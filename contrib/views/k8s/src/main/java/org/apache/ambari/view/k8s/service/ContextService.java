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

package org.apache.ambari.view.k8s.service;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.apache.ambari.view.PersistenceException;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.dto.security.OidcConfig;
import org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO;
import org.apache.ambari.view.k8s.model.ContextRequest;
import org.apache.ambari.view.k8s.model.ResolvedContext;
import org.apache.ambari.view.k8s.security.EncryptionService;
import org.apache.ambari.view.k8s.store.InstanceSettings;
import org.apache.ambari.view.k8s.store.KdpsContextBlobEntity;
import org.apache.ambari.view.k8s.store.KdpsContextEntity;
import org.apache.ambari.view.k8s.store.KdpsContextRepo;
import org.apache.ambari.view.k8s.utils.AmbariActionClient;
import org.apache.ambari.view.k8s.utils.TlsPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;

/**
 * CRUD + resolution for {@link KdpsContextEntity} platform contexts.
 *
 * <p>Secrets (e.g. an external Ranger admin password) are encrypted with
 * {@link EncryptionService} and stored in the instance settings ({@link InstanceSettings}) under
 * {@code context.<id>.<name>}, so every user of the view instance deploys with them — never in the
 * context entity, never echoed back.
 *
 * <p>{@link #resolve} turns a stored context into a {@link ResolvedContext}: for MANAGED
 * contexts it discovers Atlas/Ranger live from Ambari (mirroring DiscoveryResource); for
 * EXTERNAL contexts it reads stored config + decrypts the needed secrets.
 */
public class ContextService {

    private static final Logger LOG = LoggerFactory.getLogger(ContextService.class);

    /** Stable id of the auto-seeded context bound to the Ambari-managed cluster. */
    public static final String DEFAULT_CONTEXT_ID = "default";
    /** Virtual "no platform context" id — a standalone service wired to no backend at all. */
    public static final String NO_CONTEXT_ID = "none";
    public static final String KIND_NONE = "NONE";

    public static final String KIND_MANAGED  = "MANAGED";
    public static final String KIND_EXTERNAL = "EXTERNAL";
    // REMOTE: like MANAGED but discovery runs against a DIFFERENT cluster's Ambari, reached over
    // the network with stored credentials (the "connect to remote cluster" context).
    public static final String KIND_REMOTE   = "REMOTE";
    // CDP: like REMOTE but the remote cluster is Cloudera-managed — discovery runs against its
    // Cloudera Manager REST API instead of Ambari. Config: cmUrl, cmUsername, verifySsl (default
    // true), clusterName; secret: cmPassword.
    public static final String KIND_CDP      = "CDP";

    private static final String SECRET_PREFIX = "context.";

    /**
     * Config key every context saved by this version carries: its Kerberos, OIDC and Polaris realms are
     * stored under their own keys. Older versions stored all three under the one key {@code realm}, so
     * the last one entered replaced the others, and those values cannot be told apart any more.
     */
    static final String SEPARATE_REALMS_KEY = "separateRealms";
    /** Config key of the Kerberos realm, which older versions also used for the OIDC and Polaris realms. */
    static final String LEGACY_REALM_KEY = "realm";
    /** Config key of the Polaris realm (the polaris capability's {@code configKey}). */
    static final String POLARIS_REALM_KEY = "polarisRealm";
    /** Notice on an older context whose single stored realm is now read as its Kerberos realm only. */
    static final String SHARED_REALM_NOTICE = "This context was saved before the Kerberos, single sign-on (OIDC) and"
            + " Polaris realms were stored separately, and only one realm was kept for all three. It is now used as"
            + " the Kerberos realm. Review the OIDC realm and the Polaris realm, then save the context again.";
    /**
     * Writes {@code <}, {@code >}, {@code =}, {@code &} and {@code '} as they are: escaped, each took six characters,
     * which made pasted XML half as long again. Configs stored escaped by earlier versions read the same.
     */
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().create();
    /** Reads security profiles as {@link SecurityProfileService} stores them. */
    private static final ObjectMapper PROFILE_MAPPER = new ObjectMapper();

    /**
     * Max serialized length of {@code configJson}. Matches Ambari view persistence's per-String
     * column cap ({@code DataStoreImpl.MAX_ENTITY_STRING_FIELD_LENGTH}). The pasted files (site XML,
     * krb5.conf, CA chain) are kept apart in {@link KdpsContextBlobEntity} parts, so what is left is a
     * handful of URLs and names.
     */
    private static final int MAX_CONFIG_JSON_LENGTH = 3000;

    /**
     * Longest pasted file a context keeps (site XML, krb5.conf, CA chain): the hdfs-site.xml of a large
     * cluster is a few tens of kilobytes.
     */
    static final int MAX_LARGE_TEXT_LENGTH = 128 * 1024;

    private final ViewContext viewContext;
    private final KdpsContextRepo repo;
    private final InstanceSettings settings;
    /** Storage keys of the pasted files, from the capability schema; read once per service. */
    private Map<String, String> largeTextLabels;

    public ContextService(ViewContext ctx) {
        this.viewContext = ctx;
        this.repo = new KdpsContextRepo(ctx.getDataStore());
        this.settings = new InstanceSettings(ctx);
    }

    /** The contexts' KDC accounts, kept in Ambari's credential store. Overridden by tests. */
    /** Resolved field set to {@code true} when the context holds a KDC account KDPS issues keytabs with. */
    public static final String KDC_ACCOUNT_FIELD = "kerberos.kdcAccount";

    /**
     * Whether a context holds a KDC account, from the context's own record of its saved passwords: Ambari's credential
     * store is not read, which a context without a KDC account never touches.
     */
    static boolean holdsKdcAccount(KdpsContextEntity entity) {
        String keys = entity == null ? null : entity.getSecretKeys();
        return keys != null && Arrays.asList(keys.split(",")).contains(ContextKdcAccount.PASSWORD_KEY);
    }

    public ContextKdcAccount kdcAccount() {
        return new ContextKdcAccount(ContextKdcAccount.credentialStore(
                new org.apache.ambari.view.k8s.utils.AmbariAliasResolver(viewContext)));
    }

    // ------------------------------------------------------------------ CRUD

    /**
     * List contexts: the (virtual) MANAGED default followed by any persisted EXTERNAL
     * contexts. The managed default is synthesized live from the Ambari cluster and is
     * never stored — it is a pure projection of what Ambari already knows, so there is
     * nothing to persist and no risk of drift.
     */
    public Collection<KdpsContextEntity> list(String clusterName) {
        List<KdpsContextEntity> out = new ArrayList<>();
        out.add(managedDefault(clusterName));
        try {
            for (KdpsContextEntity e : repo.findAll()) {
                if (!DEFAULT_CONTEXT_ID.equals(e.getId())) {
                    out.add(withLargeTexts(e));
                }
            }
        } catch (Exception ex) {
            // EXTERNAL contexts require the k8s_context entity table, which only exists
            // once the view version that introduced it has been (re)registered. Tolerate
            // its absence so the managed default still lists cleanly.
            LOG.warn("ContextService.list: could not read external contexts ({})", ex.toString());
        }
        return out;
    }

    public KdpsContextEntity get(String id) {
        if (id == null || id.isBlank() || DEFAULT_CONTEXT_ID.equals(id)) {
            return managedDefault(null);
        }
        return findWithConfig(id);
    }

    /**
     * A stored context with its whole config: {@code configJson} then holds the pasted files kept apart in
     * {@link KdpsContextBlobEntity} parts as well, so whoever reads the config (the edit form, the Hadoop client
     * configuration, the krb5.conf and the Ranger CA of a deploy) finds every field in one place. The entity
     * returned is never stored as it is: {@link #save} keeps the pasted files apart again.
     *
     * @param id the context id
     * @return the context, or {@code null} when there is none
     */
    KdpsContextEntity findWithConfig(String id) {
        return withLargeTexts(repo.findById(id));
    }

    /** {@link #findWithConfig} for a context already read: adds its pasted files to its {@code configJson}. */
    private KdpsContextEntity withLargeTexts(KdpsContextEntity entity) {
        if (entity == null || entity.getId() == null) {
            return entity;
        }
        Map<String, Object> config = parseConfig(entity.getConfigJson());
        boolean added = false;
        for (String key : largeTextLabels().keySet()) {
            String text;
            try {
                text = readLargeText(entity.getId(), key);
            } catch (RuntimeException e) {
                LOG.warn("ContextService: could not read '{}' of context {}: {}", key, entity.getId(), e.toString());
                continue;
            }
            if (text != null) {
                // Contexts saved by earlier versions kept the file in configJson; the part store wins once it holds one.
                config.put(key, text);
                added = true;
            }
        }
        if (added) {
            entity.setConfigJson(GSON.toJson(config));
        }
        return entity;
    }

    /** The storage keys of the pasted-file fields, with the label the form shows them under. */
    private Map<String, String> largeTextLabels() {
        if (largeTextLabels == null) {
            largeTextLabels = new ContextSchemaService().largeTextFields();
        }
        return largeTextLabels;
    }

    /**
     * Reads a pasted file of a context from its parts.
     *
     * @return the file, or {@code null} when none is kept apart (or a part is missing: half a file is worse than none)
     */
    private String readLargeText(String contextId, String key) {
        KdpsContextBlobEntity first = findBlob(KdpsContextBlobEntity.idOf(contextId, key, 0));
        if (first == null) {
            return null;
        }
        int parts = first.getParts() == null ? 1 : first.getParts();
        StringBuilder text = new StringBuilder(first.getValue() == null ? "" : first.getValue());
        for (int i = 1; i < parts; i++) {
            KdpsContextBlobEntity part = findBlob(KdpsContextBlobEntity.idOf(contextId, key, i));
            if (part == null || part.getValue() == null) {
                LOG.warn("ContextService: '{}' of context {} is missing part {} of {}; it is ignored", key, contextId,
                        i, parts);
                return null;
            }
            text.append(part.getValue());
        }
        return text.toString();
    }

    /**
     * Keeps a pasted file of a context in parts of at most {@link KdpsContextBlobEntity#PART_LENGTH} characters, and
     * removes the parts a longer earlier value left.
     *
     * @param text the file; {@code null} removes it
     */
    private void writeLargeText(String contextId, String key, String text) {
        KdpsContextBlobEntity first;
        try {
            first = findBlob(KdpsContextBlobEntity.idOf(contextId, key, 0));
        } catch (IllegalStateException e) {
            if (text == null) {
                // A store that cannot hold pasted files (the view instance was registered by an earlier build of
                // this version) holds none to remove, so contexts without one still save and delete.
                LOG.debug("ContextService: no stored '{}' of context {} to remove: {}", key, contextId, e.toString());
                return;
            }
            throw new IllegalStateException("Could not save the " + largeTextLabels().getOrDefault(key, key)
                    + " of this platform context: this Ambari Server cannot store pasted files for the view yet."
                    + " Reinstall the view on Ambari Server, then save again.", e);
        }
        int before = first == null ? 0 : (first.getParts() == null ? 1 : first.getParts());
        int parts = 0;
        if (text != null) {
            int size = KdpsContextBlobEntity.PART_LENGTH;
            parts = Math.max(1, (text.length() + size - 1) / size);
            // The other parts first, then part 0 with the count, so the count never names a part not written yet.
            for (int i = parts - 1; i >= 0; i--) {
                String value = text.substring(i * size, Math.min(text.length(), (i + 1) * size));
                storeBlob(new KdpsContextBlobEntity(KdpsContextBlobEntity.idOf(contextId, key, i), value,
                        i == 0 ? parts : null));
            }
        }
        for (int i = parts; i < before; i++) {
            removeBlob(KdpsContextBlobEntity.idOf(contextId, key, i));
        }
    }

    private KdpsContextBlobEntity findBlob(String id) {
        try {
            return viewContext.getDataStore().find(KdpsContextBlobEntity.class, id);
        } catch (PersistenceException e) {
            throw new IllegalStateException("Could not read the platform context value " + id, e);
        }
    }

    private void storeBlob(KdpsContextBlobEntity blob) {
        try {
            viewContext.getDataStore().store(blob);
        } catch (PersistenceException e) {
            throw new IllegalStateException("Could not save the platform context value " + blob.getId(), e);
        }
    }

    private void removeBlob(String id) {
        try {
            KdpsContextBlobEntity blob = viewContext.getDataStore().find(KdpsContextBlobEntity.class, id);
            if (blob != null) {
                viewContext.getDataStore().remove(blob);
            }
        } catch (PersistenceException e) {
            throw new IllegalStateException("Could not remove the platform context value " + id, e);
        }
    }

