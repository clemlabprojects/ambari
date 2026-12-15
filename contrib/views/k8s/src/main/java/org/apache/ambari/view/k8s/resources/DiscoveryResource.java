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

package org.apache.ambari.view.k8s.resources;

import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.service.cluster.ClusterRef;
import org.apache.ambari.view.k8s.service.CaRegistryService;
import org.apache.ambari.view.k8s.security.AuthHelper;
import org.apache.ambari.view.k8s.service.KubernetesService;
import org.apache.ambari.view.k8s.store.InstanceSettings;
import org.apache.ambari.view.k8s.utils.AmbariActionClient;
import org.apache.ambari.view.k8s.utils.AmbariLoopbackUrlResolver;
import org.apache.ambari.view.k8s.model.MonitoringDiscoveryResponse;
import org.apache.ambari.view.k8s.model.KedaDiscoveryResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.inject.Inject;
import javax.ws.rs.*;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.UriInfo;
import java.util.*;

public class DiscoveryResource {

    private static final Logger LOG = LoggerFactory.getLogger(DiscoveryResource.class);

    @Inject
    private final ViewContext viewContext;

    private final KubernetesService kubernetesService;
    /** Headers of the request this resource serves: the role check asks Ambari with the caller's credentials. */
    private final HttpHeaders callerHeaders;

    /**
     * Creates the resource for one request.
     *
     * @param viewContext       active Ambari view context
     * @param kubernetesService Kubernetes access of the view
     * @param callerHeaders     headers of the request; {@code null} when unknown
     */
    public DiscoveryResource(ViewContext viewContext, KubernetesService kubernetesService, HttpHeaders callerHeaders) {
        this.viewContext = viewContext;
        this.kubernetesService = kubernetesService;
        this.callerHeaders = callerHeaders;
    }

