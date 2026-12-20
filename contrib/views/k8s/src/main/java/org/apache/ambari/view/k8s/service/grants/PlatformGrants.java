/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ambari.view.k8s.service.grants;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

/**
 * The {@code platformGrants} block of a service definition: what the release's own Kerberos account needs on the
 * platform, turned into what KDPS writes for one release ({@link #plan}), after checking that the definition asks only
 * for what a release may be given. See docs/service-json.md, "Platform grants".
 *
 * <p>The rules a definition must follow, each one refused with a message naming it:
 * <ul>
 *   <li>The account is the principal KDPS issues for the release from a {@code kerberos} entry (the one named by
 *       {@code account}, else the first): {@link #accountProblem} accepts only {@code <service>-{{namespace}}@{{realm}}}
 *       with a constant service name, the form the Ambari server's keytab policy issues per namespace.</li>
 *   <li>A cluster setting ({@code ambariConfig}) is one of: a proxy-user property of the release's account in a
 *       configuration type of {@link #PROXY_USER_PREFIXES} ({@code <prefix>{{account}}.hosts} = exactly
 *       {@code {{proxyHosts}}}, {@code .groups} = exactly one {@code {{groups.<name>}}}); a shared switch of
 *       {@link #SHARED_SWITCHES} with its one value; an entry added to a list property of {@link #LIST_PROPERTIES}, in
 *       the one form allowed there. Anything else is refused.</li>
 *   <li>Ambari's own trusted proxy ({@code ambariTrustedProxy}) names only the account, the addresses and one group
 *       input; KDPS writes {@code .users=*}, which Ambari checks together with the groups.</li>
 *   <li>A Ranger policy ({@code rangerPolicies}) names as user only {@code {{account}}}, as groups only
 *       {@code {{groups.<name>}}}, accesses of {@link #ACCESSES} only, delegated administration only for the account
 *       alone, and resources of the release only (see {@link #volumeTemplateProblem} and
 *       {@link #hdfsTemplateProblem}). Its name starts with {@code kdps:<cluster>/<namespace>/<release>: } and its
 *       description carries {@code (KDPS <cluster>/<namespace>/<release>)}. A Trino policy goes in the release's own
 *       Ranger service only and gives groups only what {@link #TRINO_RESOURCES} allows: running queries and seeing
 *       catalogs, nothing on schemas, tables or columns.</li>
 *   <li>Storage rights ({@code storageAccess}) are given only on locations the platform context names
 *       ({@code {{context.<capability>.<field>}}}), read or read and write, and nothing on a location too wide
 *       ({@link StorageLocation}).</li>
 *   <li>Groups come from form fields the operator fills in (never Ranger's {@code public} or {@code *}), addresses
 *       from the Kubernetes nodes' internal addresses KDPS reads, or from a form field the operator fills in
 *       ({@code *} and pod networks only when typed there).</li>
 * </ul>
 */
public final class PlatformGrants {

    /** The kinds of actions a definition may declare. */
    public static final String KIND_CONFIG = "ambariConfig";
    public static final String KIND_TPROXY = "ambariTrustedProxy";
    public static final String KIND_POLICIES = "rangerPolicies";
    public static final String KIND_STORAGE = "storageAccess";

    /**
     * The configuration types where a definition may set proxy-user properties, with the property prefix: the
     * account's {@code .hosts} and {@code .groups} only. Allowing another type is a KDPS change.
     */
    static final Map<String, String> PROXY_USER_PREFIXES = Map.of(
            "ranger-admin-site", "ranger.proxyuser.",
            "ozone-httpfs-site", "httpfs.proxyuser.",
            // Atlas (atlas-application.properties): its filter reads Hadoop's proxy-user rules under this prefix.
            "application-properties", "atlas.proxyuser.");

    /**
     * The components that read each configuration type KDPS may change, as the ODP stack has them: restarted after a
     * change whether or not Ambari marks them as waiting for a restart. {@code ranger-ugsync-site} and
     * {@code ozone-httpfs-site} are declared on those components ({@code configuration-dependencies} of
     * RANGER_USERSYNC and OZONE_HTTPFS_GATEWAY); {@code ranger-admin-site} only on the RANGER service, and only Ranger
     * Admin writes it out ({@code ranger-admin-site.xml}), so it is Ranger Admin's. Ambari's REST API does not serve
     * these declarations, hence this list; a type KDPS may change must have its readers here.
     */
    public static final Map<String, Set<String>> READERS = Map.of(
            "ranger-admin-site", Set.of("RANGER_ADMIN"),
            "ranger-ugsync-site", Set.of("RANGER_USERSYNC"),
            "ozone-httpfs-site", Set.of("OZONE_HTTPFS_GATEWAY"),
            // ATLAS: the type is atlas-application.properties, read by the Atlas server when it starts.
            "application-properties", Set.of("ATLAS_SERVER"),
            // POLARIS (ODP 1.3 metainfo.xml): the type is a service-level configuration dependency, and every component's
            // configure writes it (configure_polaris); the server, MCP server and console run processes.
            "polaris-application-properties", Set.of("POLARIS_SERVER", "POLARIS_MCP_SERVER", "POLARIS_CONSOLE"),
            // AMBARI_INFRA_SOLR: Infra Solr writes its security.json from this type when it starts.
            "infra-solr-security-json", Set.of("INFRA_SOLR"));

    /** Shared HDFS directories: nothing at or under them is named after the namespace for a release. */
    static final Set<String> SHARED_HDFS_DIRECTORIES = Set.of("/user", "/tmp", "/apps", "/warehouse", "/data",
            "/app-logs", "/ranger", "/hdp", "/odp", "/mr-history", "/system");

    /**
     * The HDFS directories KDPS keeps for its releases: only at or under them may a directory be named after the
     * namespace ({@code {{namespace}}}). Allowing another one is a KDPS change.
     */
    static final Set<String> KDPS_HDFS_DIRECTORIES = Set.of("/kdps");

    /** Settings of the cluster a definition may switch on, with the only value allowed. Never removed: shared. */
    static final Map<String, String> SHARED_SWITCHES = Map.of(
            "ranger-admin-site/ranger.authentication.allow.trustedproxy", "true",
            // Polaris then takes the request's realm as its only one when no Polaris-Realm header comes: clients that
            // cannot send the header (Trino's Iceberg REST catalog) reach it. Never with several realms (switchProblem).
            "polaris-application-properties/polaris.realm-context.require-header", "false");

    /**
     * Shared switches KDPS records with each release that needs them, with the value it found, and puts back once no
     * recorded release needs them any more (untick or uninstall), provided they still hold the value KDPS wrote. The
     * other shared switches are never recorded nor taken back.
     */
    public static final Set<String> RESTORED_SWITCHES = Set.of(
            "polaris-application-properties/polaris.realm-context.require-header");

    /** Whether a shared switch is put back once no release needs it ({@link #RESTORED_SWITCHES}). */
    public static boolean restored(String type, String key) {
        return RESTORED_SWITCHES.contains(type + "/" + key);
    }

    /**
     * Why a shared switch must not be turned on in a configuration as it is now, or null when it may: Polaris's realm
     * header is what separates several realms, so it stays required when {@code polaris.realm-context.realms} lists more
     * than one.
     */
    public static String switchProblem(String type, String property, Map<String, String> current) {
        if ("polaris-application-properties".equals(type) && "polaris.realm-context.require-header".equals(property)) {
            String realms = current == null ? null : current.get("polaris.realm-context.realms");
            List<String> list = new ArrayList<>();
            for (String r : (realms == null || realms.isBlank() ? "POLARIS" : realms).split(",")) {
                if (!r.isBlank()) list.add(r.trim());
            }
            if (list.size() > 1) {
                return "Polaris serves several realms (" + String.join(", ", list) + "): the Polaris-Realm header is"
                        + " what tells them apart, so KDPS leaves polaris.realm-context.require-header as it is. Trino's"
                        + " Iceberg catalog cannot send that header: give it a Polaris with one realm, or set the header"
                        + " requirement yourself.";
            }
        }
        return null;
    }

    /** The entry form of a list property that takes the release's own account ({@code {{account}}}). */
    static final String ACCOUNT_ENTRY = "ACCOUNT";

    /**
     * List-valued settings a definition may add one entry to: separator, and the only entry form allowed, where
     * {@code GROUP} is one group the operator chose. KDPS adds the release's entry and keeps the others.
     */
    static final Map<String, String[]> LIST_PROPERTIES = Map.of(
            "ranger-ugsync-site/ranger.usersync.group.based.role.assignment.rules",
            new String[]{"&", "ROLE_ADMIN_AUDITOR:g:GROUP"},
            // Ambari Infra Solr accepts Ranger audit events only from the users listed here: the release's account,
            // so that its Ranger plugin's audit reaches Ranger's audit page.
            "infra-solr-security-json/infra_solr_ranger_audit_service_users",
            new String[]{",", ACCOUNT_ENTRY});