    /**
     * Whether the deploy steps that write to a context's platform (Ranger repositories, TagSync
     * sources, Atlas federation) run for it, from the stored context alone: always for the managed
     * cluster and for a context that cannot be read, otherwise unless the operator turned
     * {@code autoConfigureRemote} off. The rule the steps apply at run time to the resolved context,
     * without the live discovery of {@link #resolve}, so a submit can apply it up front.
     */
    public boolean writesToPlatform(String contextId) {
        if (contextId == null || contextId.isBlank() || DEFAULT_CONTEXT_ID.equals(contextId)
                || NO_CONTEXT_ID.equals(contextId)) {
            return true;
        }
        try {
            return writesToPlatform(repo.findById(contextId));
        } catch (Exception e) {
            LOG.warn("ContextService.writesToPlatform: could not read context '{}' ({})", contextId, e.toString());
            return true;
        }
    }

    /** {@link #writesToPlatform(String)} for a stored context; null stands for the managed default. */
    static boolean writesToPlatform(KdpsContextEntity entity) {
        if (entity == null || entity.getKind() == null || KIND_MANAGED.equals(entity.getKind())) return true;
        return !"false".equalsIgnoreCase(str(parseConfig(entity.getConfigJson()).get("autoConfigureRemote")));
    }

    /** Synthesize the virtual MANAGED default context (never persisted). */
    private KdpsContextEntity managedDefault(String clusterName) {
        KdpsContextEntity ctx = new KdpsContextEntity();
        ctx.setId(DEFAULT_CONTEXT_ID);
        ctx.setName("Ambari-managed cluster" + (clusterName != null && !clusterName.isBlank() ? " (" + clusterName + ")" : ""));
        ctx.setKind(KIND_MANAGED);
        ctx.setClusterName(clusterName);
        ctx.setDescription("The ODP cluster managed by this Ambari. Connection details and "
                + "credentials are resolved live from Ambari; Ranger operations are delegated to "
                + "the Ambari server (no admin password handled by KDPS).");
        return ctx;
    }

    /**
     * Create or update a context from a {@link ContextRequest}. The non-secret {@link
     * ContextRequest#config} map is serialized into the entity's {@code configJson}; each plaintext
     * secret in {@link ContextRequest#secrets} is encrypted into the instance settings shared by every
     * user of the view, and its key name recorded in {@code secretKeys}. Plaintext secrets are never
     * persisted nor returned. The persisted {@link KdpsContextEntity} carries only scalar columns (see that
     * class's persistence contract).
     */
    public KdpsContextEntity save(ContextRequest request) {
        Objects.requireNonNull(request, "context must not be null");
        if (DEFAULT_CONTEXT_ID.equals(request.id) || KIND_MANAGED.equals(request.kind)
                || NO_CONTEXT_ID.equals(request.id) || KIND_NONE.equals(request.kind)) {
            throw new IllegalArgumentException(
                    "The managed default and the no-context entries are virtual and cannot be created "
                    + "or edited; only EXTERNAL and REMOTE contexts are persisted.");
        }
        validate(request);

        KdpsContextEntity entity = new KdpsContextEntity();
        entity.setId(request.id);
        entity.setName(request.name);
        entity.setKind(request.kind);
        entity.setClusterName(request.clusterName);
        entity.setDescription(request.description);

        Map<String, Object> config = request.config != null ? new LinkedHashMap<>(request.config) : new LinkedHashMap<>();
        // Defence in depth: a secret typed into `config` (the wizard sends secrets separately, an API
        // caller may not) must never be persisted in clear nor echoed by GET. Move every schema-secret
        // key out of config into the encrypted secrets.
        Map<String, String> secrets = request.secrets != null ? new LinkedHashMap<>(request.secrets) : new LinkedHashMap<>();
        for (org.apache.ambari.view.k8s.model.ContextCapabilitySchema cap : new ContextSchemaService().loadSchema()) {
            for (org.apache.ambari.view.k8s.model.ContextCapabilitySchema.ContextFieldDef f : cap.fields) {
                String key = f.storageKey();
                if (f.secret && config.containsKey(key)) {
                    Object v = config.remove(key);
                    if (v != null && !String.valueOf(v).isBlank() && !secrets.containsKey(key)) {
                        secrets.put(key, String.valueOf(v));
                    }
                }
            }
        }
        // The KDC administrator password goes to Ambari's credential store with the KDC it is for, never to the view's
        // settings (ContextKdcAccount).
        String kdcPassword = secrets.remove(ContextKdcAccount.PASSWORD_KEY);
        // On a REMOTE context the only realm an operator could enter was the Polaris one, so a bare
        // "realm" from an older client is that realm, kept under its own key from now on.
        if (KIND_REMOTE.equals(request.kind) && config.containsKey(LEGACY_REALM_KEY)
                && isBlank(str(config.get(POLARIS_REALM_KEY)))) {
            config.put(POLARIS_REALM_KEY, config.remove(LEGACY_REALM_KEY));
        }
        config.put(SEPARATE_REALMS_KEY, Boolean.TRUE);
        // The pasted files are kept apart, in parts; everything is checked before anything is written.
        Map<String, String> largeTexts = new LinkedHashMap<>();
        for (Map.Entry<String, String> field : largeTextLabels().entrySet()) {
            String text = str(config.remove(field.getKey()));
            if (isBlank(text)) {
                continue;
            }
            if (text.length() > MAX_LARGE_TEXT_LENGTH) {
                throw new IllegalArgumentException("The field '" + field.getValue() + "' is too long to be saved ("
                        + text.length() + " characters, at most " + MAX_LARGE_TEXT_LENGTH + ").");
            }
            largeTexts.put(field.getKey(), text);
        }
        // Ambari stores String columns up to 3000 chars; guard with a clear error naming the
        // longest fields rather than letting the persistence layer throw an opaque one.
        String configJson = GSON.toJson(config);
        if (configJson.length() > MAX_CONFIG_JSON_LENGTH) {
            throw new IllegalArgumentException("The context configuration is too large to be saved ("
                    + configJson.length() + " characters, at most " + MAX_CONFIG_JSON_LENGTH + "). Longest fields: "
                    + longestFields(config) + ".");
        }
        entity.setConfigJson(configJson);

        for (Map.Entry<String, String> e : secrets.entrySet()) {
            InstanceSettings.checkSecretLength("value of '" + e.getKey() + "'", e.getValue());
        }

        // Encrypt + store provided secrets; track key names. Merge with existing keys so a
        // partial update (only some secrets re-entered) does not drop previously stored ones.
        KdpsContextEntity prior = repo.findById(request.id);
        List<String> keys = new ArrayList<>();
        if (prior != null && prior.getSecretKeys() != null && !prior.getSecretKeys().isBlank()) {
            for (String k : prior.getSecretKeys().split(",")) {
                if (!k.isBlank()) keys.add(k.trim());
            }
        }
                if (!secrets.isEmpty()) {
            for (Map.Entry<String, String> e : secrets.entrySet()) {
                String name = e.getKey();
                String plain = e.getValue();
                if (name == null || name.isBlank() || plain == null || plain.isBlank()) {
                    continue;
                }
                settings.putSecret(SECRET_PREFIX + request.id + "." + name, plain);
                if (!keys.contains(name)) {
                    keys.add(name);
                }
            }
        }
        // Checked and stored before the context is written: a refused KDC account leaves the context as it was.
        // Only a context that names a KDC, or held an account it no longer names, touches the credential store.
        boolean hadKdcAccount = keys.contains(ContextKdcAccount.PASSWORD_KEY);
        boolean namesKdc = ContextKdcAccount.namesKdc(config);
        // The FreeIPA CA certificate is a pasted file, kept apart from the config: the KDC record needs it too.
        Map<String, Object> kdcConfig = config;
        if (largeTexts.get(ContextKdcAccount.CA_CERT_KEY) != null) {
            kdcConfig = new LinkedHashMap<>(config);
            kdcConfig.put(ContextKdcAccount.CA_CERT_KEY, largeTexts.get(ContextKdcAccount.CA_CERT_KEY));
        }
        boolean holdsKdcAccount = (namesKdc || hadKdcAccount) && kdcAccount().apply(request.id, kdcConfig, kdcPassword);
        keys.remove(ContextKdcAccount.PASSWORD_KEY);
        if (holdsKdcAccount) {
            // Shown as a saved password; the value is in Ambari's credential store only.
            keys.add(ContextKdcAccount.PASSWORD_KEY);
        }
        entity.setSecretKeys(String.join(",", keys));

        String now = Instant.now().toString();
        entity.setCreatedAt(prior != null && prior.getCreatedAt() != null ? prior.getCreatedAt() : now);
        entity.setUpdatedAt(now);
        for (String key : largeTextLabels().keySet()) {
            // A field left empty removes the file saved before, as it does for every other field.
            writeLargeText(request.id, key, largeTexts.get(key));
        }
        KdpsContextEntity saved = repo.upsert(entity);
        saved = withLargeTexts(saved);
        // Deterministic security-profile derivation: (re)derive this context's OIDC profile now — on
        // create/update only, never lazily — so the Step-1 picker is stable and reproducible. EXTERNAL/
        // REMOTE resolve without a local Ambari (REMOTE builds its own remote client).
        reconcileDerivedOidcProfile(saved.getId(), null, null);
        return saved;
    }

    public void delete(String id) {
        if (DEFAULT_CONTEXT_ID.equals(id)) {
            throw new IllegalStateException("The default (managed) context cannot be deleted.");
        }
        KdpsContextEntity entity = repo.findById(id);
        if (entity != null && entity.getSecretKeys() != null
                && List.of(entity.getSecretKeys().split(",")).contains(ContextKdcAccount.PASSWORD_KEY)) {
            kdcAccount().remove(id);
        }
        if (entity != null && entity.getSecretKeys() != null) {
            for (String name : entity.getSecretKeys().split(",")) {
                if (!name.isBlank()) {
                    settings.remove(SECRET_PREFIX + id + "." + name.trim());
                }
            }
        }
        repo.deleteById(id);
        for (String key : largeTextLabels().keySet()) {
            try {
                writeLargeText(id, key, null);
            } catch (RuntimeException e) {
                LOG.warn("ContextService.delete: could not remove '{}' of context {}: {}", key, id, e.toString());
            }
        }
        pruneDerivedOidcProfile(id);
    }

