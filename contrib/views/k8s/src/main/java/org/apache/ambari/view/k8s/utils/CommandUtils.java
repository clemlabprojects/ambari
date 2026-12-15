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

package org.apache.ambari.view.k8s.utils;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.requests.HelmDeployRequest;
import org.apache.ambari.view.k8s.service.CommandParamsStore;
import org.apache.ambari.view.k8s.service.CommandPlanFactory;
import org.apache.ambari.view.k8s.service.KdpsReleaseObjects;
import org.apache.ambari.view.k8s.service.KubernetesService;
import org.apache.ambari.view.k8s.store.CommandEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.ws.rs.core.UriInfo;
import java.io.File;
import java.lang.reflect.Type;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

public class CommandUtils {

    private static final Logger LOG = LoggerFactory.getLogger(CommandUtils.class);

    private final boolean isAutoDiscoveryEnabled;
    private final ViewContext ctx;
    private final KubernetesService kubernetesService;
    private final Gson gson = new GsonBuilder().create();

    /**
     * Constructs a CommandUtils instance for the given view and Kubernetes service.
     *
     * @param ctx               active Ambari view context for property and cluster lookups
     * @param kubernetesService service used for Kubernetes API operations
     */
    public CommandUtils(ViewContext ctx, KubernetesService kubernetesService){
        this.ctx = ctx;
        this.isAutoDiscoveryEnabled = this.isAutoDiscoveryEnabled();
        this.kubernetesService = kubernetesService;
    }

    /**
     * resolve the cluster name by doscvering list of cluster and picking one
     * @return
     */
    /**
     * Ambari manages no cluster (a KDPS-only Ambari). A definite answer, unlike a failure to ask: there is, for
     * instance, no Kerberos to inherit.
     */
    public static final class NoAmbariClusterException extends IllegalStateException {
        public NoAmbariClusterException() {
            super("Cluster auto-discovery found no clusters in Ambari.");
        }
    }

    public String resolveClusterName(String baseUriStr, Map<String,String> headers) throws Exception {
        // 1) Normal path: the View is bound to a cluster
        if (ctx.getCluster() != null && ctx.getCluster().getName() != null && !ctx.getCluster().getName().isBlank()) {
            return ctx.getCluster().getName();
        }

        // 2) If not bound, allow discovery only when explicitly enabled
        if (!isAutoDiscoveryEnabled()) {
            throw new IllegalStateException("No View cluster bound and auto-discovery disabled (set ambari.cluster.discovery.enabled=true to enable).");
        }

        // 3) Ask Ambari for clusters
        URI baseUri = URI.create(baseUriStr);
        // Build Ambari API base from the same host the View is running
        String ambariApiBase = baseUri.resolve("/api/v1").toString();
        var ambariActionClient = new AmbariActionClient(ctx, ambariApiBase, headers);
        List<String> all = ambariActionClient.listClusters();
        if (all == null || all.isEmpty()) {
            throw new NoAmbariClusterException();
        }

        // 4) Prefer a configured name if present
        String preferred = preferredClusterName();
        if (preferred != null && !preferred.isBlank()) {
            Optional<String> hit = all.stream().filter(n -> n.equalsIgnoreCase(preferred)).findFirst();
            if (hit.isPresent()) return hit.get();
        }

        // 5) If only one, take it; else pick a stable choice (alphabetical first)
        if (all.size() == 1) return all.get(0);
        String chosen = all.stream().sorted(String.CASE_INSENSITIVE_ORDER).findFirst().get();

        // optional: log the choice to help operators
        LOG.warn("View is unbound to a cluster; auto-discovery selected '{}' among {}", chosen, String.join(",", all));
        return chosen;
    }


    /**
     * helpers which check of the auto discovery of ambari managed cluster is enabled
     * @return
     */
    public boolean isAutoDiscoveryEnabled() {
        // view property toggle: "ambari.cluster.discovery.enabled"
        String v = ctx.getProperties() == null ? null : ctx.getProperties().get("ambari.cluster.discovery.enabled");
        return v != null && (v.equalsIgnoreCase("true") || v.equalsIgnoreCase("yes") || v.equals("1"));
    }