    @GET
    @Path("/ambari")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverAmbariServices(@QueryParam("serviceType") String serviceType,
                                           @Context HttpHeaders headers,
                                           @Context UriInfo ui) {
        LOG.info("Discovering Ambari services for type: {}", serviceType);
        List<Map<String, String>> results = new ArrayList<>();

        if ("POLARIS".equals(serviceType)) {
            try {
                String ambariBase = AmbariLoopbackUrlResolver.resolveApiBase(viewContext);
                String clusterName = resolveClusterName(ambariBase, headers);
                AmbariActionClient client = new AmbariActionClient(
                        viewContext, ambariBase, clusterName,
                        AmbariActionClient.toAuthHeaders(headers.getRequestHeaders())
                );

                List<String> hosts = client.getComponentHosts(clusterName, "POLARIS", "POLARIS_SERVER");

                // Port: read from polaris-application-properties, fall back to 8181
                String portStr = null;
                try {
                    portStr = client.getDesiredConfigProperty(clusterName, "polaris-application-properties", "quarkus.http.port");
                } catch (Exception ignored) {}
                String port = (portStr != null && !portStr.isBlank()) ? portStr.trim() : "8181";

                for (String host : hosts) {
                    String url = "http://" + host + ":" + port;
                    Map<String, String> item = new HashMap<>();
                    item.put("label", "Polaris (" + host + ":" + port + ")");
                    item.put("value", url);
                    results.add(item);
                }
                if (hosts.isEmpty()) {
                    LOG.warn("No POLARIS_SERVER hosts found in cluster {}", clusterName);
                }
            } catch (Exception e) {
                LOG.error("Failed to discover Polaris", e);
            }
        } else if ("HIVE_SERVER".equals(serviceType)) {
            try {
                String ambariBase = AmbariLoopbackUrlResolver.resolveApiBase(viewContext);
                String clusterName = resolveClusterName(ambariBase, headers);
                AmbariActionClient client = new AmbariActionClient(
                        viewContext, ambariBase, clusterName,
                        AmbariActionClient.toAuthHeaders(headers.getRequestHeaders())
                );

                List<String> hosts = client.getComponentHosts(clusterName, "HIVE", "HIVE_SERVER");

                String portStr = null;
                try {
                    portStr = client.getDesiredConfigProperty(clusterName, "hive-site", "hive.server2.thrift.port");
                } catch (Exception ignored) {}
                String port = (portStr != null && !portStr.isBlank()) ? portStr.trim() : "10000";

                for (String host : hosts) {
                    Map<String, String> item = new HashMap<>();
                    item.put("label", "HiveServer2 (" + host + ":" + port + ")");
                    item.put("value", host);
                    item.put("port", port);
                    results.add(item);
                }
                if (hosts.isEmpty()) {
                    LOG.warn("No HIVE_SERVER hosts found in cluster {}", clusterName);
                }
            } catch (Exception e) {
                LOG.error("Failed to discover HiveServer2", e);
            }
        } else if ("ATLAS".equals(serviceType)) {
            try {
                // 1. Resolve correct Ambari Base URL
                String ambariBase = AmbariLoopbackUrlResolver.resolveApiBase(viewContext);
                LOG.info("Using Ambari API Base: {}", ambariBase);

                // 2. Resolve Cluster Name
                String clusterName = resolveClusterName(ambariBase, headers);
                LOG.info("Target Cluster Name: {}", clusterName);

                // 3. Setup Client
                AmbariActionClient client = new AmbariActionClient(
                        viewContext,
                        ambariBase,
                        clusterName,
                        AmbariActionClient.toAuthHeaders(headers.getRequestHeaders())
                );

                // 4. Look up the ATLAS_SERVER host(s) from Ambari
                List<String> hosts = client.getComponentHosts(clusterName, "ATLAS", "ATLAS_SERVER");
                String httpsPort  = client.getDesiredConfigProperty(clusterName,
                        "application-properties", "atlas.server.https.port");
                String httpPort   = client.getDesiredConfigProperty(clusterName,
                        "application-properties", "atlas.server.http.port");
                String tlsEnabled = client.getDesiredConfigProperty(clusterName,
                        "application-properties", "atlas.enableTLS");

                boolean tls = tlsEnabled == null || !tlsEnabled.equalsIgnoreCase("false");
                String scheme = tls ? "https" : "http";
                String port   = tls
                        ? (httpsPort == null || httpsPort.isBlank() ? "21443" : httpsPort.trim())
                        : (httpPort  == null || httpPort.isBlank()  ? "21000" : httpPort.trim());

                // ----- Atlas auth mode (drives KDPS's atlasFederation post-deploy steps) -----
                // Atlas supports several authentication methods simultaneously (any subset
                // of file/kerberos/ldap toggled on). Priority order is "what OM's Atlas
                // connector can authenticate with most reliably":
                //   1. file (basic) — OM's Atlas connector accepts username+password directly
                //   2. ldap         — same wire shape (basic), creds typed by operator
                //   3. kerberos     — OM Atlas connector has no first-class Kerberos mode;
                //                     using it requires a SPNEGO-fronted Atlas or a sidecar
                //                     proxy. Treat as last resort.
                // The KDPS UI surfaces the resolved mode read-only so the operator sees
                // which credential path will be wired by the post-deploy steps.
                String kerberosOn = client.getDesiredConfigProperty(clusterName,
                        "application-properties", "atlas.authentication.method.kerberos");
                String ldapOn     = client.getDesiredConfigProperty(clusterName,
                        "application-properties", "atlas.authentication.method.ldap");
                String fileOn     = client.getDesiredConfigProperty(clusterName,
                        "application-properties", "atlas.authentication.method.file");
                String authMode;
                if ("true".equalsIgnoreCase(fileOn != null ? fileOn.trim() : "")) {
                    authMode = "basic";
                } else if ("true".equalsIgnoreCase(ldapOn != null ? ldapOn.trim() : "")) {
                    authMode = "ldap";
                } else if ("true".equalsIgnoreCase(kerberosOn != null ? kerberosOn.trim() : "")) {
                    authMode = "kerberos";
                } else {
                    authMode = "none";
                }

                // ----- Atlas authorization (ACL) mode -----
                // `atlas-ranger` → the Atlas-Ranger plugin pulls policies from Ranger Admin.
                // `simple` (or unset) → file-based atlas-simple-authz-policy.json.
                String authzImpl = client.getDesiredConfigProperty(clusterName,
                        "application-properties", "atlas.authorizer.impl");
                String aclMode = (authzImpl != null && authzImpl.trim().toLowerCase().contains("ranger"))
                        ? "ranger" : "simple";

                // ----- Kerberos realm (only relevant when authMode == kerberos) -----
                // The OM ingestion-bot principal KDPS already provisions follows
                // `oma-ing-<namespace>@<realm>` — we surface the realm so the wizard
                // can show the expected principal pattern.
                String krbRealm = client.getDesiredConfigProperty(clusterName,
                        "kerberos-env", "realm");

                if (hosts != null) {
                    for (String h : hosts) {
                        String url = scheme + "://" + h + ":" + port;
                        Map<String, String> item = new HashMap<>();
                        item.put("label", "Atlas (" + url + ")");
                        item.put("value", url);
                        // Enrichment used by the atlasFederation wizard + post-deploy dispatch
                        item.put("authMode", authMode);
                        item.put("aclMode", aclMode);
                        item.put("managedBy", "ambari");
                        if (krbRealm != null && !krbRealm.isBlank()) {
                            item.put("kerberosRealm", krbRealm.trim());
                        }
                        results.add(item);
                    }
                }
                if (results.isEmpty()) {
                    LOG.warn("No ATLAS_SERVER hosts found in cluster {}", clusterName);
                }
                LOG.info("Discovered Atlas: authMode={}, aclMode={}, realm={}, instances={}",
                        authMode, aclMode, krbRealm, results.size());
            } catch (Exception e) {
                LOG.error("Failed to discover Atlas", e);
            }
        } else if ("RANGER".equals(serviceType)) {
            // Discover Ranger Admin URL from this Ambari cluster, when Ranger is part
            // of the ODP stack. Returns an empty list when Ranger isn't installed —
            // the wizard falls back to the URL-override field so operators can point
            // at an external Ranger.
            try {
                String ambariBase = AmbariLoopbackUrlResolver.resolveApiBase(viewContext);
                String clusterName = resolveClusterName(ambariBase, headers);
                AmbariActionClient client = new AmbariActionClient(
                        viewContext,
                        ambariBase,
                        clusterName,
                        AmbariActionClient.toAuthHeaders(headers.getRequestHeaders())
                );

                List<String> hosts = client.getComponentHosts(clusterName, "RANGER", "RANGER_ADMIN");
                // Default Ranger ports: 6080 (http) / 6182 (https). The desired port lives
                // in ranger-admin-site under the canonical http/https keys; the TLS toggle
                // is `ranger.service.https.attrib.ssl.enabled`. Be tolerant of missing keys
                // — a freshly-bootstrapped Ranger may not have all properties yet.
                String httpsPort = client.getDesiredConfigProperty(clusterName,
                        "ranger-admin-site", "ranger.service.https.port");
                String httpPort = client.getDesiredConfigProperty(clusterName,
                        "ranger-admin-site", "ranger.service.http.port");
                String tlsEnabled = client.getDesiredConfigProperty(clusterName,
                        "ranger-admin-site", "ranger.service.https.attrib.ssl.enabled");

                boolean tls = tlsEnabled != null && tlsEnabled.equalsIgnoreCase("true");
                String scheme = tls ? "https" : "http";
                String port = tls
                        ? (httpsPort == null || httpsPort.isBlank() ? "6182" : httpsPort.trim())
                        : (httpPort == null || httpPort.isBlank() ? "6080" : httpPort.trim());

                if (hosts != null) {
                    for (String h : hosts) {
                        String url = scheme + "://" + h + ":" + port;
                        Map<String, String> item = new HashMap<>();
                        item.put("label", "Ranger Admin (" + url + ")");
                        item.put("value", url);
                        results.add(item);
                    }
                }
                if (results.isEmpty()) {
                    LOG.warn("No RANGER_ADMIN hosts found in cluster {} — operator can override the URL for external Ranger", clusterName);
                }
            } catch (Exception e) {
                // Same fail-open pattern as the ATLAS branch: an unreachable Ambari
                // shouldn't block the wizard from rendering — operators with an
                // external Ranger can still type the URL into the override field.
                LOG.error("Failed to discover Ranger Admin", e);
            }
        } else if ("HIVE_METASTORE".equals(serviceType)) {
            try {
                // 1. Resolve correct Ambari Base URL
                String ambariBase = AmbariLoopbackUrlResolver.resolveApiBase(viewContext);
                LOG.info("Using Ambari API Base: {}", ambariBase);

                // 2. Resolve Cluster Name
                String clusterName = resolveClusterName(ambariBase, headers);
                LOG.info("Target Cluster Name: {}", clusterName);

                // 3. Setup Client
                AmbariActionClient client = new AmbariActionClient(
                        viewContext,
                        ambariBase,
                        clusterName,
                        AmbariActionClient.toAuthHeaders(headers.getRequestHeaders())
                );

                // 4. Fetch Hive URIs
                String uris = client.getDesiredConfigProperty(clusterName, "hive-site", "hive.metastore.uris");

                if (uris != null && !uris.isBlank()) {
                    String[] uriList = uris.split(",");
                    for (int i = 0; i < uriList.length; i++) {
                        Map<String, String> item = new HashMap<>();
                        String uri = uriList[i].trim();
                        item.put("label", "Hive Metastore (" + uri + ")");
                        item.put("value", uri);
                        results.add(item);
                    }
                } else {
                    LOG.warn("No hive.metastore.uris found in hive-site for cluster {}", clusterName);
                }
            } catch (Exception e) {
                LOG.error("Failed to discover Hive Metastore", e);
                // Return empty list on failure so UI doesn't crash
            }
        }

        return Response.ok(results).build();
    }