    /** The three longest values of a context config, by key and length, for the message refusing it. */
    private static String longestFields(Map<String, Object> config) {
        List<Map.Entry<String, Integer>> sizes = new ArrayList<>();
        for (Map.Entry<String, Object> e : config.entrySet()) {
            sizes.add(Map.entry(e.getKey(), GSON.toJson(e.getValue()).length()));
        }
        sizes.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Integer> e : sizes.subList(0, Math.min(3, sizes.size()))) {
            out.add(e.getKey() + " (" + e.getValue() + " characters)");
        }
        return String.join(", ", out);
    }

    // ----- Derived OIDC security profiles (one per OIDC-bearing context, deterministic on CRUD) -----

    /** Name of the OIDC profile earlier versions created for the local cluster, before the per-context derivation. */
    static final String LEGACY_OIDC_PROFILE = "keycloak";
    /** Instance setting recording that the legacy OIDC profile was looked at once; it is never looked at again. */
    static final String LEGACY_OIDC_PROFILE_CHECKED_KEY = "securityProfiles.legacyOidcProfileChecked";

    private static String derivedOidcProfileKey(String contextId) { return "ctx-oidc-" + contextId; }

    /**
     * (Re)derive the OIDC security profile for a persisted context — invoked on create/update, and by every read of
     * the security profiles for the virtual default context. A profile keyed {@code ctx-oidc-<id>} and named after
     * the context is upserted when the context carries OIDC (an issuer) + client-registration admin creds + a
     * compatible backend (for REMOTE, Ambari &gt;= 2.8.2.0 with OIDC enabled); otherwise any previously-derived
     * profile for this context is pruned, unless releases deploy with it. When some of the context's OIDC settings
     * could not be read, nothing is written nor pruned. Only that one row is ever written, and only when it changes:
     * every other profile is the operator's, and so is the directory for groups of the derived one, which is kept.
     * Best-effort — never fails the context save.
     */
    public void reconcileDerivedOidcProfile(String contextId, AmbariActionClient ambari, String cluster) {
        try {
            reconcileDerivedOidcProfile(contextId, resolve(contextId, ambari, cluster));
        } catch (Exception e) {
            LOG.warn("reconcileDerivedOidcProfile: could not derive OIDC profile for context {}: {}", contextId, e.toString());
        }
    }

    /**
     * {@link #reconcileDerivedOidcProfile(String, AmbariActionClient, String)} for a context already resolved.
     *
     * @param rc the resolved context; {@code null} when it could not be resolved, which leaves its profile as it is
     * @throws IllegalStateException when the stored profiles cannot be read; nothing is written then
     */
    void reconcileDerivedOidcProfile(String contextId, ResolvedContext rc) {
        SecurityProfileService sps = new SecurityProfileService(viewContext);
        String key = derivedOidcProfileKey(contextId);
        boolean defaultContext = DEFAULT_CONTEXT_ID.equals(contextId);
        // A profile is derivable when the context exposes OIDC (an issuer) on a compatible backend
        // AND KDPS can register clients for it — either via the context's own admin creds
        // (EXTERNAL/REMOTE) or, for the default local context, via the local Ambari oidc-env.
        boolean canRegister = rc != null && (rc.hasContextOidcAdminCreds() || defaultContext);
        boolean derive = rc != null && rc.hasOidc() && oidcVersionSupported(rc) && canRegister;
        synchronized (sps.writeLock()) {
            if (!derive) {
                if (sps.readStored(key) == null) {
                    return;
                }
                if (!oidcSettingsRead(rc)) {
                    // Not knowing is not "off": the profile stays until a read succeeds, which derives it again or
                    // prunes it.
                    LOG.info("Kept derived OIDC security profile '{}': the OIDC settings of context '{}' could not be"
                            + " read", key, contextId);
                    return;
                }
                pruneUnlessUsed(sps, key, "context '" + contextId + "' no longer exposes usable OIDC");
                return;
            }
            if (!oidcSettingsRead(rc)) {
                // The issuer was read but another OIDC setting was not: a profile built now would silently drop,
                // say, the TLS or principal-domain setting releases deploy with. Nothing is written until a read
                // gets them all, the legacy profile included.
                LOG.info("Left derived OIDC security profile '{}' as it is: some OIDC settings of context '{}' could"
                        + " not be read ({})", key, contextId, rc.getUnreadFields());
                return;
            }
            SecurityProfileService.StoredProfile own = sps.readStored(key);
            SecurityConfigDTO derived = buildOidcProfileFromContext(rc);
            // The directory for groups is the operator's, not the context's: it is kept, its bind password with it (a
            // part sent without the password keeps the stored one).
            if (own != null && own.profile() != null) {
                derived.groupDirectory = own.profile().groupDirectory;
            }
            // The default flag is the operator's choice: it is only set while no profile carries it.
            boolean markDefault = (own != null && own.isDefault()) || !sps.anyMarkedDefault();
            if (own == null || own.isDefault() != markDefault || !sps.sameContent(own, derived)) {
                sps.writeProfile(key, derived, markDefault);
                LOG.info("Derived OIDC security profile '{}' (source=internal) from context '{}' (issuer={})",
                        key, rc.getName(), rc.getOidcIssuerUrl());
            }
            if (defaultContext) {
                retireLegacyOidcProfile(sps, key, derived, rc.getOidcIssuerUrl());
            }
        }
    }

    /**
     * Whether a context's OIDC settings were read, so that finding none means OIDC is off: not when the context could
     * not be resolved, when a REMOTE context's Ambari did not answer (it then reports no version), or when a call
     * reading one of its OIDC settings failed.
     */
    static boolean oidcSettingsRead(ResolvedContext rc) {
        if (rc == null) return false;
        if (KIND_REMOTE.equals(rc.getKind()) && isBlank(rc.getAmbariVersion())) return false;
        return rc.getUnreadFields() == null || rc.getUnreadFields().stream().noneMatch(f -> f.startsWith("oidc."));
    }

    /**
     * Removes a derived profile unless releases deploy with it: like any profile, it is never removed from under
     * them, since their next deploy would be refused for asking for a profile that does not exist. Callers hold the
     * profiles' write lock.
     *
     * @param reason why the profile is no longer derived, for the log
     */
    private void pruneUnlessUsed(SecurityProfileService sps, String key, String reason) {
        List<String> users = new ReleaseMetadataService(viewContext).findReleasesUsingProfile(key);
        if (!users.isEmpty()) {
            LOG.warn("Kept derived OIDC security profile '{}' although {}: releases {} deploy with it", key, reason,
                    users);
            return;
        }
        if (sps.removeStored(key)) {
            LOG.info("Pruned derived OIDC security profile '{}' — {}", key, reason);
        }
    }

    /**
     * Removes the OIDC profile earlier versions created for the local cluster ({@value #LEGACY_OIDC_PROFILE}), now
     * replaced by the derived {@code ctx-oidc-default}, once: only when it still is exactly what those versions
     * created for the same issuer, and no release uses it. A profile of that name the operator wrote or changed,
     * or that a release deploys with, is theirs and stays. When earlier versions already removed it, the releases
     * still recorded with it move to the derived profile. Callers hold the profiles' write lock.
     */
    private void retireLegacyOidcProfile(SecurityProfileService sps, String derivedKey, SecurityConfigDTO derived,
                                         String issuerUrl) {
        if ("true".equals(settings.get(LEGACY_OIDC_PROFILE_CHECKED_KEY))) {
            return;
        }
        SecurityProfileService.StoredProfile legacy = sps.readStored(LEGACY_OIDC_PROFILE);
        if (legacy == null) {
            // Earlier versions replaced it by the derived profile without updating the releases deployed with it,
            // whose next deploy would now be refused for asking for a profile that does not exist.
            List<String> moved = new ReleaseMetadataService(viewContext)
                    .reassignSecurityProfile(LEGACY_OIDC_PROFILE, derivedKey);
            if (!moved.isEmpty()) {
                LOG.info("Releases {} now use the security profile '{}': they were deployed with '{}', which earlier"
                        + " versions replaced by it", moved, derivedKey, LEGACY_OIDC_PROFILE);
            }
        } else {
            List<String> users = new ReleaseMetadataService(viewContext).findReleasesUsingProfile(LEGACY_OIDC_PROFILE);
            // Its row never holds its secrets: one stored apart makes it a profile the operator completed.
            if (!isLegacyBootstrapProfile(legacy.profile(), issuerUrl) || sps.hasStoredSecrets(LEGACY_OIDC_PROFILE)) {
                LOG.info("Kept security profile '{}': it is not the profile earlier versions created automatically",
                        LEGACY_OIDC_PROFILE);
            } else if (!users.isEmpty()) {
                LOG.info("Kept security profile '{}' that earlier versions created automatically: releases {} use it",
                        LEGACY_OIDC_PROFILE, users);
            } else {
                if (legacy.isDefault()) {
                    sps.writeProfile(derivedKey, derived, true);
                }
                sps.removeStored(LEGACY_OIDC_PROFILE);
                LOG.info("Migrated legacy auto OIDC profile '{}' -> '{}'", LEGACY_OIDC_PROFILE, derivedKey);
            }
        }
        settings.put(LEGACY_OIDC_PROFILE_CHECKED_KEY, "true");
    }

    /**
     * Whether a profile is exactly the OIDC profile earlier versions created for the local cluster: the source,
     * scopes and claims they set, the given issuer, optionally the principal domain, and nothing else.
     */
    static boolean isLegacyBootstrapProfile(SecurityConfigDTO cfg, String issuerUrl) {
        if (cfg == null || cfg.oidc == null || !"oidc".equals(cfg.mode)) return false;
        OidcConfig o = cfg.oidc;
        if (!"internal".equals(o.source) || !"openid email profile".equals(o.scopes)
                || !"preferred_username".equals(o.userClaim) || !"groups".equals(o.groupsClaim)) {
            return false;
        }
        if (isBlank(o.issuerUrl) || isBlank(issuerUrl)
                || !o.issuerUrl.trim().replaceAll("/+$", "").equals(issuerUrl.trim().replaceAll("/+$", ""))) {
            return false;
        }
        // Whatever else the profile holds must be empty: the Global Security page saves empty sections and unset
        // switches along with a profile, which change nothing.
        ObjectNode rest = PROFILE_MAPPER.valueToTree(cfg);
        rest.remove("mode");
        ObjectNode oidc = (ObjectNode) rest.get("oidc");
        for (String field : List.of("source", "issuerUrl", "scopes", "userClaim", "groupsClaim", "principalDomain")) {
            oidc.remove(field);
        }
        return isEmptyNode(rest);
    }

    /** A JSON value that sets nothing: null, blank text, false, or a container of such values only. */
    private static boolean isEmptyNode(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return true;
        if (node.isTextual()) return node.asText().isBlank();
        if (node.isBoolean()) return !node.asBoolean();
        if (node.isContainerNode()) {
            for (JsonNode child : node) {
                if (!isEmptyNode(child)) return false;
            }
            return true;
        }
        return false;
    }

    private void pruneDerivedOidcProfile(String contextId) {
        try {
            SecurityProfileService sps = new SecurityProfileService(viewContext);
            synchronized (sps.writeLock()) {
                String key = derivedOidcProfileKey(contextId);
                if (sps.readStored(key) != null) {
                    pruneUnlessUsed(sps, key, "context '" + contextId + "' was deleted");
                }
            }
        } catch (Exception e) {
            LOG.warn("pruneDerivedOidcProfile: {}", e.toString());
        }
    }

    private SecurityConfigDTO buildOidcProfileFromContext(ResolvedContext rc) {
        SecurityConfigDTO cfg = new SecurityConfigDTO();
        cfg.mode = "oidc";
        cfg.derivedFromContext = rc.getId();
        // Human title for the Step-1 picker: the context's own title + the auth type it carries, e.g.
        // "Ambari-managed cluster (OIDC)" or "CDP prod (OIDC)". The map key stays the stable
        // ctx-oidc-<id> identifier; operators see this title, not the key.
        String ctxTitle = (rc.getName() != null && !rc.getName().isBlank()) ? rc.getName() : rc.getId();
        cfg.displayName = ctxTitle + " (OIDC)";
        OidcConfig o = new OidcConfig();
        o.source = "internal"; // context carries admin creds → KDPS registers each service's client itself
        o.issuerUrl = rc.getOidcIssuerUrl();
        o.scopes = "openid email profile";
        o.userClaim = "preferred_username";
        o.groupsClaim = "groups";
        if (rc.getOidcPrincipalDomain() != null && !rc.getOidcPrincipalDomain().isBlank()) {
            o.principalDomain = rc.getOidcPrincipalDomain().trim();
        }
        if ("false".equalsIgnoreCase(rc.getOidcVerifyTls())) o.skipTlsVerify = Boolean.TRUE;
        cfg.oidc = o;
        return cfg;
    }

    /** REMOTE contexts require Ambari &gt;= 2.8.2.0 for OIDC; EXTERNAL (non-Ambari) has no version gate. */
    private boolean oidcVersionSupported(ResolvedContext rc) {
        if (!KIND_REMOTE.equals(rc.getKind())) return true;
        String v = rc.getAmbariVersion();
        if (v == null || v.isBlank()) {
            LOG.info("OIDC derive: remote context '{}' reported no Ambari version — treating as incompatible (need >= 2.8.2.0)", rc.getId());
            return false;
        }
        boolean ok = compareDottedVersions(v, "2.8.2.0") >= 0;
        if (!ok) LOG.info("OIDC derive: remote Ambari {} < 2.8.2.0 — no OIDC profile derived for context '{}'", v, rc.getId());
        return ok;
    }

    /** Numeric dotted-version compare; strips any trailing build suffix (e.g. "2.8.2.0.1-315"). */
    private static int compareDottedVersions(String a, String b) {
        String[] pa = a.replaceAll("[^0-9.].*$", "").split("\\.");
        String[] pb = b.split("\\.");
        int n = Math.max(pa.length, pb.length);
        for (int i = 0; i < n; i++) {
            int x = i < pa.length && !pa[i].isBlank() ? Integer.parseInt(pa[i]) : 0;
            int y = i < pb.length && !pb[i].isBlank() ? Integer.parseInt(pb[i]) : 0;
            if (x != y) return Integer.compare(x, y);
        }
        return 0;
    }

    private void validate(ContextRequest req) {
        if (req.id == null || req.id.isBlank()) {
            throw new IllegalArgumentException("id is required");
        }
        if (req.name == null || req.name.isBlank()) {
            throw new IllegalArgumentException("name is required");
        }
        if (req.kind == null || req.kind.isBlank()) {
            req.kind = KIND_EXTERNAL;
        }
        if (!KIND_EXTERNAL.equals(req.kind) && !KIND_REMOTE.equals(req.kind) && !KIND_CDP.equals(req.kind)) {
            // MANAGED is virtual (rejected earlier); only EXTERNAL/REMOTE/CDP are persistable.
            throw new IllegalArgumentException("kind must be EXTERNAL, REMOTE or CDP");
        }
        if (KIND_REMOTE.equals(req.kind)) {
            Map<String, Object> cfg = req.config != null ? req.config : new LinkedHashMap<>();
            if (isBlank(str(cfg.get("remoteAmbariUrl")))) {
                throw new IllegalArgumentException("REMOTE context requires remoteAmbariUrl");
            }
            if (req.clusterName == null || req.clusterName.isBlank()) {
                throw new IllegalArgumentException("REMOTE context requires clusterName (the remote cluster)");
            }
        }
        if (KIND_CDP.equals(req.kind)) {
            Map<String, Object> cfg = req.config != null ? req.config : new LinkedHashMap<>();
            if (isBlank(str(cfg.get("cmUrl")))) {
                throw new IllegalArgumentException("CDP context requires cmUrl (the Cloudera Manager URL)");
            }
        }
    }

    /** Decrypt a stored secret for a context, or null if not present. */
    public String readSecret(String contextId, String name) {
        return settings.getSecret(SECRET_PREFIX + contextId + "." + name);
    }

    // ------------------------------------------------------------- resolution

    /**
     * Resolve a context id (blank/"default" → managed cluster) into a {@link ResolvedContext}.
     *
     * @param contextId   the requested context id, or null/blank for the managed default
     * @param ambari      an Ambari client (required to resolve a MANAGED context); may be null
     *                    for purely EXTERNAL resolution
     * @param clusterName the Ambari cluster name (for MANAGED resolution)
     */
    public ResolvedContext resolve(String contextId, AmbariActionClient ambari, String clusterName) {
        // Explicit "no platform context" (standalone service): resolve to an inert context so every
        // context-dependent step (Hive/Ranger/Kerberos/OIDC wiring) skips cleanly. First-class for
        // standalone Ambari deployments where no managed cluster exists.
        if (NO_CONTEXT_ID.equals(contextId)) {
            ResolvedContext none = new ResolvedContext();
            none.setId(NO_CONTEXT_ID);
            none.setName("No platform context (standalone service)");
            none.setKind(KIND_NONE);
            none.setRangerManaged(false);
            return none;
        }
        KdpsContextEntity entity = (contextId == null || contextId.isBlank())
                ? null
                : findWithConfig(contextId);

        // REMOTE behaves like MANAGED but discovers against a remote cluster's Ambari, reached
        // with stored credentials. We build a client pointed at that Ambari and run the same
        // managed-style resolution through it.
        boolean remote = entity != null && KIND_REMOTE.equals(entity.getKind());
        AmbariActionClient effectiveAmbari = ambari;
        String effectiveCluster = clusterName;
        if (remote) {
            effectiveAmbari = buildRemoteClient(entity);
            effectiveCluster = entity.getClusterName();
        }

        boolean cdp = entity != null && KIND_CDP.equals(entity.getKind());
        boolean discover = entity == null || KIND_MANAGED.equals(entity.getKind()) || remote;
        ResolvedContext rc;
        if (cdp) {
            // Cloudera-managed remote cluster: discover via the Cloudera Manager REST API.
            rc = resolveCdp(entity);
        } else if (discover) {
            rc = resolveManaged(entity, effectiveAmbari, effectiveCluster);
            if (remote) {
                rc.setKind(KIND_REMOTE);
                // Privileged operations cannot be delegated to a remote Ambari server, so the view
                // would perform Ranger ops itself rather than hand them to the (local) server.
                rc.setRangerManaged(false);
                rc.setRemoteAmbariUrl(str(parseConfig(entity.getConfigJson()).get("remoteAmbariUrl")));
                // The "ignore self-signed" choice made for the remote Ambari also covers its Ranger and Atlas.
                rc.setVerifySsl(verifiesCertificates(parseConfig(entity.getConfigJson())));
                // Operator opt-out of auto-configuring the remote cluster's Ranger/Atlas (writes only).
                rc.setAutoConfigureRemote(!"false".equalsIgnoreCase(
                        str(parseConfig(entity.getConfigJson()).get("autoConfigureRemote"))));
                // Discover remote-cluster info (Ambari version, running stack) for display, stamp the
                // last-contact time, and cache it into the context config so the list/detail can show
                // it without another live call. Best-effort: never fails resolution.
                if (effectiveAmbari != null) {
                    try {
                        Map<String, String> info = effectiveAmbari.getServerAndStackInfo(effectiveCluster);
                        // Only treat it as a successful contact when we actually got something back
                        // (ambariVersion is the no-cluster-needed signal that the remote answered).
                        if (info != null && info.get("ambariVersion") != null) {
                            rc.setAmbariVersion(info.get("ambariVersion"));
                            rc.setStackName(info.get("stackName"));
                            rc.setStackVersion(info.get("stackVersion"));
                            String now = Instant.now().toString();
                            rc.setLastContactAt(now);
                            persistRemoteInfo(entity.getId(), info, now);
                        }
                    } catch (Exception e) {
                        LOG.debug("ContextService.resolve: remote info fetch failed for {}: {}",
                                entity.getId(), e.toString());
                    }
                }
            }
        } else {
            rc = resolveExternal(entity);
        }
        // Schema-driven generic field view (what the UI renders) on top of the typed accessors.
        populateResolvedFields(rc, entity, effectiveAmbari, effectiveCluster, discover);
        noteSharedRealm(rc, entity);
        alignRealmWithContextKrb5Conf(rc);
        markKerberosEnabled(rc, effectiveAmbari, effectiveCluster);
        // Whether KDPS issues the keytabs of the releases on this context itself: with the KDC account the context
        // holds. The wizard then asks for no keytab made elsewhere.
        if (holdsKdcAccount(entity)) {
            rc.getResolvedFields().put(KDC_ACCOUNT_FIELD, "true");
        }
        // The Ambari server itself, for a chart whose pods call its REST API (the built-in services never
        // do: the view calls Ambari for them).
        rc.getResolvedFields().putAll(ambariFields(rc.getKind(), rc.getClusterName(),
                KIND_MANAGED.equals(rc.getKind()) ? localAmbariApiBase() : null, rc.getRemoteAmbariUrl()));

        // Populate the typed OIDC admin-credential accessors used by the OIDC client-registration
        // step and by the derived-profile logic — for EXTERNAL (typed config + decrypted secret) and
        // REMOTE (remote oidc-env, via the remote client) contexts ONLY. The default local MANAGED
        // context deliberately leaves these null so registration keeps reading the local Ambari
        // oidc-env exactly as before (no regression). The non-secret fields are already in the
        // resolvedFields map (config for EXTERNAL, remote oidc-env for REMOTE); the admin client
        // secret is not (secrets are never mirrored into the map), so it is read explicitly.
        {
            Map<String, String> rf = rc.getResolvedFields();
            String issuer = rf.get("oidc.issuerUrl");
            // OIDC coordinates (issuer/realm/verifyTls/principalDomain) are populated for EVERY kind —
            // incl. the default local MANAGED context — so an OIDC security profile can be derived from
            // any context that exposes an issuer.
            if (issuer != null && !issuer.isBlank()) {
                rc.setOidcIssuerUrl(issuer);
                rc.setOidcRealm(rf.get("oidc.realm"));
                rc.setOidcVerifyTls(rf.get("oidc.verifyTls"));
                rc.setOidcPrincipalDomain(rf.get("oidc.principalDomain"));
            }
            // Admin (client-registration) creds are populated for the operator-supplied context kinds
            // EXTERNAL/REMOTE/CDP — Cloudera Manager does not manage Keycloak, so a CDP context supplies
            // its OIDC admin creds by hand exactly like an EXTERNAL one. The default local MANAGED context
            // deliberately leaves these null so the OIDC registration step keeps reading the local Ambari
            // oidc-env (with credential-store alias resolution) unchanged.
            if (KIND_EXTERNAL.equals(rc.getKind()) || KIND_REMOTE.equals(rc.getKind())
                    || KIND_CDP.equals(rc.getKind())) {
                rc.setOidcAdminRealm(defaultStr(rf.get("oidc.adminRealm"), "master"));
                rc.setOidcAdminClientId(rf.get("oidc.adminClientId"));
                if (issuer != null && !issuer.isBlank()) {
                    // Keycloak realm issuer is <adminBase>/realms/<realm>; strip to get the admin base URL.
                    rc.setOidcAdminUrl(issuer.replaceAll("/realms/.*$", ""));
                }
                // Admin client secret: prefer an operator-typed context secret; for REMOTE fall back to
                // the remote oidc-env value (may be a credential-store alias the view cannot dereference
                // — the operator then supplies it on the context instead).
                String secret = (entity != null) ? readSecret(entity.getId(), "adminClientSecret") : null;
                if ((secret == null || secret.isBlank()) && KIND_REMOTE.equals(rc.getKind())
                        && effectiveAmbari != null && effectiveCluster != null) {
                    try {
                        secret = effectiveAmbari.getDesiredConfigProperty(effectiveCluster, "oidc-env", "oidc_admin_client_secret");
                    } catch (Exception e) {
                        rc.getUnreadFields().add("oidc.adminClientSecret");
                    }
                }
                if (secret != null && !secret.isBlank()) rc.setOidcAdminClientSecret(secret);
            }
        }
        markOidcClientRegistration(rc, effectiveAmbari, effectiveCluster);
        return rc;
    }

    /**
     * Sets {@code oidc.clientRegistration} to "true" when a deploy on this context without a security profile
     * registers its OIDC client, so users sign in through single sign-on; absent otherwise, since the wizard reads
     * any non-blank {@code oidc.*} field as the context providing OIDC. The same rule as the deploy
     * (CommandService.hasConfiguredOidcProvider): the context carries the Keycloak administrator credentials, or it
     * is the default one and the cluster's oidc-env names a Keycloak administration URL. An issuer alone (Ambari's
     * own SSO, say) registers nothing, so the wizard must not take it for sign-in.
     */
    private void markOidcClientRegistration(ResolvedContext rc, AmbariActionClient ambari, String cluster) {
        Map<String, String> rf = rc.getResolvedFields();
        if (rf == null) return;
        boolean registers = rc.hasContextOidcAdminCreds();
        if (!registers && DEFAULT_CONTEXT_ID.equals(rc.getId()) && ambari != null
                && cluster != null && !cluster.isBlank()) {
            try {
                String adminUrl = ambari.getDesiredConfigProperty(cluster, "oidc-env", "oidc_admin_url");
                registers = adminUrl != null && !adminUrl.isBlank();
            } catch (Exception e) {
                LOG.debug("ContextService: oidc-env not readable on cluster {}: {}", cluster, e.toString());
            }
        }
        if (registers) rf.put("oidc.clientRegistration", "true");
    }

    /**
     * Build an {@link AmbariActionClient} pointed at a REMOTE context's Ambari, authenticated with
     * the stored credentials. Returns {@code null} when the context is missing the URL, username,
     * or password, or on any error — resolution then degrades to a skeleton (no capabilities)
     * rather than failing. The password is read from the encrypted secret store only to build the
     * request's Basic header; it is never logged nor placed on the {@link ResolvedContext}.
     */
    AmbariActionClient buildRemoteClient(KdpsContextEntity entity) {
        try {
            Map<String, Object> cfg = parseConfig(entity.getConfigJson());
            String url = str(cfg.get("remoteAmbariUrl"));
            String user = str(cfg.get("remoteUsername"));
            String pass = readSecret(entity.getId(), "remotePassword");
            if (isBlank(url) || isBlank(user) || isBlank(pass)) {
                LOG.warn("ContextService: REMOTE context {} is missing remote Ambari url/username/password; "
                        + "cannot connect", entity.getId());
                return null;
            }
            // verifySsl defaults to true; a context that opted into "ignore self-signed" stores false.
            return buildClient(url, user, pass, entity.getClusterName(), verifiesCertificates(cfg));
        } catch (Exception e) {
            LOG.warn("ContextService: failed to build remote Ambari client for {}: {}",
                    entity.getId(), e.toString());
            return null;
        }
    }

    /**
     * Build an {@link AmbariActionClient} for a remote Ambari from raw connection details (used by
     * both {@link #buildRemoteClient} and {@link #probeRemote}). Normalises the URL to end in
     * {@code /api/v1}, sets a Basic auth header, and toggles TLS verification per {@code verifySsl}.
     */
    private AmbariActionClient buildClient(String url, String user, String pass, String clusterName, boolean verifySsl) {
        String base = url.trim().replaceAll("/+$", "");
        String apiBase = base.endsWith("/api/v1") ? base : base + "/api/v1";
        String basic = "Basic " + Base64.getEncoder().encodeToString(
                (user + ":" + pass).getBytes(java.nio.charset.StandardCharsets.UTF_8));
        AmbariActionClient client = (clusterName != null && !clusterName.isBlank())
                ? new AmbariActionClient(viewContext, apiBase, clusterName,
                        java.util.Collections.singletonMap("Authorization", basic))
                : new AmbariActionClient(viewContext, apiBase,
                        java.util.Collections.singletonMap("Authorization", basic));
        return client.verifySsl(verifySsl);
    }

    /**
     * Live "test connection &amp; discover" for a remote Ambari, used by the Contexts UI before a
     * REMOTE context is saved. Connects with the given credentials (honouring {@code verifySsl}),
     * lists the clusters the remote Ambari manages, and reads the Ambari server version. The result
     * doubles as the connection test: {@code ok=false} with a human error message on any failure.
     * Never persists anything and never echoes the password.
     */
    public Map<String, Object> probeRemote(String url, String user, String pass, boolean verifySsl) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (isBlank(url) || isBlank(user) || isBlank(pass)) {
            out.put("ok", false);
            out.put("error", "remoteAmbariUrl, remoteUsername and remotePassword are required");
            return out;
        }
        try {
            AmbariActionClient client = buildClient(url, user, pass, null, verifySsl);
            List<String> clusters = client.listClusters();
            Map<String, String> info = client.getServerAndStackInfo(null); // ambari version (no cluster yet)
            out.put("ok", true);
            out.put("clusters", clusters != null ? clusters : new ArrayList<>());
            if (info.get("ambariVersion") != null) out.put("ambariVersion", info.get("ambariVersion"));
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", humanizeConnError(e));
            LOG.info("ContextService.probeRemote failed for {}: {}", url, e.toString());
        }
        return out;
    }

    /**
     * Live "test connection &amp; list clusters" for a Cloudera Manager, used by the Contexts UI before
     * a CDP context is saved (analogue of {@link #probeRemote}). Returns {@code {ok, clusters[],
     * cmVersion, apiVersion}} or {@code {ok:false, error}}. The password authenticates only this
     * probe — never persisted nor echoed.
     */
    public Map<String, Object> probeCdp(String url, String user, String pass, boolean verifySsl) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (isBlank(url) || isBlank(user) || isBlank(pass)) {
            out.put("ok", false);
            out.put("error", "cmUrl, cmUsername and cmPassword are required");
            return out;
        }
        try {
            Map<String, Object> probe = new org.apache.ambari.view.k8s.utils.CmActionClient(url, user, pass,
                    TlsPolicy.forContext(viewContext, verifySsl, null, "Cloudera Manager at " + url)).probe();
            if (!Boolean.TRUE.equals(probe.get("ok"))) {
                out.put("ok", false);
                out.put("error", humanizeConnError(new IllegalStateException(String.valueOf(probe.get("error")))));
                return out;
            }
            out.putAll(probe);
        } catch (Exception e) {
            out.put("ok", false);
            out.put("error", humanizeConnError(e));
            LOG.info("ContextService.probeCdp failed for {}: {}", url, e.toString());
        }
        return out;
    }

    /** Map a connection exception to a short, operator-friendly hint. */
    private static String humanizeConnError(Exception e) {
        String msg = String.valueOf(e.getMessage());
        if (msg.contains("401") || msg.contains("403")) {
            return "Authentication failed — check the username and password.";
        }
        if (e instanceof javax.net.ssl.SSLException || msg.contains("PKIX") || msg.contains("certificate")
                || msg.contains("SSL") || msg.contains("unable to find valid certification path")) {
            return "TLS error reaching the Ambari URL — for a self-signed certificate, enable \"Ignore SSL\".";
        }
        if (e instanceof java.net.UnknownHostException || msg.contains("UnknownHost")) {
            return "Host not found — check the Ambari URL.";
        }
        if (e instanceof java.net.ConnectException || msg.contains("Connection refused")
                || e instanceof java.net.http.HttpConnectTimeoutException || msg.contains("timed out")) {
            return "Cannot reach the Ambari URL (connection refused or timed out) — check host/port and network.";
        }
        return "Could not connect to the remote Ambari: " + msg;
    }

    /**
     * Fill {@link ResolvedContext#getResolvedFields()} for every non-secret schema field:
     * MANAGED → run each field's {@code managedResolver} live; EXTERNAL → read stored config.
     * Records which secret fields have a value in {@link ResolvedContext#getSecretFieldsSet()}.
     */
    private void populateResolvedFields(ResolvedContext rc, KdpsContextEntity entity,
                                        AmbariActionClient ambari, String clusterName, boolean managed) {
        Map<String, Object> config = (entity != null) ? parseConfig(entity.getConfigJson()) : new LinkedHashMap<>();
        ManagedContextResolver resolver = managed
                ? new ManagedContextResolver(ambari, rc.getClusterName() != null ? rc.getClusterName() : clusterName)
                : null;
        List<org.apache.ambari.view.k8s.model.ContextCapabilitySchema> schema =
                new ContextSchemaService().loadSchema();
        for (org.apache.ambari.view.k8s.model.ContextCapabilitySchema cap : schema) {
            for (org.apache.ambari.view.k8s.model.ContextCapabilitySchema.ContextFieldDef f : cap.fields) {
                String key = cap.capability + "." + f.name;
                if (f.secret) {
                    boolean set = !managed && entity != null && entity.getSecretKeys() != null
                            && java.util.Arrays.asList(entity.getSecretKeys().split(",")).contains(f.storageKey());
                    if (set) rc.getSecretFieldsSet().add(key);
                    // A secret never travels on a resolved context: this object is serialised
                    // straight to the browser. That is right, but it means a secret field's
                    // managedResolver never runs, and a step that expected the value gets nothing
                    // with no hint why — which cost an afternoon once already, for
                    // polaris.adminPassword. Whoever adds the next one is told here, and the step
                    // that needs it has to fetch it itself, on the server, where it is used.
                    if (managed && f.managedResolver != null && !f.managedResolver.isBlank()) {
                        LOG.warn("Context {}: '{}' is a secret, so its managedResolver '{}' is not run and the "
                                + "value is not resolved. A step that needs it must read it server-side itself, "
                                + "the way Polaris provisioning reads the administrator password from polaris-env.",
                                rc.getId(), key, f.managedResolver);
                    }
                    continue;
                }
                String value = null;
                if (managed) {
                    // An explicit operator-entered value in the context config OVERRIDES the live
                    // resolver, so an auto-resolved field (e.g. the Hive metastore service principal on a
                    // MANAGED/REMOTE context) can be overridden per context. Blank/absent → resolve live.
                    // Only for a field the operator can enter on this kind of context: a stray key must
                    // not replace a live value, such as the remote cluster's Kerberos realm.
                    String override = overridable(f, rc.getKind()) ? storedValue(config, rc.getKind(), f) : null;
                    if (override != null && !override.isBlank()) {
                        value = override;
                    } else if (f.managedResolver != null && resolver != null) {
                        value = resolver.resolve(f.managedResolver);
                        if (resolver.unread(f.managedResolver)) {
                            rc.getUnreadFields().add(key);
                        }
                    }
                } else {
                    value = storedValue(config, rc.getKind(), f);
                }
                if (value != null && !value.isBlank()) {
                    rc.getResolvedFields().put(key, value);
                }
            }
        }
    }

    /**
     * The value a context stores for a field, under the field's storage key. A REMOTE context saved by an
     * older version kept its Polaris realm under the bare {@code realm} key, the only realm it offered.
     */
    static String storedValue(Map<String, Object> config,
                              String kind,
                              org.apache.ambari.view.k8s.model.ContextCapabilitySchema.ContextFieldDef f) {
        String value = str(config.get(f.storageKey()));
        if (isBlank(value) && KIND_REMOTE.equals(kind) && POLARIS_REALM_KEY.equals(f.storageKey())) {
            value = str(config.get(LEGACY_REALM_KEY));
        }
        return value;
    }

    /**
     * Whether a stored value may replace the live value of a field on a context of this kind: when the
     * field's {@code appliesTo} names the kind. A field without {@code appliesTo} applies to every kind,
     * which keeps the Ranger administrator settings a REMOTE context may carry.
     */
    static boolean overridable(org.apache.ambari.view.k8s.model.ContextCapabilitySchema.ContextFieldDef f,
                               String kind) {
        if (f.appliesTo == null || f.appliesTo.isBlank()) return true;
        if (kind == null) return false;
        for (String k : f.appliesTo.split(",")) {
            if (k.trim().equalsIgnoreCase(kind)) return true;
        }
        return false;
    }

    /**
     * Adds {@link #SHARED_REALM_NOTICE} to an EXTERNAL or CDP context saved by an older version that kept one realm
     * for Kerberos, OIDC and Polaris while it also configures OIDC or Polaris: that realm is read as the Kerberos
     * realm, and the OIDC or Polaris realm it may have replaced is lost.
     */
    private static void noteSharedRealm(ResolvedContext rc, KdpsContextEntity entity) {
        if (entity == null || !(KIND_EXTERNAL.equals(entity.getKind()) || KIND_CDP.equals(entity.getKind()))) return;
        Map<String, Object> config = parseConfig(entity.getConfigJson());
        if (Boolean.parseBoolean(String.valueOf(config.get(SEPARATE_REALMS_KEY)))
                || isBlank(str(config.get(LEGACY_REALM_KEY)))) {
            return;
        }
        boolean oidcOrPolaris = false;
        for (String key : rc.getResolvedFields().keySet()) {
            oidcOrPolaris |= key.startsWith("oidc.") || key.startsWith("polaris.");
        }
        for (String key : rc.getSecretFieldsSet()) {
            oidcOrPolaris |= key.startsWith("oidc.") || key.startsWith("polaris.");
        }
        if (oidcOrPolaris) {
            rc.getNotices().add(SHARED_REALM_NOTICE);
        }
    }

    /** The local Ambari's REST API base ({@code scheme://host:port/api/v1}), or null when it cannot be told. */
    private String localAmbariApiBase() {
        try {
            return org.apache.ambari.view.k8s.utils.AmbariLoopbackUrlResolver.resolveApiBase(viewContext);
        } catch (RuntimeException e) {
            LOG.debug("ContextService: the local Ambari API address is not known: {}", e.toString());
            return null;
        }
    }

    /**
     * What a context says of its Ambari server, as resolved fields a service definition can read:
     * {@code ambari.clusterName} and {@code ambari.apiUrl} (the REST API base, ending in {@code /api/v1}).
     * A MANAGED context is the Ambari this view runs in; a REMOTE one the Ambari it was given. The other
     * kinds (EXTERNAL, CDP, none) have no Ambari: they get neither key, so a definition's Ambari part is
     * skipped or asked of the operator. No credential is ever among them.
     *
     * @param localApiBase    the local Ambari's API base, for a MANAGED context
     * @param remoteAmbariUrl the remote Ambari's address as the operator typed it, for a REMOTE context
     */
    static Map<String, String> ambariFields(String kind, String clusterName, String localApiBase, String remoteAmbariUrl) {
        Map<String, String> fields = new LinkedHashMap<>();
        String api;
        if (KIND_MANAGED.equals(kind)) {
            api = localApiBase;
        } else if (KIND_REMOTE.equals(kind)) {
            String base = isBlank(remoteAmbariUrl) ? "" : remoteAmbariUrl.trim().replaceAll("/+$", "");
            api = base.isEmpty() || base.endsWith("/api/v1") ? base : base + "/api/v1";
        } else {
            return fields;
        }
        if (!isBlank(clusterName)) fields.put("ambari.clusterName", clusterName.trim());
        // A loopback address (the local resolver's fallback when the host name is not known) reaches the pod
        // itself, not Ambari: it is left out, so the definition skips it or asks the operator.
        if (!isBlank(api) && !hasLoopbackHost(api.trim())) fields.put("ambari.apiUrl", api.trim());
        return fields;
    }

    /** Whether a URL names a loopback host (localhost, 127.0.0.0/8, ::1); false when it cannot be parsed. */
    static boolean hasLoopbackHost(String url) {
        String host;
        try {
            host = java.net.URI.create(url).getHost();
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (host == null) return false;
        host = host.toLowerCase(java.util.Locale.ROOT).replaceAll("^\\[|\\]$", "");
        return host.equals("localhost") || host.endsWith(".localhost") || host.startsWith("127.")
                || host.equals("::1") || host.equals("0:0:0:0:0:0:0:1");
    }

    private ResolvedContext resolveManaged(KdpsContextEntity entity, AmbariActionClient ambari,
                                           String clusterName) {
        ResolvedContext r = new ResolvedContext();
        r.setId(entity != null ? entity.getId() : DEFAULT_CONTEXT_ID);
        r.setName(entity != null ? entity.getName() : "Ambari-managed cluster");
        r.setKind(KIND_MANAGED);
        String cluster = (entity != null && entity.getClusterName() != null && !entity.getClusterName().isBlank())
                ? entity.getClusterName() : clusterName;
        r.setClusterName(cluster);
        r.setRangerManaged(true); // default: privileged Ranger ops delegated to the Ambari server

        // Operator-supplied Ranger admin credentials are optional even for a MANAGED context. When a
        // saved context carries rangerUrl + rangerAdminUsername + rangerAdminPassword, KDPS performs
        // Ranger repository/policy operations DIRECTLY over REST against that URL (rangerManaged=false)
        // instead of delegating to the Ambari server — this is what lets a managed/remote context
        // behave like an external one for privileged Ranger ops. The default managed context (no
        // entity/config) keeps delegating to Ambari, so existing deploys are unaffected.
        if (entity != null) {
            Map<String, Object> cfg = parseConfig(entity.getConfigJson());
            String cfgRangerUrl  = str(cfg.get("rangerUrl"));
            String cfgRangerUser = str(cfg.get("rangerAdminUsername"));
            String cfgRangerPass = readSecret(entity.getId(), "rangerAdminPassword");
            if (!isBlank(cfgRangerUrl))  r.setRangerUrl(cfgRangerUrl);
            if (!isBlank(cfgRangerUser)) r.setRangerAdminUsername(cfgRangerUser);
            if (!isBlank(cfgRangerPass)) r.setRangerAdminPassword(cfgRangerPass);
            if (!isBlank(cfgRangerUrl) && !isBlank(cfgRangerUser) && !isBlank(cfgRangerPass)) {
                r.setRangerManaged(false);
                LOG.info("ContextService.resolveManaged: Ranger admin credentials supplied on managed context '{}' — "
                        + "Ranger repository/policy ops will run directly over REST against {}", r.getId(), cfgRangerUrl);
            }
        }

        if (ambari == null || cluster == null) {
            LOG.warn("ContextService.resolveManaged: no Ambari client/cluster — returning skeleton managed context");
            return r;
        }
        try {
            List<String> atlasHosts = ambari.getComponentHosts(cluster, "ATLAS", "ATLAS_SERVER");
            boolean atlasManaged = atlasHosts != null && !atlasHosts.isEmpty();
            r.setAtlasManaged(atlasManaged);
            if (atlasManaged) {
                String httpsPort = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.server.https.port");
                String httpPort  = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.server.http.port");
                String tlsEnabled = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.enableTLS");
                boolean tls = "true".equalsIgnoreCase(tlsEnabled == null ? "" : tlsEnabled.trim());
                String port = tls
                        ? (isBlank(httpsPort) ? "21443" : httpsPort.trim())
                        : (isBlank(httpPort) ? "21000" : httpPort.trim());
                r.setAtlasUrl((tls ? "https://" : "http://") + atlasHosts.get(0) + ":" + port);

                String fileOn     = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authentication.method.file");
                String ldapOn     = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authentication.method.ldap");
                String kerberosOn = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authentication.method.kerberos");
                String authMode;
                if ("true".equalsIgnoreCase(trim(fileOn))) {
                    authMode = "basic";
                } else if ("true".equalsIgnoreCase(trim(ldapOn))) {
                    authMode = "ldap";
                } else if ("true".equalsIgnoreCase(trim(kerberosOn))) {
                    authMode = "kerberos";
                } else {
                    authMode = "none";
                }
                r.setAtlasAuthMode(authMode);
                r.setAtlasLdapAuth("true".equalsIgnoreCase(trim(ldapOn)));

                String authzImpl = ambari.getDesiredConfigProperty(cluster, "application-properties", "atlas.authorizer.impl");
                r.setAtlasAclMode(authzImpl != null && authzImpl.trim().toLowerCase().contains("ranger") ? "ranger" : "simple");
                r.setAtlasRangerServiceName(cluster + "_atlas");

                String realm = ambari.getDesiredConfigProperty(cluster, "kerberos-env", "realm");
                r.setKerberosRealm(realm);
            }
        } catch (Exception e) {
            LOG.warn("ContextService.resolveManaged: Atlas/Ranger discovery failed: {}", e.toString());
        }
        return r;
    }

    /**
     * Answers "is the target cluster Kerberized?" the same way for every context kind, as the resolved
     * field {@code kerberos.enabled}: the deploy uses it to decide whether the release needs its Kerberos
     * part (krb5.conf + keytab) without knowing the kind. MANAGED/REMOTE read the cluster's
     * {@code cluster-env/security_enabled}; CDP and EXTERNAL are Kerberized when a realm is known.
     */
    /**
     * The realm an operator types (or CM reports) has been seen in mixed case while the context's
     * krb5.conf declares it in the canonical spelling; Kerberos compares realms case-sensitively and the
     * pods kinit with that krb5.conf, so its spelling wins for {@code kerberos.realm}.
     */
    private static void alignRealmWithContextKrb5Conf(ResolvedContext rc) {
        Map<String, String> rf = rc.getResolvedFields();
        if (rf == null) return;
        String aligned = alignRealmWithKrb5Conf(rf.get("kerberos.realm"), rf.get("kerberos.krb5Conf"));
        if (aligned != null && !aligned.equals(rf.get("kerberos.realm"))) {
            rf.put("kerberos.realm", aligned);
        }
        if (aligned != null && rc.getKerberosRealm() != null && aligned.equalsIgnoreCase(rc.getKerberosRealm())) {
            rc.setKerberosRealm(aligned);
        }
    }

    private void markKerberosEnabled(ResolvedContext rc, AmbariActionClient ambari, String cluster) {
        Map<String, String> rf = rc.getResolvedFields();
        if (rf == null || rf.containsKey("kerberos.enabled")) return;
        try {
            boolean on;
            if (KIND_MANAGED.equals(rc.getKind()) || KIND_REMOTE.equals(rc.getKind())) {
                String se = ambari == null ? null
                        : ambari.getDesiredConfigProperty(cluster, "cluster-env", "security_enabled");
                on = "true".equalsIgnoreCase(se == null ? "" : se.trim());
            } else {
                String realm = rc.getKerberosRealm() != null && !rc.getKerberosRealm().isBlank()
                        ? rc.getKerberosRealm() : rf.get("kerberos.realm");
                on = realm != null && !realm.isBlank();
            }
            rf.put("kerberos.enabled", Boolean.toString(on));
        } catch (Exception e) {
            LOG.warn("ContextService: could not determine the Kerberos state of context {}: {}", rc.getId(), e.toString());
        }
    }

    private ResolvedContext resolveExternal(KdpsContextEntity entity) {
        ResolvedContext r = new ResolvedContext();
        r.setId(entity.getId());
        r.setName(entity.getName());
        r.setKind(KIND_EXTERNAL);
        r.setClusterName(entity.getClusterName());
        r.setAtlasManaged(false);
        r.setRangerManaged(false); // view performs Ranger REST itself with stored creds

        Map<String, Object> config = parseConfig(entity.getConfigJson());
        // Operator opt-out of KDPS auto-configuring the remote Ranger/Atlas (WRITE/push paths only).
        // Default true; only an explicit "false" disables. Property resolution (reads) is never gated.
        r.setAutoConfigureRemote(!"false".equalsIgnoreCase(str(config.get("autoConfigureRemote"))));
        // Certificates of Ranger and Atlas are verified unless the operator turned it off for this context.
        r.setVerifySsl(verifiesCertificates(config));
        r.setAtlasUrl(str(config.get("atlasUrl")));
        r.setAtlasAuthMode(defaultStr(str(config.get("atlasAuthMode")), "basic"));
        r.setAtlasAclMode(defaultStr(str(config.get("atlasAclMode")), "ranger"));
        r.setAtlasRangerServiceName(str(config.get("atlasRangerServiceName")));
        r.setRangerUrl(str(config.get("rangerUrl")));
        r.setRangerAdminUsername(defaultStr(str(config.get("rangerAdminUsername")), "admin"));
        r.setRangerAdminPassword(readSecret(entity.getId(), "rangerAdminPassword"));
                r.setAtlasFederationUser(str(config.get("federationUser")));
        r.setAtlasFederationPassword(readSecret(entity.getId(), "federationPassword"));
        // Mirror the typed endpoints into resolvedFields so the schema-driven UI (and the Trino tag
        // projector wiring) can consume them the same way it does for a CDP context.
        Map<String, String> erf = r.getResolvedFields();
        // Kerberos: an EXTERNAL context types its realm/KDC; expose them like MANAGED and CDP do, so
        // steps that infer "kerberos" from the realm (Hive base ingestion, keytab alignment) see it.
        String extRealm = alignRealmWithKrb5Conf(str(config.get("realm")), str(config.get("krb5Conf")));
        if (extRealm != null && !extRealm.isBlank()) {
            r.setKerberosRealm(extRealm);
            erf.put("kerberos.realm", extRealm);
        }
        if (str(config.get("kdcHost")) != null && !str(config.get("kdcHost")).isBlank()) erf.put("kerberos.kdcHost", str(config.get("kdcHost")));
        if (r.getRangerUrl() != null && !r.getRangerUrl().isBlank()) erf.put("ranger.rangerUrl", r.getRangerUrl());
        if (r.getAtlasUrl() != null && !r.getAtlasUrl().isBlank())  erf.put("atlas.atlasUrl", r.getAtlasUrl());
        markAtlasTagsCapability(r);
        return r;
    }

    /**
     * Resolve a CDP (Cloudera Manager) context by live-discovering Hive/Ranger/Atlas endpoints + the
     * Kerberos realm from CM's REST API — the CDP analogue of {@link #resolveManaged}, so an external
     * Cloudera-managed cluster can be a KDPS context source without hand-entering every property. The
     * discovery is dynamic (fresh each resolve). Ranger/Atlas admin credentials are NOT exposed by CM,
     * so those remain operator-supplied (stored config + decrypted secret). Populates both the typed
     * getters (rangerUrl/atlasUrl/kerberosRealm) and the generic {@code resolvedFields} map the deploy
     * reads Hive props from ({@code hive.*}). Best-effort: a CM read failure leaves the field unset and
     * logs — it never throws out of resolve (the context still resolves with whatever was reachable).
     */
    private ResolvedContext resolveCdp(KdpsContextEntity entity) {
        ResolvedContext r = new ResolvedContext();
        r.setId(entity.getId());
        r.setName(entity.getName());
        r.setKind(KIND_CDP);
        r.setAtlasManaged(false);
        r.setRangerManaged(false);

        Map<String, Object> config = parseConfig(entity.getConfigJson());
        r.setClusterName(str(config.get("clusterName")));
        r.setAutoConfigureRemote(!"false".equalsIgnoreCase(str(config.get("autoConfigureRemote"))));
        // Verified unless the operator turned it off: Cloudera Manager, Ranger and Atlas are all called with credentials.
        r.setVerifySsl(verifiesCertificates(config));
        // CM does not expose Ranger/Atlas admin creds; those stay operator-supplied.
        r.setRangerAdminUsername(defaultStr(str(config.get("rangerAdminUsername")), "admin"));
        r.setRangerAdminPassword(readSecret(entity.getId(), "rangerAdminPassword"));
        r.setAtlasAuthMode(defaultStr(str(config.get("atlasAuthMode")), "basic"));
        r.setAtlasAclMode(defaultStr(str(config.get("atlasAclMode")), "ranger"));
        r.setAtlasFederationUser(str(config.get("federationUser")));
        r.setAtlasFederationPassword(readSecret(entity.getId(), "federationPassword"));

        String cmUrl = str(config.get("cmUrl"));
        Map<String, String> rf = r.getResolvedFields();
        if (cmUrl == null || cmUrl.isBlank()) {
            LOG.warn("CDP context {} has no cmUrl — nothing to discover", entity.getId());
            return r;
        }
        String cmUser = str(config.get("cmUsername"));
        String cmPass = readSecret(entity.getId(), "cmPassword");
        try {
            org.apache.ambari.view.k8s.utils.CmActionClient cm =
                    new org.apache.ambari.view.k8s.utils.CmActionClient(cmUrl, cmUser, cmPass, cmTlsPolicy(entity, config));

            String cluster = str(config.get("clusterName"));
            if (cluster == null || cluster.isBlank()) {
                List<Map<String, Object>> cl = cm.listClusters();
                if (!cl.isEmpty()) { cluster = str(cl.get(0).get("name")); r.setClusterName(cluster); }
            }
            if (cluster == null || cluster.isBlank()) {
                LOG.warn("CDP context {}: CM has no clusters", entity.getId());
                return r;
            }

            // Kerberos realm (drives hive.authMode).
            String realm = null;
            try { realm = cm.cmConfig().get("SECURITY_REALM"); } catch (Exception ignore) {}
            realm = alignRealmWithKrb5Conf(realm, str(config.get("krb5Conf")));
            if (realm != null && !realm.isBlank()) {
                r.setKerberosRealm(realm);
                rf.put("kerberos.realm", realm);
            }
            rf.put("hive.authMode", (realm != null && !realm.isBlank()) ? "kerberos" : "none");
            // Hive Metastore SERVER (service) principal that Trino authenticates TO. CDP uses the
            // convention hive/<host>@<REALM>; Trino substitutes _HOST with the metastore host from
            // hive.metastore.uri, so the canonical hive/_HOST@<REALM> is correct and host-independent.
            // Only for a kerberized backend (realm present). The deploy's own CLIENT identity comes from
            // the operator's external keytab (step-3 principal field), not from here.
            if (realm != null && !realm.isBlank()) {
                rf.put("hive.servicePrincipal", "hive/_HOST@" + realm);
            }

            for (Map<String, Object> svc : cm.listServices(cluster)) {
                String type = str(svc.get("type"));
                String name = str(svc.get("name"));
                if (type == null) continue;
                switch (type) {
                    case "HIVE_ON_TEZ": {   // HiveServer2 lives here in CDP 7.x
                        String host = cm.firstRoleHost(cluster, name, "HIVESERVER2");
                        Map<String, String> cfg = cm.configForRoleType(cluster, name, "HIVESERVER2");
                        String transport = defaultStr(pick(cfg, "hive_server2_transport_mode",
                                "hive.server2.transport.mode"), "binary");
                        boolean ssl = truthy(pick(cfg, "hiveserver2_enable_ssl", "hive.server2.use.SSL", "ssl_enabled"));
                        String port = "http".equalsIgnoreCase(transport)
                                ? defaultStr(pick(cfg, "hive_server2_thrift_http_port", "hive.server2.thrift.http.port"), "10001")
                                : defaultStr(pick(cfg, "hs2_thrift_address_port", "hive.server2.thrift.port"), "10000");
                        if (host != null) {
                            rf.put("hive.hs2HostPort", host + ":" + port);
                            rf.put("hive.transportMode", transport.toLowerCase());
                            rf.put("hive.scheme", ssl ? "https" : "http");
                        }
                        break;
                    }
                    case "HIVE": {          // Metastore (and, on older CDP, HS2 too)
                        String msHost = cm.firstRoleHost(cluster, name, "HIVEMETASTORE");
                        if (msHost != null) {
                            Map<String, String> cfg = cm.configForRoleType(cluster, name, "HIVEMETASTORE");
                            String port = defaultStr(pick(cfg, "hive_metastore_port", "hive.metastore.port"), "9083");
                            rf.put("hive.metastoreUri", "thrift://" + msHost + ":" + port);
                        }
                        if (!rf.containsKey("hive.hs2HostPort")) {
                            String hs2 = cm.firstRoleHost(cluster, name, "HIVESERVER2");
                            if (hs2 != null) {
                                Map<String, String> cfg = cm.configForRoleType(cluster, name, "HIVESERVER2");
                                String transport = defaultStr(pick(cfg, "hive_server2_transport_mode"), "binary");
                                boolean ssl = truthy(pick(cfg, "hiveserver2_enable_ssl", "ssl_enabled"));
                                String port = "http".equalsIgnoreCase(transport)
                                        ? defaultStr(pick(cfg, "hive_server2_thrift_http_port"), "10001")
                                        : defaultStr(pick(cfg, "hs2_thrift_address_port"), "10000");
                                rf.put("hive.hs2HostPort", hs2 + ":" + port);
                                rf.put("hive.transportMode", transport.toLowerCase());
                                rf.put("hive.scheme", ssl ? "https" : "http");
                            }
                        }
                        break;
                    }
                    case "RANGER": {
                        String host = cm.firstRoleHost(cluster, name, "RANGER_ADMIN");
                        Map<String, String> cfg = cm.configForRoleType(cluster, name, "RANGER_ADMIN");
                        String httpsPort = pick(cfg, "ranger_service_https_port");
                        boolean ssl = httpsPort != null && !httpsPort.isBlank()
                                && truthy(pick(cfg, "ssl_enabled", "ranger.service.https.attrib.ssl.enabled"));
                        String port = ssl ? httpsPort : defaultStr(pick(cfg, "ranger_service_http_port"), "6080");
                        if (host != null) {
                            String url = (ssl ? "https" : "http") + "://" + host + ":" + port;
                            r.setRangerUrl(url);
                            rf.put("ranger.rangerUrl", url);
                        }
                        // CDP Ranger repo naming convention: cm_<component>.
                        rf.put("hive.rangerServiceName", defaultStr(str(config.get("rangerHiveService")), "cm_hive"));
                        r.setAtlasRangerServiceName(defaultStr(str(config.get("atlasRangerServiceName")), "cm_atlas"));
                        break;
                    }
                    case "ATLAS": {
                        String host = cm.firstRoleHost(cluster, name, "ATLAS_SERVER");
                        Map<String, String> cfg = cm.configForRoleType(cluster, name, "ATLAS_SERVER");
                        boolean ssl = truthy(pick(cfg, "ssl_enabled", "atlas.enableTLS"));
                        String port = ssl ? defaultStr(pick(cfg, "atlas_server_https_port"), "21443")
                                          : defaultStr(pick(cfg, "atlas_server_http_port"), "21000");
                        if (host != null) {
                            String url = (ssl ? "https" : "http") + "://" + host + ":" + port;
                            r.setAtlasUrl(url);
                            rf.put("atlas.atlasUrl", url);
                        }
                        break;
                    }
                    default:
                        // ignore other service types
                }
            }
        } catch (Exception e) {
            LOG.warn("CDP discovery failed for context {} ({}): {}", entity.getId(), cmUrl, e.toString());
        }
        markAtlasTagsCapability(r);
        return r;
    }

    /**
     * Advertise the {@code atlasTags} capability — resolvedFields key {@code atlasTags.rangerUrl} — when
     * this context has BOTH a Ranger and an Atlas whose authorization is Ranger-based, i.e. Atlas
     * classifications land in Ranger's tag store. That is precisely the shape where KDPS's Trino tag
     * projector is useful (and where stock CDP has no Trino tag mapper). The Trino wizard's
     * "Sync Atlas tags to Trino" toggle auto-enables on this capability, and its requiresContext guard
     * checks it. The Ranger admin credential the projector needs is NOT put here (secrets never go into
     * resolvedFields); the deploy's platform op mints it into a Secret from the stored context credential.
     */
    private static void markAtlasTagsCapability(ResolvedContext r) {
        Map<String, String> rf = r.getResolvedFields();
        if (rf == null) return;
        String rangerUrl = rf.get("ranger.rangerUrl");
        if (rangerUrl == null || rangerUrl.isBlank()) rangerUrl = r.getRangerUrl();
        boolean hasAtlas = (rf.get("atlas.atlasUrl") != null && !rf.get("atlas.atlasUrl").isBlank())
                || (r.getAtlasUrl() != null && !r.getAtlasUrl().isBlank());
        boolean rangerAcl = "ranger".equalsIgnoreCase(r.getAtlasAclMode());
        if (rangerUrl != null && !rangerUrl.isBlank() && hasAtlas && rangerAcl) {
            rf.put("atlasTags.rangerUrl", rangerUrl);
        }
    }

    /** First non-blank value among {@code keys} in {@code m}, or null. */
    /**
     * CM's SECURITY_REALM is free text and has been seen with a mixed-case spelling of the realm the
     * context's krb5.conf declares. Kerberos compares realms case-sensitively and the pods kinit with
     * that krb5.conf, so when the two differ only by case the krb5.conf spelling wins.
     */
    static String alignRealmWithKrb5Conf(String realm, String krb5Conf) {
        if (realm == null || realm.isBlank() || krb5Conf == null) return realm;
        java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("(?m)^\\s*default_realm\\s*=\\s*(\\S+)").matcher(krb5Conf);
        if (m.find()) {
            String declared = m.group(1).trim();
            if (declared.equalsIgnoreCase(realm) && !declared.equals(realm)) return declared;
        }
        return realm;
    }

    private static String pick(Map<String, String> m, String... keys) {
        if (m == null) return null;
        for (String k : keys) {
            String v = m.get(k);
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static boolean truthy(String v) {
        return v != null && ("true".equalsIgnoreCase(v) || "1".equals(v) || "yes".equalsIgnoreCase(v));
    }

    /**
     * Preflight check for a context's remote Ranger/Atlas — used when the operator disabled
     * {@code autoConfigureRemote} and configured those components themselves. Probes reachability +
     * admin auth (and, for Ranger, lists the service repos so the operator can confirm the expected
     * one exists). Read-only; never mutates. Returns {@code {context, autoConfigureRemote, ok,
     * checks:[{component, ok, skipped, message, detail}]}}.
     */
    public Map<String, Object> preflight(String contextId, AmbariActionClient ambari, String clusterName) {
        ResolvedContext rc = resolve(contextId, ambari, clusterName);
        List<Map<String, Object>> checks = new ArrayList<>();
        checks.add(probeRangerComponent(rc));
        checks.add(probeAtlasComponent(rc));
        boolean ok = checks.stream().allMatch(c ->
                Boolean.TRUE.equals(c.get("ok")) || Boolean.TRUE.equals(c.get("skipped")));
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        out.put("context", rc.getName());
        out.put("kind", rc.getKind());
        out.put("autoConfigureRemote", rc.isAutoConfigureRemote());
        out.put("ok", ok);
        out.put("checks", checks);
        return out;
    }

    private Map<String, Object> probeRangerComponent(ResolvedContext rc) {
        Map<String, Object> c = new java.util.LinkedHashMap<>();
        c.put("component", "Ranger");
        String url = str(rc.getRangerUrl());
        if (url == null || url.isBlank()) { c.put("skipped", true); c.put("message", "No Ranger URL in context"); return c; }
        try {
            String body = httpGet(url.replaceAll("/+$", "") + "/service/public/v2/api/service",
                    str(rc.getRangerAdminUsername()), rc.getRangerAdminPassword(), tlsPolicyOf(viewContext, rc, "Ranger"));
            java.util.List<String> repos = new ArrayList<>();
            try { for (Object s : (List<?>) new com.google.gson.Gson().fromJson(body, List.class)) {
                Object n = ((Map<?, ?>) s).get("name"); if (n != null) repos.add(String.valueOf(n)); } } catch (Exception ignore) {}
            c.put("ok", true);
            c.put("message", "Ranger reachable + admin auth OK");
            c.put("detail", "service repos: " + repos);
        } catch (Exception e) {
            c.put("ok", false);
            c.put("message", "Ranger check failed: " + trimMsg(e));
        }
        return c;
    }

    private Map<String, Object> probeAtlasComponent(ResolvedContext rc) {
        Map<String, Object> c = new java.util.LinkedHashMap<>();
        c.put("component", "Atlas");
        String url = str(rc.getAtlasUrl());
        if (url == null || url.isBlank()) { c.put("skipped", true); c.put("message", "No Atlas URL in context"); return c; }
        try {
            String body = httpGet(url.replaceAll("/+$", "") + "/api/atlas/admin/status",
                    str(rc.getAtlasFederationUser()), rc.getAtlasFederationPassword(), tlsPolicyOf(viewContext, rc, "Atlas"));
            boolean active = body != null && body.contains("ACTIVE");
            c.put("ok", active);
            c.put("message", active ? "Atlas reachable + ACTIVE" : "Atlas reachable but not ACTIVE");
            c.put("detail", body == null ? "" : body.trim());
        } catch (Exception e) {
            c.put("ok", false);
            c.put("message", "Atlas check failed: " + trimMsg(e));
        }
        return c;
    }

    /**
     * HTTPS GET with optional basic auth, for the preflight probes of a context's Ranger and Atlas. The certificate is
     * checked as {@code tls} says; when the context turned verification off, only this client skips the checks.
     */
    static String httpGet(String url, String user, String password, TlsPolicy tls) throws Exception {
        java.net.http.HttpClient.Builder cb = java.net.http.HttpClient.newBuilder()
                .connectTimeout(java.time.Duration.ofSeconds(8));
        if (url.regionMatches(true, 0, "https:", 0, 6)) {
            cb.sslContext(tls.sslContext(java.net.URI.create(url).getHost()));
        }
        java.net.http.HttpClient client = cb.build();
        java.net.http.HttpRequest.Builder b = java.net.http.HttpRequest.newBuilder(java.net.URI.create(url))
                .timeout(java.time.Duration.ofSeconds(12)).GET();
        if (user != null && !user.isBlank() && password != null) {
            String tok = java.util.Base64.getEncoder().encodeToString((user + ":" + password).getBytes(java.nio.charset.StandardCharsets.UTF_8));
            b.header("Authorization", "Basic " + tok);
        }
        java.net.http.HttpResponse<String> resp = client.send(b.build(), java.net.http.HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() / 100 != 2) throw new IllegalStateException("HTTP " + resp.statusCode());
        return resp.body();
    }

    /**
     * How the view checks the certificate of a context's {@code component} (Ranger, Atlas) when it calls it with
     * credentials: verified unless the context turned verification off, trusting the JVM, the Ambari server truststore
     * and the CA certificate stored on the context ({@code ranger.caCert}).
     *
     * @param ctx       the view context, for the Ambari server truststore
     * @param rc        the resolved platform context; null verifies against the Ambari and JVM trust
     * @param component what is called, for the log and the error message
     */
    public static TlsPolicy tlsPolicyOf(ViewContext ctx, ResolvedContext rc, String component) {
        if (rc == null) {
            return TlsPolicy.forContext(ctx, true, null, component);
        }
        String pem = rc.getResolvedFields() == null ? null : rc.getResolvedFields().get("ranger.caCert");
        String name = rc.getName() != null && !rc.getName().isBlank() ? rc.getName() : rc.getId();
        return TlsPolicy.forContext(ctx, rc.isVerifySsl(), pem,
                component + (name == null ? "" : " of platform context " + name));
    }

    /** Whether a stored context config asks for certificate verification: yes unless it says {@code verifySsl: false}. */
    static boolean verifiesCertificates(Map<String, Object> config) {
        return config == null || !"false".equalsIgnoreCase(str(config.get("verifySsl")));
    }

    /** The TLS policy of the Cloudera Manager of a CDP context, from its stored config. */
    private TlsPolicy cmTlsPolicy(KdpsContextEntity entity, Map<String, Object> config) {
        return TlsPolicy.forContext(viewContext, verifiesCertificates(config), str(config.get("caCert")),
                "Cloudera Manager of platform context " + entity.getName());
    }

    private static String trimMsg(Throwable t) {
        String m = t == null ? "" : (t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage());
        // Long enough for the advice of a refused certificate, which comes before the JDK's own detail.
        return m.length() > 400 ? m.substring(0, 400) : m;
    }

    /**
     * Cache the discovered remote-cluster info + last-contact time into the context's non-secret
     * {@code configJson} so the list/detail views can show it without another live call. Best-effort:
     * any failure (oversized config, persistence hiccup) is swallowed — it must never break resolve.
     */
    private void persistRemoteInfo(String contextId, Map<String, String> info, String now) {
        try {
            // The stored row, not the one resolve reads: that one holds the pasted files too, which stay apart.
            KdpsContextEntity entity = repo.findById(contextId);
            if (entity == null) return;
            Map<String, Object> cfg = parseConfig(entity.getConfigJson());
            if (info.get("ambariVersion") != null) cfg.put("ambariVersion", info.get("ambariVersion"));
            if (info.get("stackName") != null) cfg.put("stackName", info.get("stackName"));
            if (info.get("stackVersion") != null) cfg.put("stackVersion", info.get("stackVersion"));
            cfg.put("lastContactAt", now);
            String json = GSON.toJson(cfg);
            if (json.length() <= MAX_CONFIG_JSON_LENGTH) {
                entity.setConfigJson(json);
                repo.upsert(entity);
            }
        } catch (Exception e) {
            LOG.debug("ContextService.persistRemoteInfo failed for {}: {}", contextId, e.toString());
        }
    }

    private static Map<String, Object> parseConfig(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> m = GSON.fromJson(json, new TypeToken<LinkedHashMap<String, Object>>(){}.getType());
            return m != null ? m : new LinkedHashMap<>();
        } catch (Exception e) {
            LOG.warn("ContextService: failed to parse configJson: {}", e.toString());
            return new LinkedHashMap<>();
        }
    }

    /**
     * Downloads the backend cluster's real Hadoop client configuration (site XML) for an EXTERNAL
     * context, so a KDPS-deployed service can mount the correct core-site/hdfs-site/hive-site for a
     * different realm instead of an empty placeholder.
     *
     * <p>Sourced per context kind:
     * <ul>
     *   <li><b>CDP</b> — download each service's {@code clientConfig} ZIP from Cloudera Manager
     *       (HDFS → core-site/hdfs-site, HIVE → hive-site) and extract the files.</li>
     *   <li><b>REMOTE</b> (remote Ambari) — read the site configs from the remote Ambari's desired
     *       config and render them to XML (same source as a MANAGED cluster, but the remote one).</li>
     *   <li><b>EXTERNAL</b> (manual) — use the site XML the operator pasted into the context's Hadoop
     *       capability fields (coreSiteXml / hdfsSiteXml / hiveSiteXml).</li>
     * </ul>
     *
     * <p>Best-effort: any failure logs and yields an empty map rather than throwing, so a deploy degrades
     * to the placeholder instead of failing outright.
     *
     * @param contextId   the selected platform context id
     * @param wantedFiles site file names, with or without ".xml" (e.g. ["core-site","hdfs-site","hive-site"])
     * @return map of {@code <name>.xml} -> XML content for every file that was found; empty if none/unsupported
     */
    public Map<String, String> downloadHadoopClientConfig(String contextId, List<String> wantedFiles) {
        Map<String, String> out = new LinkedHashMap<>();
        if (contextId == null || contextId.isBlank() || DEFAULT_CONTEXT_ID.equals(contextId)
                || wantedFiles == null || wantedFiles.isEmpty()) {
            return out;
        }
        KdpsContextEntity entity = findWithConfig(contextId);
        if (entity == null) {
            return out;
        }
        String kind = entity.getKind();
        try {
            if (KIND_CDP.equals(kind)) {
                hadoopConfigFromCdp(entity, contextId, wantedFiles, out);
            } else if (KIND_REMOTE.equals(kind)) {
                hadoopConfigFromRemoteAmbari(entity, contextId, wantedFiles, out);
            } else if (KIND_EXTERNAL.equals(kind)) {
                hadoopConfigFromManualUpload(entity, contextId, wantedFiles, out);
            }
            // MANAGED is sourced by the caller from the local Ambari cluster (not here).
        } catch (Exception e) {
            LOG.warn("downloadHadoopClientConfig: context {} (kind {}) failed: {}", contextId, kind, e.toString());
        }
        return out;
    }

    /** CDP: download HDFS/HIVE clientConfig ZIPs from Cloudera Manager and extract the requested files. */
    private void hadoopConfigFromCdp(KdpsContextEntity entity, String contextId,
                                     List<String> wantedFiles, Map<String, String> out) throws Exception {
        Map<String, Object> config = parseConfig(entity.getConfigJson());
        String cmUrl = str(config.get("cmUrl"));
        if (isBlank(cmUrl)) {
            LOG.warn("downloadHadoopClientConfig: CDP context {} has no cmUrl", contextId);
            return;
        }
        String cmUser = str(config.get("cmUsername"));
        String cmPass = readSecret(entity.getId(), "cmPassword");

        // Split the requested files by the CM service that ships them.
        java.util.Set<String> hdfsWanted = new java.util.LinkedHashSet<>();
        java.util.Set<String> hiveWanted = new java.util.LinkedHashSet<>();
        for (String f : wantedFiles) {
            if (isBlank(f)) continue;
            String bn = f.endsWith(".xml") ? f : f + ".xml";
            if ("hive-site.xml".equalsIgnoreCase(bn)) {
                hiveWanted.add(bn);
            } else {
                hdfsWanted.add(bn); // core-site.xml / hdfs-site.xml both live in the HDFS clientConfig
            }
        }

        org.apache.ambari.view.k8s.utils.CmActionClient cm =
                new org.apache.ambari.view.k8s.utils.CmActionClient(cmUrl, cmUser, cmPass, cmTlsPolicy(entity, config));
        String cluster = str(config.get("clusterName"));
        if (isBlank(cluster)) {
            List<Map<String, Object>> cl = cm.listClusters();
            if (!cl.isEmpty()) cluster = str(cl.get(0).get("name"));
        }
        if (isBlank(cluster)) {
            LOG.warn("downloadHadoopClientConfig: CDP context {} — CM reports no clusters", contextId);
            return;
        }
        if (!hdfsWanted.isEmpty()) {
            String hdfsSvc = cm.findServiceNameByType(cluster, "HDFS");
            if (hdfsSvc != null) {
                out.putAll(cm.downloadClientConfigFiles(cluster, hdfsSvc, hdfsWanted));
            } else {
                LOG.warn("downloadHadoopClientConfig: CDP cluster {} has no HDFS service for {}", cluster, hdfsWanted);
            }
        }
        if (!hiveWanted.isEmpty()) {
            String hiveSvc = cm.findServiceNameByType(cluster, "HIVE", "HIVE_ON_TEZ");
            if (hiveSvc != null) {
                out.putAll(cm.downloadClientConfigFiles(cluster, hiveSvc, hiveWanted));
            } else {
                LOG.warn("downloadHadoopClientConfig: CDP cluster {} has no HIVE service for {}", cluster, hiveWanted);
            }
        }
        LOG.info("downloadHadoopClientConfig: CDP context {} cluster {} produced {} of requested {}",
                contextId, cluster, out.keySet(), wantedFiles);
    }

    /** REMOTE Ambari: read each site config from the remote Ambari's desired config and render to XML. */
    private void hadoopConfigFromRemoteAmbari(KdpsContextEntity entity, String contextId,
                                              List<String> wantedFiles, Map<String, String> out) {
        AmbariActionClient remote = buildRemoteClient(entity);
        String remoteCluster = entity.getClusterName();
        if (remote == null || isBlank(remoteCluster)) {
            LOG.warn("downloadHadoopClientConfig: REMOTE context {} has no reachable Ambari/cluster", contextId);
            return;
        }
        for (String f : wantedFiles) {
            if (isBlank(f)) continue;
            String bn = f.endsWith(".xml") ? f : f + ".xml";
            String configType = bn.substring(0, bn.length() - ".xml".length()); // core-site, hdfs-site, hive-site
            try {
                Map<String, String> props = remote.getDesiredConfigProperties(remoteCluster, configType);
                if (props != null && !props.isEmpty()) {
                    out.put(bn, org.apache.ambari.view.k8s.utils.HadoopSiteXml.render(props));
                }
            } catch (Exception ex) {
                LOG.warn("downloadHadoopClientConfig: REMOTE context {} could not read {} from {}: {}",
                        contextId, configType, remoteCluster, ex.toString());
            }
        }
        LOG.info("downloadHadoopClientConfig: REMOTE context {} cluster {} produced {} of requested {}",
                contextId, remoteCluster, out.keySet(), wantedFiles);
    }

    /** EXTERNAL manual: use the site XML the operator pasted into the context's Hadoop capability fields. */
    private void hadoopConfigFromManualUpload(KdpsContextEntity entity, String contextId,
                                              List<String> wantedFiles, Map<String, String> out) {
        Map<String, Object> config = parseConfig(entity.getConfigJson());
        for (String f : wantedFiles) {
            if (isBlank(f)) continue;
            String bn = f.endsWith(".xml") ? f : f + ".xml";
            String key = hadoopManualFieldKey(bn); // core-site.xml -> coreSiteXml, etc.
            if (key == null) continue;
            String xml = str(config.get(key));
            if (!isBlank(xml)) {
                out.put(bn, xml);
            }
        }
        LOG.info("downloadHadoopClientConfig: EXTERNAL(manual) context {} produced {} of requested {}",
                contextId, out.keySet(), wantedFiles);
    }

    /** Maps a site file basename to the context's manual-upload config key (Hadoop capability field). */
    private static String hadoopManualFieldKey(String basename) {
        switch (basename.toLowerCase()) {
            case "core-site.xml": return "coreSiteXml";
            case "hdfs-site.xml": return "hdfsSiteXml";
            case "hive-site.xml": return "hiveSiteXml";
            default: return null;
        }
    }

    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }
    private static String trim(String s) { return s == null ? "" : s.trim(); }
    private static String str(Object o) { return o == null ? null : String.valueOf(o); }
    private static String defaultStr(String v, String def) { return isBlank(v) ? def : v; }
}
