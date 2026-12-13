/*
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

package org.apache.ambari.view.k8s.service;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import io.fabric8.kubernetes.api.model.Secret;
import org.apache.ambari.view.k8s.dto.security.GroupDirectoryConfig;
import org.apache.ambari.view.k8s.dto.security.LdapConfig;
import org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO;

/**
 * Trino reads a person's groups itself, from the directory of the security profile: its LDAP group provider, configured
 * by {@code group-provider.properties} on the coordinator. Ranger then only compares those groups with the groups its
 * policies name.
 *
 * <p>The directory is the profile's "Directory for groups", whatever its sign-in mode (OIDC included), or its LDAP
 * sign-in directory when that part has the tick "Same directory as sign-in" ({@link #select}). Otherwise no provider is
 * written and nothing changes in the release. Ranger's user store is never a source of groups.</p>
 *
 * <p>The whole file, bind password included, is kept in a Secret of the release namespace that KDPS writes and labels
 * as the release's ({@code <release>-kdps-group-provider}, removed with the release). It reaches the coordinator only,
 * mounted as one file in Trino's configuration directory through the chart's {@code coordinator.secretMounts}, which
 * KDPS adds to without replacing the operator's entries. Neither the password nor the file goes through a ConfigMap,
 * an environment variable or the chart's values. The coordinator pod carries the Secret's revision as an annotation:
 * a new file (a changed password included) restarts it, and the same file does not.</p>
 *
 * <p>Property names are those of Trino 484's LDAP group provider. Groups are read from the person's member-of attribute
 * ({@code ldap.use-group-filter=false}), named by the group name attribute ({@code cn} by default). An {@code ldap://}
 * address gets {@code ldap.allow-insecure=true}, without which Trino 484 does not start; Trino then sends the bind
 * password unencrypted (it does not use StartTLS). The directory's certificate is checked against Java's default trust
 * store, which is the release truststore when the chart mounts one in JKS (it then names it with
 * {@code -Djavax.net.ssl.trustStore}), and Java's default authorities otherwise. The file names a truststore of its own
 * ({@code ldap.ssl.truststore.*}) only when the chart mounts one that is not Java's default (PEM): given one, Trino 484
 * makes its own SSL context and an LDAP socket factory of its own, which failed every lookup on a cluster running JDK 25
 * ("SSLContext was not set"); see {@link #truststore}.</p>
 */
final class GroupDirectoryProvider {

    /** The Secret key holding the file, also the file's name in Trino's configuration directory. */
    static final String FILE = "group-provider.properties";
    /** The Secret key holding the revision of the file the pod annotation carries. */
    static final String REVISION_KEY = "revision";
    /** The name of the coordinator volume KDPS adds. */
    static final String VOLUME = "kdps-group-provider";
    /** The coordinator pod annotation that restarts it when the file changes. */
    static final String ANNOTATION = "ambari.clemlab.com/group-provider-revision";

    private static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final SecureRandom RANDOM = new SecureRandom();

    /** Where the wizard holds the chart values an operator types: the panel beside its steps. */
    static final String VALUES_EDITOR = "the 'values.yaml preview' panel beside the wizard, Editor view";
    /** Where the wizard holds the release's security profile, in an install and in Upgrade / Config. */
    static final String PROFILE_STEP = "General Info step, or 'Upgrade – General' in Upgrade / Config, Security"
            + " Profile";

    private GroupDirectoryProvider() {
    }

    /** The Secret KDPS writes for a release. */
    static String secretName(String release) {
        return release + "-kdps-group-provider";
    }

    /**
     * A directory to read groups from.
     *
     * @param fromSignIn whether it is the profile's sign-in directory, the profile having no directory for groups
     */
    record Directory(String url, String bindDn, String bindPassword, String userBaseDn, String userSearchFilter,
                     String groupNameAttribute, boolean fromSignIn) {
        @Override
        public String toString() {
            // Never the password.
            return "Directory[fromSignIn=" + fromSignIn + "]";
        }
    }

    /** Where the chart takes what KDPS reads and adds; the definition's {@code ldapGroupProvider} may change them. */
    record Chart(String providerName, String memberOfAttribute, String configDirValue, String configDirDefault,
                 String secretMountsValue, String podAnnotationsValue, List<String> groupFileValues,
                 String additionalFilesValue, List<String> writableConfigDirValues, String writableConfigDirField) {

        static Chart of(Map<String, Object> def) {
            Map<String, Object> d = def == null ? Map.of() : def;
            return new Chart(text(d, "name", "ldap"), text(d, "memberOfAttribute", "memberOf"),
                    text(d, "configDirValue", "server.config.path"), text(d, "configDirDefault", "/etc/trino"),
                    text(d, "secretMountsValue", "coordinator.secretMounts"),
                    text(d, "podAnnotationsValue", "coordinator.annotations"),
                    d.get("groupFileValues") instanceof List<?> l ? l.stream().map(String::valueOf).toList()
                            : List.of("auth.groups", "auth.groupsAuthSecret"),
                    text(d, "additionalFilesValue", "coordinator.additionalConfigFiles"),
                    // Trino chart 1.44.7 (deployment-coordinator.yaml): the coordinator's configuration folder is an
                    // emptyDir only when these three are set, else the chart's own ConfigMap.
                    d.get("writableConfigDirValues") instanceof List<?> w ? w.stream().map(String::valueOf).toList()
                            : List.of("server.config.https.enabled", "server.config.https.keystore.secretName",
                                    "server.config.https.keystore.passwordSecretName"),
                    text(d, "writableConfigDirField", "Enable internal HTTPS"));
        }

        private static String text(Map<String, Object> d, String key, String otherwise) {
            Object v = d.get(key);
            return v == null || String.valueOf(v).isBlank() ? otherwise : String.valueOf(v).trim();
        }
    }