    /**
     * helpers which allow administrator to pick the cluster they prefer from the discovered one
     * @return
     */
    public String preferredClusterName() {
        // optional view property to bias the choice
        return ctx.getProperties() == null ? null : ctx.getProperties().get("ambari.cluster.preferred");
    }

    public static final Map<String, AmbariConfigRef> DYNAMIC_SOURCE_MAP = Map.of(
            // token                        // configType     // property key
            "AMBARI_KERBEROS_REALM",        new AmbariConfigRef("kerberos-env", "realm"),
            "AMBARI_OIDC_ISSUER_URL",       new AmbariConfigRef("oidc-env", "oidc_issuer_url"),
            "AMBARI_OIDC_REALM",            new AmbariConfigRef("oidc-env", "oidc_realm"),
            "AMBARI_OIDC_ADMIN_URL",        new AmbariConfigRef("oidc-env", "oidc_admin_url"),
            "AMBARI_OIDC_VERIFY_TLS",       new AmbariConfigRef("oidc-env", "oidc_verify_tls"),
            "AMBARI_OIDC_PRINCIPAL_DOMAIN", new AmbariConfigRef("oidc-env", "oidc_principal_domain")
    );

    /**
     * Maps a dynamic-value token to the {@code <capability>.<field>} key the platform-context
     * engine resolves for it. When a deploy selects a non-managed platform context, the token's
     * value is taken from that context's resolved fields instead of the local Ambari config, so a
     * service deployed against an external/remote context gets that context's Kerberos realm / OIDC
     * issuer rather than this cluster's. Tokens absent here keep resolving from {@link #DYNAMIC_SOURCE_MAP}.
     */
    public static final Map<String, String> DYNAMIC_TOKEN_CONTEXT_MAP = Map.of(
            "AMBARI_KERBEROS_REALM",  "kerberos.realm",
            "AMBARI_OIDC_ISSUER_URL", "oidc.issuerUrl",
            "AMBARI_OIDC_REALM",      "oidc.realm"
    );

    /** The resolved-field value a non-managed context provides for a dynamic token, or null. */
    public static String contextValueForToken(String token, Map<String, String> contextResolvedFields) {
        if (contextResolvedFields == null || contextResolvedFields.isEmpty()) {
            return null;
        }
        String capField = DYNAMIC_TOKEN_CONTEXT_MAP.get(token);
        return capField == null ? null : contextResolvedFields.get(capField);
    }

    public static final class AmbariConfigRef {
        public final String type;
        public final String key;
        AmbariConfigRef(String type, String key) {
            this.type = type; this.key = key;
        }
    }

    /**
     * Read the ranger spec back from params["_rangerSpec"] into a Map<String, Map<String,Object>>.
     * @param params
     * @return
     */
    @SuppressWarnings("unchecked")
    public Map<String, Map<String, Object>> getRangerSpec(Map<String, Object> params) {
        if (params == null) return Collections.emptyMap();

        Object raw = params.get("_rangerSpec");
        if (raw == null) return Collections.emptyMap();

        // If someone already parsed it, accept the Map directly
        if (raw instanceof Map) {
            try {
                // Trust but verify shape at runtime; cast will throw if insane
                return (Map<String, Map<String, Object>>) raw;
            } catch (ClassCastException ignore) {
                // fall through to JSON parse attempt below
            }
        }

        // Otherwise parse from JSON string
        String json = String.valueOf(raw);
        java.lang.reflect.Type t = new com.google.gson.reflect.TypeToken<
                Map<String, Map<String, Object>>>() {}.getType();
        try {
            Map<String, Map<String, Object>> m = gson.fromJson(json, t);
            return m != null ? m : Collections.emptyMap();
        } catch (Exception e) {
            LOG.warn("Invalid _rangerSpec JSON in params: {}", e.toString());
            return Collections.emptyMap();
        }
    }