    @GET
    @Path("/k8s")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverK8sServices(@QueryParam("label") String label) {
        try {
            List<Map<String, String>> services = kubernetesService.listServicesByLabel(label);
            return Response.ok(services).build();
        } catch (Exception e) {
            LOG.error("Failed to discover K8s services", e);
            return Response.serverError().entity(Collections.singletonMap("error", e.getMessage())).build();
        }
    }

    /**
     * Whether the Ambari server can reach a Polaris release KDPS installed, named as the install wizard's picker gives it
     * ({@code <service>.<namespace>.svc[.cluster.local]}) or as {@code <namespace>/<release>}: always from inside the
     * cluster; from outside only through a Route or Ingress that publishes its Service. The wizard asks when leaving
     * Chart Settings, so a deploy that would stop at the Polaris step is not started.
     */
    @GET
    @Path("/polaris-reachability")
    @Produces(MediaType.APPLICATION_JSON)
    public Response polarisReachability(@QueryParam("ref") String ref) {
        String[] service = polarisServiceOf(ref);
        if (service == null) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Collections.singletonMap("error",
                    "'" + ref + "' names no Polaris Service (<service>.<namespace>.svc or <namespace>/<release>).")).build();
        }
        try {
            Map<String, Object> out = new java.util.LinkedHashMap<>();
            boolean inCluster = kubernetesService.isAmbariInsideCluster();
            out.put("ambariInCluster", inCluster);
            String url = inCluster ? null : kubernetesService.externalBaseUrlOfService(service[0], service[1]);
            String refusal = inCluster ? null : url == null
                    ? org.apache.ambari.view.k8s.service.PolarisProvisioningService.notPublishedMessage(service[0], service[1])
                    : org.apache.ambari.view.k8s.service.PolarisProvisioningService.unresolvableMessage(service[0], service[1], url);
            out.put("reachable", refusal == null);
            if (url != null) out.put("url", url);
            if (refusal != null) out.put("message", refusal);
            return Response.ok(out).build();
        } catch (Exception e) {
            LOG.error("Failed to check how the Ambari server reaches Polaris {}", ref, e);
            return Response.serverError().entity(Collections.singletonMap("error", e.getMessage())).build();
        }
    }

    /** {@code [namespace, service]} of a Polaris reference, or {@code null} when it is not one. */
    static String[] polarisServiceOf(String ref) {
        String r = ref == null ? "" : ref.trim();
        java.util.regex.Matcher host = java.util.regex.Pattern.compile("^([^./]+)\\.([^./]+)\\.svc(\\..*)?(:\\d+)?$").matcher(r);
        if (host.matches()) return new String[] { host.group(2), host.group(1) };
        String[] parts = r.split("/", 2);
        String dns1123 = "[a-z0-9]([-a-z0-9]*[a-z0-9])?";
        return parts.length == 2 && parts[0].matches(dns1123) && parts[1].matches(dns1123) ? parts : null;
    }

    /**
     * Discover cert-manager.io ClusterIssuer / Issuer resources. Returns ready issuers
     * (status.conditions[type=Ready,status=True]) by default; pass {@code ?includeNotReady=true}
     * to surface all of them with their status. Form fields of type
     * {@code cluster-issuer-discovery} consume this.
     */
    @GET
    @Path("/cluster-issuers")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverClusterIssuers(@QueryParam("includeNotReady") boolean includeNotReady) {
        try {
            List<Map<String, Object>> items = kubernetesService.listClusterIssuers(includeNotReady);
            // Reshape to the {label, value, ...metadata} contract used by ServiceSelect.
            List<Map<String, String>> out = new ArrayList<>(items.size());
            for (Map<String, Object> i : items) {
                Map<String, String> e = new HashMap<>();
                String name = String.valueOf(i.getOrDefault("name", ""));
                boolean ready = Boolean.TRUE.equals(i.get("ready"));
                String kind = String.valueOf(i.getOrDefault("kind", "ClusterIssuer"));
                String type = String.valueOf(i.getOrDefault("type", "unknown"));
                e.put("label", name + " (" + kind + ", " + type + (ready ? "" : ", not-ready") + ")");
                e.put("value", name);
                e.put("kind", kind);
                e.put("type", type);
                e.put("ready", String.valueOf(ready));
                out.add(e);
            }
            return Response.ok(out).build();
        } catch (Exception e) {
            LOG.error("Failed to discover cert-manager issuers", e);
            return Response.serverError().entity(Collections.singletonMap("error", e.getMessage())).build();
        }
    }

    /**
     * Discover external-secrets.io SecretStore / ClusterSecretStore resources. Returns
     * ready stores by default; the {@code provider} field is inferred from the spec
     * (vault / aws / gcp / azurekv / kubernetes / ...). Form fields of type
     * {@code secret-store-discovery} consume this.
     */
    @GET
    @Path("/secret-stores")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverSecretStores(@QueryParam("includeNotReady") boolean includeNotReady) {
        try {
            List<Map<String, Object>> items = kubernetesService.listSecretStores(includeNotReady);
            List<Map<String, String>> out = new ArrayList<>(items.size());
            for (Map<String, Object> i : items) {
                Map<String, String> e = new HashMap<>();
                String name = String.valueOf(i.getOrDefault("name", ""));
                Object nsRaw = i.get("namespace");
                String ns = (nsRaw == null || "null".equals(String.valueOf(nsRaw))) ? "" : String.valueOf(nsRaw);
                String kind = String.valueOf(i.getOrDefault("kind", "ClusterSecretStore"));
                String provider = String.valueOf(i.getOrDefault("provider", "unknown"));
                boolean ready = Boolean.TRUE.equals(i.get("ready"));
                e.put("label", name + (ns.isEmpty() ? "" : " (" + ns + ")") + " — " + provider + (ready ? "" : ", not-ready"));
                e.put("value", name);
                e.put("kind", kind);
                e.put("namespace", ns);
                e.put("provider", provider);
                e.put("ready", String.valueOf(ready));
                out.add(e);
            }
            return Response.ok(out).build();
        } catch (Exception e) {
            LOG.error("Failed to discover external-secrets stores", e);
            return Response.serverError().entity(Collections.singletonMap("error", e.getMessage())).build();
        }
    }

    /**
     * Discover Kubernetes Secrets matching a label selector. Used by service.json
     * form fields of type "secret-discovery" — e.g. the Company CA picker in
     * KDPS/_shared/ingress.json populates from this endpoint (CA secrets carry
     * label ambari.clemlab.com/resource-type=issuing-ca in the ambari-pki namespace).
     *
     * Accepts:
     *   ?label=key=value   selector "key=value"
     *   ?label=key         existence-only selector (any value)
     *
     * Returns the same {label, value} shape as /api/discovery/k8s so the UI can
     * reuse ServiceSelect rendering with only a `lookupResource` switch.
     */
    @GET
    @Path("/secrets")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverK8sSecrets(@QueryParam("label") String label,
                                       @QueryParam("namespace") String namespace) {
        // Secret names (never their content) for the deploy wizard's Secret pickers: operators need them to
        // deploy, read-only users do not.
        new AuthHelper(viewContext, callerHeaders).checkWritePermission();
        try {
            List<Map<String, String>> secrets;
            if (namespace != null && !namespace.isBlank()) {
                // Namespace-scoped, LABEL-LESS listing: surface every user-selectable Secret in the
                // release namespace so an operator can pick a hand-created one (e.g. an external
                // Kerberos keytab Secret that carries no KDPS label). Used by service.json
                // "secret-discovery" fields that declare no lookupLabel.
                LOG.info("/discovery/secrets: listing user-selectable secrets in namespace '{}'", namespace);
                secrets = kubernetesService.listSecretsInNamespace(namespace);
            } else if (CaRegistryService.PICKER_SELECTOR.equals(label == null ? null : label.trim())) {
                // The Company CA picker: the view keeps the CAs for every cluster, so they are listed from it
                // whatever cluster the wizard deploys to. The value is the CA's identifier, as earlier pickers sent.
                List<Map<String, String>> items = new ArrayList<>();
                for (CaRegistryService.CaEntry ca : new CaRegistryService(viewContext,
                        KubernetesService.get(viewContext, ClusterRef.DEFAULT)).list()) {
                    Map<String, String> entry = new HashMap<>();
                    entry.put("label", ca.caName() + " (" + ca.subject() + ")");
                    entry.put("value", ca.secretName());
                    entry.put("description", ca.description() == null ? "" : ca.description());
                    items.add(entry);
                }
                return Response.ok(items).build();
            } else if (label != null && !label.isBlank()) {
                // Label-based, cross-namespace lookup.
                String key = label;
                String value = null;
                int eq = label.indexOf('=');
                if (eq > 0) {
                    key = label.substring(0, eq);
                    value = label.substring(eq + 1);
                }
                secrets = kubernetesService.listSecretsByLabel(key, value);
            } else {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Collections.singletonMap("error",
                                "provide either a 'label' selector or a 'namespace' to list secrets"))
                        .build();
            }
            // Rewrite into the {label, value} contract ServiceSelect expects.
            List<Map<String, String>> items = new ArrayList<>(secrets.size());
            for (Map<String, String> s : secrets) {
                String name = s.getOrDefault("name", "");
                String ns = s.getOrDefault("namespace", "");
                Map<String, String> entry = new HashMap<>();
                entry.put("label", name + (ns.isBlank() ? "" : " (" + ns + ")"));
                entry.put("value", name);
                entry.put("namespace", ns);
                entry.put("description", s.getOrDefault("description", ""));
                items.add(entry);
            }
            return Response.ok(items).build();
        } catch (Exception e) {
            LOG.error("Failed to discover K8s secrets", e);
            return Response.serverError().entity(Collections.singletonMap("error", e.getMessage())).build();
        }
    }

    /**
     * Discover monitoring stack (kube-prometheus-stack) deployment to provide namespace/release info to charts.
     * This endpoint only reads cluster state — it never triggers an install.
     * If the service is found healthy after a prior FAILED bootstrap, the state is self-healed to COMPLETED.
     * If the service is not yet found, the stored bootstrap state (RUNNING/FAILED/SKIPPED) is returned so
     * the UI can show meaningful progress rather than a generic 404.
     */
    @GET
    @Path("/monitoring/prometheus")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverMonitoringPrometheus() {
        try {
            var info = kubernetesService.discoverAndHealMonitoringState();
            InstanceSettings settings = new InstanceSettings(viewContext);
            String state = settings.get("monitoring.bootstrap.state");
            String message = settings.get("monitoring.bootstrap.message");
            if (info == null) {
                // Bootstrap in progress or not started — return stored state so UI shows RUNNING/FAILED badge.
                return Response.ok(new MonitoringDiscoveryResponse(null, null, null, state, message)).build();
            }
            MonitoringDiscoveryResponse found = new MonitoringDiscoveryResponse(info.namespace(), info.release(), info.url(), state, message);
            found.serviceMonitorLabels = info.serviceMonitorLabels();
            found.warning = info.warning();
            // Only an in-cluster address may go into the deploy (an Ambari-property URL is for the view itself).
            found.queryUrl = info.inCluster() ? info.url() : null;
            if (kubernetesService.isOpenShiftCluster()) {
                found.userWorkloadMonitoring = kubernetesService.userWorkloadMonitoringEnabled();
            }
            return Response.ok(found).build();
        } catch (Exception e) {
            LOG.error("Failed to discover monitoring stack", e);
            return Response.serverError().entity(Collections.singletonMap("error", e.getMessage())).build();
        }
    }

    /**
     * Discover an existing KEDA operator (autoscaling) so the Trino deploy can reuse it instead of
     * installing a conflicting one. Read-only; never installs. Detection is CRD/operator-based, so it
     * finds KEDA regardless of the namespace the initial operators put it in (incl. the OpenShift
     * Custom Metrics Autoscaler in openshift-keda).
     */
    @GET
    @Path("/keda")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverKeda() {
        try {
            return Response.ok(kubernetesService.discoverKeda()).build();
        } catch (Exception e) {
            LOG.error("Failed to discover KEDA", e);
            return Response.serverError().entity(Collections.singletonMap("error", e.getMessage())).build();
        }
    }

    /**
     * Advertise backend feature flags to the UI so it can enable/disable flows (e.g., Flux GitOps).
     * FLUX_GITOPS is enabled when Flux controllers are detected in the cluster (flux-system namespace).
     */
    @GET
    @Path("/features")
    @Produces(MediaType.APPLICATION_JSON)
    public Response discoverFeatures() {
        Map<String, Object> features = new LinkedHashMap<>();
        boolean fluxPresent = isFluxInstalled();
        if (fluxPresent) {
            features.put("supportedDeploymentModes", List.of("DIRECT_HELM", "FLUX_GITOPS"));
            features.put("defaultDeploymentMode", "DIRECT_HELM");
        } else {
            features.put("supportedDeploymentModes", List.of("DIRECT_HELM"));
            features.put("defaultDeploymentMode", "DIRECT_HELM");
        }
        features.put("fluxGitopsSupported", fluxPresent);
        return Response.ok(features).build();
    }

    /**
     * Detect whether Flux is installed by checking for the helm-controller Deployment in flux-system.
     */
    private boolean isFluxInstalled() {
        try {
            var deploy = kubernetesService.getClient()
                    .apps().deployments()
                    .inNamespace("flux-system")
                    .withName("helm-controller")
                    .get();
            return deploy != null;
        } catch (Exception e) {
            LOG.debug("Flux detection failed (cluster may be unconfigured): {}", e.getMessage());
            return false;
        }
    }

    // -- Private Helpers --

    private String resolveClusterName(String ambariApiBase, HttpHeaders headers) throws Exception {
        if (viewContext.getCluster() != null) {
            return viewContext.getCluster().getName();
        }

        // Auto-discovery
        AmbariActionClient client = new AmbariActionClient(
                viewContext,
                ambariApiBase,
                AmbariActionClient.toAuthHeaders(headers.getRequestHeaders())
        );

        List<String> clusters = client.listClusters();
        if (clusters.isEmpty()) throw new IllegalStateException("No clusters found");

        // Prefer "ambari.cluster.preferred" if set
        String preferred = viewContext.getProperties().get("ambari.cluster.preferred");
        if (preferred != null && !preferred.isBlank()) {
            for(String c : clusters) {
                if (c.equalsIgnoreCase(preferred)) return c;
            }
        }

        return clusters.get(0);
    }
}