    /**
     * The truststore the chart mounts on the coordinator.
     *
     * @param pathEnv     the variable naming its path, for the file; {@code null} when it is Java's default
     * @param passwordEnv the variable holding its password, {@code null} for none (PEM) or when it is Java's default
     * @param jvmDefault  whether the chart makes it the coordinator's Java default trust store: the file then names none
     */
    record Truststore(String pathEnv, String passwordEnv, boolean jvmDefault) {
    }

    /** What the deploy step reads and writes in the cluster. */
    interface Store {
        /** The Secret of that name in the release namespace, or {@code null}. */
        Secret get(String name);

        void write(String name, Map<String, byte[]> data, Map<String, String> labels, Map<String, String> annotations);

        void delete(String name);
    }

    /**
     * What a deploy does.
     *
     * @param note for the step's log, {@code null} for nothing to say
     */
    record Outcome(String note, boolean secretToDelete) {
        Outcome(String note) {
            this(note, false);
        }
    }

    /**
     * Where a release's groups come from, by the security profile.
     *
     * @param directory the directory to read them from, null for none
     * @param problem   why the profile's part gives none although it is filled or ticked, for the step's log; null
     */
    record Selection(Directory directory, String problem) {
    }

    // ----- the directory -----

    /** Trino's secrets syntax (airlift 451 SecretsResolver): always replaced when Trino reads the file, never escaped. */
    static final Pattern SECRET_REFERENCE = Pattern.compile("\\$\\{([a-zA-Z][a-zA-Z0-9_-]*):([^}]+?)}");

    /** The user search filter of a directory for groups left without one, the profile signing in with Active Directory. */
    static final String AD_USER_SEARCH_FILTER = "(sAMAccountName={0})";
    /** The user search filter of a directory for groups left without one, any other sign-in mode. */
    static final String LDAP_USER_SEARCH_FILTER = "(uid={0})";

    /**
     * The user search filter Trino is given: the one typed, else the default of the profile's sign-in mode
     * ({@code (sAMAccountName={0})} with Active Directory, {@code (uid={0})} otherwise), for the profile's "Directory
     * for groups" only. The only place the default is applied: every deploy (the wizard's, a redeploy without the form,
     * a rollback) gets the directory from {@link #select}, which takes the part's filter from here. Never stored: a
     * profile keeps the field blank. The sign-in directory lent with "Same directory as sign-in" gets no default: it
     * needs the sign-in profile's own filter, holding {@code {0}}.
     */
    static String userSearchFilter(String typed, SecurityConfigDTO cfg) {
        if (!blank(typed)) return typed.trim();
        return cfg != null && "ad".equalsIgnoreCase(cfg.mode) ? AD_USER_SEARCH_FILTER : LDAP_USER_SEARCH_FILTER;
    }

    /** The directory a release reads groups from, or null ({@link #select}). */
    static Directory directoryOf(SecurityConfigDTO cfg, String profileName) {
        return select(cfg, profileName).directory();
    }

    /**
     * Where a release's groups come from, in this order: the profile's "Directory for groups" when it is filled; the
     * sign-in directory, only when the part has the tick "Same directory as sign-in" and the profile signs in with
     * LDAP through a bind account, a user base DN and a filter holding {@code {0}}; else none (static groups the
     * release gives through the chart's own values are left alone, see {@link #staticGroups}). Never refuses: a part
     * that cannot be used (the Global Security page refuses to save one) gives no directory, and says why.
     *
     * @param cfg         the release's security profile, with its secrets; {@code null} for none
     * @param profileName its name, for the messages
     */
    static Selection select(SecurityConfigDTO cfg, String profileName) {
        if (cfg == null) return new Selection(null, null);
        GroupDirectoryConfig part = cfg.groupDirectory;
        String where = "The directory for groups of the security profile '" + profileName + "'";
        if (part != null && Boolean.TRUE.equals(part.sameAsSignIn) && signsInWithLdap(cfg)) {
            String gap = signInProblem(cfg, false);
            if (gap != null) return new Selection(null, where + " is the sign-in directory, but " + gap + ".");
            LdapConfig l = cfg.ldap;
            Directory d = new Directory(l.url.trim(), l.bindDn.trim(), l.bindPassword, l.baseDn.trim(),
                    l.userSearchFilter.trim(), blank(l.groupRdnAttribute) ? "cn" : l.groupRdnAttribute.trim(), true);
            String problem = problem(d);
            return problem == null ? new Selection(d, null)
                    : new Selection(null, "The sign-in directory of the security profile '" + profileName + "' "
                            + problem + ".");
        }
        if (!isFilled(part)) return new Selection(null, null);
        List<String> missing = missing(part, Boolean.TRUE.equals(part.bindPasswordSet));
        if (!missing.isEmpty()) {
            return new Selection(null, where + " is missing: " + String.join(", ", missing) + ".");
        }
        Directory d = new Directory(part.url.trim(), part.bindDn.trim(), part.bindPassword, part.userBaseDn.trim(),
                userSearchFilter(part.userSearchFilter, cfg), blank(part.groupNameAttribute) ? "cn"
                : part.groupNameAttribute.trim(), false);
        String problem = problem(d);
        return problem == null ? new Selection(d, null) : new Selection(null, where + " " + problem + ".");
    }