    /**
     * Append a Helm value override to the {@code _ov} map inside {@code params}.
     * Creates the override map if it does not already exist. No-op when either
     * {@code helmPath} or {@code value} is null.
     *
     * @param params   mutable command parameter map that may contain an {@code _ov} sub-map
     * @param helmPath dot-separated Helm values path (e.g., {@code "global.image.tag"})
     * @param value    string value to assign at {@code helmPath}
     */
    @SuppressWarnings("unchecked")
    public static void addOverride(Map<String, Object> params, String helmPath, String value) {
        if (helmPath == null || helmPath.isBlank()) return;
        if (value == null) return;

        Map<String, String> ov = (Map<String, String>) params.get("_ov");
        if (ov == null) {
            ov = new LinkedHashMap<>();
            params.put("_ov", ov);
        }
        ov.put(helmPath, value);
    }


    /**
     * Coerce a mounts value (which may be a {@code Map}, a JSON string, or null) into a
     * {@code Map<String, Object>}. Returns an empty map for unrecognized or unparseable input.
     *
     * @param raw raw mounts value from a command parameter map
     * @return the parsed mounts map, never null
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> normalizeMountsObject(Object raw) {
        if (raw == null) return Collections.emptyMap();
        if (raw instanceof Map) return (Map<String, Object>) raw;
        if (raw instanceof String s) {
            if (s.isBlank()) return Collections.emptyMap();
            try {
                return new com.google.gson.Gson().fromJson(s, Map.class);
            } catch (Exception ignore) {
                return Collections.emptyMap();
            }
        }
        // tolerate the (wrong) array-of-specs case by ignoring
        return Collections.emptyMap();
    }
    // -------------------- Errors --------------------

    /** Marker for transient failures deserving a retry/backoff. */
    public static class RetryableException extends RuntimeException {
        public RetryableException(String m) { super(m); }
        public RetryableException(String m, Throwable t) { super(m, t); }
    }
    /**
     * Reconstruct a {@link HelmDeployRequest} from the JSON parameters stored on a root
     * {@link CommandEntity}, including chart reference, release name, namespace, values,
     * ranger spec, OIDC, Git, and all other deploy-time fields.
     *
     * @param root the root command entity whose {@code paramsJson} carries the original deploy request
     * @return a populated {@link HelmDeployRequest}; fields may be absent if the JSON was incomplete
     */
    public HelmDeployRequest buildRequestFromRootParams(CommandEntity root) {
        HelmDeployRequest req = new HelmDeployRequest();
        try {
            Type mapType = new TypeToken<LinkedHashMap<String, Object>>() {}.getType();
            String rawParams = resolveParamsPayload(root.getParamsJson());
            Map<String, Object> p = (rawParams != null && !rawParams.isBlank())
                    ? gson.fromJson(rawParams, mapType) : Map.of();

            Object chart = p.get("chart");
            Object releaseName = p.get("releaseName");
            Object namespace = p.get("namespace");
            Object version = p.get("version");
            Object serviceKey = p.get("serviceKey");
            Object repoId = p.get("repoId");
            Object secretName = p.get("secretName");
            Object dependencies = p.get("dependencies");
            Object mounts = p.get("mounts");
            Object imgRegistryProp = p.get("imageGlobalRegistryProperty");
            Object stackOverrides = p.get("stackOverrides");
            Object requiredConfigMaps = p.get("requiredConfigMaps");
            Object ranger = p.get("ranger");
            Object endpoints = p.get("endpoints");
            Object securityProfile = p.get("securityProfile");
            Object deploymentMode = p.get("deploymentMode");
            Object tls = p.get("tls");
            Object git = p.get("git");
            Object configInstantiations = p.get("configInstantiations");

            Map<String,Object> values = loadValuesFromParams(p);

            // These setters assume your HelmDeployRequest has standard mutators.
            if (chart instanceof String) req.setChart((String) chart);
            if (releaseName instanceof String) req.setReleaseName((String) releaseName);
            if (namespace instanceof String) req.setNamespace((String) namespace);
            if (version instanceof String) req.setVersion((String) version);
            if (serviceKey instanceof String) req.setServiceKey((String) serviceKey);
            if (repoId instanceof String) req.setRepoId((String) repoId);
            if (secretName instanceof String) req.setSecretName((String) secretName);
            if (dependencies instanceof Map) {
                req.setDependencies(new LinkedHashMap<>((Map<String, Object>) dependencies));
            }
            if (mounts != null) {
                req.setMounts(mounts);
            }
            if (imgRegistryProp instanceof String) {
                req.setImageGlobalRegistryProperty((String) imgRegistryProp);
            }
            if (stackOverrides instanceof Map) {
                req.setStackConfigOverrides((Map<String, Object>) stackOverrides);
            }
            if (requiredConfigMaps != null) {
                req.setRequiredConfigMaps(requiredConfigMaps);
            }
            Map<String, Map<String, Object>> rangerMap = getRangerSpec(p);
            if (ranger instanceof Map) {
                req.setRanger(ranger);
            } else if (!rangerMap.isEmpty()) {
                req.setRanger(rangerMap);
            }
            if (endpoints != null) {
                req.setEndpoints(endpoints);
            }
            if (securityProfile instanceof String) {
                req.setSecurityProfile((String) securityProfile);
            }
            if (deploymentMode instanceof String) {
                req.setDeploymentMode((String) deploymentMode);
            }
            if (tls != null) {
                req.setTls(tls);
            }
            if (git instanceof Map<?, ?> gitMap) {
                HelmDeployRequest.GitOptions opts = new HelmDeployRequest.GitOptions();
                Object repoUrl = gitMap.get("repoUrl");
                Object baseBranch = gitMap.get("baseBranch");
                Object pathPrefix = gitMap.get("pathPrefix");
                Object authToken = gitMap.get("authToken");
                Object sshKey = gitMap.get("sshKey");
                Object commitMode = gitMap.get("commitMode");
                Object sshKnownHosts = gitMap.get("sshKnownHosts");
                Object trustHostKeyOnFirstUse = gitMap.get("trustHostKeyOnFirstUse");
                if (repoUrl instanceof String) opts.setRepoUrl((String) repoUrl);
                if (baseBranch instanceof String) opts.setBaseBranch((String) baseBranch);
                if (pathPrefix instanceof String) opts.setPathPrefix((String) pathPrefix);
                if (authToken instanceof String) opts.setAuthToken((String) authToken);
                if (sshKey instanceof String) opts.setSshKey((String) sshKey);
                if (commitMode instanceof String) opts.setCommitMode((String) commitMode);
                if (sshKnownHosts instanceof String) opts.setSshKnownHosts((String) sshKnownHosts);
                if (trustHostKeyOnFirstUse instanceof Boolean) opts.setTrustHostKeyOnFirstUse((Boolean) trustHostKeyOnFirstUse);
                req.setGit(opts);
            } else if (git instanceof String s && !s.isBlank()) {
                try {
                    Map<String, Object> gitObj = gson.fromJson(s, Map.class);
                    if (gitObj != null) {
                        HelmDeployRequest.GitOptions opts = new HelmDeployRequest.GitOptions();
                        Object repoUrl = gitObj.get("repoUrl");
                        Object baseBranch = gitObj.get("baseBranch");
                        Object pathPrefix = gitObj.get("pathPrefix");
                        Object authToken = gitObj.get("authToken");
                        Object sshKey = gitObj.get("sshKey");
                        Object commitMode = gitObj.get("commitMode");
                        Object sshKnownHosts = gitObj.get("sshKnownHosts");
                        Object trustHostKeyOnFirstUse = gitObj.get("trustHostKeyOnFirstUse");
                        if (repoUrl instanceof String) opts.setRepoUrl((String) repoUrl);
                        if (baseBranch instanceof String) opts.setBaseBranch((String) baseBranch);
                        if (pathPrefix instanceof String) opts.setPathPrefix((String) pathPrefix);
                        if (authToken instanceof String) opts.setAuthToken((String) authToken);
                        if (sshKey instanceof String) opts.setSshKey((String) sshKey);
                        if (commitMode instanceof String) opts.setCommitMode((String) commitMode);
                        if (sshKnownHosts instanceof String) opts.setSshKnownHosts((String) sshKnownHosts);
                        if (trustHostKeyOnFirstUse instanceof Boolean) opts.setTrustHostKeyOnFirstUse((Boolean) trustHostKeyOnFirstUse);
                        req.setGit(opts);
                    }
                } catch (Exception ignore) {
                    // ignore malformed git payloads
                }
            }
            if (configInstantiations instanceof List<?>) {
                //noinspection unchecked
                req.setConfigInstantiations((List<HelmDeployRequest.ConfigInstantiation>) configInstantiations);
            }
            if (values != null) {
                req.setValues(values);
            }

        } catch (Exception ex) {
            LOG.warn("[{}] Could not reconstruct HelmDeployRequest from paramsJson: {}", root.getId(), ex.toString());
        }
        return req;
    }

