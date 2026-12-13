/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements.  See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership.  The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance with
 * the License.  You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.ambari.view.k8s.service.om;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.apache.ambari.view.k8s.utils.AmbariActionClient;
import org.apache.ambari.view.k8s.utils.TlsPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Helpers shared by the Atlas-federation provisioning steps
 * ({@code ATLAS_USER_PROVISION_OM}, {@code ATLAS_SIMPLE_AUTHZ_GRANT_OM},
 * {@code RANGER_POLICY_CREATE_ATLAS_OM_READ}). Kept on its own so
 * {@code CommandService} stays focused on dispatch + composition; the
 * step bodies in CommandService delegate the actual work here.
 *
 * <p>All operations are designed to be idempotent — re-running a step
 * with the same effective inputs produces no externally-visible change.
 * That's load-bearing for the replayable-actions pattern (operator can
 * re-trigger from the UI without worrying about duplicate users/policies).
 *
 * <p>Every call to Ranger or Atlas carries an administrator's credentials, so each one takes the
 * {@link TlsPolicy} of the platform context: the server certificate and host name are checked
 * unless the operator turned verification off for that context.
 */
public final class OmAtlasProvisioning {

    private static final Logger LOG = LoggerFactory.getLogger(OmAtlasProvisioning.class);
    private static final Gson GSON = new Gson();

    /**
     * Ranger's "the user making the request" macro. Named as a policy user it matches EVERY user;
     * used as a resource value it is replaced by the requesting user, so it matches only them.
     */
    public static final String RANGER_USER_MACRO = "{USER}";

    /** The KDPS policy that lets each Trino user run queries as themselves, and only as themselves. */
    public static final String TRINO_SELF_IMPERSONATION_POLICY = "kdps - users impersonate only themselves";

    /**
     * The policy earlier KDPS versions created for self-impersonation. It granted {@link #RANGER_USER_MACRO}
     * impersonation of every Trino user ({@code trinouser=*}), i.e. anyone could act as anyone.
     */
    public static final String LEGACY_TRINO_SELF_IMPERSONATION_POLICY = "kdps - users impersonate themselves";

    /**
     * Policies asked for per call when listing a service. Kept under Ranger's default page size
     * ({@code ranger.db.maxrows.default}, 200) so a short page reliably means the last one.
     */
    private static final int POLICY_PAGE_SIZE = 100;

    /** Every list of policy items a Ranger policy carries; a policy with all of them empty grants nothing. */
    private static final String[] ALL_ITEM_KEYS = {"policyItems", "denyPolicyItems", "allowExceptions",
            "denyExceptions", "dataMaskPolicyItems", "rowFilterPolicyItems"};

    /** Holds the resolved OM federation credentials (one per release). */
    public static final class Credentials {
        public final String username;
        public final String plaintextPassword;  // populated on all paths (generated, or read back from the Secret) — used for the Atlas auth-probe
        public final String passwordSha256Hex;
        public final boolean preExisting;       // true when read from existing Secret
        Credentials(String u, String pw, String hash, boolean pre) {
            this.username = u; this.plaintextPassword = pw;
            this.passwordSha256Hex = hash; this.preExisting = pre;
        }
    }

    /**
     * Resolve (or generate) the OM federation credentials for this release.
     * The plaintext password lives ONLY in a K8s Secret in the release
     * namespace ({@code <release>-atlas-federation}); the password hash
     * lives in Ambari's {@code atlas-env} config. Re-runs reuse the existing
     * Secret so the password is stable across reapply cycles.
     *
     * @param k8s         fabric8 client
     * @param namespace   release namespace (where the K8s Secret lives)
     * @param releaseName release name (used to derive Secret + username)
     * @param explicitUsername operator-supplied username override, or null/blank for default
     */
    public static Credentials resolveOrCreate(KubernetesClient k8s,
                                              String namespace,
                                              String releaseName,
                                              String explicitUsername) {
        return resolveOrCreate(k8s, namespace, releaseName, explicitUsername, null);
    }

    /**
     * As {@link #resolveOrCreate(KubernetesClient, String, String, String)} but with an optional
     * operator-provided Secret name. When set and that Secret carries a {@code password} (and
     * optionally {@code username}), it is the SOURCE OF TRUTH — typically synced from Hashicorp
     * Vault by the external-secrets operator, or pre-created by the operator — and KDPS does NOT
     * generate a password. The same Secret is read by the OM-side connection
     * ({@code atlasFederation.existingSecret}), keeping the Atlas-side hash and the OM-side
     * plaintext password in sync. The operator's Secret is never mutated.
     */
    public static Credentials resolveOrCreate(KubernetesClient k8s,
                                              String namespace,
                                              String releaseName,
                                              String explicitUsername,
                                              String operatorSecretName) {
        String secretName = releaseName + "-atlas-federation";
        String defaultUser = (explicitUsername != null && !explicitUsername.isBlank())
                ? explicitUsername.trim() : "openmetadata-federation";

        if (operatorSecretName != null && !operatorSecretName.isBlank()
                && !operatorSecretName.trim().equals(secretName)) {
            Secret op = k8s.secrets().inNamespace(namespace).withName(operatorSecretName.trim()).get();
            Map<String, String> od = (op != null) ? op.getData() : null;
            if (od != null && od.containsKey("password")) {
                // Trimmed like the sign-in side does: a username saved with --from-file ends in a newline.
                String user = od.containsKey("username")
                        ? new String(Base64.getDecoder().decode(od.get("username")), StandardCharsets.UTF_8).trim()
                        : defaultUser;
                if (user.isBlank()) user = defaultUser;
                String pw = new String(Base64.getDecoder().decode(od.get("password")), StandardCharsets.UTF_8);
                LOG.info("OmAtlasProvisioning: using operator-provided Secret '{}/{}' (e.g. Vault via external-secrets) "
                                + "for OM Atlas federation user '{}' — KDPS will not generate a password.",
                        namespace, operatorSecretName.trim(), user);
                return new Credentials(user, pw, sha256Hex(pw), true);
            }
            LOG.warn("OmAtlasProvisioning: operator secret '{}/{}' missing or has no 'password' key — falling back to the "
                    + "KDPS-managed Secret '{}'.", namespace, operatorSecretName.trim(), secretName);
        }

        Secret existing = k8s.secrets().inNamespace(namespace).withName(secretName).get();
        if (existing != null && existing.getData() != null) {
            Map<String, String> data = existing.getData();
            byte[] userBytes = data.containsKey("username")
                    ? Base64.getDecoder().decode(data.get("username")) : defaultUser.getBytes(StandardCharsets.UTF_8);
            byte[] pwBytes = data.containsKey("password")
                    ? Base64.getDecoder().decode(data.get("password")) : null;
            if (pwBytes != null) {
                String user = new String(userBytes, StandardCharsets.UTF_8);
                String pw = new String(pwBytes, StandardCharsets.UTF_8);
                String hash = sha256Hex(pw);
                LOG.info("OmAtlasProvisioning: reusing existing Secret '{}/{}' for OM Atlas federation user '{}'",
                        namespace, secretName, user);
                return new Credentials(user, pw, hash, true);
            }
        }

        // Generate a fresh password (32 base64url chars; ~192 bits entropy)
        byte[] rand = new byte[24];
        new SecureRandom().nextBytes(rand);
        String pw = Base64.getUrlEncoder().withoutPadding().encodeToString(rand);
        String hash = sha256Hex(pw);

        Map<String, String> secretData = new LinkedHashMap<>();
        secretData.put("username", Base64.getEncoder().encodeToString(defaultUser.getBytes(StandardCharsets.UTF_8)));
        secretData.put("password", Base64.getEncoder().encodeToString(pw.getBytes(StandardCharsets.UTF_8)));
        secretData.put("password_sha256", Base64.getEncoder().encodeToString(hash.getBytes(StandardCharsets.UTF_8)));

        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("app.kubernetes.io/managed-by", "ambari-k8s-view");
        labels.put("app.kubernetes.io/component", "atlas-federation");
        labels.put("app.kubernetes.io/instance", releaseName);

        Secret built = new SecretBuilder()
                .withNewMetadata()
                .withName(secretName)
                .withNamespace(namespace)
                .withLabels(labels)
                .endMetadata()
                .withType("Opaque")
                .withData(secretData)
                .build();
        k8s.secrets().inNamespace(namespace).resource(built).serverSideApply();
        LOG.info("OmAtlasProvisioning: created fresh Secret '{}/{}' with new OM Atlas federation user '{}'",
                namespace, secretName, defaultUser);
        return new Credentials(defaultUser, pw, hash, false);
    }