    private static boolean signsInWithLdap(SecurityConfigDTO cfg) {
        return cfg != null && "ldap".equalsIgnoreCase(cfg.mode);
    }

    /**
     * What the deploy would refuse in the sign-in directory once lent ({@link #problem}): an address that is neither
     * ldap:// nor ldaps://, a line break or Trino's secrets syntax in a field. A password left blank (kept as stored)
     * is not looked at.
     */
    private static String lentProblem(LdapConfig l) {
        String password = blank(l.bindPassword) || SecurityProfileService.MASKED_SECRET.equals(l.bindPassword) ? null
                : l.bindPassword;
        String problem = problem(new Directory(l.url.trim(), l.bindDn.trim(), password, l.baseDn.trim(),
                l.userSearchFilter.trim(), blank(l.groupRdnAttribute) ? "cn" : l.groupRdnAttribute.trim(), true));
        return problem == null ? null : "it " + problem;
    }

    /** Why the profile's sign-in directory cannot be lent for groups, or null when it can. */
    static String signInProblem(SecurityConfigDTO cfg, boolean passwordStored) {
        if (cfg == null || !"ldap".equalsIgnoreCase(cfg.mode)) return "the profile does not sign in with LDAP";
        LdapConfig l = cfg.ldap;
        List<String> gaps = new ArrayList<>();
        if (l == null || blank(l.url)) gaps.add("its URL");
        if (l == null || blank(l.bindDn)) gaps.add("its bind DN");
        if (l == null || (blank(l.bindPassword) && !passwordStored)) gaps.add("its bind password");
        if (l == null || blank(l.baseDn)) gaps.add("its base DN");
        if (l == null || blank(l.userSearchFilter)) gaps.add("its user search filter");
        if (!gaps.isEmpty()) return "it has no " + String.join(", ", gaps);
        if (!l.userSearchFilter.contains("{0}")) {
            return "its user search filter does not contain {0}, the user name: Trino could give a person someone"
                    + " else's groups";
        }
        return null;
    }

    /** Whether the operator filled any field of the part, the password aside (alone, it is not a directory). */
    static boolean isFilled(GroupDirectoryConfig p) {
        return p != null && (!blank(p.url) || !blank(p.bindDn) || !blank(p.userBaseDn) || !blank(p.userSearchFilter)
                || !blank(p.groupNameAttribute));
    }

    /** The required fields of a filled part that are blank (not the filter: blank, it is the default). */
    private static List<String> missing(GroupDirectoryConfig part, boolean passwordStored) {
        List<String> missing = new ArrayList<>();
        if (blank(part.url)) missing.add("directory URL");
        if (blank(part.bindDn)) missing.add("bind DN");
        if ((blank(part.bindPassword) || SecurityProfileService.MASKED_SECRET.equals(part.bindPassword))
                && !passwordStored) {
            missing.add("bind password");
        }
        if (blank(part.userBaseDn)) missing.add("user base DN");
        return missing;
    }