    /**
     * Resolves a params payload, optionally loading it from a file reference.
     * When paramsJson is stored as "@@file:/absolute/path", the file contents are returned; encrypted parameters are
     * decrypted (see {@link CommandParamsStore}).
     *
     * @param raw raw paramsJson value from the entity
     * @return resolved JSON string, or {@code null} when the file is gone or cannot be decrypted
     */
    public static String resolveParamsPayload(String raw) {
        return CommandParamsStore.read(raw);
    }


    /**
     * Cast a raw object to a {@code Map<String, Object>} when possible, returning an
     * empty map for null or non-Map values.
     *
     * @param raw value from a parameter map, expected to be a {@code Map<String, Object>}
     * @return the cast map, or an empty map when {@code raw} is not a {@code Map}
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> extractValues(Object raw) {
        if (raw instanceof Map) return (Map<String, Object>) raw;
        return Collections.emptyMap();
    }

    /**
     * Load Helm values from a command parameter map. Prefers reading from the file path
     * stored under {@code valuesPath}; falls back to the inlined {@code values} entry.
     *
     * @param params command parameter map potentially containing {@code valuesPath} or {@code values}
     * @return the resolved values map, never null
     */
    public Map<String, Object> loadValuesFromParams(Map<String, Object> params) {
        // Prefer file path if present
        Object valuesPathObj = params.get("valuesPath");
        if (valuesPathObj instanceof String path && !path.isBlank()) {
            String json = this.kubernetesService.getConfigurationService().readCacheFile(path);
            try {
                Type t = new TypeToken<Map<String, Object>>(){}.getType();
                Map<String,Object> m = gson.fromJson(json, t);
                return m != null ? m : Collections.emptyMap();
            } catch (Exception e) {
                LOG.warn("Invalid JSON in valuesPath {}: {}", path, e.toString());
                return Collections.emptyMap();
            }
        }
        // Fallback to inlined "values" if any (keeps backward compat)
        return extractValues(params.get("values"));
    }

