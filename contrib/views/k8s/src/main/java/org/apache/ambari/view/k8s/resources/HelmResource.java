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

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import com.marcnuri.helm.Release;

import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.service.cluster.ClusterRef;
import org.apache.ambari.view.k8s.service.cluster.ProtectedClusters;
import org.apache.ambari.view.k8s.model.HelmReleaseDTO;
import org.apache.ambari.view.k8s.model.ReleaseEndpointDTO;
import org.apache.ambari.view.k8s.model.HelmReleasesResponse;
import org.apache.ambari.view.k8s.requests.HelmDeployRequest;
import org.apache.ambari.view.k8s.requests.HelmUpgradeRequest;
import org.apache.ambari.view.k8s.security.AuthHelper;
import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.apache.ambari.view.k8s.service.*;
import org.apache.ambari.view.k8s.service.deployment.FluxGitOpsBackend;
import org.apache.ambari.view.k8s.service.deployment.ReleaseHeldInGitException;
import org.apache.ambari.view.k8s.service.helm.HelmClientDefault;
import org.apache.ambari.view.k8s.service.helm.HelmOperationRegistry;
import org.apache.ambari.view.k8s.store.K8sReleaseEntity;
import org.apache.ambari.view.k8s.store.ProvisioningLedger;
import org.apache.ambari.view.k8s.service.PathConfig;
import org.apache.ambari.view.k8s.service.CommandService;
import org.apache.ambari.view.k8s.utils.AmbariLoopbackUrlResolver;

import javax.inject.Inject;
import javax.ws.rs.*;
import javax.ws.rs.ForbiddenException;
import javax.ws.rs.core.Context;
import javax.ws.rs.core.MediaType;
import javax.ws.rs.core.Response;
import javax.ws.rs.core.HttpHeaders;
import javax.ws.rs.core.UriBuilder;
import javax.ws.rs.core.UriInfo;
import java.net.URI;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * REST resource for Helm operations (list/deploy/upgrade/rollback).
 * Keeps a short-lived cache of release listings to avoid hammering the cluster
 * on frequent UI polling. Stateless otherwise; thread-safe because state is confined
 * to static cache or request scope.
 */
@Path("/helm")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
public class HelmResource {

    private static final Logger LOG = LoggerFactory.getLogger(HelmResource.class);

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Inject
    private ViewContext viewContext;

    @Inject
    private ViewConfigurationService configService;

    private final KubernetesService kubernetesService;
    private final FluxGitOpsBackend fluxGitOpsBackend;
    private final CommandService commandService;
    private final ReleaseMetadataService releaseMetadataService;
    private final AuthHelper authHelper;
    /** The Kubernetes cluster whose releases this resource lists and changes. */
    private final ClusterRef cluster;
    /** The cluster's name as the operator typed it, which an action on a protected cluster needs. */
    private final String confirmCluster;

    // Lightweight in-memory cache for releases to avoid hammering Helm/K8s on frequent polls
    private static final Map<String, CachedReleases> RELEASE_CACHE = new ConcurrentHashMap<>();
    private static final long RELEASE_CACHE_TTL_MILLIS = 10_000; // 10s


    /**
     * Creates the resource of the default cluster for one request.
     *
     * @param context       active Ambari view context
     * @param callerHeaders headers of the request; the role check asks Ambari with the caller's credentials
     */
    public HelmResource(ViewContext context, HttpHeaders callerHeaders) {
        this(context, callerHeaders, ClusterRef.DEFAULT);
    }

    /**
     * Creates the resource for one request, acting on the releases of one cluster.
     *
     * @param context       active Ambari view context
     * @param callerHeaders headers of the request; the role check asks Ambari with the caller's credentials
     * @param cluster       the cluster whose releases are listed and changed
     */
    public HelmResource(ViewContext context, HttpHeaders callerHeaders, ClusterRef cluster) {
        this(context, callerHeaders, cluster, null);
    }

    /**
     * Creates the resource for one request, acting on the releases of one cluster.
     *
     * @param context        active Ambari view context
     * @param callerHeaders  headers of the request; the role check asks Ambari with the caller's credentials
     * @param cluster        the cluster whose releases are listed and changed
     * @param confirmCluster the cluster's name as the operator typed it ({@link ProtectedClusters#PARAM}); an
     *                       uninstall, rollback or upgrade on a protected cluster needs it
     */
    public HelmResource(ViewContext context, HttpHeaders callerHeaders, ClusterRef cluster, String confirmCluster) {
        this.viewContext = context;
        this.cluster = java.util.Objects.requireNonNull(cluster, "cluster");
        this.confirmCluster = confirmCluster;
        this.configService = new ViewConfigurationService(viewContext, cluster);
        this.kubernetesService = KubernetesService.get(viewContext, cluster);
        this.fluxGitOpsBackend = new FluxGitOpsBackend(new PathConfig(viewContext).workDir(), this.kubernetesService,
                viewContext, cluster);
        this.commandService = CommandService.get(viewContext, cluster);
        this.releaseMetadataService = new ReleaseMetadataService(viewContext, cluster);
        this.authHelper = new AuthHelper(viewContext, callerHeaders);
    }

    /** The cluster this resource acts on; the default one for a resource built without one (a test's). */
    private ClusterRef cluster() {
        return cluster != null ? cluster : ClusterRef.DEFAULT;
    }

    /**
     * Refuses an action on a protected cluster the request does not confirm with the cluster's name.
     *
     * @return the refusal to answer, or {@code null} when the action may go on
     */
    private Response unconfirmed(String action) {
        try {
            ProtectedClusters.require(viewContext, cluster(), confirmCluster, action);
            return null;
        } catch (ProtectedClusters.NotConfirmedException refused) {
            LOG.warn("Refused on a protected cluster: {}", refused.getMessage());
            return refused.response();
        }
    }

    /** Helm, on this resource's cluster. */
    private HelmService helm() {
        return new HelmService(viewContext, cluster());
    }

    /**
     * Health check for a repo id.
     */
    @GET
    @Path("/repos/{id}/check")
    public Response checkRepo(@PathParam("id") String id) {
        authHelper.checkWritePermission();
        try {
            boolean ok = new HelmRepositoryService(viewContext).check(id);
            return Response.ok(Map.of("id", id, "ok", ok)).build();
        } catch (Exception e) {
            return Response.serverError().entity(Map.of("error", e.getMessage())).build();
        }
    }

  /**
   * Trigger monitoring (kube-prometheus-stack) bootstrap using the provided repoId (or default).
   */
  @POST
  @Path("/monitoring/install")
  public Response installMonitoring(@QueryParam("repoId") String repoId,
                                    @QueryParam("force") @DefaultValue("false") boolean force) {
    authHelper.checkWritePermission();
    try {
      var info = kubernetesService.ensureMonitoringInstalled(repoId, force);
      if (info == null) {
        return Response.serverError().entity(Map.of("error", "Monitoring install failed or not configured")).build();
      }
      return Response.ok(Map.of("namespace", info.namespace(), "release", info.release(), "url", info.url())).build();
    } catch (Exception e) {
      return Response.serverError().entity(Map.of("error", e.getMessage())).build();
    }
  }

    /**
     * Reset cached monitoring state (prometheus URL/repoId/bootstrap state) to force re-bootstrap.
     */
    @POST
    @Path("/monitoring/reset")
    public Response resetMonitoring() {
        authHelper.checkWritePermission();
        try {
            kubernetesService.resetMonitoringCache();
            return Response.ok(Map.of("status", "reset")).build();
        } catch (Exception e) {
            return Response.serverError().entity(Map.of("error", e.getMessage())).build();
        }
    }

    private String getKubeconfigContents() {
        return configService.getKubeconfigContents();
    }