    /** Why the provider cannot be given this directory as it is, or null. */
    private static String problem(Directory d) {
        String url = d.url().toLowerCase(Locale.ROOT);
        if (!url.startsWith("ldap://") && !url.startsWith("ldaps://")) {
            return "has no ldap:// or ldaps:// address, the only ones Trino's group provider reads";
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("directory URL", d.url());
        fields.put("bind DN", d.bindDn());
        fields.put("bind password", d.bindPassword());
        fields.put("user base DN", d.userBaseDn());
        fields.put("user search filter", d.userSearchFilter());
        fields.put("group name attribute", d.groupNameAttribute());
        for (Map.Entry<String, String> f : fields.entrySet()) {
            String reason = valueProblem(f.getValue());
            if (reason != null) return "has a " + f.getKey() + " that " + reason;
        }
        if (!d.userSearchFilter().contains("{0}")) {
            return "has a user search filter without {0}, the user name: Trino could give a person someone else's"
                    + " groups";
        }
        return null;
    }

    /** Why a value cannot be written in the provider's file, or null (never quotes the value). */
    static String valueProblem(String value) {
        if (value == null) return null;
        if (value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0 || value.indexOf('\0') >= 0) {
            return "holds a line break, which no URL, DN or filter holds";
        }
        if (SECRET_REFERENCE.matcher(value).find()) {
            return "holds ${name:key}, which Trino replaces with a secret of that name when it reads the file and"
                    + " cannot be told not to";
        }
        return null;
    }

    /**
     * What the Global Security page refuses to save in a profile's directory for groups, by field
     * ({@code groupDirectory.<field>}), with the reason; empty when nothing. A part left with every field but the
     * password blank is not refused: it is emptied ({@link #normalizeForSave}).
     */
    static Map<String, String> saveProblems(SecurityConfigDTO cfg, boolean passwordStored, boolean signInPasswordStored) {
        Map<String, String> out = new LinkedHashMap<>();
        GroupDirectoryConfig part = cfg == null ? null : cfg.groupDirectory;
        if (part == null) return out;
        // The tick counts with an LDAP sign-in only (the page offers it there only): elsewhere the part's own fields
        // are checked, as the deploy then reads them.
        if (Boolean.TRUE.equals(part.sameAsSignIn) && signsInWithLdap(cfg)) {
            String gap = signInProblem(cfg, signInPasswordStored);
            if (gap == null) gap = lentProblem(cfg.ldap);
            if (gap != null) {
                out.put("groupDirectory.sameAsSignIn", "The sign-in directory gives nobody groups: " + gap + ".");
            }
            return out;
        }
        if (!isFilled(part)) return out;
        for (String field : missing(part, passwordStored)) {
            out.put(fieldOf(field), "Required: a half-filled directory gives nobody groups.");
        }
        Map<String, String> values = new LinkedHashMap<>();
        values.put("groupDirectory.url", part.url);
        values.put("groupDirectory.bindDn", part.bindDn);
        values.put("groupDirectory.bindPassword", part.bindPassword);
        values.put("groupDirectory.userBaseDn", part.userBaseDn);
        values.put("groupDirectory.userSearchFilter", part.userSearchFilter);
        values.put("groupDirectory.groupNameAttribute", part.groupNameAttribute);
        values.forEach((field, value) -> {
            String reason = valueProblem(value);
            if (reason != null) out.putIfAbsent(field, "It " + reason + ".");
        });
        if (!blank(part.url)) {
            String url = part.url.trim().toLowerCase(Locale.ROOT);
            if (!url.startsWith("ldap://") && !url.startsWith("ldaps://")) {
                out.putIfAbsent("groupDirectory.url", "Give an ldap:// or ldaps:// address: Trino's group provider"
                        + " reads no other.");
            }
        }
        if (!blank(part.userSearchFilter) && !part.userSearchFilter.contains("{0}")) {
            out.putIfAbsent("groupDirectory.userSearchFilter", "Must contain {0}, the user name, e.g. (uid={0}):"
                    + " without it Trino could give a person someone else's groups.");
        }
        return out;
    }

    private static String fieldOf(String label) {
        return switch (label) {
            case "directory URL" -> "groupDirectory.url";
            case "bind DN" -> "groupDirectory.bindDn";
            case "bind password" -> "groupDirectory.bindPassword";
            default -> "groupDirectory.userBaseDn";
        };
    }

    /**
     * The part as it is saved: emptied (removed, its stored password with it) when every field but the password is
     * blank and the tick is not set; with the tick set, the part's own fields are dropped, its password included (the
     * sign-in directory is used).
     */
    static void normalizeForSave(SecurityConfigDTO cfg) {
        if (cfg == null || cfg.groupDirectory == null) return;
        GroupDirectoryConfig part = cfg.groupDirectory;
        if (Boolean.TRUE.equals(part.sameAsSignIn) && signsInWithLdap(cfg)) {
            GroupDirectoryConfig ticked = new GroupDirectoryConfig();
            ticked.sameAsSignIn = Boolean.TRUE;
            cfg.groupDirectory = ticked;
            return;
        }
        part.sameAsSignIn = null;
        if (!isFilled(part)) cfg.groupDirectory = null;
    }

    /**
     * Why an LDAP sign-in profile gives Trino no groups, for the step's log; {@code null} when it gives them or does
     * not sign in with LDAP.
     */
    static String signInDirectoryGap(SecurityConfigDTO cfg) {
        if (cfg == null || !"ldap".equalsIgnoreCase(cfg.mode) || isFilled(cfg.groupDirectory)
                || (cfg.groupDirectory != null && Boolean.TRUE.equals(cfg.groupDirectory.sameAsSignIn))) {
            return null;
        }
        return "The security profile signs in with LDAP, but its directory is lent for groups only with the tick 'Same"
                + " directory as sign-in' of its directory for groups (Global Security page).";
    }

    // ----- the file -----

    /** The provider's file. The truststore, when given, is named through the chart's variables, never in clear. */
    static String content(Directory d, Truststore truststore, Chart chart) {
        StringBuilder sb = new StringBuilder();
        sb.append("# Written by KDPS from the security profile: changes made here are replaced at the next deploy.\n");
        line(sb, "group-provider.name", chart.providerName());
        line(sb, "ldap.url", d.url());
        line(sb, "ldap.admin-user", d.bindDn());
        line(sb, "ldap.admin-password", d.bindPassword());
        line(sb, "ldap.user-base-dn", d.userBaseDn());
        line(sb, "ldap.user-search-filter", d.userSearchFilter());
        line(sb, "ldap.use-group-filter", "false");
        line(sb, "ldap.user-member-of-attribute", chart.memberOfAttribute());
        line(sb, "ldap.group-name-attribute", d.groupNameAttribute());
        if (d.url().toLowerCase(Locale.ROOT).startsWith("ldap://")) {
            // Trino 484 (LdapClientConfig) starts with an ldap:// address only so; it does not use StartTLS.
            line(sb, "ldap.allow-insecure", "true");
        }
        if (truststore != null && !truststore.jvmDefault()) {
            sb.append("ldap.ssl.truststore.path=${ENV:").append(truststore.pathEnv()).append("}\n");
            if (truststore.passwordEnv() != null) {
                sb.append("ldap.ssl.truststore.password=${ENV:").append(truststore.passwordEnv()).append("}\n");
            }
        }
        return sb.toString();
    }

    private static void line(StringBuilder sb, String key, String value) {
        sb.append(key).append('=').append(escape(value)).append('\n');
    }

    /** A value as a Java properties file reads it back: backslashes, a leading blank and non-ASCII escaped. */
    static String escape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\') {
                out.append("\\\\");
            } else if (i == 0 && (c == ' ' || c == '\t' || c == '\f')) {
                out.append('\\').append(c == ' ' ? ' ' : c == '\t' ? 't' : 'f');
            } else if (c < 0x20 || c > 0x7e) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /**
     * The truststore the chart mounts on the coordinator (the chart's TLS switches and truststore Secret all set);
     * {@code null} when it mounts none.
     *
     * <p>Trino chart 1.44.7, read and rendered: with those three set, the coordinator's {@code jvm.config} gets
     * {@code -Djavax.net.ssl.trustStore=<global.security.tls.mountPath>} (after the operator's
     * {@code coordinator.additionalJVMConfig}, so it wins), and its password when Helm can read the Secret, whatever the
     * format; {@code TRUSTSTORE_PATH} is that same path in JKS, but {@code /etc/security/truststore/ca.crt} in PEM,
     * where nothing is mounted at the JVM's path. So in JKS (what KDPS writes) the truststore is Java's default and the
     * file names none: Java's default socket factory then checks the directory's certificate against it. Named in the
     * file, Trino 484 (JdkLdapClient) would make its own SSL context and give JNDI its LdapSslSocketFactory, which reads
     * that context from a ScopedValue; on a cluster running JDK 25 every lookup then failed with "SSLContext was not
     * set". In PEM only, the file names it through the chart's variable.</p>
     *
     * @throws IllegalArgumentException when a PEM truststore is given a variable name that cannot be referenced
     */
    static Truststore truststore(Map<String, Object> values, Map<String, String> overrides) {
        boolean mounted = truthy(value(values, overrides, "global.security.tls.enabled"))
                && truthy(value(values, overrides, "global.security.tls.truststore.enabled"))
                && !blank(text(value(values, overrides, "global.security.tls.truststoreSecret")));
        if (!mounted) return null;
        boolean pem = "pem".equalsIgnoreCase(orDefault(text(value(values, overrides,
                "global.security.tls.truststore.format")), "jks"));
        if (!pem) return new Truststore(null, null, true);
        String pathEnv = orDefault(text(value(values, overrides, "global.security.tls.env.pathEnv")), "TRUSTSTORE_PATH");
        if (!ENV_NAME.matcher(pathEnv).matches()) {
            // No wizard field holds it: the name comes from the chart values (the values.yaml panel's editor).
            throw new IllegalArgumentException("The truststore of this Trino is given to it under a variable name"
                    + " Trino cannot read (" + pathEnv + ", from global.security.tls.env.pathEnv in the chart values: "
                    + VALUES_EDITOR + "). Use letters, digits and underscores.");
        }
        // A PEM truststore has no password, and the chart sets no variable for one.
        return new Truststore(pathEnv, null, false);
    }