    // ----- helpers for submitKeytabRequest -----

    /**
     * Copy persisted session headers (Cookie, Authorization, and others) onto an outgoing
     * HTTP request builder so that downstream Ambari calls authenticate correctly.
     * The {@code x-requested-by} header is always set by the caller and is not copied.
     *
     * @param b         the HTTP request builder to populate with headers
     * @param persisted map of header name to header value(s) saved from the original request
     */
    public static void copySessionHeaders(java.net.http.HttpRequest.Builder b, Map<String,Object> persisted) {
        if (persisted == null) return;
        // We mainly need Cookie / Authorization (depending on your Ambari auth mode)
        for (var e : persisted.entrySet()) {
            String key = e.getKey();
            Object val = e.getValue();
            if (val == null) continue;
            String value;
            if (val instanceof java.util.List<?> l) {
                value = String.join("; ", l.stream().map(String::valueOf).toList());
            } else {
                value = String.valueOf(val);
            }
            if (value.isBlank()) continue;

            if ("x-requested-by".equalsIgnoreCase(key)) continue; // we set it ourselves
            if ("cookie".equalsIgnoreCase(key)) { b.header("Cookie", value); continue; }
            if ("authorization".equalsIgnoreCase(key)) { b.header("Authorization", value); continue; }
            // copy other headers defensively
            b.header(key, value);
        }
    }