    /**
     * List all Helm releases across the cluster, optionally filtered by namespace.
     * Results are paginated; each entry is enriched with metadata, status, endpoints,
     * and version information resolved in parallel.
     *
     * @param namespace optional Kubernetes namespace to filter results; lists all namespaces when null
     * @param limit     maximum number of releases to return per page
     * @param offset    zero-based index of the first result to return
     * @return paginated response containing release DTOs and total count
     */
    @GET
    @Path("/releases")
    public HelmReleasesResponse list(@QueryParam("namespace") String namespace,
                                     @QueryParam("limit") @DefaultValue("50") int limit,
                                     @QueryParam("offset") @DefaultValue("0") int offset,
                                     @QueryParam("managedOnly") @DefaultValue("false") boolean managedOnly) {
        final GlobalConfigService globalConfigService = new GlobalConfigService();
        final String currentGlobalFingerprint = globalConfigService.fingerprint();
        final SecurityProfileService securityProfileService = new SecurityProfileService(viewContext);

        // The rows and the "deployed by KDPS" label come from the metadata of Helm's release Secrets: one request
        // without any payload, where "helm list" downloads and unpacks every revision of every release. The label
        // (KubernetesService.tagHelmReleaseSecrets) is read from the cluster, so a release still shows in the default
        // view when the view's own record of it is missing (view rebuilt or redeployed, another cluster).
        final List<HelmReleaseDTO> listed = new ArrayList<>();
        final java.util.Set<String> kdpsManaged = new java.util.HashSet<>();
        List<HelmReleaseIndex.Listed> indexed = indexedReleases(namespace);
        if (indexed != null) {
            for (HelmReleaseIndex.Listed r : indexed) {
                listed.add(HelmReleaseDTO.from(r));
                if (r.kdpsManaged) kdpsManaged.add(r.namespace + "/" + r.name);
            }
        } else {
            // Helm's own listing, as before: when the Secrets' metadata could not be read.
            List<Release> releases = helmReleases(namespace);
            // Scoped to the namespaces of the releases (NOT cluster-wide) so a namespace-scoped view ServiceAccount
            // can read it; a cluster-wide query would 403 and hide every release. Built from ALL releases, not just
            // one page, so the managed set is complete. Empty on error: we degrade to the view's records.
            final java.util.Set<String> listedNamespaces = new java.util.HashSet<>();
            for (Release r : releases) {
                if (r.getNamespace() != null && !r.getNamespace().isEmpty()) listedNamespaces.add(r.getNamespace());
                listed.add(HelmReleaseDTO.from(r));
            }
            if (namespace != null && !namespace.isEmpty()) listedNamespaces.add(namespace);
            kdpsManaged.addAll(kubernetesService.listKdpsManagedReleaseKeys(listedNamespaces));
        }

        // Compute the "managed by the UI" flag for EVERY release and, for the default (managed-only)
        // view, filter BEFORE paginating. Paginating first and filtering the page hid managed releases
        // that sort past the first page — e.g. superset/trino on a 38-release cluster where the first
        // page held none. Metadata is captured here and reused in the loop below (no second lookup).
        final java.util.Map<String, K8sReleaseEntity> metaByKey = new java.util.HashMap<>();
        final List<HelmReleaseDTO> effective = new ArrayList<>();
        for (HelmReleaseDTO r : listed) {
            String key = r.namespace + "/" + r.name;
            K8sReleaseEntity md = releaseMetadataService.find(r.namespace, r.name);
            metaByKey.put(key, md);
            boolean managed = kdpsManaged.contains(key) || (md != null && md.isManagedByUi());
            if (!managedOnly || managed) {
                effective.add(r);
            }
        }
        // GitOps releases Helm does not list yet (a pull request not merged, a branch Flux does not watch, a chart
        // source failing) or no longer lists (a merged removal): listed from their record, before the paging, so the
        // page shows what they wait for, their pull request and their Uninstall.
        final java.util.Set<String> notInHelm = new java.util.HashSet<>();
        // The releases of the cluster this resource acts on, as Helm lists them there.
        final ClusterRef listedCluster = cluster();
        for (HelmReleaseDTO recorded : gitOpsReleasesNotListed(listedCluster, namespace, metaByKey.keySet(),
                recordedReleases())) {
            String key = recorded.namespace + "/" + recorded.name;
            metaByKey.put(key, releaseMetadataService.find(recorded.namespace, recorded.name));
            notInHelm.add(key);
            effective.add(recorded);
        }

        int total = effective.size();
        int from = Math.min(Math.max(offset, 0), total);
        int to = Math.min(from + Math.max(limit, 1), total);
        List<HelmReleaseDTO> page = effective.subList(from, to);

        List<HelmReleaseDTO> releaseList = new ArrayList<>();
        // Use a small thread pool to parallelize heavy lookups (status, endpoints, version).
        final int poolSize = Math.max(2, Math.min(8, page.size()));
        ExecutorService workerPool = Executors.newFixedThreadPool(poolSize);
        List<Future<?>> workerFutures = new ArrayList<>();
        LOG.info("Refreshing Helm releases with parallel workers: {} item(s), pool size {}", page.size(), poolSize);

        for (HelmReleaseDTO releaseDto : page) {

            releaseDto.kubernetesCluster = listedCluster.id();
            boolean kdpsLabelled = kdpsManaged.contains(releaseDto.namespace + "/" + releaseDto.name);
            K8sReleaseEntity metadata = metaByKey.get(releaseDto.namespace + "/" + releaseDto.name);
            if (metadata != null) {
                releaseDto.managedByUi = metadata.isManagedByUi() || kdpsLabelled;
                releaseDto.serviceKey = metadata.getServiceKey();
                releaseDto.platformContextId = metadata.getPlatformContextId();
                releaseDto.truststoreRefs = metadata.getTruststoreRefs();
                releaseDto.catalogRefs = org.apache.ambari.view.k8s.service.TrinoCatalogService.parseRefs(metadata.getCatalogRefsJson());
                releaseDto.repoId = metadata.getRepoId();
                releaseDto.chartRef = metadata.getChartRef();
                releaseDto.restartRequired = ReleaseMetadataService.restartMarked(metadata)
                        || (currentGlobalFingerprint != null
                                && metadata.getGlobalConfigVersion() != null
                                && !currentGlobalFingerprint.equals(metadata.getGlobalConfigVersion()));
                if (metadata.getServiceKey() == null || metadata.getServiceKey().isBlank()) {
                    releaseDto.restartRequired = false;
                }
                releaseDto.securityProfile = metadata.getSecurityProfile();
                releaseDto.noGroupSource = metadata.provisioningLedger().noGroupSource();
                releaseDto.deploymentMode = metadata.getDeploymentMode();
                copyGitRecord(metadata, releaseDto);
                copyKerberosRecord(metadata, releaseDto);

                if (metadata.getSecurityProfile() != null && !metadata.getSecurityProfile().isBlank()) {
                    try {
                        var currentProfile = securityProfileService.resolveProfile(metadata.getSecurityProfile());
                        if (!securityProfileService.matchesFingerprint(currentProfile,
                                metadata.getSecurityProfileHash())) {
                            releaseDto.securityProfileStale = true;
                        }
                    } catch (Exception ex) {
                        LOG.warn("Failed to compare security profile for {}/{}: {}", releaseDto.namespace, releaseDto.name, ex.toString());
                    }
                }

            } else {
                releaseDto.managedByUi = kdpsLabelled;
                releaseDto.restartRequired = false;
            }

            // Heavy work per release in parallel: status, endpoints, version.
            workerFutures.add(workerPool.submit(() -> {
                try {
                    // First, so a failed status or endpoint lookup still leaves the release with a version.
                    releaseDto.version = releaseChartVersion(releaseDto.chart, releaseDto.version,
                            () -> kubernetesService.deployedChartVersion(releaseDto.namespace, releaseDto.name),
                            metadata != null ? metadata.getVersion() : null,
                            metadata != null ? metadata.getDeploymentMode() : null);

                    // So the page offers the Catalogs action only on a Trino release where it can run.
                    if (notInHelm.contains(releaseDto.namespace + "/" + releaseDto.name)) {
                        // Not installed by Flux (yet): there is no coordinator to run it on.
                        releaseDto.catalogManagement = "TRINO".equalsIgnoreCase(releaseDto.serviceKey)
                                ? Boolean.FALSE : null;
                    } else {
                        releaseDto.catalogManagement = catalogManagement(releaseDto.namespace, releaseDto.name,
                                releaseDto.serviceKey,
                                () -> kubernetesService.getHelmReleaseValues(releaseDto.namespace, releaseDto.name));
                    }

                    // Backend-aware status lookup
                    if (metadata != null) {
                        HelmReleaseDTO refreshed = commandService.statusViaBackend(releaseDto.namespace, releaseDto.name, metadata.getDeploymentMode());
                        if (refreshed != null) {
                            if (refreshed.status != null) releaseDto.status = refreshed.status;
                            if (refreshed.message != null) releaseDto.message = refreshed.message;
                            releaseDto.lastAppliedRevision = refreshed.lastAppliedRevision;
                            releaseDto.lastAttemptedRevision = refreshed.lastAttemptedRevision;
                            releaseDto.lastHandledReconcileAt = refreshed.lastHandledReconcileAt;
                            releaseDto.sourceStatus = refreshed.sourceStatus;
                            releaseDto.sourceMessage = refreshed.sourceMessage;
                            releaseDto.sourceName = refreshed.sourceName;
                            releaseDto.sourceNamespace = refreshed.sourceNamespace;
                            releaseDto.reconcileState = refreshed.reconcileState;
                            releaseDto.reconcileMessage = refreshed.reconcileMessage;
                            releaseDto.observedGeneration = refreshed.observedGeneration;
                            releaseDto.desiredGeneration = refreshed.desiredGeneration;
                            releaseDto.staleGeneration = refreshed.staleGeneration;
                            releaseDto.conditions = refreshed.conditions;
                            releaseDto.sourceConditions = refreshed.sourceConditions;
                            releaseDto.lastTransitionTime = refreshed.lastTransitionTime;
                            if (refreshed.gitPrState != null) {
                                releaseDto.gitPrState = refreshed.gitPrState;
                            }
                            if (refreshed.gitPrUrl != null) {
                                releaseDto.gitPrUrl = refreshed.gitPrUrl;
                            }
                            if (refreshed.gitPendingDelete != null) {
                                releaseDto.gitPendingDelete = refreshed.gitPendingDelete;
                            }
                            // A file profile's release applied without Helm: what its workloads say.
                            if (refreshed.installed != null) {
                                releaseDto.installed = refreshed.installed;
                            }
                            releaseDto.runningVersion = refreshed.runningVersion;
                            releaseDto.appliedBy = refreshed.appliedBy;
                        }
                    }
                    // Listed from its GitOps record only: its redeploy actions start from the values KDPS committed.
                    if (notInHelm.contains(releaseDto.namespace + "/" + releaseDto.name)) {
                        releaseDto.valuesHeldInGit =
                                kubernetesService.hasGitHeldValues(releaseDto.namespace, releaseDto.name);
                    }

                    // Endpoints: combine stored endpointsJson and live discovery. Live state is the
                    // truth (it sees chart-managed Ingress with spec.tls[] and picks https://), so
                    // we dedup by id and let live win — the install-time snapshot is only used as
                    // a fallback for entries that live discovery couldn't find.
                    LinkedHashMap<String, ReleaseEndpointDTO> endpointsById = new LinkedHashMap<>();
                    for (ReleaseEndpointDTO live :
                            releaseMetadataService.discoverExternalClusterEndpoints(releaseDto.namespace, releaseDto.name)) {
                        if (live.getId() != null) endpointsById.put(live.getId(), live);
                    }
                    if (metadata != null && metadata.getEndpointsJson() != null && !metadata.getEndpointsJson().isEmpty()) {
                        try {
                            @SuppressWarnings("unchecked")
                            List<Map<String, Object>> rawList =
                                    objectMapper.readValue(metadata.getEndpointsJson(), List.class);
                            if (rawList != null) {
                                for (Map<String, Object> e : rawList) {
                                    ReleaseEndpointDTO dto = new ReleaseEndpointDTO();
                                    if (e.get("id") != null) dto.setId(String.valueOf(e.get("id")));
                                    if (e.get("label") != null) dto.setLabel(String.valueOf(e.get("label")));
                                    if (e.get("url") != null) dto.setUrl(String.valueOf(e.get("url")));
                                    if (e.get("description") != null) dto.setDescription(String.valueOf(e.get("description")));
                                    if (e.get("kind") != null) dto.setKind(String.valueOf(e.get("kind")));
                                    if (dto.getId() != null) endpointsById.putIfAbsent(dto.getId(), dto);
                                }
                            }
                        } catch (Exception ex) {
                            LOG.warn("Failed to parse endpointsJson for {}/{}: {}", releaseDto.namespace, releaseDto.name, ex.toString());
                        }
                    }
                    if (!endpointsById.isEmpty()) {
                        releaseDto.endpoints = new ArrayList<>(endpointsById.values());
                        // The definition names the addresses (quickLinks): "Polaris Console", not three times "Ingress <host>".
                        String linksServiceKey = metadata == null ? null : metadata.getServiceKey();
                        if (linksServiceKey != null && !linksServiceKey.isBlank()) {
                            ReleaseQuickLinks.apply(new StackDefinitionService(viewContext)
                                    .getServiceDefinition(linksServiceKey), releaseDto.endpoints);
                        }
                    }
                } catch (Exception ex) {
                    LOG.warn("Async refresh failed for {}/{}: {}", releaseDto.namespace, releaseDto.name, ex.toString());
                }
                return null;
            }));

            releaseList.add(releaseDto);
        }

        // Wait for parallel status refreshes to complete before responding.
        try {
            for (Future<?> future : workerFutures) {
                future.get();
            }
        } catch (Exception ex) {
            LOG.warn("One or more status refresh tasks failed: {}", ex.toString());
        } finally {
            workerPool.shutdown();
            try {
                if (!workerPool.awaitTermination(5, TimeUnit.SECONDS)) {
                    workerPool.shutdownNow();
                }
            } catch (InterruptedException ie) {
                workerPool.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }

        return new HelmReleasesResponse(releaseList, total);
    }

    /**
     * What KDPS recorded of a GitOps release's Git state, for the Releases page: where its manifests are, the base
     * branch Flux reconciles and the commit mode, which a redeploy from the page sends back, and the pull request of
     * its last change or of its removal. A base branch only assumed, for a release recorded before base branches were,
     * is shown but flagged, and not sent back: recorded as the release's, it would be taken for where Flux reads it.
     * Nothing for a release deployed with Helm.
     */
    static void copyGitRecord(K8sReleaseEntity metadata, HelmReleaseDTO dto) {
        dto.gitCommitSha = metadata.getGitCommitSha();
        dto.gitBranch = metadata.getGitBranch();
        dto.gitPath = metadata.getGitPath();
        dto.gitRepoUrl = metadata.getGitRepoUrl();
        dto.gitPrUrl = metadata.getGitPrUrl();
        dto.gitPrNumber = metadata.getGitPrNumber();
        dto.gitPrState = metadata.getGitPrState();
        if ("FLUX_GITOPS".equalsIgnoreCase(metadata.getDeploymentMode())) {
            dto.gitBaseBranch = FluxGitOpsBackend.recordedBaseBranch(metadata);
            dto.gitBaseBranchAssumed = FluxGitOpsBackend.knownBaseBranch(metadata) == null;
            dto.gitCommitMode = metadata.getGitCommitMode() == null || metadata.getGitCommitMode().isBlank()
                    ? "DIRECT_COMMIT" : metadata.getGitCommitMode();
            dto.gitProfile = metadata.getGitProfile();
            dto.gitPendingDelete = metadata.isGitPendingDelete();
        }
    }

    /**
     * The Kerberos principals KDPS recorded issuing for the release (its provisioning ledger): which KDC, whether KDPS
     * created the account, and the Secret holding its keytab. Nothing when none is recorded.
     */
    static void copyKerberosRecord(K8sReleaseEntity metadata, HelmReleaseDTO dto) {
        List<ProvisioningLedger.Principal> principals = metadata.provisioningLedger().principals();
        if (principals.isEmpty()) return;
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProvisioningLedger.Principal p : principals) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("principal", p.principal());
            row.put("secret", p.secret());
            row.put("kdcContextId", p.kdcContextId());
            row.put("created", p.created());
            row.put("kvno", p.kvno());
            row.put("issuedAt", p.issuedAt());
            row.put("issuedBy", p.issuedBy());
            out.add(row);
        }
        dto.kerberosPrincipals = out;
    }

    /** The releases Helm lists, in {@code namespace} or, when it is {@code null}, in every namespace it can read. */
    /**
     * The releases read from the metadata of Helm's release Secrets, or {@code null} when they cannot be read that
     * way, in which case the caller lists them with Helm.
     */
    List<HelmReleaseIndex.Listed> indexedReleases(String namespace) {
        try {
            HelmReleaseIndex index = kubernetesService.helmReleaseIndex();
            return index == null ? null : index.list(namespace);
        } catch (RuntimeException e) {
            if (HelmReleaseIndex.isUnreachable(e)) {
                // A cluster that does not answer would not answer Helm either: asking again only doubles the wait.
                throw e;
            }
            LOG.warn("Could not list the Helm releases from their Secrets' metadata, listing them with Helm: {}",
                    e.toString());
            return null;
        }
    }

    List<Release> helmReleases(String namespace) {
        return helm().list(namespace, getKubeconfigContents());
    }

    /** Every release KDPS recorded; none when the records cannot be read (logged). */
    private Collection<K8sReleaseEntity> recordedReleases() {
        try {
            return releaseMetadataService.findAll();
        } catch (Exception ex) {
            LOG.warn("Could not read the release records to list the GitOps releases Helm does not list: {}",
                    ex.toString());
            return List.of();
        }
    }

    /**
     * The GitOps releases KDPS recorded that Helm does not list, as rows of the Releases page. One not installed yet:
     * Flux installs it once its change is merged into the branch it reconciles, its chart source is ready, or Flux
     * watches that branch at all; until then it is listed from its record, so the page shows what it waits for
     * ({@code PENDING_PR}, {@code NOT_FOUND}, {@code PROGRESSING} from Flux's status), its pull request and its
     * Uninstall. One whose removal waits for its pull request, which Flux removed from the cluster once the removal
     * was merged ({@code PENDING_DELETE}): listed so the uninstall that finishes its removal (the Polaris credential,
     * the SCC grants, the Git credential, the record) can still be run from the page. A release KDPS recorded is one
     * it deployed, so these rows are listed whether or not the page shows only managed releases.
     *
     * @param cluster   the cluster listed: the records of another cluster's releases are not its rows
     * @param namespace the namespace listed, or {@code null} for all
     * @param listed    the releases Helm listed, as {@code <namespace>/<name>}
     * @param records   the releases KDPS recorded
     */
    static List<HelmReleaseDTO> gitOpsReleasesNotListed(ClusterRef cluster, String namespace, java.util.Set<String> listed,
                                                        Collection<K8sReleaseEntity> records) {
        List<HelmReleaseDTO> rows = new ArrayList<>();
        for (K8sReleaseEntity meta : records) {
            if (meta == null || meta.getNamespace() == null || meta.getReleaseName() == null
                    || !cluster.equals(meta.clusterRef())
                    || listed.contains(meta.getNamespace() + "/" + meta.getReleaseName())
                    || (namespace != null && !namespace.isEmpty() && !namespace.equals(meta.getNamespace()))) {
                continue;
            }
            boolean gitOps = "FLUX_GITOPS".equalsIgnoreCase(meta.getDeploymentMode());
            if (!gitOps && !meta.isGitPendingDelete()) {
                continue;
            }
            HelmReleaseDTO row = new HelmReleaseDTO();
            row.id = meta.getReleaseName();
            row.name = meta.getReleaseName();
            row.namespace = meta.getNamespace();
            row.chart = meta.getChartRef();
            row.version = meta.getVersion();
            // Replaced by what Flux reports once the page reads the release's status.
            row.status = meta.isGitPendingDelete() ? "PENDING_DELETE" : "NOT_FOUND";
            // Helm has no values for it: the page offers no action that redeploys it from them.
            row.installed = Boolean.FALSE;
            rows.add(row);
        }
        rows.sort(Comparator.comparing((HelmReleaseDTO r) -> r.namespace).thenComparing(r -> r.name));
        return rows;
    }

    /**
     * The chart version of a release, as the Releases page shows it and Upgrade/Config starts from. For a release
     * deployed with Helm, the one it runs: the version {@code helm list} reports, else the one in the release's latest
     * Helm Secret, else the one KDPS recorded at its last deploy. The record is only the last resort there: it goes
     * stale when the chart changes outside a KDPS deploy (a Helm rollback, a resync that took the newest chart). The
     * {@code helm list} chart string is {@code <name>-<version>} and a version may itself hold dashes, so when the
     * parsed version disagrees with the record, the exact one is read from the Secret instead.
     *
     * <p>For a GitOps release, the recorded one comes first: it is the version last committed to Git, which Flux
     * enforces, while Helm still reports the previous one until Flux reconciles or while the change waits in a pull
     * request. Starting Upgrade/Config from Helm's would commit the previous chart back over the upgrade.
     *
     * @param chart                  the {@code helm list} chart string, e.g. {@code trino-1.43.14}; may be {@code null}
     * @param listed                 the version parsed from that string; may be {@code null}
     * @param releaseSecret          reads the version from the release's Helm Secret; may return {@code null}
     * @param recorded               the version KDPS recorded for the release; may be {@code null}
     * @param recordedDeploymentMode the deployment mode KDPS recorded for the release; may be {@code null}
     * @return the chart version, or {@code null} when none is known
     */
    static String releaseChartVersion(String chart, String listed, Supplier<String> releaseSecret, String recorded,
                                      String recordedDeploymentMode) {
        String record = CommandService.pinnedChartVersion(recorded);
        if (record != null && CommandService.chartVersionHeldInGit(recordedDeploymentMode)) {
            return record;
        }
        if (record != null && chart != null && chart.endsWith("-" + record)) {
            // Helm and the record agree, dashes included: no Secret to read.
            return record;
        }
        boolean hasListed = listed != null && !listed.isBlank();
        if (!hasListed || record != null) {
            String exact = releaseSecret.get();
            if (exact != null && !exact.isBlank()) {
                return exact.trim();
            }
        }
        return hasListed ? listed : record;
    }

    /**
     * Whether the Catalogs action can run on a release, for the Releases page to offer it: a Trino release deployed
     * with 'Let KDPS manage catalogs' and 'Enable internal HTTPS' (see
     * {@link org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService#serviceUserAvailable}). A release
     * deployed with internal HTTPS off never has the first. Only a Trino release's values are read.
     *
     * @param namespace  the release namespace, for the log
     * @param name       the release name, for the log
     * @param serviceKey the service KDPS recorded for the release; may be {@code null}
     * @param values     reads the release's values
     * @return whether the action can run, or {@code null} when the release is not Trino or its values cannot be read,
     *         in which case the page still offers the action and the action says what is missing
     */
    static Boolean catalogManagement(String namespace, String name, String serviceKey,
                                     Supplier<Map<String, Object>> values) {
        if (!"TRINO".equalsIgnoreCase(serviceKey)) return null;
        try {
            return org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService.serviceUserAvailable(values.get());
        } catch (RuntimeException e) {
            LOG.warn("Could not read the values of Trino release {}/{} for its Catalogs action: {}", namespace, name,
                    e.toString());
            return null;
        }
    }

    /**
     * Retrieve the current status and metadata for a single Helm release.
     *
     * @param namespace   Kubernetes namespace of the release
     * @param releaseName name of the Helm release
     * @return the release status DTO, or an error response on failure
     */
    @GET
    @Path("/releases/{namespace}/{release}/status")
    public Response releaseStatus(@PathParam("namespace") String namespace,
                                  @PathParam("release") String releaseName) {
        try {
            K8sReleaseEntity metadata = releaseMetadataService.find(namespace, releaseName);
            String deploymentMode = metadata != null ? metadata.getDeploymentMode() : null;
            HelmReleaseDTO status = commandService.statusViaBackend(namespace, releaseName, deploymentMode);
            if (status == null) {
                status = new HelmReleaseDTO();
                status.name = releaseName;
                status.namespace = namespace;
                status.status = "UNKNOWN";
            }
            if (metadata != null) {
                status.managedByUi = metadata.isManagedByUi();
                status.repoId = metadata.getRepoId();
                status.serviceKey = metadata.getServiceKey();
                status.platformContextId = metadata.getPlatformContextId();
                status.deploymentMode = metadata.getDeploymentMode();
                copyGitRecord(metadata, status);
                copyKerberosRecord(metadata, status);
                status.securityProfile = metadata.getSecurityProfile();
            }
            return Response.ok(status).build();
        } catch (Exception ex) {
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * "Adopt" a release into the KDPS view: stamp the KDPS managed-by label on its Helm release
     * Secret(s) so it appears in the Releases default filter. Used for releases installed before the
     * automatic tagging existed (or by another tool) — the operator adopts them from "Show all" instead
     * of a manual {@code kubectl label}. Idempotent; namespace-scoped (no cluster-wide permission).
     *
     * @param namespace release namespace
     * @param releaseName release name
     * @return HTTP 200 with the number of release Secrets tagged; 404 when the release has none
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/adopt")
    public Response adoptRelease(@PathParam("namespace") String namespace,
                                 @PathParam("release") String releaseName) {
        try {
            authHelper.checkWritePermission();
            int tagged = kubernetesService.tagHelmReleaseSecrets(namespace, releaseName);
            if (tagged <= 0) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "No Helm release Secret found for " + namespace + "/" + releaseName))
                        .build();
            }
            LOG.info("Adopted release {}/{} into KDPS view ({} Secret(s) tagged)", namespace, releaseName, tagged);
            return Response.ok(Map.of("adopted", true, "namespace", namespace,
                    "release", releaseName, "taggedSecrets", tagged)).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN).entity(Map.of("error", fe.getMessage())).build();
        } catch (Exception ex) {
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * "Retry reconcile" of a GitOps release: asks Flux to try the release again after it gave up on it (a first
     * install that timed out, a prerequisite fixed outside Git), without a new commit. Sets the Flux reset, force and
     * reconcile request annotations of its HelmRelease to one timestamp, through the namespace-scoped client.
     *
     * @param namespace   release namespace
     * @param releaseName release name
     * @return HTTP 200 with the request's timestamp; 400 for a release Flux does not manage; 404 when its HelmRelease
     *         is not on the cluster
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/retry-reconcile")
    public Response retryReleaseReconcile(@PathParam("namespace") String namespace,
                                          @PathParam("release") String releaseName) {
        try {
            authHelper.checkWritePermission();
            K8sReleaseEntity meta = releaseMetadataService.find(namespace, releaseName);
            if (meta == null || !"FLUX_GITOPS".equalsIgnoreCase(meta.getDeploymentMode())) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Map.of("error", "Retry reconcile applies to releases deployed with Flux GitOps; "
                                + namespace + "/" + releaseName + " is not one."))
                        .build();
            }
            String requestedAt = kubernetesService.requestFluxReset(namespace, releaseName);
            if (requestedAt == null) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "The HelmRelease " + namespace + "/" + releaseName + " is not on the "
                                + "cluster: Flux has not applied the release yet, so there is nothing to retry."))
                        .build();
            }
            LOG.info("Asked Flux to retry the reconcile of {}/{}", namespace, releaseName);
            return Response.ok(Map.of("requested", true, "namespace", namespace, "release", releaseName,
                    "requestedAt", requestedAt)).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN).entity(Map.of("error", fe.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("Could not ask Flux to retry {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", String.valueOf(ex.getMessage()))).build();
        }
    }

    /**
     * Re-run Kerberos keytab creation steps for a deployed release without re-installing the chart.
     * This schedules an async command which can be tracked in the background operations list.
     *
     * @param namespace release namespace
     * @param releaseName release name
     * @param requestHeaders caller headers used for Ambari auth
     * @param uriInfo request URI context for building command links
     * @return HTTP 202 with command id and href
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/keytabs")
    public Response regenerateReleaseKeytabs(@PathParam("namespace") String namespace,
                                             @PathParam("release") String releaseName,
                                             @Context HttpHeaders requestHeaders,
                                             @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            LOG.info("Submitting keytab regeneration for release {}/{}", namespace, releaseName);
            String commandId = commandService.submitReleaseKeytabRegeneration(
                    namespace,
                    releaseName,
                    requestHeaders.getRequestHeaders(),
                    uriInfo.getBaseUri()
            );
            URI commandLocation = UriBuilder.fromUri(getCommandsUrl(uriInfo)).path(commandId).build();
            return Response.status(Response.Status.ACCEPTED)
                    .entity(Map.of("id", commandId, "href", commandLocation.toString()))
                    .location(commandLocation)
                    .build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage()))
                    .build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage()))
                    .build();
        } catch (Exception ex) {
            LOG.warn("Keytab regeneration failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Re-run Ranger repository creation for a deployed release without a Helm upgrade.
     * The backend reuses the same service.json-defined Ranger specs as install time.
     *
     * @param namespace release namespace
     * @param releaseName release name
     * @param requestHeaders caller headers used for Ambari auth
     * @param uriInfo request URI context for building command links
     * @return HTTP 202 with command id and href
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/ranger")
    public Response reapplyReleaseRangerRepository(@PathParam("namespace") String namespace,
                                                   @PathParam("release") String releaseName,
                                                   @Context HttpHeaders requestHeaders,
                                                   @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            LOG.info("Submitting Ranger repository reapply for release {}/{}", namespace, releaseName);
            String commandId = commandService.submitReleaseRangerRepositoryReapply(
                    namespace,
                    releaseName,
                    requestHeaders.getRequestHeaders(),
                    uriInfo.getBaseUri()
            );
            URI commandLocation = UriBuilder.fromUri(getCommandsUrl(uriInfo)).path(commandId).build();
            return Response.status(Response.Status.ACCEPTED)
                    .entity(Map.of("id", commandId, "href", commandLocation.toString()))
                    .location(commandLocation)
                    .build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage()))
                    .build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage()))
                    .build();
        } catch (Exception ex) {
            LOG.warn("Ranger repository reapply failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Replay the OpenMetadata→Ranger TagSync source registration for a deployed release.
     * Mints a fresh ingestion-bot JWT via exec-in-pod, writes the source into Ambari's
     * {@code ranger-tagsync-site} stack config, and restarts the Ranger TagSync
     * component. Only valid for releases whose service.json declares a
     * {@code ranger-tagsync-source} entry.
     */
    // ------------------------------------------------------------------------------------------
    // Live Trino catalog management (as the logged-in operator; Ranger authorises). Trino releases only.
    // ------------------------------------------------------------------------------------------
    @GET
    @Path("/releases/{namespace}/{release}/catalogs")
    public Response listTrinoCatalogs(@PathParam("namespace") String namespace, @PathParam("release") String releaseName) {
        try {
            List<org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService.CatalogView> catalogs =
                    new org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService(viewContext, cluster(), null)
                            .list(namespace, releaseName, viewContext.getUsername());
            // The properties come from the release values, which only those who may redeploy the release can read.
            if (!authHelper.canWrite()) {
                org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService.withoutSecrets(catalogs);
            }
            return Response.ok(catalogs).build();
        } catch (SecurityException se) {
            return Response.status(Response.Status.FORBIDDEN).entity(java.util.Map.of("error", se.getMessage())).build();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(java.util.Map.of("error", e.getMessage())).build();
        } catch (Exception e) {
            LOG.warn("Listing Trino catalogs for {}/{} failed: {}", namespace, releaseName, e.toString());
            return Response.serverError().entity(java.util.Map.of("error", String.valueOf(e.getMessage()))).build();
        }
    }

    /**
     * The live catalog editor of a release. Saving a catalog to a release deployed with Flux GitOps commits its values
     * to Git, through a deploy as a redeploy from the Releases page runs it, with the caller's Ambari session; it is
     * refused while a GitOps deploy of the release has not finished.
     */
    private org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService trinoCatalogs(HttpHeaders headers,
                                                                                            UriInfo uriInfo) {
        return catalogEditor(gitOpsRedeploy(headers, uriInfo));
    }

    /** The live catalog editor, saving the catalogs of a release deployed with Flux GitOps through {@code redeploy}. */
    org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService catalogEditor(
            org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService.GitOpsRedeploy redeploy) {
        return new org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService(viewContext, cluster(), redeploy);
    }

    /**
     * Refuses, before a catalog is changed live, what the submission of a release's deploy would refuse at once, as a
     * deploy from the wizard is refused before it is submitted: no Ambari master key (the operation keeps its
     * parameters encrypted with it), or a security profile the release records that is gone.
     *
     * @throws org.apache.ambari.view.k8s.security.MasterKeyUnavailableException without the master key
     * @throws IllegalArgumentException when the release's security profile no longer exists
     */
    void requireDeploySubmittable(K8sReleaseEntity release) {
        org.apache.ambari.view.k8s.security.EncryptionService.forServer(viewContext).requireMasterKey();
        String profile = release == null ? null : release.getSecurityProfile();
        if (profile != null && !profile.isBlank()) {
            new SecurityProfileService(viewContext).requireProfile(profile);
        }
    }

    /** Commits the values of a release deployed with Flux GitOps as a deploy does, with the caller's Ambari session. */
    org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService.GitOpsRedeploy gitOpsRedeploy(
            HttpHeaders headers, UriInfo uriInfo) {
        return new org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService.GitOpsRedeploy() {
            @Override
            public String submit(HelmDeployRequest request) {
                // Redeployed on the cluster the release is on.
                if (!cluster().isDefault()) {
                    request.setKubernetesCluster(cluster().id());
                }
                try {
                    return commandService.submitDeploy(request, request.getRepoId(), null, null,
                            uriInfo == null ? null : getCommandsUrl(uriInfo),
                            headers == null ? null : headers.getRequestHeaders(),
                            AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext),
                            new org.apache.ambari.view.k8s.utils.AmbariAliasResolver(viewContext));
                } catch (RuntimeException e) {
                    // A refusal of the backend comes wrapped: answered with its own status and message, as a
                    // deploy is.
                    if (e.getClass() == RuntimeException.class && e.getCause() instanceof RuntimeException cause) {
                        throw cause;
                    }
                    throw e;
                }
            }

            @Override
            public String runningDeploy(String namespace, String release) {
                return commandService.runningGitOpsDeploy(namespace, release);
            }

            @Override
            public void checkSubmittable(K8sReleaseEntity release) {
                requireDeploySubmittable(release);
            }
        };
    }

    /**
     * Body: {name, properties (text), persist (default true)}. Runs CREATE CATALOG as the operator, then writes the
     * values: with a Helm upgrade, or for a release deployed with Flux GitOps through a commit to Git, whose operation
     * the answer names ({@code commandId}).
     */
    @POST
    @Path("/releases/{namespace}/{release}/catalogs")
    public Response createTrinoCatalog(@PathParam("namespace") String namespace, @PathParam("release") String releaseName,
                                       java.util.Map<String, Object> body,
                                       @Context HttpHeaders requestHeaders, @Context UriInfo uriInfo) {
        authHelper.checkWritePermission();
        try {
            String name = body == null ? null : java.util.Objects.toString(body.get("name"), null);
            String props = body == null ? null : java.util.Objects.toString(body.get("properties"), null);
            boolean persist = body == null || body.get("persist") == null || Boolean.parseBoolean(String.valueOf(body.get("persist")));
            return Response.ok(trinoCatalogs(requestHeaders, uriInfo)
                    .create(namespace, releaseName, name, props, persist, viewContext.getUsername())).build();
        } catch (SecurityException se) {
            return Response.status(Response.Status.FORBIDDEN).entity(java.util.Map.of("error", se.getMessage())).build();
        } catch (HelmOperationRegistry.ReleaseBusyException | FluxGitOpsBackend.GitOpsBusyException
                 | ReleaseHeldInGitException busy) {
            return Response.status(Response.Status.CONFLICT).entity(java.util.Map.of("error", busy.getMessage())).build();
        } catch (org.apache.ambari.view.k8s.security.MasterKeyUnavailableException noKey) {
            return noKey.getResponse();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(java.util.Map.of("error", e.getMessage())).build();
        } catch (Exception e) {
            LOG.warn("Creating Trino catalog on {}/{} failed: {}", namespace, releaseName, e.toString());
            return Response.serverError().entity(java.util.Map.of("error", String.valueOf(e.getMessage()))).build();
        }
    }

    /**
     * DROP CATALOG as the operator; {@code ?forget=true} (default) also removes it from the release values, through Git
     * for a release deployed with Flux GitOps.
     */
    @DELETE
    @Path("/releases/{namespace}/{release}/catalogs/{name}")
    public Response dropTrinoCatalog(@PathParam("namespace") String namespace, @PathParam("release") String releaseName,
                                     @PathParam("name") String name, @QueryParam("forget") @DefaultValue("true") boolean forget,
                                     @Context HttpHeaders requestHeaders, @Context UriInfo uriInfo) {
        authHelper.checkWritePermission();
        try {
            return Response.ok(trinoCatalogs(requestHeaders, uriInfo)
                    .drop(namespace, releaseName, name, forget, viewContext.getUsername())).build();
        } catch (SecurityException se) {
            return Response.status(Response.Status.FORBIDDEN).entity(java.util.Map.of("error", se.getMessage())).build();
        } catch (HelmOperationRegistry.ReleaseBusyException | FluxGitOpsBackend.GitOpsBusyException
                 | ReleaseHeldInGitException busy) {
            return Response.status(Response.Status.CONFLICT).entity(java.util.Map.of("error", busy.getMessage())).build();
        } catch (org.apache.ambari.view.k8s.security.MasterKeyUnavailableException noKey) {
            return noKey.getResponse();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(java.util.Map.of("error", e.getMessage())).build();
        } catch (Exception e) {
            LOG.warn("Dropping Trino catalog {} on {}/{} failed: {}", name, namespace, releaseName, e.toString());
            return Response.serverError().entity(java.util.Map.of("error", String.valueOf(e.getMessage()))).build();
        }
    }

    /** SHOW SCHEMAS FROM <name> as the operator — a connectivity + permission check. */
    @POST
    @Path("/releases/{namespace}/{release}/catalogs/{name}/test")
    public Response testTrinoCatalog(@PathParam("namespace") String namespace, @PathParam("release") String releaseName,
                                     @PathParam("name") String name) {
        authHelper.checkWritePermission();
        try {
            return Response.ok(java.util.Map.of("schemas", new org.apache.ambari.view.k8s.service.trino.TrinoCatalogRuntimeService(viewContext, cluster(), null)
                    .test(namespace, releaseName, name, viewContext.getUsername()))).build();
        } catch (SecurityException se) {
            return Response.status(Response.Status.FORBIDDEN).entity(java.util.Map.of("error", se.getMessage())).build();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(java.util.Map.of("error", e.getMessage())).build();
        } catch (Exception e) {
            return Response.serverError().entity(java.util.Map.of("error", String.valueOf(e.getMessage()))).build();
        }
    }

    /**
     * Adopt an unmanaged (runtime-only) catalog into the release values so it survives restarts; through Git for a
     * release deployed with Flux GitOps.
     */
    @POST
    @Path("/releases/{namespace}/{release}/catalogs/{name}/adopt")
    public Response adoptTrinoCatalog(@PathParam("namespace") String namespace, @PathParam("release") String releaseName,
                                      @PathParam("name") String name,
                                      @Context HttpHeaders requestHeaders, @Context UriInfo uriInfo) {
        authHelper.checkWritePermission();
        try {
            return Response.ok(trinoCatalogs(requestHeaders, uriInfo)
                    .adopt(namespace, releaseName, name, viewContext.getUsername())).build();
        } catch (SecurityException se) {
            return Response.status(Response.Status.FORBIDDEN).entity(java.util.Map.of("error", se.getMessage())).build();
        } catch (HelmOperationRegistry.ReleaseBusyException | FluxGitOpsBackend.GitOpsBusyException
                 | ReleaseHeldInGitException busy) {
            return Response.status(Response.Status.CONFLICT).entity(java.util.Map.of("error", busy.getMessage())).build();
        } catch (org.apache.ambari.view.k8s.security.MasterKeyUnavailableException noKey) {
            return noKey.getResponse();
        } catch (IllegalArgumentException | IllegalStateException e) {
            return Response.status(Response.Status.BAD_REQUEST).entity(java.util.Map.of("error", e.getMessage())).build();
        } catch (Exception e) {
            return Response.serverError().entity(java.util.Map.of("error", String.valueOf(e.getMessage()))).build();
        }
    }

        /** Releases → re-register the OpenMetadata Hive ("hive") or Trino ("trino") base ingestion. */
    @POST
    @Path("/releases/{namespace}/{release}/actions/om-base-ingestion/{kind}")
    public Response reapplyReleaseOmBaseIngestion(@PathParam("namespace") String namespace,
                                                  @PathParam("release") String releaseName,
                                                  @PathParam("kind") String kind,
                                                  @Context HttpHeaders requestHeaders,
                                                  @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            String commandId = commandService.submitReleaseOmBaseIngestionReapply(namespace, releaseName, kind,
                    requestHeaders.getRequestHeaders(), AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext));
            URI commandLocation = UriBuilder.fromUri(getCommandsUrl(uriInfo)).path(commandId).build();
            return Response.status(Response.Status.ACCEPTED)
                    .entity(Map.of("id", commandId, "href", commandLocation.toString())).location(commandLocation).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN).entity(Map.of("error", fe.getMessage())).build();
        } catch (IllegalArgumentException | IllegalStateException bad) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", bad.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("OM base-ingestion reapply failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /** Releases → "Ranger policy…": create one Ranger policy (allow / mask / row filter) for a Trino release. */
    @POST
    @Path("/releases/{namespace}/{release}/actions/ranger-policy")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response createReleaseRangerPolicy(@PathParam("namespace") String namespace,
                                              @PathParam("release") String releaseName,
                                              Map<String, Object> body,
                                              @Context HttpHeaders requestHeaders) {
        try {
            authHelper.checkWritePermission();
            Map<String, Object> result = commandService.createReleaseRangerPolicy(namespace, releaseName, body,
                    requestHeaders.getRequestHeaders(), AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext));
            return Response.ok(result).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN).entity(Map.of("error", fe.getMessage())).build();
        } catch (IllegalArgumentException bad) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", bad.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("Ranger policy creation failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    @POST
    @Path("/releases/{namespace}/{release}/actions/om-ranger-tagsync")
    public Response reapplyReleaseOmRangerTagSync(@PathParam("namespace") String namespace,
                                                  @PathParam("release") String releaseName,
                                                  @Context HttpHeaders requestHeaders,
                                                  @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            LOG.info("Submitting OM→Ranger TagSync reapply for release {}/{}", namespace, releaseName);
            // Use the loopback Ambari API base, NOT uriInfo.getBaseUri() — the
            // latter points at the VIEW resource path (.../resources/api/) which
            // 404s when resolveClusterName tries /clusters under it. The deploy
            // submit path does the same conversion (CommandResource.submitDeploy).
            String commandId = commandService.submitReleaseOmRangerTagSyncReapply(
                    namespace,
                    releaseName,
                    requestHeaders.getRequestHeaders(),
                    AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext)
            );
            URI commandLocation = UriBuilder.fromUri(getCommandsUrl(uriInfo)).path(commandId).build();
            return Response.status(Response.Status.ACCEPTED)
                    .entity(Map.of("id", commandId, "href", commandLocation.toString()))
                    .location(commandLocation)
                    .build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage())).build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("OM→Ranger TagSync reapply failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Replay the OpenMetadata Atlas-federation registration for a deployed release.
     * Mints a fresh ingestion-bot JWT and upserts the four OM REST entities
     * (metadataService, databaseService, ingestionPipeline, trigger).
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/om-atlas-federation")
    public Response reapplyReleaseOmAtlasFederation(@PathParam("namespace") String namespace,
                                                    @PathParam("release") String releaseName,
                                                    @Context HttpHeaders requestHeaders,
                                                    @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            LOG.info("Submitting OM Atlas federation reapply for release {}/{}", namespace, releaseName);
            // Use the loopback Ambari API base, NOT uriInfo.getBaseUri() — same fix
            // as actions/om-ranger-tagsync. The view's base URI points at the VIEW
            // resource path and 404s when resolveClusterName tries /clusters under it,
            // also fails SSL cert validation when the view is fronted by a different
            // hostname than the loopback API base.
            //
            // Ranger credentials are no longer passed here: a MANAGED platform context
            // delegates the grant to the Ambari server (which holds the password) and an
            // EXTERNAL context carries its own stored credentials.
            String commandId = commandService.submitReleaseOmAtlasFederationReapply(
                    namespace,
                    releaseName,
                    requestHeaders.getRequestHeaders(),
                    AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext)
            );
            URI commandLocation = UriBuilder.fromUri(getCommandsUrl(uriInfo)).path(commandId).build();
            return Response.status(Response.Status.ACCEPTED)
                    .entity(Map.of("id", commandId, "href", commandLocation.toString()))
                    .location(commandLocation)
                    .build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage())).build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("OM Atlas federation reapply failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Read-only Atlas-federation config-drift check for a deployed release. Surfaces whether an
     * operator's manual Atlas edits (file auth disabled, federation user removed, password rotated,
     * or a pending Atlas restart) would break the running OM federation. Mutates nothing.
     */
    @GET
    @Path("/releases/{namespace}/{release}/actions/atlas-federation-check")
    public Response checkReleaseAtlasFederationConfig(@PathParam("namespace") String namespace,
                                                      @PathParam("release") String releaseName,
                                                      @Context HttpHeaders requestHeaders) {
        try {
            authHelper.checkWritePermission();
            Map<String, Object> report = commandService.checkAtlasFederationConfig(
                    namespace, releaseName,
                    requestHeaders.getRequestHeaders(),
                    AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext));
            return Response.ok(report).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("Atlas federation config-check failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * One-click "Fix &amp; restart Atlas" from the config-check modal: re-asserts the federation config
     * idempotently and restarts ATLAS_SERVER, returning the Ambari request id so the UI can poll progress.
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/atlas-federation-fix-restart")
    public Response fixAndRestartAtlasFederation(@PathParam("namespace") String namespace,
                                                 @PathParam("release") String releaseName,
                                                 @Context HttpHeaders requestHeaders) {
        try {
            authHelper.checkWritePermission();
            Map<String, Object> result = commandService.fixAndRestartAtlasFederation(
                    namespace, releaseName,
                    requestHeaders.getRequestHeaders(),
                    AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext));
            return Response.ok(result).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("Atlas federation fix-restart failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /** Poll an Ambari request's live status + progress (used by the Fix &amp; restart progress bar). */
    @GET
    @Path("/releases/{namespace}/{release}/actions/ambari-request/{requestId}")
    public Response getAmbariRequestProgress(@PathParam("namespace") String namespace,
                                             @PathParam("release") String releaseName,
                                             @PathParam("requestId") int requestId,
                                             @Context HttpHeaders requestHeaders) {
        try {
            authHelper.checkWritePermission();
            Map<String, Object> progress = commandService.getAmbariRequestProgress(
                    requestId,
                    requestHeaders.getRequestHeaders(),
                    AmbariLoopbackUrlResolver.resolveApiBaseUri(viewContext));
            return Response.ok(progress).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("Ambari request progress poll failed for request {}: {}", requestId, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Why "Regenerate keytabs", "Re-register OIDC client" and "Reapply Ranger repository" cannot run for a release,
     * so the Releases page disables them with the reason: a release on another platform context than the managed
     * cluster, one deployed without OIDC login, a context without the credentials an action needs.
     *
     * @return HTTP 200 with {@code refusals}: action ({@code keytabs}, {@code oidc}, {@code ranger}) to the reason;
     *         an action left out can run
     */
    @GET
    @Path("/releases/{namespace}/{release}/actions/availability")
    public Response releaseActionAvailability(@PathParam("namespace") String namespace,
                                              @PathParam("release") String releaseName,
                                              @Context HttpHeaders requestHeaders,
                                              @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            return Response.ok(Map.of("refusals", commandService.releaseActionRefusals(namespace, releaseName,
                    requestHeaders.getRequestHeaders(), uriInfo.getBaseUri()))).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage()))
                    .build();
        } catch (Exception ex) {
            LOG.warn("Could not tell which actions release {}/{} can run: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", String.valueOf(ex.getMessage()))).build();
        }
    }

    /**
     * Register (or re-register) the OIDC client(s) for a deployed release without re-installing
     * the chart.  Reads oidc[] from the service definition, calls Keycloak admin API, and
     * writes/rotates the resulting credentials in a Kubernetes Secret.
     *
     * @param namespace      release namespace
     * @param releaseName    release name
     * @param requestHeaders caller headers for Ambari/Keycloak auth
     * @param uriInfo        request URI context for building command links
     * @return HTTP 202 with command id and href
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/oidc")
    public Response registerReleaseOidcClient(@PathParam("namespace") String namespace,
                                              @PathParam("release") String releaseName,
                                              @Context HttpHeaders requestHeaders,
                                              @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            LOG.info("Submitting OIDC client registration for release {}/{}", namespace, releaseName);
            String commandId = commandService.submitReleaseOidcRegistration(
                    namespace,
                    releaseName,
                    requestHeaders.getRequestHeaders(),
                    uriInfo.getBaseUri()
            );
            URI commandLocation = UriBuilder.fromUri(getCommandsUrl(uriInfo)).path(commandId).build();
            return Response.status(Response.Status.ACCEPTED)
                    .entity(Map.of("id", commandId, "href", commandLocation.toString()))
                    .location(commandLocation)
                    .build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage()))
                    .build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage()))
                    .build();
        } catch (Exception ex) {
            LOG.warn("OIDC registration failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Roll back a deployed release to a specific Helm revision picked by the operator.
     *
     * @param namespace      release namespace
     * @param releaseName    release name
     * @param revision       target Helm revision number (required, must be > 0)
     * @return HTTP 200 on success; 409 while another Helm operation on the release is running, or for a release
     *         deployed with Flux GitOps, whose earlier version is brought back through Git
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/rollback")
    public Response rollbackReleaseToRevision(@PathParam("namespace") String namespace,
                                              @PathParam("release") String releaseName,
                                              @QueryParam("revision") int revision) {
        try {
            authHelper.checkWritePermission();
            if (revision <= 0) {
                return Response.status(Response.Status.BAD_REQUEST)
                        .entity(Map.of("error", "revision query parameter is required and must be > 0"))
                        .build();
            }
            ReleaseHeldInGitException.refuseIfHeldInGit(releaseMetadataService.find(namespace, releaseName),
                    namespace, releaseName, "a Helm rollback");
            // A rollback the platform refuses says why before the operator is asked to confirm the cluster.
            String refusal = commandService.rollbackGroupProviderRefusal(namespace, releaseName, revision);
            if (refusal != null) {
                return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", refusal)).build();
            }
            Response notConfirmed = unconfirmed("the rollback of " + namespace + "/" + releaseName);
            if (notConfirmed != null) {
                return notConfirmed;
            }
            LOG.info("Rolling back release {}/{} to revision {}", namespace, releaseName, revision);
            // A revision mounting the Secret of the directory for groups, which a later revision had KDPS remove,
            // gets it back first (or the rollback is refused saying why); one that no longer mounts it loses it after,
            // and the release's source of groups is said as that revision gives it.
            Map<String, Object> before = commandService.valuesBeforeRollback(namespace, releaseName);
            commandService.prepareRollbackGroupProvider(namespace, releaseName, revision);
            helm().rollback(namespace, releaseName, revision, getKubeconfigContents());
            String notice = commandService.afterRollbackGroupProvider(namespace, releaseName, before);
            RELEASE_CACHE.clear();
            Map<String, Object> done = new LinkedHashMap<>();
            done.put("ok", true);
            done.put("revision", revision);
            if (notice != null) done.put("notice", notice);
            return Response.ok(done).build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage()))
                    .build();
        } catch (HelmOperationRegistry.ReleaseBusyException | ReleaseHeldInGitException conflict) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", conflict.getMessage()))
                    .build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage()))
                    .build();
        } catch (Exception ex) {
            LOG.warn("Rollback failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * List the Helm revision history for a release. Each entry mirrors {@code helm history -o json}:
     * {@code revision}, {@code updated}, {@code status}, {@code chart}, {@code app_version}, {@code description}.
     *
     * @param namespace   release namespace
     * @param releaseName release name
     * @return ordered list of revisions; 200 on success or 500 with the helm CLI error otherwise
     */
    @GET
    @Path("/releases/{namespace}/{release}/history")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getReleaseHistory(@PathParam("namespace") String namespace,
                                      @PathParam("release") String releaseName) {
        try {
            // Read history from the Helm release Secrets via the k8s Java client (no `helm` CLI binary —
            // the Ambari server has none — and no cluster-wide permission). See AMBARI history fix.
            List<Map<String, Object>> history = kubernetesService.helmReleaseHistory(namespace, releaseName);
            return Response.ok(history).build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage()))
                    .build();
        } catch (Exception ex) {
            LOG.warn("Failed to read helm history for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Describe the current TLS state of a release's Ingress(es).
     * Returns one entry per (Ingress × TLS Secret) combo:
     * <pre>
     *   [{
     *     "ingressName": "superset",
     *     "namespace": "dashboarding",
     *     "secretName": "superset-ingress-tls",
     *     "hosts": ["superset.example.com"],
     *     "source": "k8s-view-self-signed" | "cert-manager" | "external-secrets" | "external",
     *     "status": "valid" | "expiring-warning" | "expiring-soon" | "expired" | "no-tls" | ...,
     *     "issuer": "...",
     *     "subject": "...",
     *     "notBefore": "...",
     *     "notAfter": "...",
     *     "daysUntilExpiry": 87,
     *     "sans": ["..."]
     *   }, ...]
     * </pre>
     */
    @GET
    @Path("/releases/{namespace}/{release}/tls")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getReleaseTlsState(@PathParam("namespace") String namespace,
                                       @PathParam("release") String releaseName) {
        try {
            org.apache.ambari.view.k8s.service.ReleaseTlsService svc =
                    new org.apache.ambari.view.k8s.service.ReleaseTlsService(viewContext, kubernetesService);
            return Response.ok(svc.describe(namespace, releaseName)).build();
        } catch (Exception ex) {
            LOG.warn("Failed to describe TLS state for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Operator-triggered renewal of all TLS Secrets for a release. Returns the command id;
     * the UI polls /commands/{id} for progress. Internally schedules one child step per
     * (host × Secret), with dispatch by source:
     *   - k8s-view-self-signed → re-runs INGRESS_TLS_SELFSIGN
     *   - cert-manager         → patches the Certificate CR to force re-issue
     *   - external-secrets     → patches the ExternalSecret to force a Vault re-sync
     *   - external             → no-op (operator owns it)
     */
    @POST
    @Path("/releases/{namespace}/{release}/tls/renew")
    @Produces(MediaType.APPLICATION_JSON)
    public Response renewReleaseTls(@PathParam("namespace") String namespace,
                                    @PathParam("release") String releaseName,
                                    @Context HttpHeaders headers,
                                    @Context UriInfo uriInfo) {
        authHelper.checkWritePermission();
        try {
            String commandId = commandService
                    .submitReleaseTlsRenewal(namespace, releaseName,
                            headers.getRequestHeaders(), uriInfo.getBaseUri());
            return Response.ok(Map.of("id", commandId)).build();
        } catch (IllegalArgumentException | IllegalStateException iae) {
            // Nothing found or nothing KDPS renews: what the operator reads.
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage())).build();
        } catch (Exception ex) {
            LOG.warn("Failed to schedule TLS renewal for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Upgrade an existing Helm release in place to a new chart version, preserving the values
     * captured when the release was originally deployed (read from the running release).
     *
     * @param namespace      release namespace
     * @param releaseName    release name
     * @param targetVersion  chart version to upgrade to; required
     * @param requestHeaders caller headers for downstream Ambari calls
     * @param uriInfo        request URI context for building command links
     * @return HTTP 202 with command id and href; 409 while a Helm operation on the release is still running, or for a
     *         release deployed with Flux GitOps, whose chart version is changed in Git
     */
    @POST
    @Path("/releases/{namespace}/{release}/actions/chart-upgrade")
    public Response upgradeReleaseChart(@PathParam("namespace") String namespace,
                                        @PathParam("release") String releaseName,
                                        @QueryParam("version") String targetVersion,
                                        @Context HttpHeaders requestHeaders,
                                        @Context UriInfo uriInfo) {
        try {
            authHelper.checkWritePermission();
            Response notConfirmed = unconfirmed("the upgrade of " + namespace + "/" + releaseName);
            if (notConfirmed != null) {
                return notConfirmed;
            }
            LOG.info("Submitting chart upgrade for release {}/{} → version {}", namespace, releaseName, targetVersion);
            String commandId = commandService.submitReleaseUpgrade(
                    namespace,
                    releaseName,
                    targetVersion,
                    requestHeaders.getRequestHeaders(),
                    uriInfo.getBaseUri()
            );
            URI commandLocation = UriBuilder.fromUri(getCommandsUrl(uriInfo)).path(commandId).build();
            return Response.status(Response.Status.ACCEPTED)
                    .entity(Map.of("id", commandId, "href", commandLocation.toString()))
                    .location(commandLocation)
                    .build();
        } catch (ForbiddenException fe) {
            return Response.status(Response.Status.FORBIDDEN)
                    .entity(Map.of("error", fe.getMessage()))
                    .build();
        } catch (HelmOperationRegistry.ReleaseBusyException | ReleaseHeldInGitException conflict) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", conflict.getMessage()))
                    .build();
        } catch (IllegalArgumentException iae) {
            return Response.status(Response.Status.BAD_REQUEST)
                    .entity(Map.of("error", iae.getMessage()))
                    .build();
        } catch (Exception ex) {
            LOG.warn("Chart upgrade failed for {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", ex.getMessage())).build();
        }
    }

    /**
     * Deploy or upgrade a Helm chart synchronously.
     *
     * @param deployRequest    chart, release name, namespace, and Helm values to apply
     * @param repositoryId     optional repository id to look up the chart
     * @param chartVersion     optional chart version to install; uses the latest when omitted
     * @param kubeContext      optional kubeconfig content; defaults to the view-configured kubeconfig
     * @param timeoutSeconds   maximum seconds to wait for the release to become ready
     * @param waitForCompletion whether to block until all Kubernetes resources are ready
     * @param atomicUpgrade    whether to roll back automatically on failure
     * @return the deployed release details; 409 while another Helm operation on the release is running, or for a
     *         release deployed with Flux GitOps, whose changes go through Git; or an error response on failure
     */
    @POST
    @Path("/deploy")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response deploy(HelmDeployRequest deployRequest,
                          @QueryParam("repoId") String repositoryId,
                          @QueryParam("version") String chartVersion,
                          @QueryParam("kubeContext") String kubeContext,
                          @QueryParam("timeoutSec") @DefaultValue("900") int timeoutSeconds,
                          @QueryParam("wait") @DefaultValue("true") boolean waitForCompletion,
                          @QueryParam("atomic") @DefaultValue("false") boolean atomicUpgrade) {
        authHelper.checkWritePermission();
        try {
            // Flux would put back what Git holds at its next reconcile.
            ReleaseHeldInGitException.refuseIfHeldInGit(releaseMetadataService.find(deployRequest.getNamespace(),
                    deployRequest.getReleaseName()), deployRequest.getNamespace(), deployRequest.getReleaseName(),
                    "a Helm upgrade");
            if (releaseMetadataService.find(deployRequest.getNamespace(), deployRequest.getReleaseName()) != null) {
                Response notConfirmed = unconfirmed("the upgrade of " + deployRequest.getNamespace() + "/"
                        + deployRequest.getReleaseName());
                if (notConfirmed != null) {
                    return notConfirmed;
                }
            }
            if (kubeContext == null) {
                kubeContext = getKubeconfigContents();
            }
            // Values read back from the release carry its secrets hidden: the deployed ones are put back.
            HiddenReleaseValues.restore(deployRequest.getValues(), () -> kubernetesService.getHelmReleaseValues(
                    deployRequest.getNamespace(), deployRequest.getReleaseName()));
            
            HelmService helmService = helm();
            Release deployedRelease = helmService.deployOrUpgrade(
                deployRequest, kubeContext, repositoryId, chartVersion
              );
            RELEASE_CACHE.clear(); // invalidate cache after mutation
            LOG.info("Deployed release: {} in namespace: {} with id:{}", deployedRelease.getName(), deployedRelease.getNamespace());
            return Response.ok(buildReleaseDto(deployedRelease)).build();
        } catch (HelmOperationRegistry.ReleaseBusyException | ReleaseHeldInGitException conflict) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", conflict.getMessage()))
                    .build();
        } catch (Exception e) {
            LOG.error("Deployment failed", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", e.getMessage()))
                    .build();
        }
    }

    /**
     * Upgrade an existing Helm release to a new chart or values set.
     *
     * @param upgradeRequest release name, namespace, chart reference, version, repo id, and new values
     * @return the updated release DTO; 409 while another Helm operation on the release is running, or for a release
     *         deployed with Flux GitOps, whose changes go through Git
     */
    @POST
    @Path("/upgrade")
    public HelmReleaseDTO upgrade(HelmUpgradeRequest upgradeRequest) {
        authHelper.checkWritePermission();
        if (upgradeRequest == null) {
            throw new IllegalArgumentException("Empty request");
        }
        Response notConfirmed = unconfirmed("the upgrade of " + upgradeRequest.getNamespace() + "/"
                + upgradeRequest.getReleaseName());
        if (notConfirmed != null) {
            throw new WebApplicationException(notConfirmed);
        }
        try {
            // Flux would put back what Git holds at its next reconcile.
            ReleaseHeldInGitException.refuseIfHeldInGit(releaseMetadataService.find(upgradeRequest.getNamespace(),
                    upgradeRequest.getReleaseName()), upgradeRequest.getNamespace(), upgradeRequest.getReleaseName(),
                    "a Helm upgrade");
        } catch (ReleaseHeldInGitException heldInGit) {
            throw new WebApplicationException(Response.status(Response.Status.CONFLICT)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", heldInGit.getMessage()))
                    .build());
        }

        // Build the same request type used by deploy
        HelmDeployRequest deployRequest = new HelmDeployRequest();
        deployRequest.setReleaseName(upgradeRequest.getReleaseName());
        deployRequest.setNamespace(upgradeRequest.getNamespace());

        // Prefer explicit chartRef if provided; else use chartName (normalized by repoId in service)
        String chartReference = upgradeRequest.getChartRef() != null && !upgradeRequest.getChartRef().isBlank()
                ? upgradeRequest.getChartRef()
                : upgradeRequest.getChartName();
                
        if (chartReference == null || chartReference.isBlank()) {
            throw new IllegalArgumentException("chartRef or chartName is required");
        }
        
        deployRequest.setChart(chartReference);
        deployRequest.setValues(upgradeRequest.getValues());
        // Values read back from the release carry its secrets hidden: the deployed ones are put back.
        HiddenReleaseValues.restore(deployRequest.getValues(), () -> kubernetesService.getHelmReleaseValues(
                upgradeRequest.getNamespace(), upgradeRequest.getReleaseName()));

        Release upgradedRelease;
        try {
            upgradedRelease = helm()
                    .deployOrUpgrade(deployRequest, getKubeconfigContents(),
                                   upgradeRequest.getRepoId(), upgradeRequest.getVersion());
        } catch (HelmOperationRegistry.ReleaseBusyException busy) {
            throw new WebApplicationException(Response.status(Response.Status.CONFLICT)
                    .type(MediaType.APPLICATION_JSON)
                    .entity(Map.of("error", busy.getMessage()))
                    .build());
        }

        RELEASE_CACHE.clear(); // invalidate cache after mutation
        return HelmReleaseDTO.from(upgradedRelease);
    }

    private static Map<String, Object> buildReleaseDto(Release release) {
        Map<String, Object> releaseDto = new LinkedHashMap<>();
        if (release == null) {
            releaseDto.put("status", "UNKNOWN");
            return releaseDto;
        }
        
        releaseDto.put("name", release.getName());
        releaseDto.put("namespace", release.getNamespace());
        
        try { 
            releaseDto.put("revision", release.getRevision()); 
        } catch (Throwable ignored) {
            // Ignore revision extraction errors
        }
        
        try { 
            releaseDto.put("status", release.getStatus()); 
        } catch (Throwable ignored) {
            // Ignore status extraction errors
        }
        
        return releaseDto;
    }

    private static List<HelmReleaseDTO> getCachedReleases(ClusterRef cluster, String namespace) {
        String key = cluster.id() + "/" + (namespace == null ? "__ALL__" : namespace);
        CachedReleases cached = RELEASE_CACHE.get(key);
        if (cached == null) return null;
        if (System.currentTimeMillis() - cached.timestampMs > RELEASE_CACHE_TTL_MILLIS) {
            RELEASE_CACHE.remove(key);
            return null;
        }
        return cached.releases;
    }

    private static void putCachedReleases(ClusterRef cluster, String namespace, List<HelmReleaseDTO> releases) {
        String key = cluster.id() + "/" + (namespace == null ? "__ALL__" : namespace);
        RELEASE_CACHE.put(key, new CachedReleases(System.currentTimeMillis(), releases));
    }

    private static final class CachedReleases {
        final long timestampMs;
        final List<HelmReleaseDTO> releases;
        CachedReleases(long ts, List<HelmReleaseDTO> releases) {
            this.timestampMs = ts;
            this.releases = releases;
        }
    }

    /**
     * Build the commands URL for this view instance to expose command status endpoints.
     *
     * @param uriInfo JAX-RS request context for base URI
     * @return fully qualified commands URL for this view instance
     */
    private String getCommandsUrl(UriInfo uriInfo) {
        String base = UriBuilder.fromUri(uriInfo.getBaseUri())
                .path("views")
                .path(viewContext.getViewName())
                .path("versions")
                .path(viewContext.getViewDefinition().getVersion())
                .path("instances")
                .path(viewContext.getInstanceName())
                .build()
                .toString();

        if (!base.endsWith("/")) {
            base = base + "/";
        }
        return base + "resources/api/commands";
    }

    /**
     * Uninstall a Helm release and delete its stored metadata.
     * For Flux GitOps releases, the corresponding Git manifests are removed first. On OpenShift, the RoleBindings KDPS
     * made to grant the release's service accounts an SCC are deleted once the release is gone. The Ranger account the
     * release synced Atlas tags with, if any, is then disabled and its Secret deleted, and so is what the release signed
     * in through OIDC with: the Secrets holding its client secret and the client KDPS registered for it in Keycloak
     * ({@link CommandService#revokeOidcForRelease}). Last, the other objects KDPS created for the release outside its
     * chart, which carry its labels, are deleted ({@link CommandService#revokeKdpsObjectsForRelease}), and what KDPS
     * registered for it outside Kubernetes is taken back, as the release's record lists it
     * ({@link CommandService#revokeExternalForRelease}): Ranger access, the Atlas federation user, the OpenMetadata
     * source of Ranger TagSync, Ambari view instances and Vault copies. Kerberos principals are listed for the operator.
     *
     * <p>A GitOps release is removed from the repository, base branch and path its metadata records, with the Git
     * credential KDPS saved for it ({@link FluxGitOpsBackend#destroy(String, String)}): a request naming another
     * repository, branch or credential is refused, so the stored credential never goes elsewhere and no credential
     * travels in the URL. A release deployed by direct commit is removed from the base branch at once. One deployed
     * through pull requests gets a pull request removing it, and keeps running, with its record, its credentials and
     * its grants, until that pull request is merged: the uninstall run again then finishes the removal.</p>
     *
     * @param namespace    Kubernetes namespace of the release
     * @param releaseName  name of the Helm release to uninstall
     * @param polarisCleanup how far to go in Polaris for a release that was given catalog access:
     *                     {@code principal} (the default) takes back the principal and its role, so
     *                     the credential stops working while the catalog and its data stay;
     *                     {@code catalog} also drops the catalog; {@code none} leaves Polaris
     *                     untouched. The object-store bucket is never deleted.
     * @param oidcCleanup  {@code none} leaves the release's OIDC client and its Secrets in place; anything else, or
     *                     nothing, removes them
     * @param externalCleanup how far to go outside Kubernetes: {@code credentials} (the default) takes back everything
     *                     that gives access and keeps the Ranger repositories of the release, with the policies an
     *                     operator may have added; {@code all} also deletes those repositories; {@code none} leaves
     *                     everything, the release's OIDC client and its Secrets included, and lists it. The Ranger
     *                     account of Atlas tag sync, which holds the Ranger administrator role, is disabled whatever
     *                     the value
     *                     Query parameter {@code platformRestartDeclined}: the cluster services (Ambari names,
     *                     comma-separated) whose settings the uninstall takes back without restarting them (see
     *                     {@code platform-grants/removal}); the others are restarted as Ambari background operations
     * @return HTTP 200 on success, with {@code polarisCleanup}, {@code oidcCleanup}, {@code sccCleanup} and
     *         {@code tagSyncCleanup} notes saying what was taken back and what is left for an administrator to do, and
     *         {@code kdpsObjectsCleanup} ({@code removed}, {@code left}, {@code note}) for the objects KDPS created for
     *         the release outside its chart, and {@code externalCleanup} ({@code removed}, {@code left}, {@code kept},
     *         {@code note}) for what it registered outside Kubernetes; 202 when the removal of a GitOps release waits
     *         for the merge of its pull request, with {@code pendingDelete}, {@code pullRequestUrl} and a
     *         {@code message}, and nothing else done; 400, with nothing removed, when the request names a Git
     *         repository, branch or credential, or for a GitOps release whose recorded Git directory is not its own
     *         or holds another release's HelmRelease, or for an unknown {@code externalCleanup}; 409, with nothing
     *         removed, while another Helm operation or
     *         GitOps operation on the release is running or when the Git credential recorded for a GitOps release
     *         cannot be used to remove it from Git; 502, with {@code error}, {@code release} and {@code namespace},
     *         when Git refused or could not take the removal of a GitOps release, or Helm could not uninstall a
     *         release that is still installed: the release then keeps its Polaris credential, SCC grants, tag sync
     *         account, sign-in and record, from which the uninstall is retried. A direct Helm release found to be
     *         gone although Helm reported a failure is cleaned up as if the uninstall had succeeded.
     */
    @DELETE
    @Path("/release/{namespace}/{name}")
    public Response uninstall(@PathParam("namespace") String namespace,
                             @PathParam("name") String releaseName,
                             @QueryParam("polarisCleanup") String polarisCleanup,
                             @QueryParam("oidcCleanup") String oidcCleanup,
                             @QueryParam("externalCleanup") String externalCleanup,
                             @Context UriInfo uriInfo,
                             @Context HttpHeaders requestHeaders) {
        authHelper.checkWritePermission();
        String gitOverride = gitOverrideOf(uriInfo);
        if (gitOverride != null) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", "The uninstall request names '"
                    + gitOverride + "'. A GitOps release is removed from the Git repository, branch and path recorded"
                    + " for it, with the Git credential KDPS saved for it; they cannot be given with the request."))
                    .build();
        }
        Response notConfirmed = unconfirmed("the uninstall of " + namespace + "/" + releaseName);
        if (notConfirmed != null) {
            return notConfirmed;
        }
        ExternalCleanup.Mode externalMode;
        try {
            externalMode = ExternalCleanup.Mode.of(externalCleanup);
        } catch (IllegalArgumentException unknown) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", unknown.getMessage())).build();
        }
        K8sReleaseEntity meta = releaseMetadataService.find(namespace, releaseName);
        String polarisCleanupNote = null;
        // Refused before anything is removed: the release keeps everything it uses while another operation runs.
        try {
            HelmOperationRegistry.requireIdle(namespace, releaseName);
        } catch (HelmOperationRegistry.ReleaseBusyException busy) {
            return Response.status(Response.Status.CONFLICT).entity(Map.of("error", busy.getMessage())).build();
        }
        boolean gitOps = meta != null && "FLUX_GITOPS".equalsIgnoreCase(meta.getDeploymentMode());
        // What the chart leaves in place (a database, say), read while the release and its values still exist.
        List<KeptOnUninstall.Entry> keptEntries = keptOnUninstallOf(namespace, releaseName, meta);
        if (gitOps) {
            // A GitOps release whose recorded Git directory is not its own is refused here, before the cleanup below:
            // its manifests stay in Git and Flux keeps running it, so it keeps its catalog credential and its record,
            // which a retried uninstall needs once the record names the release's own directory.
            String repoUrl = meta.getGitRepoUrl();
            if (repoUrl != null && !repoUrl.isBlank()) {
                try {
                    FluxGitOpsBackend.releaseDirectory(meta.getGitPath(), namespace, releaseName);
                } catch (IllegalArgumentException refused) {
                    LOG.warn("Uninstall of {}/{} refused: {}", namespace, releaseName, refused.getMessage());
                    return Response.status(Response.Status.BAD_REQUEST).entity(Map.of(
                            "error", refused.getMessage(),
                            "release", releaseName,
                            "namespace", namespace
                    )).build();
                }
            }
            // For the same reason: a release KDPS cannot remove from Git would stay there, applied by Flux, once KDPS
            // has forgotten it.
            try {
                fluxGitOpsBackend.checkRemovable(meta);
            } catch (IllegalStateException refused) {
                return Response.status(Response.Status.CONFLICT).entity(Map.of("error", refused.getMessage())).build();
            }
        }
        // If this was deployed via Flux GitOps, the Flux backend removes the release from Git first, then from the
        // cluster. A refused or failed removal returns at once: the release keeps its Polaris catalog credential, its
        // Git credentials, its SCC grants and its record, from which the uninstall is retried.
        try {
            if (gitOps) {
                try {
                    // The values Secrets stay while the branch Flux reconciles still holds the release: a removal
                    // proposed in a pull request is not applied until merged. Only the manifests the release wrote
                    // into its own directory, as checked above, are removed, with what its metadata records.
                    fluxGitOpsBackend.destroy(namespace, releaseName);
                    LOG.info("Requested Flux GitOps destroy for {}/{} (repo={}, mode={}, path={})", namespace,
                            releaseName, meta.getGitRepoUrl(), meta.getGitCommitMode(), meta.getGitPath());
                } catch (FluxGitOpsBackend.NotOwnDirectoryException refused) {
                    // Found once the branch is read, such as another HelmRelease in the release's directory:
                    // nothing was removed, so the release keeps its credentials and its record, as above.
                    LOG.warn("Uninstall of {}/{} refused: {}", namespace, releaseName, refused.getMessage());
                    return Response.status(Response.Status.BAD_REQUEST).entity(Map.of(
                            "error", refused.getMessage(),
                            "release", releaseName,
                            "namespace", namespace
                    )).build();
                } catch (FluxGitOpsBackend.GitOpsBusyException busy) {
                    // Another deploy or uninstall of the release holds its Git workspace: nothing was removed.
                    LOG.warn("Uninstall of {}/{} refused (409): {}", namespace, releaseName, busy.getMessage());
                    return Response.status(Response.Status.CONFLICT).entity(Map.of("error", busy.getMessage())).build();
                } catch (Exception ex) {
                    // Git refused or could not take the removal: the manifests stay in Git and Flux keeps running
                    // the release.
                    LOG.warn("Flux destroy failed for {}/{}: {}", namespace, releaseName, ex.toString());
                    return uninstallFailed(namespace, releaseName, "Flux destroy failed: " + ex.getMessage());
                }
                K8sReleaseEntity after = releaseMetadataService.find(namespace, releaseName);
                if (after != null && after.isGitPendingDelete()) {
                    // Flux keeps running the release until the pull request is merged: it keeps everything it uses.
                    RELEASE_CACHE.clear();
                    return Response.status(Response.Status.ACCEPTED).entity(pendingRemoval(after)).build();
                }
            } else {
                // Use backend dispatcher (defaults to direct Helm).
                try {
                    commandService.destroyViaBackend(namespace, releaseName,
                            meta != null ? meta.getDeploymentMode() : null);
                } catch (HelmOperationRegistry.ReleaseBusyException busy) {
                    throw busy;
                } catch (RuntimeException ex) {
                    // Helm also fails on a release that is already gone, such as one a partial uninstall removed
                    // before failing, or a stale record: that one is finished below like any other removal.
                    if (!directReleaseGone(namespace, releaseName, ex)) {
                        String reason = rootMessage(ex);
                        LOG.warn("Helm uninstall failed for {}/{}: {}", namespace, releaseName, reason);
                        return uninstallFailed(namespace, releaseName, "Helm could not uninstall " + namespace + "/"
                                + releaseName + ": " + reason + ". The release is still installed and keeps its"
                                + " record and its catalog access. Fix the cause, then uninstall it again.");
                    }
                    LOG.info("Helm uninstall of {}/{} failed, but the release is no longer installed: finishing the"
                            + " removal ({})", namespace, releaseName, rootMessage(ex));
                }
            }
        } catch (HelmOperationRegistry.ReleaseBusyException busy) {
            // An operation on the release started since the check above: the release is untouched.
            return Response.status(Response.Status.CONFLICT).entity(Map.of("error", busy.getMessage())).build();
        }
        // A release that was given Polaris catalog access leaves a working credential behind unless it is taken back.
        // Done after the release itself is gone, and never allowed to fail the uninstall: an unreachable Polaris must
        // not leave a half-removed release.
        try {
            polarisCleanupNote = commandService.revokePolarisForRelease(namespace, releaseName, polarisCleanup,
                    requestHeaders != null ? requestHeaders.getRequestHeaders() : null);
        } catch (Exception ex) {
            LOG.warn("Polaris cleanup for {}/{} failed: {}", namespace, releaseName, ex.toString());
        }
        // What KDPS registered outside Kubernetes, read before the record goes with it.
        ProvisioningLedger ledger;
        try {
            ledger = releaseMetadataService.provisioningOf(meta, namespace, releaseName);
        } catch (Exception ex) {
            LOG.warn("Could not read what KDPS registered for {}/{}: {}", namespace, releaseName, ex.toString());
            ledger = new ProvisioningLedger();
            ledger.markTruncated();
        }
        // Only once the release is gone: a failed or refused removal keeps the record the uninstall is retried from.
        try {
            if (meta != null) {
                releaseMetadataService.delete(namespace, releaseName);
            }
        } catch (Exception ex) {
            LOG.warn("Failed to delete metadata for {}/{} after uninstall: {}", namespace, releaseName, ex.toString());
        }
        RELEASE_CACHE.clear(); // invalidate cache after mutation
        // Only once the release is gone: its pods no longer need the OpenShift SCCs KDPS granted to its service
        // accounts. Never fails the uninstall; grants KDPS did not make are listed for the platform team instead.
        String sccCleanupNote = null;
        try {
            sccCleanupNote = commandService.removeSccGrantsForRelease(namespace, releaseName,
                    meta != null ? meta.getServiceKey() : null);
        } catch (Exception ex) {
            LOG.warn("SCC cleanup for {}/{} failed: {}", namespace, releaseName, ex.toString());
        }
        // Likewise, the Ranger account the release's Atlas tag projector wrote tags with is disabled and its Secret
        // deleted: it holds the Ranger administrator role. Never fails the uninstall; what could not be done is left
        // for an administrator.
        String tagSyncCleanupNote = null;
        try {
            tagSyncCleanupNote = commandService.revokeTagSyncRangerAccountForRelease(namespace, releaseName,
                    meta != null ? meta.getPlatformContextId() : null,
                    requestHeaders != null ? requestHeaders.getRequestHeaders() : null);
        } catch (Exception ex) {
            LOG.warn("Atlas tag sync account cleanup for {}/{} failed: {}", namespace, releaseName, ex.toString());
        }
        // Likewise, the release's sign-in: the Secrets holding its client secret, and the client KDPS registered for it
        // in Keycloak, which would otherwise keep accepting that secret and be silently reused by a release deployed
        // again under the same name. Never fails the uninstall.
        String oidcCleanupNote = null;
        boolean keepSignIn = oidcCleanup != null && "none".equalsIgnoreCase(oidcCleanup.trim());
        if (!keepSignIn && externalMode != ExternalCleanup.Mode.NONE) {
            try {
                oidcCleanupNote = commandService.revokeOidcForRelease(namespace, releaseName,
                        meta != null ? meta.getPlatformContextId() : null,
                        requestHeaders != null ? requestHeaders.getRequestHeaders() : null);
            } catch (Exception ex) {
                LOG.warn("OIDC cleanup for {}/{} failed: {}", namespace, releaseName, ex.toString());
            }
        }
        // Last, what KDPS created for the release outside its chart, which neither Helm nor Flux removes: its keytab,
        // truststore and krb5.conf, its Ranger plugin configuration, its ingress certificate objects and its
        // autoscaler's monitoring account. Only objects carrying the release's labels go, so what an administrator
        // provided stays; done after the steps above, which read their own Secrets before removing them. Never fails
        // the uninstall: what this account may not delete is listed with the command that deletes it.
        // A release KDPS holds no record of is none it deployed: nothing of an earlier version to look for either.
        Map<String, Object> kdpsObjectsCleanup = null;
        try {
            kdpsObjectsCleanup = commandService.revokeKdpsObjectsForRelease(namespace, releaseName,
                    meta != null ? meta.getKdpsObjects() : List.of());
        } catch (Exception ex) {
            LOG.warn("Cleanup of the objects KDPS created for {}/{} failed: {}", namespace, releaseName, ex.toString());
        }
        // Then what KDPS registered for the release outside Kubernetes. Never fails the uninstall either: what could
        // not be taken back is listed with what to do.
        Map<String, Object> externalCleanupReport = null;
        try {
            // The cluster services the operator unticked in the restart dialog (query parameter platformRestartDeclined).
            java.util.Set<String> noRestart = new java.util.LinkedHashSet<>();
            String declined = uriInfo == null ? null : uriInfo.getQueryParameters().getFirst("platformRestartDeclined");
            for (String service : String.valueOf(declined == null ? "" : declined).split(",")) {
                if (!service.isBlank()) noRestart.add(service.trim());
            }
            externalCleanupReport = noRestart.isEmpty()
                    ? commandService.revokeExternalForRelease(namespace, releaseName, ledger, externalMode.name(),
                            keepSignIn || oidcCleanupNote != null,
                            requestHeaders != null ? requestHeaders.getRequestHeaders() : null)
                    : commandService.revokeExternalForRelease(namespace, releaseName, ledger, externalMode.name(),
                            keepSignIn || oidcCleanupNote != null,
                            requestHeaders != null ? requestHeaders.getRequestHeaders() : null, noRestart);
        } catch (Exception ex) {
            LOG.warn("Cleanup of what KDPS registered for {}/{} outside Kubernetes failed: {}", namespace, releaseName,
                    ex.toString());
        }
        // What the chart left in place on purpose: kept, unless the operator chose to delete it. Never fails the
        // uninstall.
        Map<String, Object> keptReport = null;
        try {
            // removeKept: the keys of the kept objects the operator chose to delete (read from the URL, which the
            // existing callers of this method do not pass).
            List<String> removeKept = uriInfo == null || uriInfo.getQueryParameters() == null ? null
                    : uriInfo.getQueryParameters().get("removeKept");
            keptReport = KeptOnUninstall.apply(keptEntries.isEmpty() ? null : kubernetesService.getClient(), namespace,
                    keptEntries, removeKept);
        } catch (Exception ex) {
            LOG.warn("Kept objects of {}/{}: {}", namespace, releaseName, ex.toString());
        }
        Map<String, Object> notes = new LinkedHashMap<>();
        if (keptReport != null) notes.put("keptOnUninstall", keptReport);
        if (polarisCleanupNote != null) notes.put("polarisCleanup", polarisCleanupNote);
        if (oidcCleanupNote != null) notes.put("oidcCleanup", oidcCleanupNote);
        if (sccCleanupNote != null) notes.put("sccCleanup", sccCleanupNote);
        if (tagSyncCleanupNote != null) notes.put("tagSyncCleanup", tagSyncCleanupNote);
        if (kdpsObjectsCleanup != null) notes.put("kdpsObjectsCleanup", kdpsObjectsCleanup);
        if (externalCleanupReport != null) notes.put("externalCleanup", externalCleanupReport);
        if (gitOps && FluxGitOpsBackend.isProfileRelease(meta)) {
            // No Flux to prune it: what reads the repository removes the release from the cluster, or nothing does.
            notes.put("gitOpsProfile", "Removed from Git with GitOps profile " + meta.getGitProfile() + ". What reads"
                    + " the repository removes the release from the cluster: Argo CD prunes it, while a pipeline that"
                    + " only deploys does not, so remove it there.");
        }
        return notes.isEmpty() ? Response.ok().build() : Response.ok(notes).build();
    }

    /** What the chart of a release leaves in place on uninstall, see {@link KeptOnUninstall}; empty when nothing. */
    private List<KeptOnUninstall.Entry> keptOnUninstallOf(String namespace, String releaseName, K8sReleaseEntity meta) {
        try {
            String serviceKey = meta == null ? null : meta.getServiceKey();
            if (serviceKey == null || serviceKey.isBlank()) return List.of();
            StackServiceDef def = new StackDefinitionService(viewContext).getServiceDefinition(serviceKey);
            if (def == null || def.keptOnUninstall == null) return List.of();
            return KeptOnUninstall.of(def, releaseName, kubernetesService.getHelmReleaseValues(namespace, releaseName));
        } catch (Exception ex) {
            LOG.warn("Could not tell what {}/{} keeps on uninstall: {}", namespace, releaseName, ex.toString());
            return List.of();
        }
    }

    /**
     * What the chart of a release leaves in place when it is uninstalled (a database, say), for the uninstall
     * confirmation to offer keeping it.
     *
     * @return 200 with {@code entries}: {@code key}, {@code label}, {@code help}, {@code object}
     */
    @GET
    @Path("/release/{namespace}/{name}/kept-on-uninstall")
    public Response keptOnUninstallOfRelease(@PathParam("namespace") String namespace,
                                             @PathParam("name") String releaseName) {
        authHelper.checkWritePermission();
        K8sReleaseEntity meta = releaseMetadataService.find(namespace, releaseName);
        return Response.ok(Map.of("entries",
                KeptOnUninstall.describe(keptOnUninstallOf(namespace, releaseName, meta)))).build();
    }

    /**
     * What the uninstall of a release would change in the cluster's settings it was given through its definition's
     * {@code platformGrants}, for the restart dialog: the cluster services concerned, each with its changes (before and
     * after). Reads only.
     *
     * @param mode the {@code externalCleanup} the uninstall would be given
     * @return 200 with {@code services} and {@code ambariChanges}, and {@code refusal} when the settings cannot be read
     */
    /**
     * The groups the last deploy of a release chose for its platform grants, by group input of its definition's
     * {@code platformGrants.groups}: what Upgrade/Config shows in those fields, so that what is shown is what applies.
     *
     * @return 200 with {@code groups} ({@code input -> [group, ...]}), empty when the release has none recorded
     */
    @GET
    @Path("/release/{namespace}/{name}/platform-grants/groups")
    public Response platformGrantsGroupsOfRelease(@PathParam("namespace") String namespace,
                                                  @PathParam("name") String releaseName) {
        authHelper.checkWritePermission();
        try {
            return Response.ok(Map.of("groups", commandService.platformGrantsGroups(namespace, releaseName))).build();
        } catch (Exception ex) {
            LOG.warn("Could not read the platform grant groups of {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.ok(Map.of("groups", Map.of())).build();
        }
    }

    /**
     * The options of a release's service form recorded with it ({@code recordWithRelease} fields, by form path): what
     * Upgrade/Config shows in those fields, so that sending the form back changes nothing the operator did not change.
     *
     * @return 200 with {@code options} ({@code path -> true|false}), empty when the release records none; 500 when they
     *         cannot be read, and the wizard then does not start the upgrade (showing them unticked would untick them)
     */
    @GET
    @Path("/release/{namespace}/{name}/recorded-options")
    public Response recordedOptionsOfRelease(@PathParam("namespace") String namespace,
                                             @PathParam("name") String releaseName) {
        authHelper.checkWritePermission();
        try {
            return Response.ok(Map.of("options", commandService.recordedOptions(namespace, releaseName))).build();
        } catch (Exception ex) {
            LOG.warn("Could not read the recorded options of {}/{}: {}", namespace, releaseName, ex.toString());
            return Response.serverError().entity(Map.of("error", "KDPS could not read the options recorded with "
                    + namespace + "/" + releaseName + ".")).build();
        }
    }

    @GET
    @Path("/release/{namespace}/{name}/platform-grants/removal")
    public Response platformGrantsRemovalOfRelease(@PathParam("namespace") String namespace,
                                                   @PathParam("name") String releaseName,
                                                   @QueryParam("mode") String mode,
                                                   @Context HttpHeaders requestHeaders) {
        authHelper.checkWritePermission();
        try {
            return Response.ok(commandService.previewPlatformGrantsRemoval(namespace, releaseName, mode,
                    requestHeaders != null ? requestHeaders.getRequestHeaders() : null)).build();
        } catch (Exception ex) {
            LOG.warn("Could not preview the settings the uninstall of {}/{} takes back: {}", namespace, releaseName,
                    ex.toString());
            return Response.ok(Map.of("services", List.of(), "ambariChanges", List.of())).build();
        }
    }

    /**
     * What the uninstall of a release would do with what KDPS registered for it outside Kubernetes (see
     * {@link CommandService#revokeExternalForRelease}), for the uninstall confirmation to list.
     *
     * @param mode the {@code externalCleanup} the uninstall would be given: {@code credentials} (the default),
     *             {@code all} or {@code none}
     * @return 200 with {@code removed}, {@code left}, {@code kept}, {@code note} and {@code recorded} (false when KDPS
     *         recorded nothing for the release); 400 for an unknown mode
     */
    @GET
    @Path("/release/{namespace}/{name}/external-registrations")
    public Response externalRegistrationsOfRelease(@PathParam("namespace") String namespace,
                                                   @PathParam("name") String releaseName,
                                                   @QueryParam("mode") String mode) {
        authHelper.checkWritePermission();
        try {
            ExternalCleanup.Mode.of(mode);
        } catch (IllegalArgumentException unknown) {
            return Response.status(Response.Status.BAD_REQUEST).entity(Map.of("error", unknown.getMessage())).build();
        }
        try {
            return Response.ok(commandService.externalRegistrationsOfRelease(namespace, releaseName, mode)).build();
        } catch (Exception ex) {
            LOG.warn("Could not list what KDPS registered for {}/{}: {}", namespace, releaseName, ex.toString());
            Map<String, Object> answer = new LinkedHashMap<>();
            answer.put("removed", List.of());
            answer.put("left", List.of());
            answer.put("kept", List.of());
            answer.put("recorded", false);
            return Response.ok(answer).build();
        }
    }

    /**
     * What the uninstall of a release removes of the objects KDPS created for it outside its chart (see
     * {@link CommandService#revokeKdpsObjectsForRelease}), for the uninstall confirmation to list.
     *
     * @return 200 with {@code objects}, as {@code <Kind>/<name>}; empty when there are none or they cannot be listed
     */
    @GET
    @Path("/release/{namespace}/{name}/kdps-objects")
    public Response kdpsObjectsOfRelease(@PathParam("namespace") String namespace,
                                         @PathParam("name") String releaseName) {
        authHelper.checkWritePermission();
        List<String> objects;
        try {
            K8sReleaseEntity meta = releaseMetadataService.find(namespace, releaseName);
            objects = commandService.kdpsObjectsOfRelease(namespace, releaseName,
                    meta != null ? meta.getKdpsObjects() : null);
        } catch (Exception ex) {
            LOG.warn("Could not list the objects KDPS created for {}/{}: {}", namespace, releaseName, ex.toString());
            objects = List.of();
        }
        return Response.ok(Map.of("objects", objects)).build();
    }

    /**
     * What an uninstall that could not remove the release answers: 502, since the cluster or the Git server refused
     * or could not take the removal, with the reason, the release and its namespace. The release list is read again:
     * a failed removal can still have moved the release to another state (uninstalling, failed).
     */
    static Response uninstallFailed(String namespace, String releaseName, String error) {
        RELEASE_CACHE.clear();
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("error", error);
        answer.put("release", releaseName);
        answer.put("namespace", namespace);
        return Response.status(502).entity(answer).build(); // Bad Gateway, which JAX-RS 1 does not name
    }

    /**
     * Whether a direct Helm release whose uninstall failed is gone all the same. Helm is asked first; when it cannot
     * list the namespace, only its own "release: not found" answer counts: any other doubt keeps the release, its
     * record and its credentials.
     */
    boolean directReleaseGone(String namespace, String releaseName, Throwable failure) {
        try {
            return !commandService.directHelmReleaseExists(namespace, releaseName);
        } catch (Exception listing) {
            LOG.warn("Could not check whether {}/{} is still installed: {}", namespace, releaseName,
                    listing.toString());
        }
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t.getMessage() != null && t.getMessage().toLowerCase(Locale.ROOT).contains("release: not found")) {
                return true;
            }
        }
        return false;
    }

    /** The innermost message of a failure, without the wrapping exception class names. */
    static String rootMessage(Throwable failure) {
        String message = null;
        for (Throwable t = failure; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t.getMessage() != null && !t.getMessage().isBlank()) {
                message = t.getMessage();
            }
        }
        return message != null ? message.trim() : failure.getClass().getSimpleName();
    }

    /** What an uninstall that waits for the merge of its removal pull request answers. */
    static Map<String, Object> pendingRemoval(K8sReleaseEntity meta) {
        String base = FluxGitOpsBackend.recordedBaseBranch(meta);
        String pullRequest = meta.getGitPrUrl() != null && !meta.getGitPrUrl().isBlank()
                ? meta.getGitPrUrl() : "#" + meta.getGitPrNumber();
        Map<String, Object> answer = new LinkedHashMap<>();
        answer.put("pendingDelete", true);
        if (meta.getGitPrUrl() != null && !meta.getGitPrUrl().isBlank()) {
            answer.put("pullRequestUrl", meta.getGitPrUrl());
        }
        answer.put("message", "The removal of " + meta.getNamespace() + "/" + meta.getReleaseName() + " is proposed in"
                + " pull request " + pullRequest + " into " + base + ". The release keeps running until it is merged;"
                + " uninstall it again then to finish removing it from the cluster and KDPS.");
        return answer;
    }

    /** Query parameters earlier versions read on an uninstall to override what a GitOps release records. */
    static final List<String> GIT_OVERRIDE_PARAMETERS = List.of("gitRepoUrl", "gitBranch", "gitAuthToken", "gitSshKey");

    /** The first Git override an uninstall request names, or {@code null}. */
    static String gitOverrideOf(UriInfo uriInfo) {
        if (uriInfo == null || uriInfo.getQueryParameters() == null) {
            return null;
        }
        return GIT_OVERRIDE_PARAMETERS.stream()
                .filter(name -> uriInfo.getQueryParameters().containsKey(name))
                .findFirst().orElse(null);
    }

    /**
     * Roll back a Helm release to a previously installed revision.
     *
     * @param namespace   Kubernetes namespace of the release
     * @param releaseName name of the Helm release to roll back
     * @param revision    target revision number to restore
     * @return HTTP 200 on success; 409 while another Helm operation on the release is running, or for a release
     *         deployed with Flux GitOps, or an error response on failure
     */
    @POST
    @Path("/rollback")
    public Response rollback(@QueryParam("namespace") String namespace,
                            @QueryParam("name") String releaseName,
                            @QueryParam("revision") int revision) {
        authHelper.checkWritePermission();
        Response notConfirmed = unconfirmed("the rollback of " + namespace + "/" + releaseName);
        if (notConfirmed != null) {
            return notConfirmed;
        }
        try {
            ReleaseHeldInGitException.refuseIfHeldInGit(releaseMetadataService.find(namespace, releaseName),
                    namespace, releaseName, "a Helm rollback");
            helm().rollback(namespace, releaseName, revision, getKubeconfigContents());
        } catch (HelmOperationRegistry.ReleaseBusyException | ReleaseHeldInGitException conflict) {
            return Response.status(Response.Status.CONFLICT)
                    .entity(Map.of("error", conflict.getMessage()))
                    .build();
        }
        RELEASE_CACHE.clear(); // invalidate cache after mutation
        return Response.ok().build();
    }

    /**
     * Check whether a chart exists in the given repository and report the latest available version.
     *
     * @param repositoryId repository id whose index to search
     * @param chartName    name of the chart to look up
     * @param chartVersion specific chart version to check; pass null to check any version
     * @return JSON with {@code exists} (boolean) and {@code latest} (version string) fields
     */
    @GET
    @Path("validate")
    @Produces(MediaType.APPLICATION_JSON)
    public Response validate(@QueryParam("repoId") String repositoryId,
                            @QueryParam("chart") String chartName,
                            @QueryParam("version") String chartVersion) {

        try {
            HelmRepositoryService repositoryService = new HelmRepositoryService(this.viewContext);
            java.nio.file.Path repositoryYaml = repositoryService.ensureHttpRepo(repositoryId);
            HelmClientDefault helmClient = new HelmClientDefault();
            
            boolean chartExists = helmClient.existsInRepo(repositoryYaml, chartName, chartVersion);
            String latestVersion = chartExists ? helmClient.latestVersion(repositoryYaml, chartName) : null;

            return Response.ok(Map.of("exists", chartExists, "latest", latestVersion)).build();
        } catch (Exception e) {
            return Response.serverError()
                    .entity(Map.of("message", e.getMessage()))
                    .build();
        }
    }

    /**
     * Validate a chart reference from a deploy request, ensuring the repository is synced
     * and returning the resolved chart existence and latest version.
     *
     * @param requestBody  deploy request carrying the chart reference to validate
     * @param repositoryId optional repository id to sync before validating; inferred from chart prefix when absent
     * @param chartVersion optional chart version to verify
     * @param kubeContext  optional kubeconfig context (currently unused during validation)
     * @return JSON with {@code exists}, {@code resolvedChartRef}, and {@code latest} fields
     */
    @POST
    @Path("/validate")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    public Response validate(HelmDeployRequest requestBody,
                            @QueryParam("repoId") String repositoryId,
                            @QueryParam("version") String chartVersion,
                            @QueryParam("kubeContext") String kubeContext) {
        try {
            String chartReference = requestBody.getChart();
            PathConfig pathConfig = new PathConfig(viewContext);
            HelmClientDefault helmClient = new HelmClientDefault();
            HelmRepositoryService repositoryService = new HelmRepositoryService(viewContext, helmClient);

            // Ensure repositories.yaml is present + repo registered when possible
            if (repositoryId != null && !repositoryId.isBlank()) {
                try {
                    repositoryService.loginOrSync(repositoryId); // HTTP -> ensureHttpRepo; OCI -> ociLogin (no repo file)
                } catch (Exception ex) {
                    LOG.warn("Repository {} sync failed during validation: {}", repositoryId, ex.toString());
                }
            } else {
                // Try to infer repo id from chartRef prefix (repo/chart)
                int separatorIndex = chartReference != null ? chartReference.indexOf('/') : -1;
                if (separatorIndex > 0) {
                    String inferredRepoId = chartReference.substring(0, separatorIndex);
                    try {
                        repositoryService.ensureHttpRepo(inferredRepoId);
                    } catch (Exception ex) {
                        LOG.debug("No ensure for inferred repository {}: {}", inferredRepoId, ex.toString());
                    }
                }
            }

            boolean chartExists = helmClient.existsInRepo(pathConfig.repositoriesConfig(), chartReference, chartVersion);
            String latestVersion = helmClient.latestVersion(pathConfig.repositoriesConfig(), chartReference);

            Map<String, Object> validationResult = new LinkedHashMap<>();
            validationResult.put("exists", chartExists);
            validationResult.put("resolvedChartRef", chartReference);
            validationResult.put("latest", latestVersion);

            return Response.ok(validationResult).build();
        } catch (Exception e) {
            LOG.error("Validation failed", e);
            return Response.status(Response.Status.INTERNAL_SERVER_ERROR)
                    .entity(Map.of("error", e.getMessage()))
                    .build();
        }
    }


    /**
     * Retrieve the Helm values a release KDPS deployed runs with, to redeploy it (upgrade wizard, resync, security
     * refresh, autoscaling change), so only users who may redeploy it can read them. Its secrets read as
     * {@link HiddenReleaseValues#PLACEHOLDER}; a redeploy that sends the placeholder back keeps the deployed value. The
     * values of a release KDPS did not deploy are not served.
     *
     * @param namespace   Kubernetes namespace of the release
     * @param releaseName name of the Helm release
     * @return the values; 404 for a release KDPS did not deploy; an error response on failure
     */
    @GET
    @Path("/{namespace}/{releaseName}/values")
    @Produces(MediaType.APPLICATION_JSON)
    public Response getValues(@PathParam("namespace") String namespace,
                              @PathParam("releaseName") String releaseName) {
        authHelper.checkWritePermission();
        try {
            K8sReleaseEntity metadata = releaseMetadataService.find(namespace, releaseName);
            boolean managed = (metadata != null && metadata.isManagedByUi())
                    || kubernetesService.listKdpsManagedReleaseKeys(java.util.Set.of(namespace))
                            .contains(namespace + "/" + releaseName);
            if (!managed) {
                return Response.status(Response.Status.NOT_FOUND)
                        .entity(Map.of("error", "The release " + namespace + "/" + releaseName + " was not deployed by"
                                + " KDPS: only the values of the releases KDPS deploys are shown."))
                        .build();
            }
            Map<String, Object> values = this.kubernetesService.getHelmReleaseValues(namespace, releaseName);
            String serviceKey = metadata == null ? null : metadata.getServiceKey();
            return Response.ok(HiddenReleaseValues.hide(values, SensitiveFields.valuePathsOfService(serviceKey)))
                    .build();
        } catch (Exception e) {
            return Response.serverError()
                    .entity(Collections.singletonMap("error", e.getMessage()))
                    .build();
        }
    }
}