    /**
     * Why the coordinator's configuration folder cannot hold KDPS's group file, {@code null} when it can. KDPS mounts
     * that file from its Secret inside the folder ({@link #apply}). The Trino chart mounts the folder from an emptyDir
     * only with internal HTTPS on and both its keystore Secrets named; otherwise from its own ConfigMap, which is
     * read-only, and the container then fails to start (the runtime cannot create the file's mount point there; seen on
     * a cluster). So a release that takes groups from a directory needs internal HTTPS, which the wizard keeps ticked
     * and greyed for it.
     *
     * @param values      the release's values (nested or dotted keys)
     * @param overrides   the overrides applied on top of them
     * @param def         the definition's {@code ldapGroupProvider}
     * @param profileName the security profile giving the directory, for the message
     */
    static String configDirProblem(Map<String, Object> values, Map<String, String> overrides, Map<String, Object> def,
                                   String profileName) {
        Chart chart = Chart.of(def);
        Map<String, Object> expanded = HelmService.expandDotPaths(values == null ? Map.of() : values);
        List<String> unset = new ArrayList<>();
        for (String path : chart.writableConfigDirValues()) {
            Object v = value(expanded, overrides, path);
            boolean set = v instanceof Boolean b ? b : !blank(text(v)) && !"false".equalsIgnoreCase(text(v).trim());
            if (!set) unset.add(path);
        }
        if (unset.isEmpty()) return null;
        String field = "'" + chart.writableConfigDirField() + "' (Chart Settings step)";
        // Review 20, R13-3: two sentences, what is refused and what to change where; the reason is in
        // configDirExplanation, for the log.
        if (unset.contains(chart.writableConfigDirValues().get(0))) {
            return field + " is off, and Trino needs it to read the directory for groups of the security profile '"
                    + profileName + "'. Turn it on (Upgrade / Config for a running release), or empty that profile's"
                    + " directory for groups (Global Security page).";
        }
        return field + " is on but its keystore Secrets are not named (" + String.join(", ", unset) + " in the chart"
                + " values), and Trino needs them to read the directory for groups of the security profile '"
                + profileName + "'. Name them (Upgrade / Config for a running release), or empty that profile's"
                + " directory for groups (Global Security page).";
    }