    /** Ambari's own trusted-proxy category (Ambari reloads it when it changes: no restart). */
    public static final String TPROXY_CATEGORY = "tproxy-configuration";
    static final String TPROXY_ENABLED = "ambari.tproxy.authentication.enabled";

    /** The accesses a policy may grant, by Ranger service type. */
    static final Map<String, Set<String>> ACCESSES = Map.of(
            "ozone", Set.of("read", "write", "create", "list", "delete", "read_acl", "write_acl"),
            "hdfs", Set.of("read", "write", "execute"),
            "trino", Set.of("execute", "show", "use"),
            "atlas", Set.of("entity-read", "entity-update", "entity-add-classification", "entity-add-label"));

    /**
     * The Atlas entity types a policy may name: what Atlas records of Hive. Nothing on Atlas's own types, its
     * administration, relationships, business metadata, or the entities of other sources.
     */
    static final Set<String> ATLAS_ENTITY_TYPES = Set.of("hive_db", "hive_table", "hive_column");

    /**
     * What an Atlas policy may give, by the one resource it names beside the entities ({@code ""}: none): reading and
     * changing an entity's own attributes (a description), adding a classification, adding a label. Never removing a
     * classification or a label, creating or deleting an entity, or anything on types: those stay with the operator's
     * own policies. Ranger's default policies hold {@code *} for the entity type; a policy that names the Hive types
     * stands beside them without touching them.
     */
    static final Map<String, Set<String>> ATLAS_RESOURCES = Map.of(
            "", Set.of("entity-read", "entity-update"),
            "classification", Set.of("entity-add-classification"),
            "entity-label", Set.of("entity-add-label"));

    /**
     * What a Trino policy may name, by resource, with the accesses allowed on it: running queries ({@code queryid},
     * execute) and seeing catalogs ({@code catalog} alone, show and use). Nothing on schemas, tables, columns, users,
     * functions or system information: rights on data stay with the operator's own policies.
     */
    static final Map<String, Set<String>> TRINO_RESOURCES = Map.of(
            "queryid", Set.of("execute"),
            "catalog", Set.of("show", "use"));

    /**
     * The only value a Trino policy's resource may hold: every query id, every catalog. Ranger refuses a second policy
     * over the same resources as one already there (error 3010), and the service's default policies hold {@code *}
     * for queryid and catalog; {@code ?*} (one character or more) is another value with the same reach, as query ids
     * and catalog names are never empty, so KDPS's own policy stands beside the defaults without touching them.
     */
    static final String TRINO_ANY = "?*";



    /** Ozone's volume of S3 buckets, shared by every S3 user: never a release's own. */
    static final String OZONE_S3_VOLUME = "s3v";