    /**
     * URL-encode a string using UTF-8, returning the original value on failure.
     *
     * @param s the string to encode
     * @return the percent-encoded string
     */
    public static String url(String s) {
        try { return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8); }
        catch (Exception e) { return s; }
    }

    /**
     * Wrap a string as a JSON string literal, escaping backslashes and double-quotes.
     * Returns {@code "null"} when {@code s} is null.
     *
     * @param s the raw string value
     * @return a JSON-safe quoted string (including surrounding double-quote characters)
     */
    public static String jsonString(String s) {
        if (s == null) return "null";
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    /**
     * Extract the Ambari API base URL (up to and including {@code /api/v1}) from a JAX-RS
     * {@link UriInfo} whose base URI contains the view path segment.
     *
     * @param ui JAX-RS request URI info from within the view
     * @return the Ambari REST API base URL, e.g. {@code http://host:8080/api/v1}
     */
    public static String ambariApiBaseFrom(UriInfo ui) {
        String base = ui.getBaseUri().toString(); // ends with '/api/v1/views/...'
        int i = base.indexOf("/api/v1/views/");
        if (i > 0) {
            return base.substring(0, i + "/api/v1".length()); // -> http(s)://host:port/api/v1
        }
        // Fallback: if for some reason we didn’t find views segment, assume {base}/api/v1
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base; // already points to /api/v1 in all normal View requests
    }



    // --- Ranger spec (de)serialization helpers ---


    /**
     * read the local krb5 config
     * @param namespace
     * @param configMapName
     */
    public void ensureKrb5ConfConfigMap(String namespace, String configMapName) {
        ensureKrb5ConfConfigMap(namespace, configMapName, null);
    }

    /**
     * The name of a release's krb5.conf ConfigMap, unique per release so installs never share one.
     *
     * @param releaseName the release; blank for the shared name
     * @return {@code <release>-krb5-conf}
     */
    public static String krb5ConfigMapName(String releaseName) {
        String release = releaseName == null ? "" : releaseName.trim();
        return release.isEmpty() ? "krb5-conf" : release + "-krb5-conf";
    }

    /**
     * Writes the krb5.conf ConfigMap of a Kerberized release, before anything is installed or committed to Git. The
     * one preparation of Kerberos shared by direct and GitOps deploys: the caller sets
     * {@code global.security.kerberos.enabled} and {@code configMapName} only once this returned, so a chart is never
     * pointed at a ConfigMap that does not exist.
     *
     * @param namespace    the release namespace
     * @param releaseName  the release
     * @param contextKrb5  the krb5.conf of the selected platform context, or {@code null} for this host's
     *                     /etc/krb5.conf
     * @return the ConfigMap name
     * @throws IllegalStateException when no krb5.conf can be found, or the ConfigMap cannot be written, with what to do
     */
    public String prepareKrb5ConfConfigMap(String namespace, String releaseName, String contextKrb5) {
        String configMapName = krb5ConfigMapName(releaseName);
        boolean written;
        try {
            written = ensureKrb5ConfConfigMap(namespace, configMapName, contextKrb5, releaseName);
        } catch (RuntimeException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new IllegalStateException("Kerberos is enabled for this deploy but its krb5.conf ConfigMap "
                    + configMapName + " could not be written in namespace " + namespace + ": "
                    + (cause.getMessage() != null ? cause.getMessage() : cause.toString()), e);
        }
        if (!written) {
            // Fails now with what to do, rather than letting the pod fail later with the opaque
            // "MountVolume.SetUp failed ... configmap <release>-krb5-conf not found".
            throw new IllegalStateException(
                    "Kerberos is enabled for this deploy but no krb5.conf could be found: the selected "
                    + "platform context has no krb5.conf and this Ambari host has no /etc/krb5.conf. "
                    + "For a backend in a different Kerberos realm (e.g. CDP), paste that realm's krb5.conf "
                    + "into the platform context — Contexts → <your context> → Kerberos → krb5.conf — "
                    + "then redeploy. (Expected ConfigMap: " + configMapName + " in namespace "
                    + namespace + ".)");
        }
        return configMapName;
    }

    /**
     * Same as {@link #ensureKrb5ConfConfigMap(String, String)}, but when {@code krb5Override}
     * is non-blank the ConfigMap is built from that content (supplied by the selected external
     * platform context's {@code kerberos.krb5Conf}) instead of the host's /etc/krb5.conf.
     * Used when a service is deployed against a backend (e.g. CDP) whose Kerberos realm differs
     * from the Ambari-hosting cluster.
     */
    public boolean ensureKrb5ConfConfigMap(String namespace, String configMapName, String krb5Override) {
        return ensureKrb5ConfConfigMap(namespace, configMapName, krb5Override, null);
    }

    /**
     * Same as {@link #ensureKrb5ConfConfigMap(String, String, String)}, for the krb5.conf ConfigMap of
     * {@code releaseName}, which gets the release labels so the uninstall of the release removes it.
     *
     * @param releaseName the release the ConfigMap is for; null for one shared by the namespace, left unlabelled
     */
    public boolean ensureKrb5ConfConfigMap(String namespace, String configMapName, String krb5Override,
                                           String releaseName) {
        final boolean fromContext = (krb5Override != null && !krb5Override.isBlank());
        final String krb5Path = "/etc/krb5.conf";
        File f = new File(krb5Path);

        if (!fromContext && (!f.exists() || !f.isFile())) {
            LOG.warn("Kerberos enabled but {} not found on this host and no context krb5.conf supplied; skipping krb5.conf ConfigMap creation (cm={})",
                    krb5Path, configMapName);
            return false;
        }

        try {
            String content;
            if (fromContext) {
                LOG.info("Using krb5.conf supplied by the selected platform context to create/update ConfigMap {} in namespace {}",
                        configMapName, namespace);
                content = krb5Override;
            } else {
                LOG.info("Reading Kerberos config from {} to create/update ConfigMap {} in namespace {}",
                        krb5Path, configMapName, namespace);
                content = Files.readString(
                        f.toPath(),
                        StandardCharsets.UTF_8
                );
            }

            // The krb5.conf is mounted into in-cluster pods whose resolver (ndots:5,
            // *.svc.cluster.local search domains) canonicalizes external service hostnames to
            // bogus in-cluster names — which corrupts the Kerberos SPN realm and yields
            // "krbtgt/<svc>.SVC.CLUSTER.LOCAL not found in Kerberos database" on SPNEGO.
            // Force hostname canonicalization OFF so GSSAPI uses the literal host as configured.
            content = hardenKrb5ForInCluster(content);

            Map<String, String> data = new LinkedHashMap<>();
            // key name inside the CM; this is what you mount with subPath: "krb5.conf"
            data.put("krb5.conf", content);

            Map<String, String> labels = new LinkedHashMap<>();
            labels.put("managed-by", "ambari-k8s-view");
            labels.put("purpose", "kerberos-krb5-conf");
            labels.putAll(KdpsReleaseObjects.labels(releaseName));

            Map<String, String> annotations = new LinkedHashMap<>();
            annotations.put("managed-at", java.time.Instant.now().toString());
            if (labels.containsKey(KdpsReleaseObjects.LABEL_RELEASE)) {
                annotations.putAll(KdpsReleaseObjects.annotations(namespace));
            }

            this.kubernetesService.createNamespace(namespace);
            this.kubernetesService.createOrUpdateConfigMap(
                    namespace,
                    configMapName,
                    data,
                    labels,
                    annotations
            );

            LOG.info("Successfully created/updated krb5.conf ConfigMap {} in namespace {} (source={})",
                    configMapName, namespace, fromContext ? "platform-context" : krb5Path);
            return true;
        } catch (Exception ex) {
            LOG.error("Failed to create/update krb5.conf ConfigMap {} in namespace {}: {}",
                    configMapName, namespace, ex.toString(), ex);
            throw new RuntimeException("Unable to create krb5.conf ConfigMap", ex);
        }
    }

    /**
     * Ensure a krb5.conf staged for in-cluster pods disables DNS-based hostname
     * canonicalization (both forward {@code dns_canonicalize_hostname} and reverse
     * {@code rdns}). Inside Kubernetes the pod resolver rewrites external service
     * hostnames to {@code *.svc.cluster.local} names, which would otherwise produce a
     * bogus Kerberos SPN realm and break SPNEGO against backends like HiveServer2.
     * It also forces Kerberos over TCP ({@code udp_preference_limit = 1}): a KDC's answer that
     * carries a ticket is often larger than one packet, and container networks (the user-mode
     * network of OpenShift Local among them) drop the fragments of a UDP reply, so a login from a
     * pod times out ("Receive timed out") while the same login on a host works. Every KDC serves
     * TCP on port 88. Keys already present in {@code [libdefaults]} are forced to these values;
     * missing keys are inserted; a missing section is prepended.
     */
    static String hardenKrb5ForInCluster(String content) {
        if (content == null || content.isBlank()) {
            return "[libdefaults]\n    dns_canonicalize_hostname = false\n    rdns = false\n    udp_preference_limit = 1\n";
        }
        List<String> out = new ArrayList<>();
        boolean inLib = false, sawLib = false, canonSet = false, rdnsSet = false, udpSet = false;
        for (String line : content.split("\n", -1)) {
            String t = line.trim();
            boolean header = t.startsWith("[") && t.endsWith("]");
            if (inLib && header) {
                if (!canonSet) out.add("    dns_canonicalize_hostname = false");
                if (!rdnsSet)  out.add("    rdns = false");
                if (!udpSet)   out.add("    udp_preference_limit = 1");
                inLib = false;
            }
            if (header && t.equalsIgnoreCase("[libdefaults]")) {
                inLib = true;
                sawLib = true;
                out.add(line);
                continue;
            }
            if (inLib && t.contains("=")) {
                String key = t.substring(0, t.indexOf('=')).trim().toLowerCase();
                if (key.equals("dns_canonicalize_hostname")) { out.add("    dns_canonicalize_hostname = false"); canonSet = true; continue; }
                if (key.equals("rdns"))                       { out.add("    rdns = false");                       rdnsSet = true;  continue; }
                if (key.equals("udp_preference_limit"))       { out.add("    udp_preference_limit = 1");           udpSet = true;   continue; }
            }
            out.add(line);
        }
        if (inLib) {
            if (!canonSet) out.add("    dns_canonicalize_hostname = false");
            if (!rdnsSet)  out.add("    rdns = false");
            if (!udpSet)   out.add("    udp_preference_limit = 1");
        }
        if (!sawLib) {
            List<String> pre = new ArrayList<>(Arrays.asList(
                    "[libdefaults]", "    dns_canonicalize_hostname = false", "    rdns = false",
                    "    udp_preference_limit = 1"));
            pre.addAll(out);
            out = pre;
        }
        return String.join("\n", out);
    }
}