    /**
     * Why {@link #configDirProblem} refuses, for the log: the refusal itself stays short enough to be read where it is
     * shown.
     */
    static String configDirExplanation(String profileName) {
        return "Trino takes people's groups from the directory of the security profile '" + profileName + "': it reads"
                + " that directory's settings from a file KDPS adds to its configuration folder, which the chart makes"
                + " read-only without internal HTTPS (and both its keystore Secrets named), so the coordinator would not"
                + " start. Other way out: choose a security profile without a directory for groups (" + PROFILE_STEP
                + ").";
    }

    // ----- the deploy -----

    /**
     * Brings the release's group provider in line with its security profile, before the chart is installed or
     * committed: writes or removes the Secret (only when {@code write}), and adds or takes out KDPS's mount and pod
     * annotation in {@code values}, which it expands as the chart gets them. The operator's own mounts and annotations
     * are kept.
     *
     * @param def               the definition's {@code ldapGroupProvider}
     * @param directory         the directory to read groups from ({@link #directoryOf}), {@code null} for none
     * @param values            the release's values, changed in place
     * @param overrides         the overrides applied on top of them
     * @param write             {@code false} for a dry run: nothing is written in the cluster (never removed here:
     *                          {@link #sweep} removes the Secret once the release no longer mounts it)
     * @throws IllegalArgumentException when the release already has a group provider of its own
     * @throws IllegalStateException    when a Secret of that name exists that KDPS did not write for the release
     */
    static Outcome apply(Map<String, Object> def, Directory directory, String namespace, String release,
                         Map<String, Object> values, Map<String, String> overrides, Store store, boolean write) {
        Chart chart = Chart.of(def);
        // As Helm gets them (HelmService expands them before applying the overrides): KDPS's entries are found and
        // added under the paths the chart reads, whether the values gave them nested or as dotted keys.
        Map<String, Object> expanded = HelmService.expandDotPaths(values);
        String secretName = secretName(release);
        Secret existing;
        try {
            existing = store.get(secretName);
        } catch (RuntimeException e) {
            if (directory != null) throw e;
            existing = null; // nothing to write: a release without a directory is not held back by this read
        }
        boolean ours = existing != null
                && KdpsReleaseObjects.ofRelease(existing.getMetadata(), namespace, release);

        if (directory == null) {
            // Values without KDPS's entries are left exactly as given.
            boolean had = removeOurs(expanded, chart);
            if (had) {
                values.clear();
                values.putAll(expanded);
            }
            // The Secret goes only once the release no longer mounts it (after Helm returns, or once Flux is ready):
            // see sweep. Deleted now, a pod restarting before the chart changes would not start.
            return had || ours ? new Outcome("Trino no longer reads people's groups from a directory: the security"
                    + " profile has none for it.", write && ours) : new Outcome(null);
        }
        values.clear();
        values.putAll(expanded);

        String conflict = ownProvider(values, overrides, chart);
        if (conflict != null) {
            throw new IllegalArgumentException(conflict);
        }
        if (existing != null && !ours) {
            throw new IllegalStateException("A Secret " + secretName + " already exists in " + namespace + " and KDPS"
                    + " did not write it for this release: KDPS does not replace it. Rename or delete it, then deploy"
                    + " again, or choose a security profile without a directory for groups (" + PROFILE_STEP + ").");
        }
        Truststore truststore = truststore(values, overrides);
        String content = content(directory, truststore, chart);
        String revision = ours ? sameFileRevision(existing, content) : null;
        boolean unchanged = revision != null;
        if (revision == null) {
            byte[] bytes = new byte[8];
            RANDOM.nextBytes(bytes);
            revision = HexFormat.of().formatHex(bytes);
        }
        if (write && !unchanged) {
            Map<String, byte[]> data = new LinkedHashMap<>();
            data.put(FILE, content.getBytes(StandardCharsets.UTF_8));
            data.put(REVISION_KEY, revision.getBytes(StandardCharsets.UTF_8));
            store.write(secretName, data, KdpsReleaseObjects.labels(release),
                    KdpsReleaseObjects.annotations(namespace));
        }
        removeOurs(values, chart);
        String dir = orDefault(text(value(values, overrides, chart.configDirValue())), chart.configDirDefault());
        Map<String, Object> mount = new LinkedHashMap<>();
        mount.put("name", VOLUME);
        mount.put("secretName", secretName);
        mount.put("path", dir.replaceAll("/+$", "") + "/" + FILE);
        mount.put("subPath", FILE);
        listAt(values, chart.secretMountsValue()).add(mount);
        mapAt(values, chart.podAnnotationsValue()).put(ANNOTATION, revision);

        StringBuilder note = new StringBuilder("Trino reads people's groups from the security profile's ")
                .append(directory.fromSignIn() ? "sign-in directory" : "directory for groups")
                .append(" (Secret ").append(secretName).append(unchanged ? ", unchanged)." : ").");
        if (truststore == null) {
            note.append(" No truststore is mounted on this Trino: the directory's certificate is checked against"
                    + " Java's default authorities.");
        } else if (truststore.jvmDefault()) {
            note.append(" The directory's certificate is checked against this Trino's truststore.");
        }
        return new Outcome(note.toString());
    }