    /**
     * SHA-256 hex digest in the same format Atlas's
     * {@code users-credentials.properties} expects (lowercase hex, no prefix).
     */
    public static String sha256Hex(String plaintext) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(plaintext.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format("%02x", b & 0xff));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 not available", e);
        }
    }

    /**
     * Writes the three {@code openmetadata.federation.*} keys into Ambari's
     * {@code atlas-env} config. Returns true when the config actually changed
     * (signals that an Atlas restart is now required). Idempotent.
     */
    public static boolean writeAtlasEnvConfig(AmbariActionClient ambari,
                                              String cluster,
                                              String username,
                                              String passwordSha256Hex,
                                              String role) throws Exception {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("openmetadata.federation.username", username);
        props.put("openmetadata.federation.password_hash", passwordSha256Hex);
        props.put("openmetadata.federation.role", role != null && !role.isBlank() ? role : "ROLE_USER");
        return ambari.updateClusterConfig(cluster, "atlas-env", props,
                "kdps-om-atlas-federation-" + System.currentTimeMillis());
    }

    /**
     * Idempotently ensure Atlas accepts the file-based (basic-auth) user store the OM federation
     * user lives in: asserts {@code application-properties: atlas.authentication.method.file=true}
     * and sets the user-store filename ONLY if currently unset (so an operator's custom filename is
     * preserved). {@code updateClusterConfig} merges + diffs, so this is a true no-op (no new config
     * version, no Atlas restart) when file auth is already enabled.
     *
     * <p>Non-breaking by design: Atlas runs file/kerberos/ldap auth simultaneously, so enabling file
     * auth never disables the others, and KDPS only ever asserts {@code true} (never flips to false).
     *
     * <p>Not to be called on its own: turning file auth on makes the ODP Atlas scripts add a local
     * administrator account to the user store, so it is the operator's decision. Use
     * {@link #applyFileAuthDecision}, which only gets here once the operator allowed it.
     *
     * @return {@code true} iff the config actually changed (i.e. an Atlas restart is now warranted).
     */
    public static boolean ensureFileAuthEnabled(AmbariActionClient ambari, String cluster) throws Exception {
        Map<String, String> props = new LinkedHashMap<>();
        props.put("atlas.authentication.method.file", "true");
        String curFilename = ambari.getDesiredConfigProperty(
                cluster, "application-properties", "atlas.authentication.method.file.filename");
        if (curFilename == null || curFilename.isBlank()) {
            props.put("atlas.authentication.method.file.filename", "{{conf_dir}}/users-credentials.properties");
        }
        boolean changed = ambari.updateClusterConfig(cluster, "application-properties", props,
                "kdps-om-atlas-fileauth");
        LOG.info("OmAtlasProvisioning: ensured Atlas file-based auth is enabled for OM federation "
                + "(method.file=true; existing filename preserved); configChanged={}", changed);
        return changed;
    }

    /** How OpenMetadata signs in to the Atlas of the cluster. */
    public enum FederationAuth {
        /**
         * Atlas file authentication is already on, and either no LDAP service account was given or an earlier deploy
         * already put that account in the file user store: the federation user goes in (or stays in) its user store.
         */
        FILE,
        /** Atlas signs users in against LDAP: OpenMetadata uses a dedicated LDAP service account, nothing changes in Atlas. */
        LDAP_ACCOUNT,
        /** Atlas file authentication is off and the operator allowed KDPS to turn it on for the federation user. */
        FILE_OPT_IN,
        /** OpenMetadata has no way to sign in: it speaks HTTP Basic only, and Atlas offers nothing it may use. */
        NONE
    }

    /** Raised when OpenMetadata cannot be given a way to sign in to Atlas without a change the operator did not allow. */
    public static final class FederationAuthUnavailableException extends IllegalStateException {
        public FederationAuthUnavailableException(String message) {
            super(message);
        }
    }

    /**
     * Decides how OpenMetadata signs in to Atlas, from the authentication methods the cluster has on.
     * OpenMetadata's Atlas connector only speaks HTTP Basic, so it needs either Atlas file authentication
     * or an LDAP-backed Atlas with a service account. Atlas file authentication is never turned on by
     * KDPS by itself: the ODP Atlas scripts then write a local administrator into the user store, which
     * on a Kerberos or LDAP cluster would be a new way in. It is on only when it already was, or when the
     * operator allowed it ({@code allowFileAuth}).
     *
     * @param operatorSecret         true when the operator named the Secret holding the account OpenMetadata signs in
     *                               with; on an LDAP Atlas that is an LDAP service account, whether or not file
     *                               authentication is also on
     * @param operatorSecretUsername the {@code username} in that Secret, or null when it is not known (no Secret named,
     *                               or the Secret is not there yet)
     * @param allowFileAuth          true when the operator allowed KDPS to turn Atlas file authentication on
     */
    public static FederationAuth planFederationAuth(AmbariActionClient ambari, String cluster, boolean operatorSecret,
                                                    String operatorSecretUsername, boolean allowFileAuth) throws Exception {
        boolean ldapOn = isOn(ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authentication.method.ldap"));
        boolean fileOn = isOn(ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authentication.method.file"));
        // On an LDAP Atlas the operator's Secret holds a directory account, even when file authentication is also on
        // (it is on by default in the Atlas stack): writing that account into the file user store would shadow the
        // directory account with a local one and copy its password hash into the Ambari config.
        if (ldapOn && operatorSecret) {
            // Earlier versions did write it there. When the file user store already holds the Secret's account, Atlas
            // signs OpenMetadata in with that local copy: keep it in step with the Secret, or a rotated password is
            // refused by the stale local copy.
            if (fileOn && operatorSecretUsername != null && !operatorSecretUsername.isBlank()
                    && operatorSecretUsername.trim().equals(trimmed(
                            ambari.getDesiredConfigProperty(cluster, "atlas-env", "openmetadata.federation.username")))) {
                LOG.warn("OmAtlasProvisioning: Atlas on cluster '{}' signs users in against LDAP, but its file user store "
                        + "already holds the account '{}' from an earlier deploy; that local account is kept in step with "
                        + "the operator's Secret.", cluster, operatorSecretUsername.trim());
                return FederationAuth.FILE;
            }
            return FederationAuth.LDAP_ACCOUNT;
        }
        if (fileOn) {
            return FederationAuth.FILE;
        }
        return allowFileAuth ? FederationAuth.FILE_OPT_IN : FederationAuth.NONE;
    }

    /** The message that tells the operator why OpenMetadata cannot sign in to Atlas and what to choose. */
    public static String federationAuthUnavailableMessage(AmbariActionClient ambari, String cluster) throws Exception {
        boolean ldapOn = isOn(ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authentication.method.ldap"));
        return "OpenMetadata can only sign in to Atlas with a user name and password, and Atlas on this cluster "
                + (ldapOn ? "uses LDAP sign-in" : "does not offer password sign-in")
                + ". KDPS does not turn on Atlas file authentication by itself: it adds a local administrator account "
                + "to Atlas. " + (ldapOn
                        ? "Set 'Existing Secret' to a Secret holding an LDAP service account (keys 'username' and 'password') "
                          + "so OpenMetadata signs in through LDAP, or "
                        : "")
                + "tick 'Allow Atlas file authentication' to let KDPS turn it on for a dedicated federation user.";
    }

    /**
     * Applies the file-authentication decision for the federation user: leaves Atlas alone when file
     * authentication is already on, turns it on only when the operator allowed it, and otherwise
     * refuses instead of changing Atlas.
     *
     * @return {@code true} iff the Atlas config changed (an Atlas restart is then warranted)
     */
    public static boolean applyFileAuthDecision(AmbariActionClient ambari, String cluster, boolean allowFileAuth) throws Exception {
        if (isOn(ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authentication.method.file"))) {
            return false;
        }
        if (!allowFileAuth) {
            throw new FederationAuthUnavailableException(federationAuthUnavailableMessage(ambari, cluster));
        }
        LOG.warn("OmAtlasProvisioning: turning on Atlas file authentication on cluster '{}' because the operator allowed it; "
                + "the ODP Atlas scripts add a local administrator account to Atlas's user store when it is on.", cluster);
        return ensureFileAuthEnabled(ambari, cluster);
    }

    private static boolean isOn(String value) {
        return value != null && "true".equalsIgnoreCase(value.trim());
    }

    private static String trimmed(String value) {
        return value == null ? "" : value.trim();
    }

    /** Result of a live federation-user auth probe against Atlas. */
    public enum AtlasAuthProbe {
        /** HTTP 200/403 — the user authenticates (it IS in Atlas's running user store; 403 = exists, not authorized). */
        LOADED,
        /** HTTP 401 — the user is NOT in the running store (given KDPS keeps hash==Secret, "not materialized yet"). */
        NOT_LOADED,
        /** Could not determine (no URL/creds, network error, 5xx) — caller should fall back to the config heuristic. */
        UNKNOWN
    }

    /**
     * Resolve the Atlas REST base URL from cluster config: prefer {@code atlas.rest.address}
     * (the canonical advertised URL), else build {@code scheme://<ATLAS_SERVER host>:<port>}
     * from {@code atlas.enableTLS} + the http/https port. Returns {@code null} if unresolvable.
     */
    public static String resolveAtlasRestUrl(AmbariActionClient ambari, String cluster) {
        try {
            String addr = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.rest.address");
            if (addr != null && !addr.isBlank()) {
                String first = addr.split(",")[0].trim();
                if (!first.isEmpty()) return first.replaceAll("/+$", "");
            }
            java.util.List<String> hosts = ambari.getComponentHosts(cluster, "ATLAS", "ATLAS_SERVER");
            if (hosts != null && !hosts.isEmpty()) {
                String tls = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.enableTLS");
                boolean https = "true".equalsIgnoreCase(tls != null ? tls.trim() : "");
                String port = ambari.getDesiredConfigProperty(cluster, "application-properties",
                        https ? "atlas.server.https.port" : "atlas.server.http.port");
                if (port == null || port.isBlank()) port = https ? "21443" : "21000";
                return (https ? "https://" : "http://") + hosts.get(0) + ":" + port.trim();
            }
        } catch (Exception e) {
            LOG.warn("OmAtlasProvisioning: could not resolve Atlas REST URL for cluster '{}' ({})", cluster, e.toString());
        }
        return null;
    }

    /**
     * Probe whether the OM federation user is ACTUALLY loaded in Atlas's running user store —
     * the decisive signal for "does Atlas need a restart".
     *
     * <p>Atlas's {@code users-credentials.properties} is a DERIVED file the ODP {@code metadata.py}
     * hook regenerates ONLY on Atlas START/RESTART — never on a plain config push. Ambari's
     * {@code stale_configs} flag tracks {@code atlas-env} (the managed config), NOT that derived file,
     * so it can read {@code false} even when the federation user was never materialized into the live
     * store. A direct auth probe is the only reliable check.
     *
     * <p>Given KDPS keeps the {@code atlas-env} password hash equal to the release Secret password
     * (invariant), the outcome is unambiguous: 200/403 → {@link AtlasAuthProbe#LOADED};
     * 401 → {@link AtlasAuthProbe#NOT_LOADED} (a restart materializes it); anything else / error →
     * {@link AtlasAuthProbe#UNKNOWN} (fail-safe — caller keeps current behaviour, no forced restart).
     * The certificate of Atlas is checked as {@code tls} says, like the Ranger calls.
     */
    public static AtlasAuthProbe probeFederationUser(TlsPolicy tls, String atlasRestUrl, String username, String plaintextPassword) {
        if (atlasRestUrl == null || atlasRestUrl.isBlank() || username == null || username.isBlank()
                || plaintextPassword == null || plaintextPassword.isEmpty()) {
            return AtlasAuthProbe.UNKNOWN;
        }
        HttpURLConnection conn = null;
        try {
            URL url = new URL(atlasRestUrl.trim().replaceAll("/+$", "") + "/api/atlas/admin/version");
            conn = (HttpURLConnection) url.openConnection();
            configureSsl(conn, tls);            // certificate checked per the context; no-op on plain http
            conn.setConnectTimeout(5_000);      // tighter than configureSsl's defaults — a probe must not stall a deploy
            conn.setReadTimeout(8_000);
            conn.setRequestMethod("GET");
            String basic = Base64.getEncoder().encodeToString(
                    (username + ":" + plaintextPassword).getBytes(StandardCharsets.UTF_8));
            conn.setRequestProperty("Authorization", "Basic " + basic);
            int code = conn.getResponseCode();
            if (code == 200 || code == 403) return AtlasAuthProbe.LOADED;
            if (code == 401) return AtlasAuthProbe.NOT_LOADED;
            LOG.warn("OmAtlasProvisioning: Atlas federation auth-probe to {} returned HTTP {} — treating as UNKNOWN.", url, code);
            return AtlasAuthProbe.UNKNOWN;
        } catch (Exception e) {
            LOG.warn("OmAtlasProvisioning: Atlas federation auth-probe to {} failed ({}) — UNKNOWN (no forced restart).",
                    atlasRestUrl, e.toString());
            return AtlasAuthProbe.UNKNOWN;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    /**
     * Ranger Admin REST policy create + propagation poll. Idempotent.
     *
     * <p>Atlas's Ranger service-def validates resource keys against a fixed list
     * of allowed sets. A single policy can NOT mix resources from different
     * sets (e.g. {@code entity-type+type-category}). To grant the OM federation
     * user both {@code entity-read} and {@code type-read} we create TWO
     * separate policies:
     * <ul>
     *   <li>{@code <name>-entities} — resources {@code (entity-type, entity-classification, entity)},
     *       access {@code entity-read}</li>
     *   <li>{@code <name>-types} — resources {@code (type-category, type)},
     *       access {@code type-read}</li>
     * </ul>
     *
     * <p>Each policy go through: 1) GET-by-name (skip if exists), 2) POST,
     * 3) GET-by-id poll until readable (proxy for "persisted + indexed").
     *
     * @return the entity-policy id (the most important of the two; types
     *         policy id is logged separately)
     */
    public static long createOrFindAtlasReadPolicy(TlsPolicy tls, String rangerAdminUrl,
                                                   String rangerUser,
                                                   String rangerPassword,
                                                   String atlasServiceName,
                                                   String policyName,
                                                   String omPrincipal,
                                                   boolean isKerberos,
                                                   long timeoutMs) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));

        // Ranger Admin enforces that any user/group referenced in a policy MUST
        // exist in its own xuser table — Atlas-side user provisioning is a
        // separate identity store. Register first (idempotent), then grant.
        ensureRangerUserExists(tls, rangerAdminUrl, basic, omPrincipal);

        // Per-policy timeout: split the budget so a slow first poll doesn't
        // starve the second create.
        long perPolicyMs = Math.max(5_000L, timeoutMs / 2);

        long entityPolicyId = createOrFindOnePolicy(tls, rangerAdminUrl, basic, atlasServiceName,
                policyName + "-entities", omPrincipal, isKerberos,
                AtlasResourceSet.ENTITIES, perPolicyMs);
        long typePolicyId = createOrFindOnePolicy(tls, rangerAdminUrl, basic, atlasServiceName,
                policyName + "-types", omPrincipal, isKerberos,
                AtlasResourceSet.TYPES, perPolicyMs);
        LOG.info("OmAtlasProvisioning: Atlas read policies provisioned — entities={} types={}",
                entityPolicyId, typePolicyId);
        return entityPolicyId;
    }

    /** Which of the Atlas-Ranger servicedef resource sets a policy targets. */
    private enum AtlasResourceSet {
        ENTITIES("entity-type", "entity-classification", "entity"),  // → entity-read
        TYPES("type-category", "type");                              // → type-read
        final String[] keys;
        AtlasResourceSet(String... keys) { this.keys = keys; }
        String accessType() {
            return this == ENTITIES ? "entity-read" : "type-read";
        }
        /**
         * Name of the Atlas-Ranger plugin's auto-created default policy for this
         * resource set. Ranger refuses two policies with identical resources
         * (code 3010), so we GRANT-by-appending a policyItem to the default
         * policy instead of creating a new one with the same resource scope.
         */
        String defaultPolicyName() {
            return this == ENTITIES
                    ? "all - entity-type, entity-classification, entity"
                    : "all - type-category, type";
        }
    }

    /**
     * Grant the OM federation principal read access for one Atlas resource set.
     *
     * <p>Strategy:
     * <ol>
     *   <li>Look up the Atlas-Ranger plugin's auto-created DEFAULT policy for
     *       this resource set (e.g. "all - entity-type, entity-classification, entity").
     *       If found, GET its current JSON, append a new policyItem granting
     *       {@code (entity-read | type-read)} to our principal (idempotent — skip if
     *       already present), PUT the updated policy back. This avoids Ranger's
     *       "duplicate resource" rejection (code 3010) that fires when two
     *       policies share the same resource scope.</li>
     *   <li>If the default policy isn't there (rare — operator deleted it),
     *       POST a fresh policy with our canonical name as a fallback.</li>
     * </ol>
     */
    private static long createOrFindOnePolicy(TlsPolicy tls, String rangerAdminUrl, String basic,
                                              String atlasServiceName, String policyName,
                                              String omPrincipal, boolean isKerberos,
                                              AtlasResourceSet set, long timeoutMs) throws Exception {
        // Path A: append to the default Atlas policy (preferred — matches how
        // operators normally grant in the Ranger UI).
        Long defaultId = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, atlasServiceName,
                set.defaultPolicyName());
        if (defaultId != null) {
            return appendPolicyItemToExisting(tls, rangerAdminUrl, basic, atlasServiceName,
                    set.defaultPolicyName(), defaultId, omPrincipal, set, timeoutMs);
        }

        // Path B: default policy missing — fall back to creating our own.
        Long existing = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, atlasServiceName, policyName);
        if (existing != null) {
            LOG.info("OmAtlasProvisioning: KDPS-created Ranger policy '{}' already exists (id={}) — skip create",
                    policyName, existing);
            return existing;
        }
        JsonObject policy = buildAtlasReadPolicy(atlasServiceName, policyName, omPrincipal, isKerberos, set);
        HttpURLConnection conn = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy").openConnection();
        configureSsl(conn, tls);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", basic);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (var os = conn.getOutputStream()) {
            os.write(GSON.toJson(policy).getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            String err = readBody(conn, true);
            throw new IllegalStateException("Ranger policy create failed: HTTP " + code + " — " + err);
        }
        JsonObject created = JsonParser.parseString(readBody(conn, false)).getAsJsonObject();
        long policyId = created.get("id").getAsLong();
        LOG.info("OmAtlasProvisioning: Ranger policy '{}' created (id={})", policyName, policyId);

        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        Exception lastErr = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpURLConnection get = (HttpURLConnection) new URL(
                        rangerAdminUrl + "/service/public/v2/api/policy/" + policyId).openConnection();
                configureSsl(get, tls);
                get.setRequestProperty("Authorization", basic);
                int gc = get.getResponseCode();
                if (gc == 200) {
                    LOG.info("OmAtlasProvisioning: Ranger policy id={} verified readable", policyId);
                    return policyId;
                }
                lastErr = new IllegalStateException("policy GET returned HTTP " + gc);
            } catch (Exception e) {
                lastErr = e;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException(
                "Ranger policy id=" + policyId + " created but did not become readable within "
                        + timeoutMs + "ms — last error: " + (lastErr == null ? "n/a" : lastErr.getMessage()));
    }

    /**
     * Ensure the OM federation principal is registered in Ranger Admin's xuser table.
     * Ranger rejects PUTs to a policy that reference an unknown user
     * ("Operation denied. User name: X specified in policy does not exist in ranger admin").
     *
     * <p>Idempotent — uses GET-by-name then POST.
     */
    private static void ensureRangerUserExists(TlsPolicy tls, String rangerAdminUrl, String basic,
                                                String userName) throws Exception {
        ensureRangerUserExists(tls, rangerAdminUrl, basic, userName,
                "Provisioned by Ambari KDPS for OpenMetadata Atlas federation");
    }

    /** {@link #ensureRangerUserExists(TlsPolicy, String, String, String)} with the description a new user gets. */
    private static void ensureRangerUserExists(TlsPolicy tls, String rangerAdminUrl, String basic,
                                                String userName, String description) throws Exception {
        // Ranger macros ({USER}, {OWNER}) are resolved by Ranger at evaluation time; there is no
        // account to create for them.
        if (userName == null || userName.startsWith("{")) return;
        // Check existence first via the v2 xusers list filtered by name.
        HttpURLConnection check = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/xusers/users?name=" + pathSegmentEncode(userName)).openConnection();
        configureSsl(check, tls);
        check.setRequestProperty("Authorization", basic);
        int cc = check.getResponseCode();
        if (cc == 200) {
            String body = readBody(check, false);
            // Response is { vXUsers: [ ... ] } — present if user exists
            try {
                JsonObject root = JsonParser.parseString(body).getAsJsonObject();
                if (root.has("vXUsers") && root.getAsJsonArray("vXUsers").size() > 0) {
                    for (int i = 0; i < root.getAsJsonArray("vXUsers").size(); i++) {
                        JsonObject u = root.getAsJsonArray("vXUsers").get(i).getAsJsonObject();
                        if (userName.equals(u.has("name") ? u.get("name").getAsString() : null)) {
                            LOG.info("OmAtlasProvisioning: Ranger user '{}' already exists (id={}) — no-op",
                                    userName, u.has("id") ? u.get("id").getAsString() : "?");
                            return;
                        }
                    }
                }
            } catch (Exception ignore) { /* fall through to create */ }
        }

        // POST a new external user. Use a long random password — Ranger requires
        // a value but for an external user authenticated by Atlas (basic) or
        // Kerberos, this password is never used to log in to Ranger directly.
        JsonObject xuser = new JsonObject();
        xuser.addProperty("name", userName);
        xuser.addProperty("password", java.util.UUID.randomUUID().toString() + "Aa1!");
        xuser.addProperty("firstName", userName);
        xuser.addProperty("lastName", "(KDPS)");
        xuser.addProperty("emailAddress", "");
        xuser.addProperty("description", description);
        xuser.addProperty("status", 1);
        xuser.addProperty("isVisible", 1);
        xuser.addProperty("userSource", 0);
        JsonArray roles = new JsonArray(); roles.add("ROLE_USER");
        xuser.add("userRoleList", roles);

        HttpURLConnection post = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/xusers/secure/users").openConnection();
        configureSsl(post, tls);
        post.setRequestMethod("POST");
        post.setRequestProperty("Authorization", basic);
        post.setRequestProperty("Content-Type", "application/json");
        post.setDoOutput(true);
        try (var os = post.getOutputStream()) {
            os.write(GSON.toJson(xuser).getBytes(StandardCharsets.UTF_8));
        }
        int pc = post.getResponseCode();
        if (pc >= 200 && pc < 300) {
            LOG.info("OmAtlasProvisioning: created Ranger xuser '{}'", userName);
            return;
        }
        // 400 with "already exists" is benign (raced with an external sync) — treat as success.
        String err = readBody(post, true);
        if (pc == 400 && err.toLowerCase().contains("already exists")) {
            LOG.info("OmAtlasProvisioning: Ranger xuser '{}' already exists (raced) — continuing", userName);
            return;
        }
        throw new IllegalStateException("Ranger xuser create failed for '" + userName
                + "': HTTP " + pc + " — " + err);
    }

    /**
     * Fetch the policy by id, append a new policyItem granting the OM principal
     * the resource-set's access type (idempotent — skip if already present),
     * PUT back. Returns the policy id.
     */
    private static long appendPolicyItemToExisting(TlsPolicy tls, String rangerAdminUrl, String basic,
                                                   String atlasServiceName, String policyName,
                                                   long policyId, String omPrincipal,
                                                   AtlasResourceSet set, long timeoutMs) throws Exception {
        // 1) GET the policy
        HttpURLConnection get = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy/" + policyId).openConnection();
        configureSsl(get, tls);
        get.setRequestProperty("Authorization", basic);
        int gc = get.getResponseCode();
        if (gc != 200) {
            throw new IllegalStateException("Ranger policy GET by id=" + policyId
                    + " returned HTTP " + gc + ": " + readBody(get, true));
        }
        JsonObject policy = JsonParser.parseString(readBody(get, false)).getAsJsonObject();

        // 2) Check if our principal already has the required access — idempotency
        JsonArray policyItems = policy.has("policyItems") && policy.get("policyItems").isJsonArray()
                ? policy.getAsJsonArray("policyItems")
                : new JsonArray();
        for (int i = 0; i < policyItems.size(); i++) {
            JsonObject existing = policyItems.get(i).getAsJsonObject();
            JsonArray users = existing.has("users") ? existing.getAsJsonArray("users") : new JsonArray();
            boolean hasUser = false;
            for (int j = 0; j < users.size(); j++) {
                if (omPrincipal.equals(users.get(j).getAsString())) { hasUser = true; break; }
            }
            if (!hasUser) continue;
            JsonArray accesses = existing.has("accesses") ? existing.getAsJsonArray("accesses") : new JsonArray();
            for (int k = 0; k < accesses.size(); k++) {
                JsonObject a = accesses.get(k).getAsJsonObject();
                if (set.accessType().equals(a.has("type") ? a.get("type").getAsString() : null)
                        && a.has("isAllowed") && a.get("isAllowed").getAsBoolean()) {
                    LOG.info("OmAtlasProvisioning: Atlas policy '{}' (id={}) already grants '{}' to '{}' — no-op",
                            policyName, policyId, set.accessType(), omPrincipal);
                    return policyId;
                }
            }
        }

        // 3) Append a new policyItem
        JsonObject newItem = new JsonObject();
        newItem.add("users", arrayOf(omPrincipal));
        newItem.add("groups", new JsonArray());
        newItem.add("roles", new JsonArray());
        newItem.add("accesses", arrayOfObjects(new String[]{set.accessType()}, "isAllowed", true));
        newItem.addProperty("delegateAdmin", false);
        policyItems.add(newItem);
        policy.add("policyItems", policyItems);

        // 4) PUT back
        HttpURLConnection put = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy/" + policyId).openConnection();
        configureSsl(put, tls);
        put.setRequestMethod("PUT");
        put.setRequestProperty("Authorization", basic);
        put.setRequestProperty("Content-Type", "application/json");
        put.setDoOutput(true);
        try (var os = put.getOutputStream()) {
            os.write(GSON.toJson(policy).getBytes(StandardCharsets.UTF_8));
        }
        int pc = put.getResponseCode();
        if (pc < 200 || pc >= 300) {
            throw new IllegalStateException("Ranger policy update failed: HTTP " + pc + " — " + readBody(put, true));
        }
        LOG.info("OmAtlasProvisioning: appended policyItem (user='{}', access='{}') to Atlas policy '{}' (id={})",
                omPrincipal, set.accessType(), policyName, policyId);

        // 5) Poll — confirm the update is queryable back.
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        Exception lastErr = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpURLConnection verify = (HttpURLConnection) new URL(
                        rangerAdminUrl + "/service/public/v2/api/policy/" + policyId).openConnection();
                configureSsl(verify, tls);
                verify.setRequestProperty("Authorization", basic);
                if (verify.getResponseCode() == 200) {
                    LOG.info("OmAtlasProvisioning: Ranger policy id={} update verified readable", policyId);
                    return policyId;
                }
            } catch (Exception e) {
                lastErr = e;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("Ranger policy id=" + policyId
                + " updated but did not become readable within " + timeoutMs
                + "ms — last error: " + (lastErr == null ? "n/a" : lastErr.getMessage()));
    }

    /**
     * EXTERNAL-context path: grant {@code omUser} the Hive {@code accessType} access over every
     * database, table and column of the given Hive Ranger service. Appends a policyItem to the
     * plugin's default "all - database, table, column" policy (avoids Ranger's duplicate-resource
     * rejection 3010); falls back to creating a dedicated policy if the default is missing.
     * Idempotent. (MANAGED contexts grant via the Ambari server instead.)
     *
     * <p>The caller names the access type so each identity gets only what it needs: {@code read}
     * lets a metadata reader list databases and tables without being able to query data, while
     * {@code select} is for an identity that must read the data itself.
     */
    /**
     * Gives {@code user} the {@code accesses} on {@code resources} of a Hive Ranger service: added to the service's
     * default policy {@code defaultPolicy} (whose resources must be {@code resources}; null: none) when it has one (an item of the user's own, holding the accesses it does not
     * have yet; the other items stay as they are), else in a policy {@code policyName} created for it. Idempotent.
     */
    public static long createOrFindHiveGrant(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                             String rangerPassword, String hiveServiceName, String defaultPolicy,
                                             String policyName, java.util.Map<String, java.util.List<String>> resources,
                                             String user, java.util.List<String> accesses, long timeoutMs)
            throws Exception {
        return ensureHiveGrant(tls, rangerAdminUrl, rangerUser, rangerPassword, hiveServiceName, defaultPolicy,
                policyName, resources, user, accesses, timeoutMs).policyId();
    }

    /**
     * What {@link #ensureHiveGrant} did: the policy that holds the grant, and the accesses asked for that the user
     * already held there (KDPS did not add them).
     */
    public record HiveGrant(long policyId, java.util.Set<String> present) {
    }

    /**
     * {@link #createOrFindHiveGrant}, telling which of the accesses the user already held. Without the default policy,
     * the policy {@code policyName} gets the accesses the user lacks when it exists (KDPS's own: a grant asked again with
     * more accesses is not left unchanged); otherwise it is created, and when Ranger already has a policy over the same
     * resources (error 3010) the grant goes into that one, as the Ambari server's grant does.
     */
    public static HiveGrant ensureHiveGrant(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                            String rangerPassword, String hiveServiceName, String defaultPolicy,
                                            String policyName, java.util.Map<String, java.util.List<String>> resources,
                                            String user, java.util.List<String> accesses, long timeoutMs)
            throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        ensureRangerUserExists(tls, rangerAdminUrl, basic, user);
        Long defaultId = defaultPolicy == null ? null
                : lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, hiveServiceName, defaultPolicy);
        if (defaultId != null) {
            return appendAccesses(tls, rangerAdminUrl, basic, defaultPolicy, defaultId, user,
                    String.join(",", accesses));
        }
        // Looked up by a query parameter. createOrFindPolicy below looks the name up again inside a path, where Ranger's
        // web server refuses an encoded '/': a name given here must hold none (CommandService#hivePolicyName).
        JsonObject own = namedPolicy(tls, rangerAdminUrl, basic, hiveServiceName, policyName);
        if (own != null) {
            return appendAccesses(tls, rangerAdminUrl, basic, policyName, own.get("id").getAsLong(), user,
                    String.join(",", accesses));
        }
        try {
            long id = createOrFindPolicy(tls, rangerAdminUrl, rangerUser, rangerPassword, hiveServiceName, policyName,
                    "KDPS-managed: " + String.join(", ", accesses) + " in Hive for " + user + ".", resources, accesses,
                    user, timeoutMs);
            return new HiveGrant(id, java.util.Set.of());
        } catch (IllegalStateException refused) {
            java.util.regex.Matcher conflict = java.util.regex.Pattern.compile("policy-name=\\[(.*?)\\]")
                    .matcher(String.valueOf(refused.getMessage()));
            if (!conflict.find()) throw refused;
            JsonObject other = namedPolicy(tls, rangerAdminUrl, basic, hiveServiceName, conflict.group(1));
            if (other == null) throw refused;
            return appendAccesses(tls, rangerAdminUrl, basic, conflict.group(1), other.get("id").getAsLong(), user,
                    String.join(",", accesses));
        }
    }

    public static long createOrFindHiveReadPolicy(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                                  String rangerPassword, String hiveServiceName,
                                                  String policyName, String omUser, String accessType,
                                                  long timeoutMs) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        ensureRangerUserExists(tls, rangerAdminUrl, basic, omUser);

        final String DEFAULT_POLICY = "all - database, table, column";
        Long defaultId = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, hiveServiceName, DEFAULT_POLICY);
        if (defaultId != null) {
            return appendAccessToPolicy(tls, rangerAdminUrl, basic, DEFAULT_POLICY, defaultId, omUser, accessType, timeoutMs);
        }

        // Default policy missing (operator deleted it) — create a dedicated one.
        Long existing = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, hiveServiceName, policyName);
        if (existing != null) return existing;

        JsonObject p = new JsonObject();
        p.addProperty("service", hiveServiceName);
        p.addProperty("name", policyName);
        p.addProperty("description", "KDPS-managed: '" + accessType + "' access to Hive for " + omUser + ".");
        p.addProperty("isAuditEnabled", true);
        p.addProperty("isEnabled", true);
        p.addProperty("policyType", 0);
        p.addProperty("policyPriority", 0);
        JsonObject resources = new JsonObject();
        for (String t : new String[]{"database", "table", "column"}) {
            JsonObject r = new JsonObject();
            r.add("values", arrayOf("*"));
            r.addProperty("isExcludes", false);
            r.addProperty("isRecursive", false);
            resources.add(t, r);
        }
        p.add("resources", resources);
        JsonObject item = new JsonObject();
        item.add("users", arrayOf(omUser));
        item.add("groups", new JsonArray());
        item.add("roles", new JsonArray());
        item.add("accesses", arrayOfObjects(new String[]{accessType}, "isAllowed", true));
        item.addProperty("delegateAdmin", false);
        JsonArray items = new JsonArray();
        items.add(item);
        p.add("policyItems", items);

        HttpURLConnection conn = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy").openConnection();
        configureSsl(conn, tls);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", basic);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (var os = conn.getOutputStream()) {
            os.write(GSON.toJson(p).getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("Ranger Hive policy create failed: HTTP " + code + " — " + readBody(conn, true));
        }
        long id = JsonParser.parseString(readBody(conn, false)).getAsJsonObject().get("id").getAsLong();
        LOG.info("OmAtlasProvisioning: Ranger Hive read policy '{}' created (id={})", policyName, id);
        return id;
    }

    /**
     * EXTERNAL-context path: grant {@code trinoUser} the Trino {@code impersonate} access on the
     * {@code trinouser=*} resource in the given Trino Ranger service, so a Superset-style Trino
     * database connection (authenticating as {@code trinoUser}) can run every user's queries as
     * that user (the Trino session user). Create-or-find a dedicated policy; idempotent — if the
     * policy already exists its id is returned unchanged (Ranger append semantics are unnecessary
     * here because the resource set is a single {@code trinouser=*}). (MANAGED contexts grant via
     * the Ambari server instead.)
     */
    public static long createOrFindTrinoImpersonatePolicy(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                                          String rangerPassword, String trinoServiceName,
                                                          String policyName, String trinoUser,
                                                          long timeoutMs) throws Exception {
        // This grant covers every Trino user; given to a Ranger macro such as {USER}, which stands for
        // every user, it would let anyone act as anyone.
        if (trinoUser == null || trinoUser.isBlank() || trinoUser.startsWith("{")) {
            throw new IllegalArgumentException("Trino impersonation of every user can only be granted to a named "
                    + "service identity, not '" + trinoUser + "'");
        }
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        ensureRangerUserExists(tls, rangerAdminUrl, basic, trinoUser);
        // Ranger allows one policy per resource set, and a new Trino repository already owns
        // trinouser=* through its default 'all - trinouser' policy. Append to that one when present.
        final String DEFAULT_TRINOUSER_POLICY = "all - trinouser";
        Long defaultId = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, trinoServiceName, DEFAULT_TRINOUSER_POLICY);
        if (defaultId != null) {
            return appendAccessToPolicy(tls, rangerAdminUrl, basic, DEFAULT_TRINOUSER_POLICY, defaultId, trinoUser, "impersonate", timeoutMs);
        }

        Long existing = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, trinoServiceName, policyName);
        if (existing != null) {
            LOG.info("OmAtlasProvisioning: Ranger Trino impersonate policy '{}' already exists (id={}) — left unchanged",
                    policyName, existing);
            return existing;
        }

        JsonObject p = new JsonObject();
        p.addProperty("service", trinoServiceName);
        p.addProperty("name", policyName);
        p.addProperty("description", "KDPS-managed: allow the Superset service user to impersonate end users on Trino.");
        p.addProperty("isAuditEnabled", true);
        p.addProperty("isEnabled", true);
        p.addProperty("policyType", 0);
        p.addProperty("policyPriority", 0);
        JsonObject resources = new JsonObject();
        JsonObject r = new JsonObject();
        r.add("values", arrayOf("*"));
        r.addProperty("isExcludes", false);
        r.addProperty("isRecursive", false);
        resources.add("trinouser", r);
        p.add("resources", resources);
        JsonObject item = new JsonObject();
        item.add("users", arrayOf(trinoUser));
        item.add("groups", new JsonArray());
        item.add("roles", new JsonArray());
        item.add("accesses", arrayOfObjects(new String[]{"impersonate"}, "isAllowed", true));
        item.addProperty("delegateAdmin", false);
        JsonArray items = new JsonArray();
        items.add(item);
        p.add("policyItems", items);

        HttpURLConnection conn = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy").openConnection();
        configureSsl(conn, tls);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", basic);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (var os = conn.getOutputStream()) {
            os.write(GSON.toJson(p).getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("Ranger Trino impersonate policy create failed: HTTP " + code + " — " + readBody(conn, true));
        }
        long id = JsonParser.parseString(readBody(conn, false)).getAsJsonObject().get("id").getAsLong();
        LOG.info("OmAtlasProvisioning: Ranger Trino impersonate policy '{}' created (id={})", policyName, id);
        return id;
    }

    /**
     * Takes back the rule earlier KDPS versions added to a Trino repository: {@link #RANGER_USER_MACRO}
     * granted {@code impersonate} on every Trino user ({@code trinouser=*}), which let any authenticated
     * user run queries as any other user. The grant is removed from every access policy over exactly
     * {@code trinouser=*} — the repository's default {@code all - trinouser} policy keeps its other
     * items, such as the service principals that legitimately impersonate — and the
     * {@link #LEGACY_TRINO_SELF_IMPERSONATION_POLICY} is deleted if that leaves it granting nothing.
     *
     * @return the number of policies changed; 0 on a repository that never carried the rule
     */
    public static int revokeTrinoImpersonationOfEveryone(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                                         String rangerPassword, String trinoServiceName) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        return revokeAccessOnScope(tls, rangerAdminUrl, basic, trinoServiceName, Map.of("trinouser", List.of("*")),
                RANGER_USER_MACRO, "impersonate", LEGACY_TRINO_SELF_IMPERSONATION_POLICY);
    }

    /**
     * Lets each Trino user act as themselves and nobody else: {@link #RANGER_USER_MACRO} is granted
     * {@code impersonate} on {@code trinouser={USER}}, which Ranger resolves to the requesting user, so
     * a Trino session whose user is the authenticated principal is authorized while a request to act
     * as someone else is not. Table access stays governed by the operator's policies.
     *
     * <p>Idempotent: an existing {@link #TRINO_SELF_IMPERSONATION_POLICY} only gains the grant if it
     * lacks it, and an operator policy that already owns {@code trinouser={USER}} receives the grant
     * instead of a duplicate (Ranger allows one policy per resource set). A policy of that name over
     * any other Trino users is refused rather than widened.
     */
    public static long ensureTrinoSelfImpersonationPolicy(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                                         String rangerPassword, String trinoServiceName,
                                                         long timeoutMs) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        Map<String, List<String>> scope = Map.of("trinouser", List.of(RANGER_USER_MACRO));

        Long existing = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, trinoServiceName, TRINO_SELF_IMPERSONATION_POLICY);
        if (existing != null) {
            RangerAnswer current = rangerCall(tls, "GET", rangerAdminUrl + "/service/public/v2/api/policy/" + existing, basic, null);
            if (current.code() != 200) {
                throw new IllegalStateException("Ranger policy GET id=" + existing + " failed: HTTP " + current.code()
                        + " — " + current.body());
            }
            if (!coversExactly(JsonParser.parseString(current.body()).getAsJsonObject(), scope)) {
                throw new IllegalStateException("Ranger policy '" + TRINO_SELF_IMPERSONATION_POLICY + "' on '"
                        + trinoServiceName + "' covers other Trino users than each user themselves; it was left unchanged");
            }
            return appendAccessToPolicy(tls, rangerAdminUrl, basic, TRINO_SELF_IMPERSONATION_POLICY, existing,
                    RANGER_USER_MACRO, "impersonate", timeoutMs);
        }

        JsonObject p = new JsonObject();
        p.addProperty("service", trinoServiceName);
        p.addProperty("name", TRINO_SELF_IMPERSONATION_POLICY);
        p.addProperty("description", "KDPS-managed: lets every authenticated user run Trino queries as themselves, "
                + "and only as themselves.");
        p.addProperty("isAuditEnabled", true);
        p.addProperty("isEnabled", true);
        p.addProperty("policyType", 0);
        p.addProperty("policyPriority", 0);
        JsonObject resources = new JsonObject();
        JsonObject r = new JsonObject();
        r.add("values", arrayOf(RANGER_USER_MACRO));
        r.addProperty("isExcludes", false);
        r.addProperty("isRecursive", false);
        resources.add("trinouser", r);
        p.add("resources", resources);
        JsonObject item = new JsonObject();
        item.add("users", arrayOf(RANGER_USER_MACRO));
        item.add("groups", new JsonArray());
        item.add("roles", new JsonArray());
        item.add("accesses", arrayOfObjects(new String[]{"impersonate"}, "isAllowed", true));
        item.addProperty("delegateAdmin", false);
        JsonArray items = new JsonArray();
        items.add(item);
        p.add("policyItems", items);

        RangerAnswer created = rangerCall(tls, "POST", rangerAdminUrl + "/service/public/v2/api/policy", basic, p);
        if (created.code() >= 200 && created.code() < 300) {
            long id = JsonParser.parseString(created.body()).getAsJsonObject().get("id").getAsLong();
            LOG.info("OmAtlasProvisioning: Ranger Trino self-impersonation policy '{}' created on '{}' (id={})",
                    TRINO_SELF_IMPERSONATION_POLICY, trinoServiceName, id);
            return id;
        }
        // Ranger refuses a second policy over the same resources (error 3010) and names the one that
        // owns them; that policy covers exactly trinouser={USER}, so the grant goes there.
        java.util.regex.Matcher owner = java.util.regex.Pattern.compile("policy-name=\\[(.*?)\\]").matcher(created.body());
        if (created.code() == 400 && owner.find()) {
            Long ownerId = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, trinoServiceName, owner.group(1));
            if (ownerId != null) {
                return appendAccessToPolicy(tls, rangerAdminUrl, basic, owner.group(1), ownerId,
                        RANGER_USER_MACRO, "impersonate", timeoutMs);
            }
        }
        throw new IllegalStateException("Ranger Trino self-impersonation policy create failed: HTTP " + created.code()
                + " — " + created.body());
    }

    /**
     * Removes {@code accessType} from {@code user} in every access policy of the service whose
     * resources are exactly {@code scope}, and returns how many policies changed. A policy named
     * {@code ownedPolicyName} that grants nothing afterwards is deleted rather than left empty.
     */
    private static int revokeAccessOnScope(TlsPolicy tls, String rangerAdminUrl, String basic, String serviceName,
                                           Map<String, List<String>> scope, String user, String accessType,
                                           String ownedPolicyName) throws Exception {
        return revokeAccessOnScope(tls, rangerAdminUrl, basic, serviceName, scope, user, Set.of(accessType),
                ownedPolicyName, false);
    }

    /**
     * Takes back access KDPS granted in Ranger for a release that is uninstalled: {@code accessTypes} of
     * {@code user} over exactly {@code scope}. With {@code ownedPolicyOnly}, only the policy named
     * {@code ownedPolicyName} is changed, for an account that holds access of its own over the same
     * resources (a service user of the platform); otherwise every access policy over that scope is,
     * since the grant may have been added to a policy Ranger already had there. The named policy is
     * deleted once it grants nothing; a policy of another name is kept, even empty.
     *
     * @return the number of policies changed; 0 when the access was already gone
     */
    public static int revokeGrant(TlsPolicy tls, String rangerAdminUrl, String rangerUser, String rangerPassword,
                                  String serviceName, Map<String, List<String>> scope, String user,
                                  Set<String> accessTypes, String ownedPolicyName, boolean ownedPolicyOnly)
            throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        return revokeAccessOnScope(tls, rangerAdminUrl, basic, serviceName, scope, user, accessTypes, ownedPolicyName,
                ownedPolicyOnly);
    }

    /**
     * Keeps the policies of a Ranger service by their name, with the context's own Ranger administrator: the same rules
     * as the Ambari server's {@code namedPolicies} mode (see {@code grants.NamedRangerPolicy}). The service must be of
     * {@code serviceType}; each policy is created when missing, updated when different, left alone when equal; the
     * policies named in {@code remove} are deleted when they exist. A stored policy is updated or deleted only when its
     * description carries {@code ownerMarker}; otherwise nothing is changed and the call fails naming it. Every policy
     * asked for must start with {@code kdps:} and carry the marker. No other policy is read or changed.
     *
     * @return the names {@code created}, {@code updated}, {@code unchanged} and {@code deleted}
     */
    public static Map<String, List<String>> ensureNamedPolicies(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                                                String rangerPassword, String serviceName,
                                                                String serviceType, String ownerMarker,
                                                                List<JsonObject> policies,
                                                                List<String> remove) throws Exception {
        com.google.gson.JsonArray askedArray = new com.google.gson.JsonArray();
        policies.forEach(askedArray::add);
        String problem = policies.isEmpty() ? null
                : org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.problem(askedArray, ownerMarker);
        if (problem == null) {
            problem = org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.removeProblem(remove, ownerMarker);
        }
        if (problem != null) throw new IllegalArgumentException("Refused named Ranger policies: " + problem);
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        RangerAnswer service = rangerCall(tls, "GET", rangerAdminUrl + "/service/public/v2/api/service/name/"
                + pathSegmentEncode(serviceName), basic, null);
        if (service.code() == 404) throw new IllegalStateException("Ranger has no service named '" + serviceName + "'");
        if (service.code() != 200) {
            throw new IllegalStateException("Reading the Ranger service '" + serviceName + "' returned HTTP " + service.code());
        }
        JsonObject found = JsonParser.parseString(service.body()).getAsJsonObject();
        String type = found.has("type") && !found.get("type").isJsonNull() ? found.get("type").getAsString() : "";
        if (!serviceType.equalsIgnoreCase(type)) {
            throw new IllegalStateException("The Ranger service '" + serviceName + "' is of type '" + type + "', not '"
                    + serviceType + "': nothing was changed");
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String k : List.of("created", "updated", "unchanged", "deleted")) out.put(k, new ArrayList<>());
        if (org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.GROUPS_MUST_EXIST.contains(
                serviceType.toLowerCase(java.util.Locale.ROOT))) {
            // Groups of people: those Ranger knows (Usersync) only. A name typed wrong is refused, never created.
            for (JsonObject asked : policies) {
                for (String group : org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.groups(asked)) {
                    if (!rangerGroupExists(tls, rangerAdminUrl, basic, group)) {
                        throw new IllegalStateException(org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy
                                .unknownGroup(group, asked.get("name").getAsString()));
                    }
                }
            }
        }
        for (JsonObject asked : policies) {
            String name = asked.get("name").getAsString();
            JsonObject wanted = org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.wanted(serviceName, asked);
            JsonObject stored = namedPolicy(tls, rangerAdminUrl, basic, serviceName, name);
            if (stored != null && !org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.ownedBy(stored, ownerMarker)) {
                throw new IllegalStateException("The Ranger policy '" + name + "' was not written for " + ownerMarker
                        + ": nothing was changed in it");
            }
            if (stored != null && org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.same(stored, wanted)) {
                out.get("unchanged").add(name);
                continue;
            }
            for (String user : org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.users(asked)) {
                ensureRangerUserExists(tls, rangerAdminUrl, basic, user, "Provisioned by Ambari KDPS for a release");
            }
            for (String group : org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.groups(asked)) {
                ensureRangerGroupExists(tls, rangerAdminUrl, basic, group);
            }
            if (stored == null) {
                RangerAnswer created = rangerCall(tls, "POST", rangerAdminUrl + "/service/public/v2/api/policy", basic, wanted);
                if (created.code() < 200 || created.code() >= 300) {
                    java.util.regex.Matcher owner = java.util.regex.Pattern.compile("policy-name=\\[(.*?)\\]")
                            .matcher(created.body() == null ? "" : created.body());
                    throw new IllegalStateException(owner.find()
                            ? namedPolicyConflict(owner.group(1), name)
                            : "Creating the Ranger policy '" + name + "' returned HTTP " + created.code() + ": " + created.body());
                }
                out.get("created").add(name);
            } else {
                long id = stored.get("id").getAsLong();
                RangerAnswer updated = rangerCall(tls, "PUT", rangerAdminUrl + "/service/public/v2/api/policy/" + id, basic,
                        org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.merged(stored, wanted));
                if (updated.code() < 200 || updated.code() >= 300) {
                    throw new IllegalStateException("Updating the Ranger policy '" + name + "' returned HTTP "
                            + updated.code() + ": " + updated.body());
                }
                out.get("updated").add(name);
            }
        }
        for (String name : remove) {
            JsonObject stored = namedPolicy(tls, rangerAdminUrl, basic, serviceName, name);
            if (stored == null) continue;
            if (!org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.ownedBy(stored, ownerMarker)) {
                throw new IllegalStateException("The Ranger policy '" + name + "' was not written for " + ownerMarker
                        + ": it was not deleted");
            }
            RangerAnswer deleted = rangerCall(tls, "DELETE", rangerAdminUrl + "/service/public/v2/api/policy/"
                    + stored.get("id").getAsLong(), basic, null);
            if ((deleted.code() < 200 || deleted.code() >= 300) && deleted.code() != 404) {
                throw new IllegalStateException("Deleting the Ranger policy '" + name + "' returned HTTP " + deleted.code());
            }
            out.get("deleted").add(name);
        }
        LOG.info("OmAtlasProvisioning: named policies of Ranger service '{}': {}", serviceName, out);
        return out;
    }

    /**
     * The policy of a service named exactly {@code name}, or null: looked up with the {@code policyName} filter, since
     * the names hold a '/' that Ranger's web server refuses encoded in a path.
     */
    /**
     * Adds {@code user} to the shared KDPS storage policies {@code add} and takes it away from those named in
     * {@code remove}, with the context's own Ranger administrator: the same rules as the Ambari server's
     * {@code storageUser} mode (see {@code grants.StoragePolicies}). Each change is made on a policy read right before
     * and checked by reading it again, once more if it did not hold; other users are never removed; a policy that is not
     * a KDPS storage policy is never touched.
     *
     * @return the names {@code added}, {@code unchanged}, {@code removed} and {@code deleted}
     */
    public static Map<String, List<String>> storagePolicyUsers(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                                               String rangerPassword, String serviceName,
                                                               String serviceType, String user, List<JsonObject> add,
                                                               List<String> remove) throws Exception {
        com.google.gson.JsonArray askedArray = new com.google.gson.JsonArray();
        add.forEach(askedArray::add);
        String problem = add.isEmpty() ? null
                : org.apache.ambari.view.k8s.service.grants.StoragePolicies.problem(askedArray, serviceType, user);
        if (problem == null) {
            problem = org.apache.ambari.view.k8s.service.grants.StoragePolicies.removeProblem(remove, serviceType, user);
        }
        if (problem != null) throw new IllegalArgumentException("Refused storage policies: " + problem);
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        RangerAnswer service = rangerCall(tls, "GET", rangerAdminUrl + "/service/public/v2/api/service/name/"
                + pathSegmentEncode(serviceName), basic, null);
        if (service.code() != 200) {
            throw new IllegalStateException("Ranger has no service named '" + serviceName + "' (HTTP " + service.code() + ")");
        }
        JsonObject found = JsonParser.parseString(service.body()).getAsJsonObject();
        String type = found.has("type") && !found.get("type").isJsonNull() ? found.get("type").getAsString() : "";
        if (!serviceType.equalsIgnoreCase(type)) {
            throw new IllegalStateException("The Ranger service '" + serviceName + "' is of type '" + type + "', not '"
                    + serviceType + "': nothing was changed");
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (String k : List.of("added", "unchanged", "removed", "deleted")) out.put(k, new ArrayList<>());
        if (!add.isEmpty()) ensureRangerUserExists(tls, rangerAdminUrl, basic, user, "Provisioned by Ambari KDPS for a release");
        for (JsonObject asked : add) {
            String name = asked.get("name").getAsString();
            boolean done = false;
            for (int attempt = 0; attempt < 2 && !done; attempt++) {
                JsonObject stored = namedPolicy(tls, rangerAdminUrl, basic, serviceName, name);
                if (stored == null) {
                    RangerAnswer created = rangerCall(tls, "POST", rangerAdminUrl + "/service/public/v2/api/policy", basic,
                            org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy.wanted(serviceName, asked));
                    if (created.code() < 200 || created.code() >= 300) {
                        java.util.regex.Matcher owner = java.util.regex.Pattern.compile("policy-name=\\[(.*?)\\]")
                                .matcher(created.body() == null ? "" : created.body());
                        String existing = owner.find() ? owner.group(1) : null;
                        if (name.equals(existing)) continue; // created meanwhile by another release
                        throw new IllegalStateException(existing != null ? namedPolicyConflict(existing, name)
                                : "Creating the Ranger policy '" + name + "' returned HTTP " + created.code());
                    }
                } else {
                    if (!org.apache.ambari.view.k8s.service.grants.StoragePolicies.marked(stored)) {
                        throw new IllegalStateException("The Ranger policy '" + name + "' is not a KDPS storage policy:"
                                + " nothing was changed in it");
                    }
                    JsonObject next = org.apache.ambari.view.k8s.service.grants.StoragePolicies.withUser(serviceName,
                            stored, asked, user);
                    if (next == null) {
                        out.get("unchanged").add(name);
                        done = true;
                        continue;
                    }
                    RangerAnswer put = rangerCall(tls, "PUT", rangerAdminUrl + "/service/public/v2/api/policy/"
                            + stored.get("id").getAsLong(), basic, next);
                    if (put.code() < 200 || put.code() >= 300) {
                        throw new IllegalStateException("Updating the Ranger policy '" + name + "' returned HTTP " + put.code());
                    }
                }
                JsonObject check = namedPolicy(tls, rangerAdminUrl, basic, serviceName, name);
                done = check != null && org.apache.ambari.view.k8s.service.grants.StoragePolicies.users(check).contains(user);
                if (done) out.get("added").add(name);
            }
            if (!done) {
                throw new IllegalStateException("The account " + user + " could not be added to the Ranger policy '"
                        + name + "': it changed while KDPS was writing it. Deploy again.");
            }
        }
        for (String name : remove) {
            boolean done = false;
            for (int attempt = 0; attempt < 2 && !done; attempt++) {
                JsonObject stored = namedPolicy(tls, rangerAdminUrl, basic, serviceName, name);
                if (stored == null) { done = true; continue; }
                if (!org.apache.ambari.view.k8s.service.grants.StoragePolicies.marked(stored)) {
                    throw new IllegalStateException("The Ranger policy '" + name + "' is not a KDPS storage policy: the"
                            + " account was not taken away from it");
                }
                JsonObject next = org.apache.ambari.view.k8s.service.grants.StoragePolicies.withoutUser(stored, user);
                if (next == null) { done = true; continue; }
                long id = stored.get("id").getAsLong();
                boolean last = org.apache.ambari.view.k8s.service.grants.StoragePolicies.unused(next);
                if (last) {
                    // Read again just before deleting: a release that joined meanwhile keeps the policy.
                    JsonObject fresh = namedPolicy(tls, rangerAdminUrl, basic, serviceName, name);
                    if (fresh == null) { done = true; continue; }
                    JsonObject again = org.apache.ambari.view.k8s.service.grants.StoragePolicies.withoutUser(fresh, user);
                    if (again == null) { done = true; continue; }
                    if (!org.apache.ambari.view.k8s.service.grants.StoragePolicies.unused(again)) continue;
                }
                RangerAnswer r = last
                        ? rangerCall(tls, "DELETE", rangerAdminUrl + "/service/public/v2/api/policy/" + id, basic, null)
                        : rangerCall(tls, "PUT", rangerAdminUrl + "/service/public/v2/api/policy/" + id, basic, next);
                if ((r.code() < 200 || r.code() >= 300) && r.code() != 404) {
                    throw new IllegalStateException("Changing the Ranger policy '" + name + "' returned HTTP " + r.code());
                }
                JsonObject check = namedPolicy(tls, rangerAdminUrl, basic, serviceName, name);
                done = check == null || !org.apache.ambari.view.k8s.service.grants.StoragePolicies.users(check).contains(user);
                if (done) out.get(check == null ? "deleted" : "removed").add(name);
            }
            if (!done) {
                throw new IllegalStateException("The account " + user + " could not be taken away from the Ranger policy '"
                        + name + "': it changed while KDPS was writing it. Uninstall again.");
            }
        }
        LOG.info("OmAtlasProvisioning: storage policies of Ranger service '{}' for {}: {}", serviceName, user, out);
        return out;
    }

    private static JsonObject namedPolicy(TlsPolicy tls, String rangerAdminUrl, String basic, String serviceName,
                                          String name) throws Exception {
        RangerAnswer r = rangerCall(tls, "GET", rangerAdminUrl + "/service/public/v2/api/service/"
                + pathSegmentEncode(serviceName) + "/policy?policyName="
                + java.net.URLEncoder.encode(name, StandardCharsets.UTF_8), basic, null);
        if (r.code() == 404) return null;
        if (r.code() != 200 || r.body() == null || r.body().isBlank()) {
            throw new IllegalStateException("Reading the Ranger policy '" + name + "' returned HTTP " + r.code());
        }
        for (com.google.gson.JsonElement e : JsonParser.parseString(r.body()).getAsJsonArray()) {
            JsonObject p = e.getAsJsonObject();
            if (p.has("id") && p.has("name") && name.equals(p.get("name").getAsString())) return p;
        }
        return null;
    }

    /** What the operator reads when Ranger already has a policy over the same resources (error 3010). */
    public static String namedPolicyConflict(String existing, String wanted) {
        return "Ranger already has the policy '" + existing + "' over the same resources as '" + wanted + "'. KDPS"
                + " does not change a policy it did not write: give the account what it needs in '" + existing
                + "', or remove that policy, then run the deploy again.";
    }

    /**
     * Deletes a Ranger service (repository) and the policies it holds.
     *
     * @return false when Ranger has no service of that name
     */
    public static boolean deleteService(TlsPolicy tls, String rangerAdminUrl, String rangerUser, String rangerPassword,
                                        String serviceName) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        Long id = lookupServiceByName(tls, rangerAdminUrl, basic, serviceName);
        if (id == null) return false;
        RangerAnswer deleted = rangerCall(tls, "DELETE", rangerAdminUrl + "/service/public/v2/api/service/" + id, basic, null);
        if (deleted.code() == 404) return false;
        if (deleted.code() < 200 || deleted.code() >= 300) {
            throw new IllegalStateException("Ranger service delete '" + serviceName + "' (id=" + id + ") failed: HTTP "
                    + deleted.code() + " — " + deleted.body());
        }
        LOG.info("OmAtlasProvisioning: deleted Ranger service '{}' (id={})", serviceName, id);
        return true;
    }

    private static int revokeAccessOnScope(TlsPolicy tls, String rangerAdminUrl, String basic, String serviceName,
                                           Map<String, List<String>> scope, String user, Set<String> accessTypes,
                                           String ownedPolicyName, boolean ownedPolicyOnly) throws Exception {
        int changed = 0;
        String accessType = String.join(",", accessTypes);
        for (JsonObject policy : listServicePolicies(tls, rangerAdminUrl, basic, serviceName)) {
            if (!isAccessPolicy(policy) || !coversExactly(policy, scope)) continue;
            String policyName = policy.has("name") ? policy.get("name").getAsString() : "";
            if (ownedPolicyOnly && !policyName.equals(ownedPolicyName)) continue;
            JsonArray items = policy.has("policyItems") && policy.get("policyItems").isJsonArray()
                    ? policy.getAsJsonArray("policyItems") : new JsonArray();
            JsonArray kept = withoutAccess(items, user, accessTypes);
            if (kept == null) continue;
            policy.add("policyItems", kept);
            long policyId = policy.get("id").getAsLong();
            String url = rangerAdminUrl + "/service/public/v2/api/policy/" + policyId;
            if (policyName.equals(ownedPolicyName) && grantsNothing(policy)) {
                RangerAnswer deleted = rangerCall(tls, "DELETE", url, basic, null);
                if ((deleted.code() < 200 || deleted.code() >= 300) && deleted.code() != 404) {
                    throw new IllegalStateException("Ranger policy delete (id=" + policyId + ") failed: HTTP "
                            + deleted.code() + " — " + deleted.body());
                }
                LOG.info("OmAtlasProvisioning: deleted Ranger policy '{}' (id={}) on '{}': it granted nothing once '{}' of '{}' was removed",
                        policyName, policyId, serviceName, accessType, user);
            } else {
                RangerAnswer updated = rangerCall(tls, "PUT", url, basic, policy);
                if (updated.code() < 200 || updated.code() >= 300) {
                    throw new IllegalStateException("Ranger policy update (id=" + policyId + ") failed: HTTP "
                            + updated.code() + " — " + updated.body());
                }
                LOG.info("OmAtlasProvisioning: removed '{}' of '{}' from Ranger policy '{}' (id={}) on '{}'",
                        accessType, user, policyName, policyId, serviceName);
            }
            changed++;
        }
        return changed;
    }

    /**
     * Every policy of the service, read page by page. Pages are merged by policy id, so a Ranger that
     * ignores the paging parameters and repeats a page still ends the listing.
     */
    private static List<JsonObject> listServicePolicies(TlsPolicy tls, String rangerAdminUrl, String basic, String serviceName) throws Exception {
        Map<Long, JsonObject> byId = new LinkedHashMap<>();
        for (int start = 0; ; start += POLICY_PAGE_SIZE) {
            RangerAnswer page = rangerCall(tls, "GET", rangerAdminUrl + "/service/public/v2/api/service/"
                    + pathSegmentEncode(serviceName) + "/policy?startIndex=" + start + "&pageSize=" + POLICY_PAGE_SIZE,
                    basic, null);
            if (page.code() != 200) {
                throw new IllegalStateException("Listing the policies of Ranger service '" + serviceName
                        + "' returned HTTP " + page.code() + ": " + page.body());
            }
            JsonArray policies = JsonParser.parseString(page.body()).getAsJsonArray();
            int before = byId.size();
            for (int i = 0; i < policies.size(); i++) {
                JsonObject policy = policies.get(i).getAsJsonObject();
                if (policy.has("id")) byId.putIfAbsent(policy.get("id").getAsLong(), policy);
            }
            if (policies.size() < POLICY_PAGE_SIZE || byId.size() == before) {
                return new ArrayList<>(byId.values());
            }
        }
    }

    /** True for an access policy (policyType 0 or absent), the only kind a revoke edits. */
    static boolean isAccessPolicy(JsonObject policy) {
        return !policy.has("policyType") || policy.get("policyType").isJsonNull()
                || policy.get("policyType").getAsInt() == 0;
    }

    /**
     * True when the policy's resources are exactly {@code scope}: the same resource names, each with
     * the same set of values and no exclusion. A policy over a narrower or wider set is left alone.
     */
    static boolean coversExactly(JsonObject policy, Map<String, List<String>> scope) {
        if (!policy.has("resources") || !policy.get("resources").isJsonObject()) return false;
        JsonObject resources = policy.getAsJsonObject("resources");
        if (!resources.keySet().equals(scope.keySet())) return false;
        for (Map.Entry<String, List<String>> e : scope.entrySet()) {
            if (!resources.get(e.getKey()).isJsonObject()) return false;
            JsonObject resource = resources.getAsJsonObject(e.getKey());
            if (resource.has("isExcludes") && resource.get("isExcludes").getAsBoolean()) return false;
            if (!stringSet(resource.get("values")).equals(new LinkedHashSet<>(e.getValue()))) return false;
        }
        return true;
    }

    /**
     * The policy items once {@code revoked} accesses are taken from {@code user}, or null when no item
     * gave that user any of them. An item shared with other principals keeps them with everything it
     * had; the user keeps, in an item of their own, only the accesses not revoked. An item left with
     * no principal or no access is dropped.
     */
    static JsonArray withoutAccess(JsonArray items, String user, Set<String> revoked) {
        JsonArray out = new JsonArray();
        boolean changed = false;
        for (int i = 0; i < items.size(); i++) {
            JsonObject item = items.get(i).getAsJsonObject();
            Set<String> users = stringSet(item.get("users"));
            JsonArray accesses = item.has("accesses") && item.get("accesses").isJsonArray()
                    ? item.getAsJsonArray("accesses") : new JsonArray();
            JsonArray rest = new JsonArray();
            boolean grantsRevoked = false;
            for (int k = 0; k < accesses.size(); k++) {
                JsonObject access = accesses.get(k).getAsJsonObject();
                if (revoked.contains(access.has("type") ? access.get("type").getAsString() : null)) {
                    grantsRevoked = true;
                } else {
                    rest.add(access);
                }
            }
            if (!users.contains(user) || !grantsRevoked) {
                out.add(item);
                continue;
            }
            changed = true;

            Set<String> otherUsers = new LinkedHashSet<>(users);
            otherUsers.remove(user);
            if (!otherUsers.isEmpty() || !stringSet(item.get("groups")).isEmpty() || !stringSet(item.get("roles")).isEmpty()) {
                JsonObject others = item.deepCopy();
                others.add("users", arrayOf(otherUsers.toArray(new String[0])));
                out.add(others);
            }
            if (rest.size() > 0) {
                JsonObject theirs = item.deepCopy();
                theirs.add("users", arrayOf(user));
                theirs.add("groups", new JsonArray());
                theirs.add("roles", new JsonArray());
                theirs.add("accesses", rest);
                out.add(theirs);
            }
        }
        return changed ? out : null;
    }

    /** True when the policy carries no item of any kind, i.e. grants and denies nothing. */
    static boolean grantsNothing(JsonObject policy) {
        for (String key : ALL_ITEM_KEYS) {
            if (policy.has(key) && policy.get(key).isJsonArray() && policy.getAsJsonArray(key).size() > 0) return false;
        }
        return true;
    }

    private static Set<String> stringSet(com.google.gson.JsonElement array) {
        Set<String> out = new LinkedHashSet<>();
        if (array != null && array.isJsonArray()) {
            JsonArray a = array.getAsJsonArray();
            for (int i = 0; i < a.size(); i++) {
                if (!a.get(i).isJsonNull()) out.add(a.get(i).getAsString());
            }
        }
        return out;
    }

    /**
     * What making a service's administrators did: who was added (only those, so that a later deploy takes back only
     * what KDPS gave), and how many service-wide policies the service has.
     */
    public record ServiceAdminsResult(RangerServiceAdmins.Principals added, int serviceWidePolicies) {}

    /**
     * Makes {@code users} and {@code groups} the administrators of a Ranger service ({@link RangerServiceAdmins}),
     * creating them in Ranger when missing, and takes that status back from {@code revokedUsers} and
     * {@code revokedGroups} (a name still wanted is kept). A policy is written only when it changes. Same rules as the
     * Ambari server's {@code serviceAdmins} action for the managed cluster.
     */
    public static ServiceAdminsResult ensureServiceAdmins(TlsPolicy tls, String rangerAdminUrl, String rangerUser,
                                                          String rangerPassword, String serviceName,
                                                          Set<String> users, Set<String> groups,
                                                          Set<String> revokedUsers, Set<String> revokedGroups)
            throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        Set<String> revokeUsers = new java.util.LinkedHashSet<>(revokedUsers);
        revokeUsers.removeAll(users);
        Set<String> revokeGroups = new java.util.LinkedHashSet<>(revokedGroups);
        revokeGroups.removeAll(groups);
        for (String user : users) {
            ensureRangerUserExists(tls, rangerAdminUrl, basic, user,
                    "Provisioned by Ambari KDPS: an administrator of Ranger service " + serviceName);
        }
        for (String group : groups) {
            ensureRangerGroupExists(tls, rangerAdminUrl, basic, group);
        }
        RangerServiceAdmins.Principals added = new RangerServiceAdmins.Principals();
        int serviceWide = 0;
        for (JsonObject policy : listServicePolicies(tls, rangerAdminUrl, basic, serviceName)) {
            if (!RangerServiceAdmins.isServiceWide(policy)) {
                continue;
            }
            serviceWide++;
            boolean revokedHere = RangerServiceAdmins.revoke(policy, revokeUsers, revokeGroups);
            RangerServiceAdmins.Principals addedHere = RangerServiceAdmins.grant(policy, users, groups);
            if (!revokedHere && addedHere.isEmpty()) {
                continue;
            }
            long policyId = policy.get("id").getAsLong();
            RangerAnswer put = rangerCall(tls, "PUT", rangerAdminUrl + "/service/public/v2/api/policy/" + policyId,
                    basic, policy);
            if (put.code() / 100 != 2) {
                throw new IllegalStateException("Ranger refused the administrators of policy '"
                        + (policy.has("name") ? policy.get("name").getAsString() : policyId) + "' of service '"
                        + serviceName + "': HTTP " + put.code() + " — " + put.body());
            }
            LOG.info("OmAtlasProvisioning: Ranger policy '{}' of '{}': added {}{}", policy.has("name")
                    ? policy.get("name").getAsString() : policyId, serviceName, addedHere,
                    revokedHere ? ", removed users " + revokeUsers + " and groups " + revokeGroups : "");
            added.addAll(addedHere);
        }
        return new ServiceAdminsResult(added, serviceWide);
    }

    /** A Ranger Admin REST answer: the status and the body (the error body on a failure). */
    private record RangerAnswer(int code, String body) {}

    private static RangerAnswer rangerCall(TlsPolicy tls, String method, String url, String basic, JsonObject body) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        configureSsl(conn, tls);
        conn.setRequestMethod(method);
        conn.setRequestProperty("Authorization", basic);
        conn.setRequestProperty("Accept", "application/json");
        if (body != null) {
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            try (var os = conn.getOutputStream()) {
                os.write(GSON.toJson(body).getBytes(StandardCharsets.UTF_8));
            }
        }
        int code = conn.getResponseCode();
        return new RangerAnswer(code, readBody(conn, code < 200 || code >= 300));
    }

    /**
     * Creates, or finds, a policy granting {@code accessTypes} to one user on an arbitrary resource
     * scope of any Ranger service. The Trino and Hive helpers above each speak one service's
     * resource shape; this one takes the scope as given, so a caller that knows its service
     * definition — Polaris, say, whose hierarchy is {@code root → catalog → namespace → table} —
     * can grant at whichever level it needs without a helper per service.
     *
     * <p>Idempotent by policy name: an existing policy of that name is left exactly as it is and
     * its id returned, so re-running an install never edits a policy an operator has since adjusted.
     *
     * @param resources   resource level → values, e.g. {@code {"root": ["*"], "catalog": ["c1"]}};
     *                    Ranger validates these against the service definition and rejects unknown
     *                    levels, so a wrong name fails the call rather than granting nothing
     * @param accessTypes access type names as the service definition spells them
     */
        public static long createOrFindPolicy(TlsPolicy tls, String rangerAdminUrl, String rangerUser, String rangerPassword,
                                          String serviceName, String policyName, String description,
                                          java.util.Map<String, java.util.List<String>> resources,
                                          java.util.List<String> accessTypes, String grantee,
                                          long timeoutMs) throws Exception {
        return createOrFindPolicy(tls, rangerAdminUrl, rangerUser, rangerPassword, serviceName, policyName, description,
                resources, accessTypes, grantee, null, 0, null, null, null, null, timeoutMs);
    }

    /**
     * {@link #createOrFindPolicy} with the full policy shape: {@code policyType} 0 = access, 1 = data
     * masking ({@code maskType}, optional {@code maskValueExpr}/{@code maskConditionExpr}), 2 = row
     * filtering ({@code rowFilterExpr}); {@code groups} may replace or complement the user. On a tag
     * service the component-prefixed spellings apply ({@code trino:select}, {@code trino:MASK_HASH}).
     */
    public static long createOrFindPolicy(TlsPolicy tls, String rangerAdminUrl, String rangerUser, String rangerPassword,
                                          String serviceName, String policyName, String description,
                                          java.util.Map<String, java.util.List<String>> resources,
                                          java.util.List<String> accessTypes, String grantee,
                                          java.util.List<String> groups, int policyType, String maskType,
                                          String maskValueExpr, String maskConditionExpr, String rowFilterExpr,
                                          long timeoutMs) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
                if (grantee != null && !grantee.isBlank()) {
            ensureRangerUserExists(tls, rangerAdminUrl, basic, grantee);
        }
        if (groups != null) {
            for (String g : groups) if (g != null && !g.isBlank()) ensureRangerGroupExists(tls, rangerAdminUrl, basic, g.trim());
        }

        Long existing = lookupAtlasPolicyByName(tls, rangerAdminUrl, basic, serviceName, policyName);
        if (existing != null) {
            LOG.info("OmAtlasProvisioning: Ranger policy '{}' on service '{}' already exists (id={}) — left unchanged",
                    policyName, serviceName, existing);
            return existing;
        }

        JsonObject p = new JsonObject();
        p.addProperty("service", serviceName);
        p.addProperty("name", policyName);
        p.addProperty("description", description);
                p.addProperty("isAuditEnabled", true);
        p.addProperty("isEnabled", true);
        p.addProperty("policyType", policyType);
        p.addProperty("policyPriority", 0);
        JsonObject resourceObj = new JsonObject();
        for (java.util.Map.Entry<String, java.util.List<String>> e : resources.entrySet()) {
            JsonObject r = new JsonObject();
            JsonArray values = new JsonArray();
            for (String v : e.getValue()) values.add(v);
            r.add("values", values);
            r.addProperty("isExcludes", false);
            r.addProperty("isRecursive", false);
            resourceObj.add(e.getKey(), r);
        }
                p.add("resources", resourceObj);
        JsonObject item = new JsonObject();
        item.add("users", grantee == null || grantee.isBlank() ? new JsonArray() : arrayOf(grantee));
        JsonArray groupArray = new JsonArray();
        if (groups != null) for (String g : groups) if (g != null && !g.isBlank()) groupArray.add(g.trim());
        item.add("groups", groupArray);
        item.add("roles", new JsonArray());
        item.add("accesses", arrayOfObjects(accessTypes.toArray(new String[0]), "isAllowed", true));
        item.addProperty("delegateAdmin", false);
        if (policyType == 1) {
            JsonObject mask = new JsonObject();
            mask.addProperty("dataMaskType", maskType);
            if (maskConditionExpr != null && !maskConditionExpr.isBlank()) mask.addProperty("conditionExpr", maskConditionExpr);
            if (maskValueExpr != null && !maskValueExpr.isBlank()) mask.addProperty("valueExpr", maskValueExpr);
            item.add("dataMaskInfo", mask);
        } else if (policyType == 2) {
            JsonObject filter = new JsonObject();
            filter.addProperty("filterExpr", rowFilterExpr);
            item.add("rowFilterInfo", filter);
        }
        JsonArray items = new JsonArray();
        items.add(item);
        p.add("policyItems", policyType == 0 ? items : new JsonArray());
        p.add("dataMaskPolicyItems", policyType == 1 ? items : new JsonArray());
        p.add("rowFilterPolicyItems", policyType == 2 ? items : new JsonArray());

        HttpURLConnection conn = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy").openConnection();
        configureSsl(conn, tls);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", basic);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (var os = conn.getOutputStream()) {
            os.write(GSON.toJson(p).getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("Ranger policy create failed for '" + policyName
                    + "' on service '" + serviceName + "': HTTP " + code + " — " + readBody(conn, true));
        }
        long id = JsonParser.parseString(readBody(conn, false)).getAsJsonObject().get("id").getAsLong();
        LOG.info("OmAtlasProvisioning: Ranger policy '{}' created on service '{}' (id={})", policyName, serviceName, id);
        return id;
    }

    private static long appendAccessToPolicy(TlsPolicy tls, String rangerAdminUrl, String basic, String policyName,
                                             long policyId, String omUser, String accessType, long timeoutMs) throws Exception {
        return appendAccesses(tls, rangerAdminUrl, basic, policyName, policyId, omUser, accessType).policyId();
    }

    /** Adds to a policy an item giving the user the accesses its items lack; says which ones it held already. */
    private static HiveGrant appendAccesses(TlsPolicy tls, String rangerAdminUrl, String basic, String policyName,
                                            long policyId, String omUser, String accessType) throws Exception {
        HttpURLConnection get = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy/" + policyId).openConnection();
        configureSsl(get, tls);
        get.setRequestProperty("Authorization", basic);
        if (get.getResponseCode() != 200) {
            throw new IllegalStateException("Ranger policy GET id=" + policyId + " failed: " + readBody(get, true));
        }
        JsonObject policy = JsonParser.parseString(readBody(get, false)).getAsJsonObject();
        JsonArray policyItems = policy.has("policyItems") && policy.get("policyItems").isJsonArray()
                ? policy.getAsJsonArray("policyItems") : new JsonArray();
        // accessType may list several (comma-separated): only those the user's items lack are added.
        java.util.Set<String> missing = new java.util.LinkedHashSet<>();
        for (String a : accessType.split(",")) if (!a.isBlank()) missing.add(a.trim());
        for (int i = 0; i < policyItems.size(); i++) {
            JsonObject ex = policyItems.get(i).getAsJsonObject();
            JsonArray users = ex.has("users") ? ex.getAsJsonArray("users") : new JsonArray();
            boolean hasUser = false;
            for (int j = 0; j < users.size(); j++) if (omUser.equals(users.get(j).getAsString())) { hasUser = true; break; }
            if (!hasUser) continue;
            JsonArray accesses = ex.has("accesses") ? ex.getAsJsonArray("accesses") : new JsonArray();
            for (int k = 0; k < accesses.size(); k++) {
                JsonObject a = accesses.get(k).getAsJsonObject();
                if (a.has("isAllowed") && a.get("isAllowed").getAsBoolean() && a.has("type")) {
                    missing.remove(a.get("type").getAsString());
                }
            }
        }
        java.util.Set<String> present = new java.util.LinkedHashSet<>();
        for (String a : accessType.split(",")) if (!a.isBlank() && !missing.contains(a.trim())) present.add(a.trim());
        if (missing.isEmpty()) {
            LOG.info("OmAtlasProvisioning: Hive policy '{}' (id={}) already grants '{}' to '{}' — no-op",
                    policyName, policyId, accessType, omUser);
            return new HiveGrant(policyId, present);
        }
        JsonObject newItem = new JsonObject();
        newItem.add("users", arrayOf(omUser));
        newItem.add("groups", new JsonArray());
        newItem.add("roles", new JsonArray());
        newItem.add("accesses", arrayOfObjects(missing.toArray(new String[0]), "isAllowed", true));
        newItem.addProperty("delegateAdmin", false);
        policyItems.add(newItem);
        policy.add("policyItems", policyItems);

        HttpURLConnection put = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/policy/" + policyId).openConnection();
        configureSsl(put, tls);
        put.setRequestMethod("PUT");
        put.setRequestProperty("Authorization", basic);
        put.setRequestProperty("Content-Type", "application/json");
        put.setDoOutput(true);
        try (var os = put.getOutputStream()) {
            os.write(GSON.toJson(policy).getBytes(StandardCharsets.UTF_8));
        }
        int pc = put.getResponseCode();
        if (pc < 200 || pc >= 300) {
            throw new IllegalStateException("Ranger Hive policy update failed: HTTP " + pc + " — " + readBody(put, true));
        }
        LOG.info("OmAtlasProvisioning: appended '{}' for '{}' to policy '{}' (id={})",
                missing, omUser, policyName, policyId);
        return new HiveGrant(policyId, present);
    }

    private static Long lookupAtlasPolicyByName(TlsPolicy tls, String rangerAdminUrl, String authHeader,
                                                String atlasServiceName, String policyName) throws Exception {
        // Ranger expects RFC-3986 path-segment encoding (' ' → %20). Java's
        // URLEncoder.encode does form encoding (' ' → '+'), which Ranger 404s on
        // for policy names containing spaces (e.g. "all - entity-type, entity-classification, entity").
        // Build the path with %20 by post-processing URLEncoder output.
        String urlStr = rangerAdminUrl + "/service/public/v2/api/service/"
                + pathSegmentEncode(atlasServiceName)
                + "/policy/" + pathSegmentEncode(policyName);
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        configureSsl(conn, tls);
        conn.setRequestProperty("Authorization", authHeader);
        int code = conn.getResponseCode();
        if (code == 200) {
            JsonObject found = JsonParser.parseString(readBody(conn, false)).getAsJsonObject();
            return found.has("id") ? found.get("id").getAsLong() : null;
        }
        if (code == 404) return null;
        throw new IllegalStateException("Ranger policy lookup-by-name returned HTTP " + code
                + ": " + readBody(conn, true));
    }

    /** Whether Ranger has a service (repository) of that name. */
    public static boolean serviceExists(TlsPolicy tls, String rangerAdminUrl, String rangerUser, String rangerPassword,
                                        String serviceName) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
        return lookupServiceByName(tls, rangerAdminUrl, basic, serviceName) != null;
    }

    /**
     * Create-or-find a Ranger SERVICE (a.k.a. plugin "repository") over the Admin REST API.
     * Idempotent: GET-by-name first; if absent, POST. This is the direct-REST equivalent of the
     * Ambari-delegated {@code submitRangerPluginRepository}, used when the platform context carries
     * its own Ranger admin credentials (external, or a managed/remote context with creds entered).
     *
     * @param serviceName the repository name (e.g. {@code <release>_trino})
     * @param serviceType Ranger service-def type (e.g. {@code trino}, {@code hive}, {@code hdfs})
     * @param configs     service configs (jdbc.url, username, resource-lookup creds, tag.download.auth.users …);
     *                    may be empty — Ranger accepts a minimal repo and configs can be refined later
     * @return the Ranger service id
     */
    public static long createOrFindService(TlsPolicy tls, String rangerAdminUrl, String rangerUser, String rangerPassword,
                                           String serviceName, String serviceType,
                                           Map<String, String> configs) throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));

                Long existing = lookupServiceByName(tls, rangerAdminUrl, basic, serviceName);
        if (existing != null) {
            LOG.info("OmAtlasProvisioning: Ranger service '{}' already exists (id={}) — keeping it, checking its configs and tag service",
                    serviceName, existing);
            // A service created by an earlier deploy, or by hand, keeps its policies; it gets the configs this deploy
            // gives a new one (the plugin's download users above all), as a first deploy would have set them.
            reconcileServiceConfigs(tls, rangerAdminUrl, basic, existing, serviceName, configs);
            relinkTagServiceIfNeeded(tls, rangerAdminUrl, basic, existing, serviceName);
            return existing;
        }

        JsonObject svc = new JsonObject();
        svc.addProperty("name", serviceName);
        svc.addProperty("type", serviceType);
        svc.addProperty("isEnabled", true);
        JsonObject cfg = new JsonObject();
        if (configs != null) {
            for (Map.Entry<String, String> e : configs.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) cfg.addProperty(e.getKey(), e.getValue());
            }
        }
                svc.add("configs", cfg);
        // Tags flow Atlas/OpenMetadata -> tag service -> every repo linked to it, so the new repo must
        // sit on the SAME tag service as the context's Hive repo for Hive-side tags to apply to it
        // (Ranger would otherwise auto-link a default 'tag' service nothing else uses).
        String tagService = deriveTagServiceFromHive(tls, rangerAdminUrl, basic);
        if (tagService != null) {
            svc.addProperty("tagService", tagService);
            LOG.info("OmAtlasProvisioning: linking Ranger service '{}' to tag service '{}' (from the Hive repo)", serviceName, tagService);
        }

        HttpURLConnection conn = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/service").openConnection();
        configureSsl(conn, tls);
        conn.setRequestMethod("POST");
        conn.setRequestProperty("Authorization", basic);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setDoOutput(true);
        try (var os = conn.getOutputStream()) {
            os.write(GSON.toJson(svc).getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new IllegalStateException("Ranger service create failed for '" + serviceName
                    + "' (type=" + serviceType + "): HTTP " + code + " — " + readBody(conn, true));
        }
        long id = JsonParser.parseString(readBody(conn, false)).getAsJsonObject().get("id").getAsLong();
        LOG.info("OmAtlasProvisioning: Ranger service '{}' (type={}) created (id={})", serviceName, serviceType, id);
        return id;
    }

            /**
     * Gives an existing Ranger service the configs a deploy would create it with: what KDPS derives (the JDBC URL of
     * the lookups, the users allowed to download policies and tags) replaces what the service holds, users allowed to
     * download are added to those already listed, and the lookup credentials are only filled in when the service has
     * none, so credentials an administrator set are kept. Nothing is written when the service already has them all.
     *
     * @throws IllegalStateException when Ranger refuses the update: a plugin left without its download users would be
     *                               refused its policies
     */
    static void reconcileServiceConfigs(TlsPolicy tls, String rangerAdminUrl, String basic, long serviceId,
                                        String serviceName, Map<String, String> wanted) throws Exception {
        if (wanted == null || wanted.isEmpty()) {
            return;
        }
        String url = rangerAdminUrl + "/service/public/v2/api/service/" + serviceId;
        HttpURLConnection get = (HttpURLConnection) new URL(url).openConnection();
        configureSsl(get, tls);
        get.setRequestMethod("GET");
        get.setRequestProperty("Authorization", basic);
        get.setRequestProperty("Accept", "application/json");
        int getCode = get.getResponseCode();
        if (getCode != 200) {
            throw new IllegalStateException("Ranger service '" + serviceName + "' could not be read to update its configs: HTTP "
                    + getCode + " — " + readBody(get, true));
        }
        JsonObject svc = JsonParser.parseString(readBody(get, false)).getAsJsonObject();
        Map<String, String> current = new java.util.LinkedHashMap<>();
        if (svc.has("configs") && svc.get("configs").isJsonObject()) {
            for (Map.Entry<String, com.google.gson.JsonElement> e : svc.getAsJsonObject("configs").entrySet()) {
                current.put(e.getKey(), e.getValue().isJsonNull() ? null : e.getValue().getAsString());
            }
        }
        Map<String, String> merged = mergeServiceConfigs(current, wanted);
        if (merged.equals(current)) {
            LOG.info("OmAtlasProvisioning: Ranger service '{}' already has the configs of this deploy", serviceName);
            return;
        }
        JsonObject cfg = new JsonObject();
        merged.forEach((k, v) -> { if (k != null && v != null) cfg.addProperty(k, v); });
        svc.add("configs", cfg);
        HttpURLConnection put = (HttpURLConnection) new URL(url).openConnection();
        configureSsl(put, tls);
        put.setRequestMethod("PUT");
        put.setRequestProperty("Authorization", basic);
        put.setRequestProperty("Content-Type", "application/json");
        put.setDoOutput(true);
        try (var os = put.getOutputStream()) {
            os.write(GSON.toJson(svc).getBytes(StandardCharsets.UTF_8));
        }
        int code = put.getResponseCode();
        if (code / 100 != 2) {
            throw new IllegalStateException("Ranger refused the configs of service '" + serviceName + "': HTTP " + code
                    + " — " + readBody(put, true));
        }
        java.util.Set<String> changed = new java.util.TreeSet<>();
        merged.forEach((k, v) -> { if (!java.util.Objects.equals(v, current.get(k))) changed.add(k); });
        LOG.info("OmAtlasProvisioning: updated configs {} of Ranger service '{}'", changed, serviceName);
    }

    /**
     * The configs of an existing Ranger service once a deploy's are applied (see {@link #reconcileServiceConfigs}):
     * {@code *.download.auth.users} lists get the wanted users added, {@code username} and {@code password} are only
     * set when absent, every other wanted config replaces the service's.
     */
    static Map<String, String> mergeServiceConfigs(Map<String, String> current, Map<String, String> wanted) {
        Map<String, String> merged = new java.util.LinkedHashMap<>(current == null ? Map.of() : current);
        if (wanted == null) {
            return merged;
        }
        for (Map.Entry<String, String> e : wanted.entrySet()) {
            String key = e.getKey();
            String value = e.getValue();
            if (key == null || value == null) {
                continue;
            }
            String present = merged.get(key);
            if ("username".equals(key) || "password".equals(key)) {
                if (present == null || present.isBlank()) merged.put(key, value);
            } else if (key.endsWith(".download.auth.users")) {
                // The users already listed are kept as Ranger holds them; the wanted ones missing are appended.
                java.util.List<String> listed = new java.util.ArrayList<>();
                if (present != null) {
                    for (String user : present.split(",")) if (!user.isBlank()) listed.add(user.trim());
                }
                java.util.List<String> missing = new java.util.ArrayList<>();
                for (String user : value.split(",")) {
                    String u = user.trim();
                    if (!u.isEmpty() && !listed.contains(u) && !missing.contains(u)) missing.add(u);
                }
                if (!missing.isEmpty()) {
                    listed.addAll(missing);
                    merged.put(key, String.join(",", listed));
                }
            } else {
                merged.put(key, value);
            }
        }
        return merged;
    }

    /**
     * An existing repo created before KDPS set tag services sits on Ranger's default {@code tag}
     * service (or none). Move it to the Hive repo's tag service so Hive-side tags apply to it; a repo
     * already on a non-default tag service is left alone. Best effort — never fails the caller.
     */
    static void relinkTagServiceIfNeeded(TlsPolicy tls, String rangerAdminUrl, String basic, long serviceId, String serviceName) {
        try {
            String want = deriveTagServiceFromHive(tls, rangerAdminUrl, basic);
            if (want == null) return;
            HttpURLConnection get = (HttpURLConnection) new URL(
                    rangerAdminUrl + "/service/public/v2/api/service/" + serviceId).openConnection();
            configureSsl(get, tls);
            get.setRequestMethod("GET");
            get.setRequestProperty("Authorization", basic);
            get.setRequestProperty("Accept", "application/json");
            if (get.getResponseCode() != 200) return;
            JsonObject svc = JsonParser.parseString(readBody(get, false)).getAsJsonObject();
            String current = svc.has("tagService") && !svc.get("tagService").isJsonNull() ? svc.get("tagService").getAsString() : "";
            if (want.equals(current) || (!current.isBlank() && !"tag".equals(current))) return;
            svc.addProperty("tagService", want);
            HttpURLConnection put = (HttpURLConnection) new URL(
                    rangerAdminUrl + "/service/public/v2/api/service/" + serviceId).openConnection();
            configureSsl(put, tls);
            put.setRequestMethod("PUT");
            put.setRequestProperty("Authorization", basic);
            put.setRequestProperty("Content-Type", "application/json");
            put.setDoOutput(true);
            try (var os = put.getOutputStream()) {
                os.write(GSON.toJson(svc).getBytes(StandardCharsets.UTF_8));
            }
            int code = put.getResponseCode();
            LOG.info("OmAtlasProvisioning: relinked Ranger service '{}' from tag service '{}' to '{}' (HTTP {})",
                    serviceName, current, want, code);
        } catch (Exception e) {
            LOG.warn("OmAtlasProvisioning: could not relink the tag service of '{}': {}", serviceName, e.toString());
        }
    }

    /** Whether Ranger has a group of exactly that name. */
    static boolean rangerGroupExists(TlsPolicy tls, String rangerAdminUrl, String basic, String groupName) throws Exception {
        HttpURLConnection get = (HttpURLConnection) new URL(rangerAdminUrl + "/service/xusers/groups?name="
                + java.net.URLEncoder.encode(groupName, StandardCharsets.UTF_8)).openConnection();
        configureSsl(get, tls);
        get.setRequestMethod("GET");
        get.setRequestProperty("Authorization", basic);
        get.setRequestProperty("Accept", "application/json");
        return get.getResponseCode() == 200 && readBody(get, false).contains("\"name\":\"" + groupName + "\"");
    }

        /** Ranger refuses a policy naming an unknown group: create it as an internal group (idempotent). */
    static void ensureRangerGroupExists(TlsPolicy tls, String rangerAdminUrl, String basic, String groupName) throws Exception {
        if (rangerGroupExists(tls, rangerAdminUrl, basic, groupName)) return;
        JsonObject group = new JsonObject();
        group.addProperty("name", groupName);
        group.addProperty("description", "Provisioned by KDPS for Ranger policies");
        HttpURLConnection post = (HttpURLConnection) new URL(rangerAdminUrl + "/service/xusers/secure/groups").openConnection();
        configureSsl(post, tls);
        post.setRequestMethod("POST");
        post.setRequestProperty("Authorization", basic);
        post.setRequestProperty("Content-Type", "application/json");
        post.setDoOutput(true);
        try (var os = post.getOutputStream()) {
            os.write(GSON.toJson(group).getBytes(StandardCharsets.UTF_8));
        }
        int code = post.getResponseCode();
        if (code / 100 != 2 && !(code == 400 && readBody(post, true).toLowerCase().contains("already exists"))) {
            throw new IllegalStateException("Ranger group '" + groupName + "' could not be created: HTTP " + code + " — " + readBody(post, true));
        }
        LOG.info("OmAtlasProvisioning: created Ranger group '{}'", groupName);
    }

    /**
     * Creates an internal Ranger user with {@code roles} and {@code password}, or, when Ranger already has an internal
     * user of that name created for the same owner, resets its password and roles; either way the user ends up
     * enabled. The view uses it for the account of a Trino release's Atlas tag projector on a context whose Ranger it
     * reaches directly, with a password generated for every deploy. A user of that name whose description is not
     * {@code owner}, and an external (synced) one, are refused rather than taken over: KDPS did not create them for
     * this owner.
     *
     * @param owner the user's description, naming what it belongs to
     */
    public static void ensureInternalRangerUser(TlsPolicy tls, String rangerAdminUrl, String adminUser, String adminPassword,
                                                String userName, String password, List<String> roles,
                                                String owner) throws Exception {
        String basic = basicAuth(adminUser, adminPassword);
        JsonArray roleList = new JsonArray();
        roles.forEach(roleList::add);
        JsonObject user = findRangerUser(tls, rangerAdminUrl, basic, userName);
        if (user == null) {
            JsonObject xuser = new JsonObject();
            xuser.addProperty("name", userName);
            xuser.addProperty("password", password);
            xuser.addProperty("firstName", userName);
            xuser.addProperty("lastName", "(KDPS)");
            xuser.addProperty("emailAddress", "");
            xuser.addProperty("description", owner);
            xuser.addProperty("status", 1);
            xuser.addProperty("isVisible", 1);
            xuser.addProperty("userSource", 0);
            xuser.add("userRoleList", roleList);
            RangerAnswer created = rangerCall(tls, "POST", rangerAdminUrl + "/service/xusers/secure/users", basic, xuser);
            if (created.code() / 100 != 2) {
                throw new IllegalStateException("Ranger user '" + userName + "' could not be created: HTTP "
                        + created.code() + " — " + created.body());
            }
            LOG.info("OmAtlasProvisioning: created Ranger user '{}' with roles {}", userName, roles);
            return;
        }
        refuseExternalUser(user, userName);
        refuseOtherOwner(user, userName, owner);
        user.addProperty("password", password);
        user.add("userRoleList", roleList);
        user.addProperty("status", 1);
        RangerAnswer updated = rangerCall(tls, "PUT",
                rangerAdminUrl + "/service/xusers/secure/users/" + user.get("id").getAsLong(), basic, user);
        if (updated.code() / 100 != 2) {
            throw new IllegalStateException("Ranger user '" + userName + "' could not be updated: HTTP "
                    + updated.code() + " — " + updated.body());
        }
        LOG.info("OmAtlasProvisioning: reset the password and roles {} of Ranger user '{}'", roles, userName);
    }

    /**
     * Disables an internal Ranger user: status 0, only {@code ROLE_USER} and a random password nobody is told, so a
     * copy of the old password, wherever it was kept, no longer logs in, and the account would hold no administrator
     * role should someone enable it again. Ranger keeps the user, so its audit trail still names it. The administrator
     * account the call is made with, external (synced) users, and a user whose description is not {@code owner}, are
     * refused.
     *
     * @param owner the description the user must have, or null to disable it whatever its description
     * @return false when Ranger has no user of that name
     */
    public static boolean disableInternalRangerUser(TlsPolicy tls, String rangerAdminUrl, String adminUser, String adminPassword,
                                                    String userName, String owner) throws Exception {
        if (userName.trim().equalsIgnoreCase(adminUser == null ? "" : adminUser.trim())) {
            throw new IllegalArgumentException("Refusing to disable '" + userName
                    + "': it is the Ranger administrator account of the platform context");
        }
        String basic = basicAuth(adminUser, adminPassword);
        JsonObject user = findRangerUser(tls, rangerAdminUrl, basic, userName);
        if (user == null) {
            return false;
        }
        refuseExternalUser(user, userName);
        refuseOtherOwner(user, userName, owner);
        JsonArray roleList = new JsonArray();
        roleList.add("ROLE_USER");
        user.addProperty("password", java.util.UUID.randomUUID().toString().replace("-", "") + "Kd9");
        user.add("userRoleList", roleList);
        user.addProperty("status", 0);
        RangerAnswer updated = rangerCall(tls, "PUT",
                rangerAdminUrl + "/service/xusers/secure/users/" + user.get("id").getAsLong(), basic, user);
        if (updated.code() / 100 != 2) {
            throw new IllegalStateException("Ranger user '" + userName + "' could not be disabled: HTTP "
                    + updated.code() + " — " + updated.body());
        }
        LOG.info("OmAtlasProvisioning: disabled Ranger user '{}'", userName);
        return true;
    }

    /**
     * The Ranger user of exactly that name, or null when Ranger has none. Ranger's lookup matches names partially, so
     * the exact name is picked out of what it answers; a lookup Ranger refuses throws rather than reading as no user.
     */
    private static JsonObject findRangerUser(TlsPolicy tls, String rangerAdminUrl, String basic, String userName) throws Exception {
        RangerAnswer found = rangerCall(tls, "GET", rangerAdminUrl + "/service/xusers/users?name="
                + java.net.URLEncoder.encode(userName, StandardCharsets.UTF_8), basic, null);
        if (found.code() != 200) {
            throw new IllegalStateException("Ranger user lookup for '" + userName + "' failed: HTTP " + found.code()
                    + " — " + found.body());
        }
        JsonObject root = JsonParser.parseString(found.body()).getAsJsonObject();
        if (!root.has("vXUsers") || !root.get("vXUsers").isJsonArray()) {
            return null;
        }
        for (com.google.gson.JsonElement e : root.getAsJsonArray("vXUsers")) {
            JsonObject u = e.getAsJsonObject();
            if (u.has("name") && userName.equals(u.get("name").getAsString())) {
                return u;
            }
        }
        return null;
    }

    private static void refuseExternalUser(JsonObject user, String userName) {
        int userSource = user.has("userSource") && !user.get("userSource").isJsonNull()
                ? user.get("userSource").getAsInt() : 0;
        if (userSource != 0) {
            throw new IllegalStateException("Ranger user '" + userName + "' is an external (synced) user, which KDPS"
                    + " did not create; it was left unchanged");
        }
    }

    /** Refuses a user whose description does not name {@code owner}: another release's account, or not KDPS's. */
    private static void refuseOtherOwner(JsonObject user, String userName, String owner) {
        if (owner == null) {
            return;
        }
        String description = user.has("description") && user.get("description").isJsonPrimitive()
                ? user.get("description").getAsString() : "";
        if (!owner.equals(description)) {
            throw new IllegalStateException("Ranger user '" + userName + "' is not the one KDPS created: its"
                    + " description is '" + description + "', not '" + owner + "'. It was left unchanged.");
        }
    }

    private static String basicAuth(String user, String password) {
        return "Basic " + Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
    }

    /** The tag service of a Ranger repo by name, or null. */
    public static String getTagServiceOf(TlsPolicy tls, String rangerAdminUrl, String rangerUser, String rangerPassword, String serviceName) {
        try {
            String basic = "Basic " + Base64.getEncoder().encodeToString(
                    (rangerUser + ":" + rangerPassword).getBytes(StandardCharsets.UTF_8));
            HttpURLConnection get = (HttpURLConnection) new URL(
                    rangerAdminUrl + "/service/public/v2/api/service/name/" + java.net.URLEncoder.encode(serviceName, StandardCharsets.UTF_8)).openConnection();
            configureSsl(get, tls);
            get.setRequestMethod("GET");
            get.setRequestProperty("Authorization", basic);
            get.setRequestProperty("Accept", "application/json");
            if (get.getResponseCode() != 200) return null;
            JsonObject svc = JsonParser.parseString(readBody(get, false)).getAsJsonObject();
            return svc.has("tagService") && !svc.get("tagService").isJsonNull() ? svc.get("tagService").getAsString() : null;
        } catch (Exception e) {
            LOG.warn("OmAtlasProvisioning: could not read the tag service of '{}': {}", serviceName, e.toString());
            return null;
        }
    }

    /** The tag service of the first Hive repo that has one, or null (best effort — never fails the caller). */
    static String deriveTagServiceFromHive(TlsPolicy tls, String rangerAdminUrl, String basic) {
        try {
            HttpURLConnection conn = (HttpURLConnection) new URL(
                    rangerAdminUrl + "/service/public/v2/api/service?serviceType=hive").openConnection();
            configureSsl(conn, tls);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("Authorization", basic);
            conn.setRequestProperty("Accept", "application/json");
            if (conn.getResponseCode() != 200) return null;
            com.google.gson.JsonElement root = JsonParser.parseString(readBody(conn, false));
            if (!root.isJsonArray()) return null;
            for (com.google.gson.JsonElement e : root.getAsJsonArray()) {
                JsonObject svc = e.getAsJsonObject();
                if (svc.has("tagService") && !svc.get("tagService").isJsonNull()
                        && !svc.get("tagService").getAsString().isBlank()) {
                    return svc.get("tagService").getAsString().trim();
                }
            }
        } catch (Exception e) {
            LOG.warn("OmAtlasProvisioning: could not derive the tag service from the Hive repo: {}", e.toString());
        }
        return null;
    }

    /** GET a Ranger service by name; returns its id, or null on 404. */
    private static Long lookupServiceByName(TlsPolicy tls, String rangerAdminUrl, String basic, String serviceName) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(
                rangerAdminUrl + "/service/public/v2/api/service/name/" + pathSegmentEncode(serviceName)).openConnection();
        configureSsl(conn, tls);
        conn.setRequestProperty("Authorization", basic);
        int code = conn.getResponseCode();
        if (code == 200) {
            JsonObject found = JsonParser.parseString(readBody(conn, false)).getAsJsonObject();
            return found.has("id") ? found.get("id").getAsLong() : null;
        }
        if (code == 404) return null;
        throw new IllegalStateException("Ranger service lookup-by-name '" + serviceName + "' returned HTTP " + code
                + ": " + readBody(conn, true));
    }

    private static JsonObject buildAtlasReadPolicy(String atlasServiceName, String policyName,
                                                   String omPrincipal, boolean isKerberos,
                                                   AtlasResourceSet set) {
        JsonObject p = new JsonObject();
        p.addProperty("service", atlasServiceName);
        p.addProperty("name", policyName);
        p.addProperty("description",
                "KDPS-managed: read-only Atlas access for the OpenMetadata federation user. "
                        + "Generated by ATLAS_FEDERATION post-deploy step.");
        p.addProperty("isAuditEnabled", true);
        p.addProperty("isEnabled", true);
        p.addProperty("policyType", 0);  // 0=Access (vs 1=Masking, 2=Row-level)
        p.addProperty("policyPriority", 0);

        // Atlas Ranger resources — `*` matches every entity/classification.
        // The set of keys MUST match one of the servicedef-declared combinations
        // (see AtlasResourceSet for the two we use).
        JsonObject resources = new JsonObject();
        for (String t : set.keys) {
            JsonObject r = new JsonObject();
            r.add("values", arrayOf("*"));
            r.addProperty("isExcludes", false);
            r.addProperty("isRecursive", false);
            resources.add(t, r);
        }
        p.add("resources", resources);

        JsonObject item = new JsonObject();
        // Kerberos principals look like `<service>@<realm>`; Ranger stores them
        // in `users` (Ranger normalises against the auth-to-local rule).
        item.add("users", arrayOf(omPrincipal));
        item.add("groups", new JsonArray());
        item.add("roles", new JsonArray());
        // Single access type per policy — entity-read for the ENTITIES set,
        // type-read for the TYPES set (see AtlasResourceSet.accessType).
        item.add("accesses", arrayOfObjects(new String[]{set.accessType()}, "isAllowed", true));
        item.addProperty("delegateAdmin", false);
        p.add("policyItems", arrayOfObjects(new JsonObject[]{item}));

        p.add("denyPolicyItems", new JsonArray());
        p.add("allowExceptions", new JsonArray());
        p.add("denyExceptions", new JsonArray());
        p.add("dataMaskPolicyItems", new JsonArray());
        p.add("rowFilterPolicyItems", new JsonArray());
        return p;
    }

    private static String pathSegmentEncode(String s) {
        return java.net.URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static JsonArray arrayOf(String... values) {
        JsonArray a = new JsonArray();
        for (String v : values) a.add(v);
        return a;
    }

    private static JsonArray arrayOfObjects(JsonObject[] items) {
        JsonArray a = new JsonArray();
        for (JsonObject o : items) a.add(o);
        return a;
    }

    /** Helper: build a JsonArray of {type: X, key: value} objects. */
    private static JsonArray arrayOfObjects(String[] types, String key, Object value) {
        JsonArray a = new JsonArray();
        for (String t : types) {
            JsonObject o = new JsonObject();
            o.addProperty("type", t);
            if (value instanceof Boolean) o.addProperty(key, (Boolean) value);
            else if (value instanceof Number) o.addProperty(key, (Number) value);
            else o.addProperty(key, value == null ? null : value.toString());
            a.add(o);
        }
        return a;
    }

    /**
     * Checks the server certificate of one connection as {@code tls} says (the JVM trust when none is given) and sets
     * its timeouts. Every call sends an administrator's credentials, so the certificate and the host name are checked
     * unless the platform context turned verification off.
     */
    private static void configureSsl(HttpURLConnection conn, TlsPolicy tls) throws Exception {
        (tls == null ? TlsPolicy.JVM_DEFAULT : tls).apply(conn);
        conn.setConnectTimeout(10_000);
        conn.setReadTimeout(20_000);
    }

    private static String readBody(HttpURLConnection conn, boolean errorStream) throws Exception {
        var is = errorStream ? conn.getErrorStream() : conn.getInputStream();
        if (is == null) return "";
        try (is) {
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private OmAtlasProvisioning() { /* utility */ }
}