    private static final Pattern TOKEN = Pattern.compile("\\{\\{\\s*([^{}]+?)\\s*}}");
    private static final Pattern GROUP_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._@ -]{0,127}");
    private static final Pattern OZONE_VOLUME = Pattern.compile("[a-z0-9][a-z0-9.-]{2,62}");
    private static final Pattern HOST_ENTRY = Pattern.compile(
            "\\*|[0-9]{1,3}(\\.[0-9]{1,3}){3}(/[0-9]{1,2})?|[0-9a-fA-F:]+(/[0-9]{1,3})?|[A-Za-z0-9]([A-Za-z0-9.-]{0,252})");
    private static final Pattern ACCOUNT = Pattern.compile("[a-z0-9][a-z0-9_-]{0,31}");
    /** A service name, as the Ambari server accepts it for an add-on's keytabs. */
    private static final Pattern SERVICE_NAME = Pattern.compile("[a-z0-9]([a-z0-9-]{0,28}[a-z0-9])?");
    private static final Pattern ACCOUNT_TEMPLATE = Pattern.compile(
            "(\\{\\{service}}|[a-z0-9]([a-z0-9-]{0,28}[a-z0-9])?)-\\{\\{namespace}}@\\{\\{realm}}");

    private PlatformGrants() {
    }

    // ------------------------------------------------------------------------------------------------ inputs

    /** What KDPS knows of the release when it plans the grants. */
    public static final class Release {
        public String releaseName;
        public String namespace;
        /** The Kubernetes cluster KDPS deploys the release to ({@code default} for the default one). */
        public String kubernetesCluster = "default";
        public String realm;
        /** The short name of the release's Kerberos account; null when the definition has none. */
        public String account;
        /** Why the account cannot be used, or null. */
        public String accountProblem;
        /**
         * Whether the release signs in with a keytab the operator chose instead of one KDPS issues: KDPS then gives
         * that account nothing, and says so, rather than refusing the deploy.
         */
        public boolean accountOperatorOwned;
        public Map<String, Object> formValues = Collections.emptyMap();
        /** The resolved platform context, {@code <capability>.<field>} to value. */
        public Map<String, String> contextFields = Collections.emptyMap();
        /**
         * The context fields ({@code <capability>.<field>}) KDPS could not read (Ambari could not be asked), as opposed
         * to those the context does not set: an action whose target is compared with one of them is neither applied nor
         * taken back.
         */
        public Set<String> unreadContextFields = Collections.emptySet();
        /** The Kubernetes nodes' internal addresses KDPS read; empty when it could not. */
        public List<String> clusterAddresses = Collections.emptyList();
        /** What an earlier deploy of the release applied, or null. */
        public PlatformGrantsRecord recorded;
        /** {@code <ranger service>|<volume>} of the volumes other releases' policies are on. */
        public Map<String, String> otherReleasesVolumes = Collections.emptyMap();
        /**
         * The restored switches other releases record ({@code <type>/<key>} to the value found before KDPS turned it),
         * see {@link PlatformGrantsRecord#restore}; null when they could not be read (then nothing is put back).
         */
        public Map<String, String> otherReleasesSwitches = Collections.emptyMap();
        /** Whether the context is the cluster this Ambari manages: only then are its settings written. */
        public boolean managedCluster = true;
        /** Whether KDPS can write Ranger policies on the context's Ranger. */
        public boolean rangerReachable = true;
        public String contextName = "";
        /**
         * The release's own Ranger service, as KDPS named its repository when it planned the deploy (never a value of
         * the request); null: {@code <release>-<namespace>}.
         */
        public String rangerService;
        /** The Ranger services other releases record as their own repository, with the release ({@code ns/release}). */
        public Map<String, String> otherReleasesRangerServices = Collections.emptyMap();
    }

    // ------------------------------------------------------------------------------------------------ outputs

    /** One wanted property: a value to set, or (with a separator) an entry the list must hold. */
    public record Want(String value, String separator, boolean shared) {
        public boolean isEntry() { return separator != null; }
    }

    /**
     * The policies of one Ranger service an action wants: the release's own, or, with {@code storageUser}, shared KDPS
     * storage policies to which the release adds that account (see {@link StoragePolicies}).
     */
    public record PolicySet(String actionKey, String serviceType, String serviceName, List<JsonObject> policies,
                            boolean keepWithData, String storageUser) {
        public PolicySet(String actionKey, String serviceType, String serviceName, List<JsonObject> policies,
                         boolean keepWithData) {
            this(actionKey, serviceType, serviceName, policies, keepWithData, null);
        }

        public List<String> names() {
            List<String> names = new ArrayList<>();
            policies.forEach(p -> names.add(p.get("name").getAsString()));
            return names;
        }

        /** The Ozone volumes the release's own policies are on (none for shared storage policies). */
        public List<String> volumes() {
            Set<String> volumes = new LinkedHashSet<>();
            if (storageUser != null) return new ArrayList<>();
            for (JsonObject p : policies) {
                JsonObject r = p.getAsJsonObject("resources");
                if (r != null && r.has("volume")) {
                    volumes.addAll(NamedRangerPolicy.strings(r.getAsJsonObject("volume").get("values")));
                }
            }
            return new ArrayList<>(volumes);
        }
    }

    /** What KDPS writes for the release, or why it refuses. */
    public static final class Plan {
        public final List<String> refusals = new ArrayList<>();
        public final List<String> notices = new ArrayList<>();
        /** Config type to property to what is wanted, for the cluster this Ambari manages. */
        public final Map<String, Map<String, Want>> settings = new LinkedHashMap<>();
        /** Ambari's trusted-proxy properties wanted; empty when none. */
        public final Map<String, Want> tproxy = new LinkedHashMap<>();
        public final List<PolicySet> policySets = new ArrayList<>();
        /** The groups chosen, by input name: recorded for the next deploy. */
        public final Map<String, List<String>> groups = new LinkedHashMap<>();
        public String account;
        /** {@code (KDPS <cluster>/<namespace>/<release>)}: what every policy of the release carries. */
        public String ownerMarker;
        /**
         * The restored switches other releases record ({@code <type>/<key>} to the value found), from
         * {@link Release#otherReleasesSwitches}; null when unknown, and then no switch is put back.
         */
        public Map<String, String> otherSwitches = new LinkedHashMap<>();
        /**
         * The form paths gating ({@code when}) the actions that are on but change nothing: their target is not the
         * platform context's ({@code sameAsContext}), or the context is not the cluster this Ambari manages. An option
         * among them did nothing on this deploy.
         */
        public final Set<String> withoutEffect = new LinkedHashSet<>();
        /**
         * The settings ({@code <type>/<key>}) of the actions whose target could not be compared with the platform
         * context's, because that context field could not be read, to what could not be read: whatever an earlier
         * deploy set there is left as it is, still recorded, so that the next deploy decides again.
         */
        public final Map<String, String> unreadSettings = new LinkedHashMap<>();
        /** The form paths gating the action that wants each shared switch, by {@code <type>/<key>}. */
        public final Map<String, Set<String>> switchGates = new LinkedHashMap<>();
        /**
         * Set for the uninstall of the release: no later deploy of it will put back a switch it holds, so a switch that
         * cannot be put back now is said to be left for the operator.
         */
        public boolean finalRun;

        public boolean isEmpty() {
            return settings.isEmpty() && tproxy.isEmpty() && policySets.isEmpty();
        }

        /** Every refusal in one message for the operator. */
        public String refusal() {
            return refusals.isEmpty() ? null : String.join(" ", refusals);
        }
    }

    // ------------------------------------------------------------------------------------------------ account

    /**
     * Why the principal template of the account's {@code kerberos} entry cannot name a release's own account, or null
     * when it can: it must be exactly {@code <service>-{{namespace}}@{{realm}}}, the form the Ambari server's keytab
     * policy ({@code AdhocKeytabPrincipalPolicy}) issues for one namespace, where the service is a constant of
     * lower-case letters, digits and inner dashes (30 at most), written in the template or given by the entry's
     * {@code serviceName} for {@code {{service}}}. No form field and no release name can then name another account.
     */
    public static String accountProblem(String principalTemplate, String serviceName) {
        if (principalTemplate == null || principalTemplate.isBlank()) {
            return "its Kerberos entry has no principal template";
        }
        String t = principalTemplate.trim();
        Matcher m = ACCOUNT_TEMPLATE.matcher(t);
        if (!m.matches()) {
            return "the principal template '" + t + "' is not <service name>-{{namespace}}@{{realm}}";
        }
        if (m.group(1).startsWith("{{") && (serviceName == null || !SERVICE_NAME.matcher(serviceName.trim()).matches())) {
            return "{{service}} in '" + t + "' needs the entry's serviceName, a name of lower-case letters, digits and"
                    + " inner dashes";
        }
        return null;
    }

    // ------------------------------------------------------------------------------------------------ plan

    /**
     * What the block asks for the release, rendered and checked. Actions whose {@code when} is off are left out (an
     * earlier deploy's effects of them are then removed, see {@link PlatformGrantsRecord}). A plan with refusals is
     * not applied at all.
     */
    @SuppressWarnings("unchecked")
    public static Plan plan(Map<String, Object> block, Release release) {
        Plan plan = new Plan();
        plan.otherSwitches = release.otherReleasesSwitches == null ? null
                : new LinkedHashMap<>(release.otherReleasesSwitches);
        if (block == null || !(block.get("actions") instanceof List<?> actions) || actions.isEmpty()) {
            return plan;
        }
        List<Map<String, Object>> active = new ArrayList<>();
        for (Object a : actions) {
            if (!(a instanceof Map<?, ?> m)) {
                plan.refusals.add("An action of platformGrants is not an object.");
                continue;
            }
            Map<String, Object> action = (Map<String, Object>) m;
            if (isOn(action.get("when"), release.formValues)) active.add(action);
        }
        if (active.isEmpty() || !plan.refusals.isEmpty()) return plan;

        if (release.accountOperatorOwned) {
            plan.notices.add("The release signs in with the keytab of a Secret you chose: KDPS gives that account no"
                    + " rights on the platform (" + String.join(", ", keysOf(active)) + "); give them yourself.");
            return plan;
        }
        if (release.account == null || release.accountProblem != null) {
            plan.refusals.add("KDPS gives platform rights only to the Kerberos account it creates for the release, and"
                    + " this service's account cannot be one: " + (release.accountProblem == null
                    ? "it declares no Kerberos account" : release.accountProblem) + ".");
            return plan;
        }
        if (!ACCOUNT.matcher(release.account).matches()) {
            plan.refusals.add("The release's Kerberos account '" + release.account + "' is not a plain account name.");
            return plan;
        }
        plan.account = release.account;
        plan.ownerMarker = ownerMarker(release.kubernetesCluster, release.namespace, release.releaseName);

        Renderer r = new Renderer(block, release, plan);
        Set<String> keys = new LinkedHashSet<>();
        for (Map<String, Object> action : active) {
            String key = str(action.get("key"));
            if (key.isBlank() || !key.matches("[a-z0-9][a-z0-9-]{0,40}") || !keys.add(key)) {
                plan.refusals.add("The platformGrants action '" + key + "' needs a unique key of lower-case letters,"
                        + " digits and dashes.");
                continue;
            }
            String unread = r.contextUnread(action);
            if (unread != null) {
                // Review 20, R13-2: a context that could not be read is not a context without that target. Nothing is
                // applied, nothing is taken back, and the option is not counted as without effect.
                String label = action.get("label") == null ? str(action.get("key")) : str(action.get("label"));
                plan.notices.add(label + ": " + unread + ", so KDPS changes nothing there on this deploy and decides"
                        + " again at the next one.");
                if (action.get("configs") instanceof Map<?, ?> configs) {
                    configs.forEach((type, props) -> {
                        if (props instanceof Map<?, ?> m) {
                            m.keySet().forEach(k -> plan.unreadSettings.put(type + "/" + k, unread));
                        }
                    });
                }
                continue;
            }
            String elsewhere = r.notTheContexts(action);
            if (elsewhere != null) {
                plan.notices.add(elsewhere);
                plan.withoutEffect.addAll(whenPaths(action));
                continue;
            }
            String kind = str(action.get("kind"));
            switch (kind) {
                case KIND_CONFIG -> r.config(key, action);
                case KIND_TPROXY -> r.tproxy(key, action);
                case KIND_POLICIES -> r.policies(key, action);
                case KIND_STORAGE -> r.storage(key, action);
                default -> plan.refusals.add("The platformGrants action '" + key + "' has the unknown kind '" + kind
                        + "'.");
            }
        }
        return plan;
    }

    /**
     * The form fields a block reads (its {@code when}s, group and address fields, Ranger service fields and
     * {@code {{form.<path>}}} tokens): only their values travel with the deploy's steps, never the whole form.
     */
    @SuppressWarnings("unchecked")
    public static Set<String> formPaths(Map<String, Object> block) {
        Set<String> paths = new LinkedHashSet<>();
        if (block == null) return paths;
        if (block.get("groups") instanceof Map<?, ?> g) {
            for (Object decl : g.values()) {
                if (decl instanceof Map<?, ?> d && d.get("field") != null) paths.add(str(d.get("field")));
            }
        }
        if (block.get("hosts") instanceof Map<?, ?> h && h.get("field") != null) paths.add(str(h.get("field")));
        if (block.get("actions") instanceof List<?> actions) {
            for (Object a : actions) {
                if (!(a instanceof Map<?, ?> m)) continue;
                for (Object w : m.get("when") instanceof List<?> l ? l : m.get("when") == null ? List.of()
                        : List.of(m.get("when"))) {
                    paths.add(str(w).split("=", 2)[0].trim());
                }
                if (m.get("sameAsContext") instanceof Map<?, ?> same && same.get("field") != null) {
                    paths.add(str(same.get("field")));
                }
                if (m.get("serviceNameField") != null) paths.add(str(m.get("serviceNameField")));
            }
        }
        Matcher t = TOKEN.matcher(new com.google.gson.Gson().toJson(block));
        while (t.find()) {
            for (String alt : t.group(1).split("\\|")) {
                if (alt.trim().startsWith("form.")) paths.add(alt.trim().substring(5));
            }
        }
        paths.removeIf(String::isBlank);
        return paths;
    }

    /** The form paths an action's {@code when} reads. */
    static Set<String> whenPaths(Map<?, ?> action) {
        Set<String> out = new LinkedHashSet<>();
        Object when = action.get("when");
        for (Object w : when instanceof List<?> l ? l : when == null ? List.of() : List.of(when)) {
            String path = str(w).split("=", 2)[0].trim();
            if (!path.isBlank()) out.add(path);
        }
        return out;
    }

    /** The values of {@code paths} in {@code formValues}, keyed by path. */
    public static Map<String, Object> formSubset(Map<String, Object> formValues, Set<String> paths) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String p : paths) {
            Object v = valueAt(formValues, p);
            if (v != null) out.put(p, v);
        }
        return out;
    }

    private static List<String> keysOf(List<Map<String, Object>> actions) {
        List<String> keys = new ArrayList<>();
        actions.forEach(a -> keys.add(a.get("label") != null ? str(a.get("label")) : str(a.get("key"))));
        return keys;
    }

    /** Whether a {@code when} holds: absent, or the form value at that dotted path is true. */
    static boolean isOn(Object when, Map<String, Object> formValues) {
        if (when instanceof List<?> all) return all.stream().allMatch(w -> isOn(w, formValues));
        if (when == null || String.valueOf(when).isBlank()) return true;
        String[] gate = String.valueOf(when).split("=", 2);
        Object v = valueAt(formValues, gate[0].trim());
        // "path=value": on when the field holds that value; "path": on when it is true.
        String expected = gate.length == 2 ? gate[1].trim() : "true";
        return v != null && expected.equalsIgnoreCase(String.valueOf(v).trim());
    }

    /** The form value at a dotted path, flat key first. */
    @SuppressWarnings("unchecked")
    static Object valueAt(Map<String, Object> values, String path) {
        if (values == null || path == null) return null;
        if (values.containsKey(path)) return values.get(path);
        Object cur = values;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = ((Map<String, Object>) m).get(part);
        }
        return cur;
    }

    /** The entries of a comma-separated (or list) form value, trimmed, blanks left out. */
    static List<String> entries(Object v) {
        List<String> out = new ArrayList<>();
        if (v == null) return out;
        if (v instanceof List<?> l) {
            for (Object o : l) if (o != null && !String.valueOf(o).isBlank()) out.add(String.valueOf(o).trim());
            return out;
        }
        for (String s : String.valueOf(v).split("[,\\n]")) if (!s.isBlank()) out.add(s.trim());
        return out;
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o).trim();
    }

    // ------------------------------------------------------------------------------------------------ rendering

    /** Renders and checks the actions of one block for one release. */
    private static final class Renderer {
        private final Release release;
        private final Plan plan;
        /** Group input name to its declaration. */
        private final Map<String, Map<String, Object>> groupInputs = new LinkedHashMap<>();
        private final Map<String, Object> hostsInput;
        private List<String> hosts;

        @SuppressWarnings("unchecked")
        Renderer(Map<String, Object> block, Release release, Plan plan) {
            this.release = release;
            this.plan = plan;
            if (block.get("groups") instanceof Map<?, ?> g) {
                for (Map.Entry<?, ?> e : g.entrySet()) {
                    if (e.getValue() instanceof Map<?, ?> decl) {
                        groupInputs.put(String.valueOf(e.getKey()), (Map<String, Object>) decl);
                    }
                }
            }
            this.hostsInput = block.get("hosts") instanceof Map<?, ?> h ? (Map<String, Object>) h : Map.of();
        }

        /** What each group input gives the actions: the groups typed, or those of its {@code else} input. */
        private final Map<String, List<String>> givenGroups = new LinkedHashMap<>();

        /**
         * The groups of input {@code name}: typed in its form field, else those an earlier deploy recorded; and, for an
         * input that declares {@code else} and names nobody, the groups of that other input, read at each deploy (only
         * what was typed is recorded, so the field stays empty and keeps following the other one).
         */
        List<String> groups(String name, String where) {
            if (givenGroups.containsKey(name)) return givenGroups.get(name);
            List<String> typed = typedGroups(name, where);
            List<String> given = typed;
            Map<String, Object> decl = groupInputs.get(name);
            String other = decl == null ? "" : str(decl.get("else"));
            if (!other.isBlank()) {
                Map<String, Object> otherDecl = groupInputs.get(other);
                if (otherDecl == null || other.equals(name) || !str(otherDecl.get("else")).isBlank()) {
                    plan.refusals.add("The group input '" + name + "' names '" + other + "' as its else, which must be"
                            + " another group input of platformGrants.groups, itself without an else.");
                } else if (typed.isEmpty()) {
                    givenGroups.put(name, List.of());
                    given = groups(other, "The group input '" + name + "'");
                    // What the input promises of its own groups holds for those it takes from the other one.
                    String label = decl.get("label") == null ? str(decl.get("field")) : str(decl.get("label"));
                    if (Boolean.TRUE.equals(decl.get("single")) && given.size() > 1) {
                        plan.refusals.add("Name one group in '" + label + "': left empty it takes the groups of '"
                                + str(otherDecl.getOrDefault("label", other)) + "', which are several.");
                    }
                    String within = str(decl.get("within"));
                    if (!within.isBlank() && !within.equals(other) && !given.isEmpty()) {
                        List<String> outer = groups(within, "The group input '" + name + "'");
                        for (String g : given) {
                            if (!outer.contains(g)) {
                                plan.refusals.add("The group '" + g + "', taken for '" + label + "' left empty, must also"
                                        + " be one of the groups of '" + str(groupInputs.getOrDefault(within, Map.of())
                                        .getOrDefault("label", within)) + "'.");
                            }
                        }
                    }
                }
            }
            givenGroups.put(name, given);
            return given;
        }

        /** The groups typed in the input's own field (or recorded by an earlier deploy), checked. */
        private List<String> typedGroups(String name, String where) {
            if (plan.groups.containsKey(name)) return plan.groups.get(name);
            Map<String, Object> decl = groupInputs.get(name);
            if (decl == null) {
                plan.refusals.add(where + " names the group input '" + name + "', which platformGrants.groups does"
                        + " not declare.");
                plan.groups.put(name, List.of());
                return List.of();
            }
            String field = str(decl.get("field"));
            String label = decl.get("label") == null ? field : str(decl.get("label"));
            // The field as sent decides, emptied included (nobody; refused when required): the wizard shows the last
            // deploy's groups in it. Only a deploy that sends no form at all (a redeploy without the wizard) keeps them.
            Object sent = valueAt(release.formValues, field);
            List<String> chosen = entries(sent);
            if (sent == null && release.recorded != null) {
                chosen = release.recorded.groups().getOrDefault(name, List.of());
            }
            List<String> valid = new ArrayList<>();
            for (String g : chosen) {
                if ("public".equalsIgnoreCase(g)) {
                    plan.refusals.add("'" + g + "' in '" + label + "' is Ranger's group of every user: name the groups"
                            + " of the people who use the release.");
                } else if (!GROUP_NAME.matcher(g).matches()) {
                    plan.refusals.add("'" + g + "' in '" + label + "' is not a group name.");
                } else if (!valid.contains(g)) {
                    valid.add(g);
                }
            }
            boolean single = Boolean.TRUE.equals(decl.get("single"));
            if (single && valid.size() > 1) {
                plan.refusals.add("Name one group only in '" + label + "'.");
            }
            String within = str(decl.get("within"));
            if (within.equals(name)) {
                plan.refusals.add("The group input '" + name + "' names itself as its within.");
                within = "";
            }
            if (!within.isBlank() && !valid.isEmpty()) {
                List<String> outer = groups(within, "The group input '" + name + "'");
                for (String g : valid) {
                    if (!outer.contains(g)) {
                        plan.refusals.add("The group '" + g + "' of '" + label + "' must also be one of the groups of '"
                                + str(groupInputs.getOrDefault(within, Map.of()).getOrDefault("label", within)) + "'.");
                    }
                }
            }
            if (valid.isEmpty() && Boolean.TRUE.equals(decl.get("required"))) {
                plan.refusals.add("Name the groups in '" + label + "': " + where.toLowerCase(Locale.ROOT)
                        + " needs them.");
            }
            plan.groups.put(name, valid);
            return valid;
        }

        /** The addresses the release connects from: typed in the hosts field, else the cluster's. */
        List<String> hosts() {
            if (hosts != null) return hosts;
            String field = str(hostsInput.get("field"));
            List<String> typed = field.isBlank() ? List.of() : entries(valueAt(release.formValues, field));
            List<String> chosen = new ArrayList<>(typed);
            if (typed.isEmpty()) {
                // The nodes' own addresses only: a network or every address only when the operator types it.
                for (String a : release.clusterAddresses) {
                    if (!a.contains("/") && !a.equals("*") && !chosen.contains(a)) chosen.add(a);
                }
            }
            for (String h : chosen) {
                if (!HOST_ENTRY.matcher(h).matches()) {
                    plan.refusals.add("'" + h + "' is not an address, a network or a host name.");
                }
            }
            if (chosen.isEmpty()) {
                plan.refusals.add("KDPS could not read the addresses of the Kubernetes nodes"
                        + (field.isBlank() ? "." : ": type the addresses the release connects from in the form."));
            }
            hosts = chosen;
            return hosts;
        }

        /** The value of one {@code {{...}}} token (alternatives separated by {@code |}: first non-blank wins). */
        String token(String expr, String where) {
            for (String alt : expr.split("\\|")) {
                String t = alt.trim();
                String v = switch (t) {
                    case "releaseName" -> release.releaseName;
                    case "namespace" -> release.namespace;
                    case "realm" -> release.realm;
                    case "account" -> release.account;
                    case "proxyHosts" -> String.join(",", hosts());
                    default -> {
                        if (t.startsWith("groups.")) yield String.join(",", groups(t.substring(7), where));
                        if (t.startsWith("form.")) yield String.join(",", entries(valueAt(release.formValues, t.substring(5))));
                        if (t.startsWith("context.")) yield release.contextFields.get(t.substring(8));
                        plan.refusals.add(where + " uses the unknown {{" + t + "}}.");
                        yield "";
                    }
                };
                if (v != null && !v.isBlank()) return v.trim();
            }
            return "";
        }

        String render(String template, String where) {
            if (template == null) return "";
            Matcher m = TOKEN.matcher(template);
            StringBuilder out = new StringBuilder();
            while (m.find()) m.appendReplacement(out, Matcher.quoteReplacement(token(m.group(1), where)));
            m.appendTail(out);
            return out.toString();
        }

        /** The group input a template names, when it is exactly one {@code {{groups.<name>}}}; else null. */
        static String onlyGroupInput(String template) {
            Matcher m = Pattern.compile("\\{\\{\\s*groups\\.([A-Za-z0-9_-]+)\\s*}}").matcher(template == null ? "" : template.trim());
            return m.matches() ? m.group(1) : null;
        }

        // ---------------------------------------------------------------- ambariConfig

        @SuppressWarnings("unchecked")
        void config(String key, Map<String, Object> action) {
            String where = "The action '" + key + "'";
            if (!(action.get("configs") instanceof Map<?, ?> configs) || configs.isEmpty()) {
                plan.refusals.add(where + " sets no configuration.");
                return;
            }
            Map<String, Map<String, Want>> wanted = new LinkedHashMap<>();
            for (Map.Entry<?, ?> byType : configs.entrySet()) {
                String type = String.valueOf(byType.getKey());
                if (!type.matches("[a-z0-9][a-z0-9_.-]{0,99}") || !(byType.getValue() instanceof Map<?, ?> props)) {
                    plan.refusals.add(where + " names the configuration '" + type + "', which is not a configuration"
                            + " type with properties.");
                    continue;
                }
                for (Map.Entry<?, ?> p : props.entrySet()) {
                    String keyTemplate = String.valueOf(p.getKey());
                    String property = render(keyTemplate, where);
                    Want want = settingWant(where, type, keyTemplate, property, p.getValue());
                    if (want != null) wanted.computeIfAbsent(type, t -> new LinkedHashMap<>()).put(property, want);
                }
            }
            if (!release.managedCluster) {
                plan.notices.add("The platform context '" + release.contextName + "' is not the cluster this Ambari"
                        + " manages: set these yourself there: " + describe(wanted) + ".");
                plan.withoutEffect.addAll(whenPaths(action));
                return;
            }
            wanted.forEach((type, props) -> plan.settings.computeIfAbsent(type, t -> new LinkedHashMap<>()).putAll(props));
            wanted.forEach((type, props) -> props.forEach((property, w) -> {
                if (w.shared()) {
                    plan.switchGates.computeIfAbsent(type + "/" + property, k -> new LinkedHashSet<>())
                            .addAll(whenPaths(action));
                }
            }));
        }

        /** What one declared property becomes, or null (with a refusal) when the definition may not ask for it. */
        @SuppressWarnings("unchecked")
        Want settingWant(String where, String type, String keyTemplate, String property, Object rawValue) {
            String id = type + "/" + property;
            String proxyPrefix = PROXY_USER_PREFIXES.get(type);
            String suffix = proxyPrefix != null && keyTemplate.startsWith(proxyPrefix + "{{account}}.")
                    ? keyTemplate.substring((proxyPrefix + "{{account}}.").length()) : null;
            if (suffix != null && (suffix.equals("hosts") || suffix.equals("groups"))) {
                String template = rawValue == null ? "" : String.valueOf(rawValue).trim();
                if ("hosts".equals(suffix)) {
                    if (!template.equals("{{proxyHosts}}")) {
                        plan.refusals.add(where + ": " + id + " must be exactly {{proxyHosts}}.");
                        return null;
                    }
                    return new Want(render(template, where), null, false);
                }
                String input = onlyGroupInput(template);
                if (input == null) {
                    plan.refusals.add(where + ": " + id + " must be exactly one {{groups.<name>}}.");
                    return null;
                }
                List<String> groups = groups(input, where);
                if (groups.isEmpty()) {
                    plan.refusals.add(where + ": " + id + " needs at least one group.");
                    return null;
                }
                return new Want(String.join(",", groups), null, false);
            }
            String sharedValue = SHARED_SWITCHES.get(id);
            if (sharedValue != null && !keyTemplate.contains("{{")) {
                if (!sharedValue.equals(String.valueOf(rawValue).trim())) {
                    plan.refusals.add(where + ": " + id + " may only be set to " + sharedValue + ".");
                    return null;
                }
                return new Want(sharedValue, null, true);
            }
            String[] list = LIST_PROPERTIES.get(id);
            if (list != null && !keyTemplate.contains("{{") && rawValue instanceof Map<?, ?> entry) {
                String add = str(((Map<String, Object>) entry).get("addEntry"));
                String sep = str(((Map<String, Object>) entry).get("separator"));
                if (ACCOUNT_ENTRY.equals(list[1])) {
                    if (!list[0].equals(sep) || !"{{account}}".equals(add.trim())) {
                        plan.refusals.add(where + ": KDPS adds to " + id + " only the release's account '{{account}}',"
                                + " separated by '" + list[0] + "'.");
                        return null;
                    }
                    return new Want(release.account, list[0], false);
                }
                String prefix = list[1].substring(0, list[1].indexOf("GROUP"));
                String input = add.startsWith(prefix) ? onlyGroupInput(add.substring(prefix.length())) : null;
                if (!list[0].equals(sep) || input == null) {
                    plan.refusals.add(where + ": KDPS adds to " + id + " only entries '" + list[1].replace("GROUP",
                            "{{groups.<name>}}") + "' separated by '" + list[0] + "'.");
                    return null;
                }
                Map<String, Object> decl = groupInputs.getOrDefault(input, Map.of());
                if (!Boolean.TRUE.equals(decl.get("single"))) {
                    plan.refusals.add(where + ": the group of " + id + " must come from a group input marked single.");
                    return null;
                }
                List<String> groups = groups(input, where);
                if (groups.isEmpty()) return null; // optional and not chosen: nothing to add
                return new Want(prefix + groups.get(0), list[0], false);
            }
            List<String> allowed = new ArrayList<>();
            PROXY_USER_PREFIXES.forEach((t, prefix) -> allowed.add(t + "/" + prefix + "{{account}}.hosts|groups"));
            java.util.Collections.sort(allowed);
            plan.refusals.add(where + " asks for " + type + "/" + keyTemplate + ", which KDPS does not let a definition"
                    + " change: only " + String.join(", ", allowed) + ", " + String.join(", ", SHARED_SWITCHES.keySet())
                    + " and entries of " + String.join(", ", LIST_PROPERTIES.keySet()) + ".");
            return null;
        }

        // ---------------------------------------------------------------- ambariTrustedProxy

        void tproxy(String key, Map<String, Object> action) {
            String where = "The action '" + key + "'";
            String input = onlyGroupInput(str(action.get("groups")));
            if (input == null) {
                plan.refusals.add(where + ": groups must be exactly one {{groups.<name>}}.");
                return;
            }
            List<String> groups = groups(input, where);
            String prefix = "ambari.tproxy.proxyuser." + release.account;
            Map<String, Want> wanted = new LinkedHashMap<>();
            wanted.put(TPROXY_ENABLED, new Want("true", null, true));
            wanted.put(prefix + ".hosts", new Want(String.join(",", hosts()), null, false));
            // Ambari accepts a proxied user only when the user AND one of its groups match: the groups restrict it.
            wanted.put(prefix + ".users", new Want("*", null, false));
            wanted.put(prefix + ".groups", new Want(String.join(",", groups), null, false));
            if (groups.isEmpty()) {
                plan.refusals.add(where + " needs at least one group.");
                return;
            }
            if (!release.managedCluster) {
                plan.notices.add("The platform context '" + release.contextName + "' is not the cluster this Ambari"
                        + " manages: set Ambari's trusted proxy there yourself: " + describe(Map.of(TPROXY_CATEGORY,
                        wanted)) + ".");
                return;
            }
            plan.tproxy.putAll(wanted);
        }

        // ---------------------------------------------------------------- storageAccess

        /**
         * Read (and write) rights for the release's account on storage the platform context names (Trino's Hive
         * catalog: the Hive warehouses), as Ranger policies in the HDFS or Ozone service holding each location. A
         * location is only ever a {@code {{context.<capability>.<field>}}}: a definition cannot point at storage of
         * its own choosing. A location KDPS cannot read, or one too wide to grant (the root, a wildcard), gives
         * nothing and a notice; so does a file system Ranger does not protect here.
         */
        void storage(String key, Map<String, Object> action) {
            String where = "The action '" + key + "'";
            String access = str(action.get("access"));
            if (!access.equals("readWrite") && !access.equals("read")) {
                plan.refusals.add(where + ": access must be read or readWrite.");
                return;
            }
            List<String> templates = entriesOf(action.get("locations"));
            if (templates.isEmpty()) {
                plan.refusals.add(where + " names no location.");
                return;
            }
            String label = action.get("label") == null ? key : str(action.get("label"));
            Map<String, Map<String, JsonObject>> byType = new LinkedHashMap<>();
            for (String t : templates) {
                if (!t.trim().matches("\\{\\{\\s*context\\.[A-Za-z0-9_]+\\.[A-Za-z0-9_]+\\s*}}")) {
                    plan.refusals.add(where + ": a location must be exactly one {{context.<capability>.<field>}},"
                            + " where the platform keeps its data, not '" + t + "'.");
                    continue;
                }
                String uri = render(t, where);
                if (uri.isBlank()) {
                    plan.notices.add(label + ": the platform context does not say where " + t.replace("{{", "")
                            .replace("}}", "").trim() + " is, so KDPS gives no rights there.");
                    continue;
                }
                StorageLocation loc = StorageLocation.parse(uri);
                if (loc.problem() != null) {
                    plan.notices.add(label + ": KDPS gives no rights on " + uri + " (" + loc.problem()
                            + "); give them yourself if the release needs them.");
                    continue;
                }
                Map<String, JsonObject> policies = byType.computeIfAbsent(loc.type(), x -> new LinkedHashMap<>());
                for (JsonObject p : loc.policies(release.account, access.equals("readWrite"))) {
                    policies.putIfAbsent(p.get("name").getAsString(), p);
                }
            }
            for (Map.Entry<String, Map<String, JsonObject>> e : byType.entrySet()) {
                String type = e.getKey();
                String service = str(release.contextFields.get(contextServiceField(type)));
                if (service.isBlank()) {
                    plan.notices.add(label + ": " + ("hdfs".equals(type) ? "HDFS" : "Ozone") + " is not protected by"
                            + " Ranger on the platform context (no Ranger service), so its own permissions apply;"
                            + " KDPS gives no policy there.");
                    continue;
                }
                if (!release.rangerReachable) {
                    plan.notices.add("KDPS cannot write policies on the Ranger of the platform context '"
                            + release.contextName + "': add " + e.getValue().keySet() + " to " + service
                            + " yourself.");
                    continue;
                }
                plan.policySets.add(new PolicySet(key, type, service, new ArrayList<>(e.getValue().values()), false,
                        release.account));
            }
        }

        // ---------------------------------------------------------------- rangerPolicies

        @SuppressWarnings("unchecked")
        void policies(String key, Map<String, Object> action) {
            String where = "The action '" + key + "'";
            String type = str(action.get("serviceType")).toLowerCase(Locale.ROOT);
            Set<String> allowed = ACCESSES.get(type);
            if (allowed == null) {
                plan.refusals.add(where + ": serviceType must be one of " + ACCESSES.keySet() + ".");
                return;
            }
            String serviceName = "";
            String nameField = str(action.get("serviceNameField"));
            if ("trino".equals(type)) {
                // The release's own Trino service, as its Ranger repository is named: never another one.
                if (!nameField.isBlank()) {
                    plan.refusals.add(where + ": a Trino policy goes in the release's own Ranger service; it names no"
                            + " serviceNameField.");
                    return;
                }
                serviceName = release.rangerService == null || release.rangerService.isBlank()
                        ? release.releaseName + "-" + release.namespace : release.rangerService.trim();
                String other = release.otherReleasesRangerServices.get(serviceName);
                if (other != null) {
                    plan.refusals.add(where + ": the Ranger service " + serviceName + " is the repository of the release "
                            + other + ", not this one's: KDPS writes no policy there.");
                    return;
                }
            }
            if ("atlas".equals(type) && !nameField.isBlank()) {
                plan.refusals.add(where + ": an Atlas policy goes in the Ranger service of the platform context's Atlas;"
                        + " it names no serviceNameField.");
                return;
            }
            if (!nameField.isBlank()) serviceName = String.join(",", entries(valueAt(release.formValues, nameField)));
            if (serviceName.isBlank()) serviceName = str(release.contextFields.get(contextServiceField(type)));
            if (serviceName.isBlank() || !serviceName.matches("[A-Za-z0-9_.-]{1,255}")) {
                plan.refusals.add("atlas".equals(type)
                        ? where + ": Atlas is not under Ranger on the platform context (KDPS finds no Ranger service of"
                        + " Atlas there), so KDPS can give no right in it: put Atlas under Ranger, or turn the option off."
                        : where + ": KDPS does not know the Ranger service of " + type + (nameField.isBlank()
                        ? "" : "; name it in the form") + ".");
                return;
            }
            if (!(action.get("policies") instanceof List<?> declared) || declared.isEmpty()) {
                plan.refusals.add(where + " declares no policy.");
                return;
            }
            String prefix = policyPrefix(release.kubernetesCluster, release.namespace, release.releaseName);
            List<JsonObject> policies = new ArrayList<>();
            Set<String> names = new LinkedHashSet<>();
            for (Object d : declared) {
                if (!(d instanceof Map<?, ?> m)) {
                    plan.refusals.add(where + " has a policy that is not an object.");
                    continue;
                }
                JsonObject p = policy(where, type, allowed, serviceName, prefix, (Map<String, Object>) m);
                if (p != null && names.add(p.get("name").getAsString())) policies.add(p);
            }
            if (policies.isEmpty()) return;
            if (!release.rangerReachable) {
                plan.notices.add("KDPS cannot write policies on the Ranger of the platform context '"
                        + release.contextName + "' (no Ranger administrator is set on it): add the policies "
                        + names + " to the Ranger service " + serviceName + " yourself.");
                return;
            }
            plan.policySets.add(new PolicySet(key, type, serviceName, policies,
                    Boolean.TRUE.equals(action.get("keepWithData"))));
        }

        @SuppressWarnings("unchecked")
        JsonObject policy(String where, String type, Set<String> allowed, String serviceName, String prefix,
                          Map<String, Object> m) {
            String shortName = render(str(m.get("name")), where);
            if (shortName.isBlank() || !shortName.matches("[A-Za-z0-9 ._,()-]{1,120}")) {
                plan.refusals.add(where + " has a policy whose name '" + shortName + "' is empty or holds other"
                        + " characters than letters, digits, spaces and . _ , ( ) -.");
                return null;
            }
            String name = prefix + shortName;
            String at = where + ", policy '" + shortName + "'";
            if (!(m.get("resources") instanceof Map<?, ?> res) || res.isEmpty()) {
                plan.refusals.add(at + " has no resources.");
                return null;
            }
            if (!templatesOfRelease(at, type, (Map<String, Object>) res)) return null;
            JsonObject resources = new JsonObject();
            for (Map.Entry<?, ?> e : res.entrySet()) {
                String kind = String.valueOf(e.getKey());
                List<String> templates = new ArrayList<>();
                boolean recursive = false;
                if (e.getValue() instanceof Map<?, ?> rm) {
                    templates = entriesOf(((Map<String, Object>) rm).get("values"));
                    recursive = Boolean.TRUE.equals(((Map<String, Object>) rm).get("isRecursive"));
                } else {
                    templates = entriesOf(e.getValue());
                }
                JsonArray values = new JsonArray();
                for (String t : templates) {
                    String v = render(t, at);
                    if (v.isBlank()) {
                        plan.refusals.add(at + ": the resource '" + kind + "' renders empty.");
                        return null;
                    }
                    values.add(v);
                }
                if (values.isEmpty()) {
                    plan.refusals.add(at + ": the resource '" + kind + "' has no values.");
                    return null;
                }
                JsonObject r = new JsonObject();
                r.add("values", values);
                r.addProperty("isExcludes", false);
                r.addProperty("isRecursive", recursive);
                resources.add(kind, r);
            }
            if (!releaseOwns(at, type, serviceName, resources, (Map<String, Object>) res)) return null;

            if (!(m.get("items") instanceof List<?> items) || items.isEmpty()) {
                plan.refusals.add(at + " grants nothing.");
                return null;
            }
            JsonArray policyItems = new JsonArray();
            for (Object o : items) {
                if (!(o instanceof Map<?, ?> im)) continue;
                Map<String, Object> item = (Map<String, Object>) im;
                List<String> users = new ArrayList<>();
                if ("trino".equals(type) && !entriesOf(item.get("users")).isEmpty()) {
                    plan.refusals.add(at + " names users: a Trino policy gives rights to groups of people only.");
                    return null;
                }
                if ("atlas".equals(type) && !entriesOf(item.get("users")).isEmpty()) {
                    plan.refusals.add(at + " names users: an Atlas policy gives rights to groups of people only.");
                    return null;
                }
                for (String u : entriesOf(item.get("users"))) {
                    if (!"{{account}}".equals(u)) {
                        plan.refusals.add(at + " names the user '" + u + "': a policy may name only {{account}}.");
                        return null;
                    }
                    users.add(release.account);
                }
                List<String> groups = new ArrayList<>();
                for (String g : entriesOf(item.get("groups"))) {
                    String input = onlyGroupInput(g);
                    if (input == null) {
                        plan.refusals.add(at + " names the group '" + g + "': a policy may name only"
                                + " {{groups.<name>}}.");
                        return null;
                    }
                    for (String chosen : groups(input, at)) if (!groups.contains(chosen)) groups.add(chosen);
                }
                if (item.get("roles") != null && !entriesOf(item.get("roles")).isEmpty()) {
                    plan.refusals.add(at + " names roles, which KDPS does not give.");
                    return null;
                }
                if (users.isEmpty() && groups.isEmpty()) continue; // an optional group left blank
                JsonArray accesses = new JsonArray();
                Set<String> allowedHere = allowed;
                if ("atlas".equals(type)) {
                    allowedHere = ATLAS_RESOURCES.get(atlasExtra(resources.keySet()));
                    if (Boolean.TRUE.equals(item.get("delegateAdmin"))) {
                        plan.refusals.add(at + ": an Atlas policy delegates no administration.");
                        return null;
                    }
                }
                if ("trino".equals(type)) {
                    allowedHere = TRINO_RESOURCES.get(resources.keySet().iterator().next());
                    if (Boolean.TRUE.equals(item.get("delegateAdmin"))) {
                        plan.refusals.add(at + ": a Trino policy delegates no administration.");
                        return null;
                    }
                }
                for (String a : entriesOf(item.get("accesses"))) {
                    if (!allowedHere.contains(a)) {
                        plan.refusals.add(at + " grants '" + a + "', which is not one of " + new java.util.TreeSet<>(allowedHere)
                                + ".");
                        return null;
                    }
                    if (!allowed.contains(a)) {
                        plan.refusals.add(at + " grants '" + a + "', which is not one of " + allowed + ".");
                        return null;
                    }
                    JsonObject access = new JsonObject();
                    access.addProperty("type", a);
                    access.addProperty("isAllowed", true);
                    accesses.add(access);
                }
                if (accesses.isEmpty()) {
                    plan.refusals.add(at + " has an item that allows nothing.");
                    return null;
                }
                boolean delegate = Boolean.TRUE.equals(item.get("delegateAdmin"));
                if (delegate && (!groups.isEmpty() || users.isEmpty())) {
                    plan.refusals.add(at + ": only the release's account alone may be a delegated administrator.");
                    return null;
                }
                JsonObject pi = new JsonObject();
                JsonArray u = new JsonArray();
                users.forEach(u::add);
                JsonArray g = new JsonArray();
                groups.forEach(g::add);
                pi.add("users", u);
                pi.add("groups", g);
                pi.add("accesses", accesses);
                pi.addProperty("delegateAdmin", delegate);
                policyItems.add(pi);
            }
            if (policyItems.isEmpty()) return null; // only optional groups, none chosen
            JsonObject p = new JsonObject();
            p.addProperty("name", name);
            String descriptionTemplate = str(m.get("description"));
            if (descriptionTemplate.contains("{{form.")) {
                plan.refusals.add(at + ": a description may not hold form values.");
                return null;
            }
            String description = render(descriptionTemplate, at);
            if (description.contains("(KDPS")) {
                plan.refusals.add(at + ": a description may not hold '(KDPS': KDPS ends it with the release's marker.");
                return null;
            }
            p.addProperty("description", (description.isBlank() ? "" : description + " ") + plan.ownerMarker);
            p.add("resources", resources);
            p.add("policyItems", policyItems);
            return p;
        }

        /**
         * Whether the policy's resource templates are the release's own, checked before anything is rendered: an
         * Ozone policy names a volume of {@link #volumeTemplateProblem}, an HDFS policy paths of
         * {@link #hdfsTemplateProblem}.
         */
        boolean templatesOfRelease(String at, String type, Map<String, Object> declared) {
            if ("trino".equals(type)) return trinoResourcesAllowed(at, declared);
            if ("atlas".equals(type)) return atlasResourcesAllowed(at, declared);
            String kind = "ozone".equals(type) ? "volume" : "path";
            if (!declared.containsKey(kind)) {
                plan.refusals.add(at + ": an " + ("ozone".equals(type) ? "Ozone policy must name the release's volume"
                        : "HDFS policy must name paths of the release") + ".");
                return false;
            }
            Object templates = declared.get(kind) instanceof Map<?, ?> m ? ((Map<?, ?>) m).get("values") : declared.get(kind);
            for (String t : entriesOf(templates)) {
                String problem = "ozone".equals(type) ? volumeTemplateProblem(t) : hdfsTemplateProblem(t);
                if (problem != null) {
                    plan.refusals.add(at + ": " + problem);
                    return false;
                }
            }
            return true;
        }

        /**
         * Whether the policy's rendered resources are the release's own (see the class comment), refusing with the
         * reason when not.
         */
        boolean releaseOwns(String at, String type, String serviceName, JsonObject resources, Map<String, Object> declared) {
            if ("trino".equals(type)) {
                // Checked again as rendered: one resource of TRINO_RESOURCES, holding TRINO_ANY only.
                if (resources.size() != 1 || !TRINO_RESOURCES.containsKey(resources.keySet().iterator().next())
                        || !NamedRangerPolicy.strings(resources.entrySet().iterator().next().getValue()
                        .getAsJsonObject().get("values")).equals(List.of(TRINO_ANY))) {
                    plan.refusals.add(at + ": a Trino policy names one of " + new java.util.TreeSet<>(TRINO_RESOURCES.keySet())
                            + " alone, with the value " + TRINO_ANY + ".");
                    return false;
                }
                return true;
            }
            if ("atlas".equals(type)) {
                // Checked again as rendered: the Hive entity types, every entity of them, one extra resource at most.
                Map<String, Object> rendered = new LinkedHashMap<>();
                for (String k : resources.keySet()) {
                    rendered.put(k, NamedRangerPolicy.strings(resources.getAsJsonObject(k).get("values")));
                }
                return atlasResourcesAllowed(at, rendered);
            }
            if ("ozone".equals(type)) {
                if (!resources.has("volume")) {
                    plan.refusals.add(at + ": an Ozone policy must name the release's volume.");
                    return false;
                }
                List<String> volumes = NamedRangerPolicy.strings(resources.getAsJsonObject("volume").get("values"));
                Object vt = declared.get("volume") instanceof Map<?, ?> vm ? ((Map<?, ?>) vm).get("values") : declared.get("volume");
                for (String t : entriesOf(vt)) {
                    String problem = volumeTemplateProblem(t);
                    if (problem != null) {
                        plan.refusals.add(at + ": " + problem);
                        return false;
                    }
                }
                for (String v : volumes) {
                    if (!OZONE_VOLUME.matcher(v).matches() || OZONE_S3_VOLUME.equals(v)) {
                        plan.refusals.add(at + ": '" + v + "' cannot be the release's volume (an Ozone volume name has 3 to 63"
                                + " lower-case letters, digits, dots and dashes, and s3v is shared by every S3 user).");
                        return false;
                    }
                    if (release.otherReleasesVolumes.containsKey(serviceName + "|" + v)) {
                        plan.refusals.add(at + ": another release already has policies on the volume '" + v + "'.");
                        return false;
                    }
                }
                return true;
            }
            // hdfs
            if (!resources.has("path")) {
                plan.refusals.add(at + ": an HDFS policy must name paths of the release.");
                return false;
            }
            Object pt = declared.get("path") instanceof Map<?, ?> pm ? ((Map<?, ?>) pm).get("values") : declared.get("path");
            for (String t : entriesOf(pt)) {
                String problem = hdfsTemplateProblem(t);
                if (problem != null) {
                    plan.refusals.add(at + ": " + problem);
                    return false;
                }
            }
            return true;
        }

        /**
         * Why an action with {@code sameAsContext} ({@code {"field": <form field>, "contextField": <capability.field>}})
         * does not concern the platform context, or null when it does: the form names another target (an override)
         * than the one the context gives, or the context gives none. The context's settings are not the target's then.
         */
        /**
         * Why an action with {@code sameAsContext} cannot be judged on this deploy ("the platform context's Polaris could
         * not be read"), or null when it can: the context field it compares with has no value because KDPS could not
         * read it ({@link Release#unreadContextFields}), which says nothing of the target.
         */
        String contextUnread(Map<String, Object> action) {
            if (!(action.get("sameAsContext") instanceof Map<?, ?> same)) return null;
            String field = str(same.get("contextField"));
            if (!str(release.contextFields.get(field)).isBlank() || release.unreadContextFields == null
                    || !release.unreadContextFields.contains(field)) {
                return null;
            }
            String capability = field.contains(".") ? field.substring(0, field.indexOf('.')) : field;
            return "the platform context's " + (capability.isEmpty() ? field
                    : Character.toUpperCase(capability.charAt(0)) + capability.substring(1)) + " could not be read";
        }

        String notTheContexts(Map<String, Object> action) {
            if (!(action.get("sameAsContext") instanceof Map<?, ?> same)) return null;
            String typed = str(valueAt(release.formValues, str(same.get("field")))).trim();
            String context = str(release.contextFields.get(str(same.get("contextField")))).trim();
            if (context.isBlank() || (!typed.isBlank() && !stripSlash(typed).equalsIgnoreCase(stripSlash(context)))) {
                String label = action.get("label") == null ? str(action.get("key")) : str(action.get("label"));
                String settings = action.get("configs") instanceof Map<?, ?> c ? describeDeclared(c) : "";
                return label + ": the target is not the platform context's (" + (typed.isBlank() ? "none on the context"
                        : typed) + "), so KDPS changes nothing there" + (settings.isBlank() ? "" : "; set it yourself: "
                        + settings) + ".";
            }
            return null;
        }

        private String stripSlash(String s) {
            return s.replaceAll("/+$", "");
        }

        private String describeDeclared(Map<?, ?> configs) {
            List<String> out = new ArrayList<>();
            configs.forEach((type, props) -> {
                if (props instanceof Map<?, ?> m) m.forEach((k, v) -> out.add(type + "/" + k + "=" + v));
            });
            return String.join(", ", out);
        }

        /**
         * Whether a Trino policy's declared resources are allowed: one resource of {@link #TRINO_RESOURCES} alone (never a
         * catalog with a schema, table or column under it), holding {@link #TRINO_ANY} only, not recursive.
         */
        /**
         * Whether an Atlas policy names what {@link #ATLAS_RESOURCES} allows: {@code entity-type} holding Hive's types
         * only ({@link #ATLAS_ENTITY_TYPES}), {@code entity-classification} and {@code entity} holding {@code *}, and at
         * most one of {@code classification} or {@code entity-label}, holding {@code *}. Nothing recursive, no token.
         */
        private boolean atlasResourcesAllowed(String at, Map<String, Object> declared) {
            String expected = "entity-type among " + new java.util.TreeSet<>(ATLAS_ENTITY_TYPES)
                    + ", entity-classification and entity with the value *, and at most one of classification or"
                    + " entity-label with the value *";
            Set<String> kinds = new LinkedHashSet<>();
            for (Object k : declared.keySet()) kinds.add(String.valueOf(k));
            String extra = atlasExtra(kinds);
            if (extra == null) {
                plan.refusals.add(at + ": an Atlas policy names " + expected + ".");
                return false;
            }
            for (Map.Entry<String, Object> e : declared.entrySet()) {
                Object r = e.getValue();
                Object values = r instanceof Map<?, ?> m ? ((Map<?, ?>) m).get("values") : r;
                boolean recursive = r instanceof Map<?, ?> m && Boolean.TRUE.equals(((Map<?, ?>) m).get("isRecursive"));
                List<String> held = entriesOf(values);
                boolean ok = "entity-type".equals(e.getKey())
                        ? !held.isEmpty() && ATLAS_ENTITY_TYPES.containsAll(held) : held.equals(List.of("*"));
                if (recursive || !ok) {
                    plan.refusals.add(at + ": an Atlas policy names " + expected + ".");
                    return false;
                }
            }
            return true;
        }

        private boolean trinoResourcesAllowed(String at, Map<String, Object> declared) {
            String expected = "one of " + new java.util.TreeSet<>(TRINO_RESOURCES.keySet()) + " alone, with the value "
                    + TRINO_ANY;
            if (declared.size() != 1 || !TRINO_RESOURCES.containsKey(declared.keySet().iterator().next())) {
                plan.refusals.add(at + ": a Trino policy names " + expected + "; nothing on schemas, tables or columns.");
                return false;
            }
            Object r = declared.values().iterator().next();
            Object values = r instanceof Map<?, ?> m ? ((Map<?, ?>) m).get("values") : r;
            boolean recursive = r instanceof Map<?, ?> m && Boolean.TRUE.equals(((Map<?, ?>) m).get("isRecursive"));
            if (recursive || !entriesOf(values).equals(List.of(TRINO_ANY))) {
                plan.refusals.add(at + ": a Trino policy names " + expected + ".");
                return false;
            }
            return true;
        }
    }

    /**
     * Why an Ozone volume template is not the release's own, or null when it is: exactly {@code {{account}}}, or a
     * literal followed by {@code -{{namespace}}} or {@code -{{account}}}. The account is the release's alone (the keytab
     * policy issues it per namespace), so is the volume; a form field or a fallback could name any volume.
     */
    static String volumeTemplateProblem(String template) {
        String t = template == null ? "" : template.trim();
        if (t.equals("{{account}}") || t.matches("[a-z0-9][a-z0-9.-]*-\\{\\{(namespace|account)}}")) return null;
        return "the volume '" + t + "' must be {{account}}, or a name followed by -{{namespace}} or -{{account}}";
    }

    /**
     * Why an HDFS path template is not the release's own, or null when it is: fixed directories of the definition, then
     * {@code /{{account}}} (anywhere but at the root), or {@code /{{namespace}}} only at or under a directory KDPS keeps
     * ({@link #KDPS_HDFS_DIRECTORIES}) and never at or under a shared one ({@link #SHARED_HDFS_DIRECTORIES}), then fixed
     * directories only. No other token, no wildcard, no {@code .} or {@code ..} component.
     */
    static String hdfsTemplateProblem(String template) {
        String t = template == null ? "" : template.trim();
        Matcher m = Pattern.compile("((?:/[A-Za-z0-9._-]+)+)/\\{\\{(account|namespace)}}((?:/[A-Za-z0-9._-]+)*)").matcher(t);
        if (!m.matches() || java.util.Arrays.asList(t.split("/")).stream().anyMatch(c -> c.equals(".") || c.equals(".."))) {
            return "the path '" + t + "' must be a directory of the definition followed by /{{account}} (or"
                    + " /{{namespace}}), then fixed directories only";
        }
        if (m.group(2).equals("namespace")) {
            String parent = m.group(1);
            boolean shared = SHARED_HDFS_DIRECTORIES.stream().anyMatch(d -> parent.equals(d) || parent.startsWith(d + "/"));
            boolean kdps = KDPS_HDFS_DIRECTORIES.stream().anyMatch(d -> parent.equals(d) || parent.startsWith(d + "/"));
            if (shared || !kdps) {
                return "the path '" + t + "' puts the namespace under " + parent + ": a directory named after the"
                        + " namespace may only be under " + new java.util.TreeSet<>(KDPS_HDFS_DIRECTORIES)
                        + "; use /{{account}} elsewhere";
            }
        }
        return null;
    }

    /** {@code kdps:<cluster>/<namespace>/<release>: }: every policy KDPS keeps for a release starts with it. */
    public static String policyPrefix(String kubernetesCluster, String namespace, String releaseName) {
        return NamedRangerPolicy.NAME_PREFIX + kubernetesCluster + "/" + namespace + "/" + releaseName + ": ";
    }

    /** {@code (KDPS <cluster>/<namespace>/<release>)}: the owner marker every policy of the release carries. */
    public static String ownerMarker(String kubernetesCluster, String namespace, String releaseName) {
        return "(KDPS " + kubernetesCluster + "/" + namespace + "/" + releaseName + ")";
    }

    /** The context field naming the Ranger service of a type. */
    public static String contextServiceField(String type) {
        if ("atlas".equals(type)) return "atlas.atlasRangerServiceName";
        return "hdfs".equals(type) ? "hadoop.hdfsRangerServiceName" : type + ".rangerServiceName";
    }

    /**
     * The one resource an Atlas policy names beside the entities ({@code ""} when none), or null when its resources
     * are not exactly {@code entity-type}, {@code entity-classification}, {@code entity} and at most one of
     * {@link #ATLAS_RESOURCES}' others.
     */
    static String atlasExtra(Set<String> kinds) {
        Set<String> rest = new LinkedHashSet<>(kinds);
        if (!rest.remove("entity-type") | !rest.remove("entity-classification") | !rest.remove("entity")) return null;
        if (rest.isEmpty()) return "";
        if (rest.size() != 1) return null;
        String extra = rest.iterator().next();
        return ATLAS_RESOURCES.containsKey(extra) && !extra.isEmpty() ? extra : null;
    }

    private static List<String> entriesOf(Object o) {
        List<String> out = new ArrayList<>();
        if (o instanceof List<?> l) {
            for (Object x : l) if (x != null && !String.valueOf(x).isBlank()) out.add(String.valueOf(x).trim());
        } else if (o != null && !String.valueOf(o).isBlank()) {
            out.add(String.valueOf(o).trim());
        }
        return out;
    }

    static String describe(Map<String, Map<String, Want>> settings) {
        List<String> parts = new ArrayList<>();
        settings.forEach((type, props) -> props.forEach((k, w) -> parts.add(type + "/" + k
                + (w.isEntry() ? " += " : " = ") + w.value())));
        return String.join("; ", parts);
    }
}