    /** The revision of the file a Secret holds when it holds this very file, else {@code null}. */
    private static String sameFileRevision(Secret existing, String content) {
        Map<String, String> data = existing.getData();
        if (data == null || data.get(FILE) == null || data.get(REVISION_KEY) == null) return null;
        try {
            String held = new String(Base64.getDecoder().decode(data.get(FILE)), StandardCharsets.UTF_8);
            String revision = new String(Base64.getDecoder().decode(data.get(REVISION_KEY)), StandardCharsets.UTF_8);
            return held.equals(content) && !revision.isBlank() ? revision.trim() : null;
        } catch (IllegalArgumentException notBase64) {
            return null;
        }
    }

    /**
     * Why the release has a group provider of its own that KDPS would replace, {@code null} when it has none: a group
     * file, a {@code group-provider.properties} among the coordinator's extra files, or one mounted where KDPS mounts
     * its own; or extra Secret mounts given as single overrides, where KDPS's would land.
     */
    static String ownProvider(Map<String, Object> values, Map<String, String> overrides, Chart chart) {
        // Where to go back: the chart values (the values.yaml panel beside the wizard's steps) and the security profile
        // chosen on the first step, whose directory for groups is filled on the Global Security page.
        String both = " Trino takes groups from one provider only: take that one out of the chart values ("
                + VALUES_EDITOR + "), or choose a security profile without a directory for groups (" + PROFILE_STEP
                + "), or empty that profile's directory for groups (Global Security page).";
        for (String path : chart.groupFileValues()) {
            if (!blank(text(value(values, overrides, path)))) {
                return "This Trino already has a group file of its own (" + path + " in the chart values)." + both;
            }
        }
        Object files = value(values, overrides, chart.additionalFilesValue());
        boolean extraFile = files instanceof Map<?, ?> m && (m.containsKey(FILE)
                || m.get("group-provider") instanceof Map<?, ?> g && g.containsKey("properties"));
        if (!extraFile && overrides != null) {
            String prefix = chart.additionalFilesValue() + ".";
            extraFile = overrides.keySet().stream().anyMatch(k -> k.startsWith(prefix)
                    && k.substring(prefix.length()).replace("\\.", ".").startsWith(FILE));
        }
        if (extraFile) {
            return "This Trino already has a " + FILE + " among the coordinator's extra configuration files ("
                    + chart.additionalFilesValue() + " in the chart values)." + both;
        }
        String dir = orDefault(text(value(values, overrides, chart.configDirValue())), chart.configDirDefault());
        String target = dir.replaceAll("/+$", "") + "/" + FILE;
        // Every list the chart mounts on the coordinator (deployment-coordinator.yaml): Kubernetes refuses two mounts
        // at one path.
        for (String list : mountLists(chart)) {
            if (value(values, null, list) instanceof List<?> mounts) {
                for (Object o : mounts) {
                    if (o instanceof Map<?, ?> m && !VOLUME.equals(m.get("name"))
                            && target.equals(String.valueOf(m.get("path")))) {
                        return "This Trino already mounts a file at " + target + " (" + list + " in the chart"
                                + " values)." + both;
                    }
                }
            }
        }
        if (overrides != null && overrides.keySet().stream().anyMatch(k -> k.startsWith(chart.secretMountsValue()))) {
            return "The coordinator's extra Secret mounts are given one setting at a time, where KDPS adds the one of"
                    + " the groups: give them as a list in the values instead.";
        }
        return null;
    }

    /** The coordinator mount lists of the chart: KDPS's own one, and the others the chart reads. */
    static List<String> mountLists(Chart chart) {
        List<String> lists = new ArrayList<>(List.of(chart.secretMountsValue()));
        for (String other : List.of("coordinator.secretMounts", "coordinator.configMounts", "secretMounts",
                "configMounts")) {
            if (!lists.contains(other)) lists.add(other);
        }
        return lists;
    }

    /**
     * Whether the release gives Trino static groups through the chart's own values (a group file, its Secret, or its
     * own {@code group-provider.properties}): a source of groups KDPS leaves alone.
     */
    static boolean staticGroups(Map<String, Object> def, Map<String, Object> values, Map<String, String> overrides) {
        Chart chart = Chart.of(def);
        Map<String, Object> expanded = HelmService.expandDotPaths(values == null ? Map.of() : values);
        String own = ownProvider(expanded, overrides, chart);
        return own != null && !own.startsWith("The coordinator's extra Secret mounts");
    }

    /**
     * After the release was deployed with {@code deployedValues} (Helm returned, or Flux is ready): deletes KDPS's
     * Secret when the release no longer mounts it. A Secret KDPS did not write is never touched.
     *
     * @return whether it was deleted
     */
    static boolean sweep(Map<String, Object> def, String namespace, String release, Map<String, Object> deployedValues,
                         Store store) {
        Secret existing = store.get(secretName(release));
        if (existing == null || !KdpsReleaseObjects.ofRelease(existing.getMetadata(), namespace, release)) return false;
        if (mountsOwnProvider(def, deployedValues)) return false;
        store.delete(secretName(release));
        return true;
    }

    /** Whether values a release is deployed with mount KDPS's group provider (the directory of its security profile). */
    static boolean mountsOwnProvider(Map<String, Object> def, Map<String, Object> values) {
        Chart chart = Chart.of(def);
        Map<String, Object> expanded = HelmService.expandDotPaths(values == null ? Map.of() : values);
        if (value(expanded, null, chart.secretMountsValue()) instanceof List<?> mounts) {
            for (Object o : mounts) {
                if (o instanceof Map<?, ?> m && VOLUME.equals(m.get("name"))) return true;
            }
        }
        return false;
    }

    /** Takes KDPS's mount and annotation out of the values. Whether there were any. */
    private static boolean removeOurs(Map<String, Object> values, Chart chart) {
        boolean had = false;
        if (value(values, null, chart.secretMountsValue()) instanceof List<?>) {
            had = listAt(values, chart.secretMountsValue())
                    .removeIf(o -> o instanceof Map<?, ?> m && VOLUME.equals(m.get("name")));
        }
        if (value(values, null, chart.podAnnotationsValue()) instanceof Map<?, ?>) {
            had |= mapAt(values, chart.podAnnotationsValue()).remove(ANNOTATION) != null;
        }
        return had;
    }

    // ----- values -----

    /** A value as the chart gets it: the override, else the values' (nested maps). */
    @SuppressWarnings("unchecked")
    static Object value(Map<String, Object> values, Map<String, String> overrides, String path) {
        if (overrides != null && overrides.containsKey(path)) return HelmSetValues.typed(overrides.get(path));
        Object cur = values;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = ((Map<String, Object>) m).get(part);
        }
        return cur;
    }

    /** The list at a path of the values, made (and put there) when missing, as a list that can be changed. */
    @SuppressWarnings("unchecked")
    private static List<Object> listAt(Map<String, Object> values, String path) {
        String[] parts = path.split("\\.");
        Map<String, Object> parent = mapAt(values, String.join(".", java.util.Arrays.copyOf(parts, parts.length - 1)));
        Object cur = parent.get(parts[parts.length - 1]);
        List<Object> list = cur instanceof List<?> l ? new ArrayList<>((List<Object>) l) : new ArrayList<>();
        parent.put(parts[parts.length - 1], list);
        return list;
    }

    /** The map at a path of the values, made (and put there) when missing, as a map that can be changed. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapAt(Map<String, Object> values, String path) {
        Map<String, Object> cur = values;
        if (path.isEmpty()) return cur;
        for (String part : path.split("\\.")) {
            Object next = cur.get(part);
            Map<String, Object> copy = next instanceof Map<?, ?> m ? new LinkedHashMap<>((Map<String, Object>) m)
                    : new LinkedHashMap<>();
            cur.put(part, copy);
            cur = copy;
        }
        return cur;
    }

    private static boolean truthy(Object v) {
        return v != null && "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    private static String text(Object v) {
        return v == null ? null : String.valueOf(v);
    }

    private static String orDefault(String v, String otherwise) {
        return blank(v) ? otherwise : v.trim();
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }
}
