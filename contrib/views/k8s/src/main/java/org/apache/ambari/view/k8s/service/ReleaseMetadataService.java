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

import org.apache.ambari.view.k8s.service.cluster.ClusterRef;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.networking.v1.Ingress;
import io.fabric8.kubernetes.api.model.networking.v1.IngressRule;
import io.fabric8.kubernetes.api.model.networking.v1.IngressTLS;
import io.fabric8.kubernetes.api.model.networking.v1.HTTPIngressPath;
import io.fabric8.kubernetes.api.model.networking.v1.HTTPIngressRuleValue;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.model.ReleaseEndpointDTO;
import org.apache.ambari.view.k8s.store.InstanceSettings;
import org.apache.ambari.view.k8s.store.K8sReleaseEntity;
import org.apache.ambari.view.k8s.store.K8sReleaseRepo;
import org.apache.ambari.view.k8s.store.ProvisioningLedger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Service for managing release metadata and Helm secret annotations
 */
/**
 * Stores/loads metadata for Helm releases deployed via the view.
 * Handles endpoint snapshot recording and best-effort discovery of ingress/LB endpoints.
 * Thread-safe via underlying repo/client usage; no shared mutable state beyond injected repo.
 */
public class ReleaseMetadataService {
    private static final Logger LOG = LoggerFactory.getLogger(ReleaseMetadataService.class);

    /** The reusable-catalog references of a release that has none, see {@link #recordCatalogRefs}. */
    static final String NO_CATALOG_REFS = "{}";

    private final ViewContext viewContext;
    private final K8sReleaseRepo releaseRepository;
    private final ObjectMapper objectMapper = new ObjectMapper();
    /** The cluster of the releases named by namespace and name; see {@link #ReleaseMetadataService(ViewContext, ClusterRef)}. */
    private final ClusterRef cluster;

    /**
     * Constructs a {@code ReleaseMetadataService} bound to the given view context.
     *
     * @param ctx the Ambari view context providing the data store and instance configuration
     */
    public ReleaseMetadataService(ViewContext ctx) {
        this(ctx, ClusterRef.DEFAULT);
    }

    /**
     * Constructs a {@code ReleaseMetadataService} whose releases, named by namespace and name, are those of a cluster.
     * Listing every release ({@link #findAll()}) still lists those of every cluster.
     *
     * @param ctx     the Ambari view context providing the data store and instance configuration
     * @param cluster the cluster of the releases named by namespace and name
     */
    public ReleaseMetadataService(ViewContext ctx, ClusterRef cluster) {
        this.viewContext = ctx;
        this.cluster = java.util.Objects.requireNonNull(cluster, "cluster");
        this.releaseRepository = new K8sReleaseRepo(ctx);
    }

    /** The cluster of the releases this service names by namespace and name. */
    public ClusterRef cluster() {
        return cluster;
    }

    /**
     * Looks up the metadata record for a specific release.
     *
     * @param namespace the Kubernetes namespace of the release
     * @param name      the Helm release name
     * @return the entity if found, or {@code null} if no record exists
     */
    public K8sReleaseEntity find(String namespace, String name) {
        return releaseRepository.findById(K8sReleaseEntity.idOf(cluster, namespace, name));
    }

    /**
     * Delete a release metadata record by namespace/release.
     *
     * @param namespace namespace of the release
     * @param name      release name
     */
    public void delete(String namespace, String name) {
        releaseRepository.deleteById(K8sReleaseEntity.idOf(cluster, namespace, name));
        forgetPendingProvisioning(namespace, name);
    }

    // ---------- What KDPS registered outside Kubernetes (see ProvisioningLedger) ----------

    /** Prefix of the view settings keeping the ledger of a release that has no record yet. */
    static final String PENDING_PROVISIONING_PREFIX = "release.provisioning.";

    /** Serialises the read-modify-write of the ledgers: steps of different releases run on several threads. */
    private static final Object PROVISIONING_LOCK = new Object();

    /**
     * Records what a deploy step registered for a release outside Kubernetes. A release that has no record yet (a
     * GitOps release is recorded by its commit, after the steps that register it) keeps its ledger in the view
     * settings until its record is created, which then takes it over. Never throws: a ledger that cannot be written is
     * logged, and the deploy goes on.
     *
     * @param change what to add to the ledger
     */
    public void recordProvisioning(String namespace, String releaseName,
                                   java.util.function.Consumer<ProvisioningLedger> change) {
        if (namespace == null || namespace.isBlank() || releaseName == null || releaseName.isBlank() || change == null) {
            return;
        }
        synchronized (PROVISIONING_LOCK) {
            try {
                K8sReleaseEntity e = find(namespace, releaseName);
                if (e != null) {
                    ProvisioningLedger ledger = e.provisioningLedger();
                    change.accept(ledger);
                    String before = e.getProvisioningJson();
                    e.recordProvisioningLedger(ledger);
                    if (!java.util.Objects.equals(before, e.getProvisioningJson())) {
                        releaseRepository.update(e);
                    }
                    return;
                }
                InstanceSettings settings = new InstanceSettings(viewContext);
                String key = pendingProvisioningKey(namespace, releaseName);
                ProvisioningLedger current = ProvisioningLedger.parse(settings.get(key));
                ProvisioningLedger updated = current.copy();
                change.accept(updated);
                settings.put(key, ProvisioningLedger.fitting(current, updated, InstanceSettings.MAX_VALUE_LENGTH).toJson());
            } catch (RuntimeException ex) {
                LOG.warn("Could not record what KDPS registered for {}/{} outside Kubernetes: {}", namespace,
                        releaseName, ex.toString());
            }
        }
    }

    /**
     * {@link #recordProvisioning}, but failing instead of going on: for a change that must be recorded before KDPS makes
     * it (what a release is given on the platform). Throws when the ledger cannot be read or stored, or would no longer
     * fit and be kept truncated; then nothing was recorded, and the caller makes no change.
     */
    public void recordProvisioningOrFail(String namespace, String releaseName,
                                         java.util.function.Consumer<ProvisioningLedger> change) {
        if (namespace == null || namespace.isBlank() || releaseName == null || releaseName.isBlank() || change == null) {
            throw new IllegalStateException("KDPS does not know which release to record the change for");
        }
        synchronized (PROVISIONING_LOCK) {
            K8sReleaseEntity e = find(namespace, releaseName);
            if (e != null) {
                ProvisioningLedger ledger = e.provisioningLedger();
                if (ledger.isTruncated()) {
                    throw new IllegalStateException("the release's record is already incomplete");
                }
                change.accept(ledger);
                requireFits(ledger);
                e.recordProvisioningLedger(ledger);
                if (e.provisioningLedger().isTruncated()) {
                    throw new IllegalStateException("the release's record would not hold it");
                }
                releaseRepository.update(e);
                return;
            }
            InstanceSettings settings = new InstanceSettings(viewContext);
            String key = pendingProvisioningKey(namespace, releaseName);
            ProvisioningLedger current = ProvisioningLedger.parse(settings.get(key));
            if (current.isTruncated()) {
                throw new IllegalStateException("the release's record is already incomplete");
            }
            ProvisioningLedger updated = current.copy();
            change.accept(updated);
            requireFits(updated);
            settings.put(key, updated.toJson());
            if (ProvisioningLedger.parse(settings.get(key)).isTruncated()) {
                throw new IllegalStateException("the release's record could not be stored");
            }
        }
    }

    private static void requireFits(ProvisioningLedger ledger) {
        String json = ledger.toJson();
        if (json != null && json.length() > InstanceSettings.MAX_VALUE_LENGTH) {
            throw new IllegalStateException("the release's record would not hold it");
        }
    }

    /**
     * What KDPS registered for a release outside Kubernetes: what its record holds, with what was recorded while it
     * had none. Empty when nothing is recorded; truncated when it cannot be read.
     */
    public ProvisioningLedger provisioningOf(String namespace, String releaseName) {
        K8sReleaseEntity e = find(namespace, releaseName);
        return provisioningOf(e, namespace, releaseName);
    }

    /** {@link #provisioningOf(String, String)} for a record already read ({@code null} when there is none). */
    public ProvisioningLedger provisioningOf(K8sReleaseEntity record, String namespace, String releaseName) {
        ProvisioningLedger ledger = record != null ? record.provisioningLedger() : new ProvisioningLedger();
        try {
            ledger.merge(ProvisioningLedger.parse(
                    new InstanceSettings(viewContext).get(pendingProvisioningKey(namespace, releaseName))));
        } catch (RuntimeException ex) {
            LOG.warn("Could not read what KDPS registered for {}/{} before its record existed: {}", namespace,
                    releaseName, ex.toString());
        }
        return ledger;
    }

    /**
     * The ledgers of the other releases KDPS knows, by {@code namespace/release}: what the uninstall of a release
     * checks before taking back something another release may share with it (a Ranger account, a principal, the Atlas
     * federation user, a view instance, a Vault path). A release deployed before KDPS kept ledgers is listed with {@link ProvisioningLedger#unrecorded}.
     * Null when they cannot be read, which the caller takes as "may be shared".
     */
    public Map<String, ProvisioningLedger> otherReleasesProvisioning(String namespace, String releaseName) {
        try {
            Map<String, ProvisioningLedger> others = new java.util.LinkedHashMap<>();
            String self = K8sReleaseEntity.idOf(cluster, namespace, releaseName);
            for (K8sReleaseEntity other : findAll()) {
                // The same name in the same namespace on another cluster is another release, which may share what
                // KDPS registered outside Kubernetes (Keycloak, Ranger and Atlas serve every cluster).
                if (other == null || self.equals(other.getId())) {
                    continue;
                }
                String key = otherReleaseKey(other);
                if (!other.hasProvisioningLedger()) {
                    others.put(key, ProvisioningLedger.unrecorded());
                    continue;
                }
                ProvisioningLedger ledger = other.provisioningLedger();
                if (!ledger.isEmpty()) others.put(key, ledger);
            }
            return others;
        } catch (RuntimeException ex) {
            LOG.warn("Could not read the other releases' ledgers: {}", ex.toString());
            return null;
        }
    }

    /**
     * How the uninstall names another release: {@code namespace/release}, followed by {@code @cluster} on a cluster
     * other than the default one. It starts with the namespace either way, which is how the uninstall tells the
     * releases of a namespace apart ({@code ExternalCleanup}).
     */
    static String otherReleaseKey(K8sReleaseEntity other) {
        ClusterRef otherCluster = other.clusterRef();
        return other.getNamespace() + "/" + other.getReleaseName() + (otherCluster.isDefault() ? "" : "@" + otherCluster.id());
    }

    private String pendingProvisioningKey(String namespace, String releaseName) {
        return PENDING_PROVISIONING_PREFIX + K8sReleaseEntity.idOf(cluster, namespace, releaseName);
    }

    /**
     * Moves the ledger kept while a release had no record into the record just created. The record gets a ledger even
     * when nothing was kept, which tells it apart from a release deployed before KDPS kept ledgers.
     */
    private void adoptPendingProvisioning(K8sReleaseEntity entity) {
        entity.recordProvisioningLedger(entity.provisioningLedger());
        try {
            InstanceSettings settings = new InstanceSettings(viewContext);
            String key = pendingProvisioningKey(entity.getNamespace(), entity.getReleaseName());
            ProvisioningLedger pending = ProvisioningLedger.parse(settings.get(key));
            if (pending.isEmpty()) return;
            ProvisioningLedger ledger = entity.provisioningLedger();
            ledger.merge(pending);
            entity.recordProvisioningLedger(ledger);
        } catch (RuntimeException ex) {
            LOG.warn("Could not move what KDPS registered for {}/{} into its record: {}", entity.getNamespace(),
                    entity.getReleaseName(), ex.toString());
        }
    }

    private void forgetPendingProvisioning(String namespace, String releaseName) {
        try {
            new InstanceSettings(viewContext).delete(pendingProvisioningKey(namespace, releaseName));
        } catch (RuntimeException ex) {
            LOG.warn("Could not forget the ledger kept for {}/{}: {}", namespace, releaseName, ex.toString());
        }
    }

    /**
     * Persist only the PR state for an existing release.
     *
     * @param namespace namespace of the release
     * @param name      release name
     * @param prState   state string (open/closed/merged, etc.)
     */
    public void updatePrState(String namespace, String name, String prState) {
        if (prState == null) {
            return;
        }
        K8sReleaseEntity entity = releaseRepository.findById(K8sReleaseEntity.idOf(cluster, namespace, name));
        if (entity != null) {
            entity.setGitPrState(prState);
            releaseRepository.update(entity);
        }
    }

    /**
     * Updates PR-related fields (URL, number, state) on an existing release metadata record.
     * Only non-blank values that differ from the current record are written.
     *
     * @param namespace the Kubernetes namespace of the release
     * @param name      the Helm release name
     * @param prUrl     the pull request URL; ignored if blank
     * @param prNumber  the pull request number; ignored if blank
     * @param prState   the pull request state (open/closed/merged); ignored if blank
     */
    public void updatePrInfo(String namespace, String name, String prUrl, String prNumber, String prState) {
        if ((prUrl == null || prUrl.isBlank()) && (prNumber == null || prNumber.isBlank()) && (prState == null || prState.isBlank())) {
            return;
        }
        K8sReleaseEntity entity = releaseRepository.findById(K8sReleaseEntity.idOf(cluster, namespace, name));
        if (entity == null) {
            return;
        }
        boolean dirty = false;
        if (prUrl != null && !prUrl.isBlank() && !prUrl.equals(entity.getGitPrUrl())) {
            entity.setGitPrUrl(prUrl);
            dirty = true;
        }
        if (prNumber != null && !prNumber.isBlank() && !prNumber.equals(entity.getGitPrNumber())) {
            entity.setGitPrNumber(prNumber);
            dirty = true;
        }
        if (prState != null && !prState.isBlank() && !prState.equals(entity.getGitPrState())) {
            entity.setGitPrState(prState);
            dirty = true;
        }
        if (dirty) {
            releaseRepository.update(entity);
        }
    }

    /**
     * What the global configuration version of a release record holds once the release must be restarted: something
     * its pods read at startup (its keytab, its OIDC client secret) changed outside a deploy. It never equals a
     * configuration fingerprint, so the Releases page offers "Resync / restart" until a deploy has restarted the
     * release's pods and recorded the current fingerprint (see {@link #clearRestartRequired}).
     */
    public static final String RESTART_REQUIRED_MARKER = "restart-required";

    /**
     * Flags a release for a restart, see {@link #RESTART_REQUIRED_MARKER}. Does nothing for a release without a
     * record.
     */
    public void markRestartRequired(String namespace, String name) {
        K8sReleaseEntity entity = releaseRepository.findById(K8sReleaseEntity.idOf(cluster, namespace, name));
        if (entity == null || RESTART_REQUIRED_MARKER.equals(entity.getGlobalConfigVersion())) {
            return;
        }
        entity.setGlobalConfigVersion(RESTART_REQUIRED_MARKER);
        releaseRepository.update(entity);
    }

    /**
     * Clears the restart flag of a release once its pods were restarted, see {@link #RESTART_REQUIRED_MARKER}. Does
     * nothing for a release that is not flagged.
     *
     * @param globalConfigVersion the global configuration fingerprint the release was deployed with
     */
    public void clearRestartRequired(String namespace, String name, String globalConfigVersion) {
        K8sReleaseEntity entity = releaseRepository.findById(K8sReleaseEntity.idOf(cluster, namespace, name));
        if (!restartMarked(entity)) {
            return;
        }
        entity.setGlobalConfigVersion(globalConfigVersion);
        releaseRepository.update(entity);
    }

    /** Whether a release record says the release must be restarted, see {@link #RESTART_REQUIRED_MARKER}. */
    public static boolean restartMarked(K8sReleaseEntity entity) {
        return entity != null && RESTART_REQUIRED_MARKER.equals(entity.getGlobalConfigVersion());
    }

    /**
     * Return all managed releases recorded in the datastore.
     */
    public List<K8sReleaseEntity> findAll() {
        return new java.util.ArrayList<>(releaseRepository.findAll());
    }

    /**
     * Returns the logical identifiers of Helm releases wired to the provided security profile.
     *
     * @param profileName security profile name
     * @return list of namespace/release strings
     */
    public List<String> findReleasesUsingProfile(String profileName) {
        if (profileName == null || profileName.isBlank()) {
            return java.util.Collections.emptyList();
        }
        List<String> results = new java.util.ArrayList<>();
        for (K8sReleaseEntity entity : releaseRepository.findAll()) {
            if (profileName.equals(entity.getSecurityProfile())) {
                results.add(entity.getNamespace() + "/" + entity.getReleaseName());
            }
        }
        return results;
    }

    /**
     * Points every release recorded with one security profile at another, for a profile replaced by another under a
     * new name: their next deploy applies the new one.
     *
     * @param fromProfile the profile the releases are recorded with
     * @param toProfile   the profile they use from now on
     * @return the releases ({@code namespace/release}) that were changed
     */
    public List<String> reassignSecurityProfile(String fromProfile, String toProfile) {
        if (fromProfile == null || fromProfile.isBlank() || toProfile == null || toProfile.isBlank()) {
            return java.util.Collections.emptyList();
        }
        List<String> changed = new java.util.ArrayList<>();
        for (K8sReleaseEntity entity : releaseRepository.findAll()) {
            if (fromProfile.equals(entity.getSecurityProfile())) {
                entity.setSecurityProfile(toProfile);
                releaseRepository.update(entity);
                changed.add(entity.getNamespace() + "/" + entity.getReleaseName());
            }
        }
        return changed;
    }

    /**
     * Creates or updates the metadata record for a Helm install or upgrade operation.
     * All nullable parameters are ignored when {@code null} or blank.
     *
     * @param namespace            the Kubernetes namespace
     * @param releaseName          the Helm release name
     * @param serviceKey           optional service key identifying the chart type; may be {@code null}
     * @param chartRef             the chart reference used for the deployment
     * @param repoId               the repository ID; may be {@code null}
     * @param version              the chart version deployed; may be {@code null}
     * @param values               the values map applied; may be {@code null}
     * @param deploymentId         a UUID identifying the deployment operation; may be {@code null}
     * @param endpoints            discovered endpoint list to snapshot; may be {@code null}
     * @param globalConfigVersion  version string of the global config applied; may be {@code null}
     * @param securityProfile      the security profile name applied; may be {@code null}
     * @param securityProfileHash  hash of the applied security profile; may be {@code null}
     * @param deploymentMode       deployment mode identifier (e.g. "git", "ui"); may be {@code null}
     * @param gitCommitSha         the git commit SHA; may be {@code null}
     * @param gitBranch            the git branch name; may be {@code null}
     * @param gitPath              the path within the git repository; may be {@code null}
     * @param gitRepoUrl           the git repository URL; may be {@code null}
     * @param gitCredentialAlias   the credential alias for git; may be {@code null}
     * @param gitCommitMode        the commit mode (e.g. "direct", "pr"); may be {@code null}
     * @param gitPrUrl             the pull request URL; may be {@code null}
     * @param gitPrNumber          the pull request number; may be {@code null}
     * @param gitPrState           the pull request state; may be {@code null}
     */
    /**
     * Persist (or clear, with null/blank) the reusable-catalog references of a release. Separate
     * from {@link #recordInstallOrUpgrade} on purpose: only Trino deploys set it and the metadata
     * record call already carries twenty positional parameters.
     * <p>
     * No references are stored as {@code {}}, never as null: the DataStore leaves a column alone when
     * it is given null, so a null would keep the catalogs of the previous deploy attached.
     */
    public void recordCatalogRefs(String namespace, String releaseName, String catalogRefsJson) {
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null) return;
        String v = catalogRefsJson == null || catalogRefsJson.isBlank() ? NO_CATALOG_REFS : catalogRefsJson;
        String current = e.getCatalogRefsJson() == null || e.getCatalogRefsJson().isBlank()
                ? NO_CATALOG_REFS : e.getCatalogRefsJson();
        if (v.equals(current)) return;
        e.setCatalogRefsJson(v);
        releaseRepository.update(e);
    }

    /**
     * Detaches one reusable catalog from a release, for a catalog removed from the release outside the wizard
     * (dropped and forgotten on the Trino Catalogs page), so the release no longer holds it from deletion.
     *
     * @param catalogName the catalog's name in the release
     */
    public void forgetCatalogRef(String namespace, String releaseName, String catalogName) {
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null || catalogName == null) return;
        java.util.Map<String, java.util.Map<String, String>> refs = TrinoCatalogService.parseRefs(e.getCatalogRefsJson());
        if (refs.remove(catalogName) == null) return;
        recordCatalogRefs(namespace, releaseName, TrinoCatalogService.toRefsJson(refs));
    }

    /**
     * Records the truststores selected for a release, so a later redeploy without a selection keeps them.
     *
     * @param refs the selection; an empty list is a choice too (default truststores only); null changes nothing
     */
    public void recordTruststoreRefs(String namespace, String releaseName, java.util.List<String> refs) {
        if (refs == null) return;
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null || java.util.Objects.equals(refs, e.getTruststoreRefs())) return;
        e.setTruststoreRefs(refs);
        releaseRepository.update(e);
    }

    /**
     * Records where the last GitOps change of a release went, exactly as given: a value left out is cleared, so a
     * direct commit forgets the pull request of an earlier change and a deploy ends a removal that was waiting for its
     * merge. The base branch is kept for the next deploys, which need not name it.
     *
     * @param branch     the branch the change was pushed to: the base branch for a direct commit
     * @param baseBranch the branch Flux reconciles; null or blank keeps the recorded one
     * @param commitMode DIRECT_COMMIT or PR_MODE
     * @param prUrl      the pull request of the change, or null for none
     * @param prNumber   its number, or null
     * @param prState    its state, or null
     * @param specDigest the spec digest annotation of the HelmRelease Git now holds for the release, or null
     */
    /** Records the GitOps output profile a release is written into Git with; {@code null} for the Flux layout. */
    public void recordGitProfile(String namespace, String releaseName, String profile) {
        recordGitProfile(namespace, releaseName, profile, null);
    }

    /**
     * Records the GitOps output profile a release is written into Git with ({@code null} for the Flux layout) and the
     * files of the release the deploy wrote with it, which its uninstall removes ({@code null} or empty: none kept).
     */
    public void recordGitProfile(String namespace, String releaseName, String profile, java.util.List<String> files) {
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null) return;
        e.setGitProfile(profile);
        e.setGitProfileFiles(profile == null ? null : files);
        releaseRepository.update(e);
    }

    public void recordGitChange(String namespace, String releaseName, String branch, String baseBranch,
                                String commitMode, String prUrl, String prNumber, String prState,
                                String specDigest) {
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null) return;
        e.setGitBranch(branch);
        if (baseBranch != null && !baseBranch.isBlank()) {
            e.setGitBaseBranch(baseBranch);
        }
        e.setGitCommitMode(commitMode);
        e.setGitPrUrl(prUrl);
        e.setGitPrNumber(prNumber);
        e.setGitPrState(prState);
        e.setGitSpecDigest(specDigest);
        e.setGitPendingDelete(false);
        e.setGitRemovedHelmReleases(null);
        releaseRepository.update(e);
    }

    /**
     * Records that the uninstall of a GitOps release waits for the merge of its removal: the release keeps running, and
     * its record, until the removal reaches the branch Flux reconciles.
     *
     * @param branch       the branch the removal was pushed to
     * @param prUrl        the pull request proposing it
     * @param prNumber     its number
     * @param prState      its state
     * @param helmReleases the HelmReleases the removal takes out of Git, as {@code <namespace>/<name>}
     */
    public void recordPendingRemoval(String namespace, String releaseName, String branch, String prUrl,
                                     String prNumber, String prState, List<String> helmReleases) {
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null) return;
        e.setGitBranch(branch);
        e.setGitPrUrl(prUrl);
        e.setGitPrNumber(prNumber);
        e.setGitPrState(prState);
        e.setGitPendingDelete(true);
        e.setGitRemovedHelmReleases(helmReleases);
        releaseRepository.update(e);
    }

    /**
     * Records the credential store alias a GitOps release pushes with, when a deploy that changed nothing in Git still
     * gave it a new Git credential.
     *
     * @param alias the alias; null or blank changes nothing
     */
    public void recordGitCredentialAlias(String namespace, String releaseName, String alias) {
        if (alias == null || alias.isBlank()) return;
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null || alias.equals(e.getGitCredentialAlias())) return;
        e.setGitCredentialAlias(alias);
        releaseRepository.update(e);
    }

    /**
     * Records the SSH host keys of a GitOps release's Git server, which its later operations require the server to
     * present.
     *
     * @param knownHosts known_hosts lines; null or blank changes nothing
     */
    public void recordGitSshKnownHosts(String namespace, String releaseName, String knownHosts) {
        if (knownHosts == null || knownHosts.isBlank()) return;
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null || knownHosts.equals(e.getGitSshKnownHosts())) return;
        e.setGitSshKnownHosts(knownHosts);
        if (!knownHosts.equals(e.getGitSshKnownHosts())) {
            // The keys recorded before are removed all the same, so that the later operations read the current ones
            // from the Git credential rather than keys the server may no longer present.
            LOG.warn("The Git server host keys of {}/{} were not recorded with the release: its Git metadata is full;"
                    + " they stay recorded with its Git credential", namespace, releaseName);
        }
        releaseRepository.update(e);
    }

    /**
     * Records the objects KDPS created for a release outside its chart (see {@link KdpsReleaseObjects}), as found on
     * the cluster after a deploy. The ClusterRoleBindings recorded before are kept: an account that may not list them
     * finds none, although they are still there, and the uninstall deletes one only when it is recorded.
     *
     * @param objects the objects found, as {@code <Kind>/<name>}; null changes nothing
     */
    public void recordKdpsObjects(String namespace, String releaseName, java.util.List<String> objects) {
        if (objects == null) return;
        K8sReleaseEntity e = find(namespace, releaseName);
        if (e == null) return;
        java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(objects);
        java.util.List<String> before = e.getKdpsObjects();
        if (before != null) {
            before.stream().filter(o -> o != null && o.startsWith(KdpsReleaseObjects.CLUSTER_ROLE_BINDING + "/"))
                    .forEach(merged::add);
        }
        java.util.List<String> recorded = new java.util.ArrayList<>(merged);
        if (recorded.equals(before)) return;
        e.setKdpsObjects(recorded);
        releaseRepository.update(e);
    }

    /** The truststores recorded for a release, or {@code null} when no selection was ever recorded. */
    public java.util.List<String> truststoreRefs(String namespace, String releaseName) {
        K8sReleaseEntity e = find(namespace, releaseName);
        return e == null ? null : e.getTruststoreRefs();
    }

    public void recordInstallOrUpgrade(
            String namespace,
            String releaseName,
            String serviceKey,           // can be null if unknown
            String platformContextId,    // KDPS context the release was deployed against; can be null
            String chartRef,
            String repoId,               // can be null
            String version,              // can be null
            Map<String,Object> values,   // can be null
            String deploymentId,         // UUID generated by UI or backend; can be null
            List<Map<String,Object>> endpoints,
            String globalConfigVersion,
            String securityProfile,
            String securityProfileHash,
            String deploymentMode,
            String gitCommitSha,
            String gitBranch,
            String gitPath,
            String gitRepoUrl,
            String gitCredentialAlias,
            String gitCommitMode,
            String gitPrUrl,
            String gitPrNumber,
            String gitPrState
    ) {
        String releaseId = K8sReleaseEntity.idOf(cluster, namespace, releaseName);
        K8sReleaseEntity entity = releaseRepository.findById(releaseId);
        boolean isNewEntity = (entity == null);
        
        if (entity == null) {
            entity = new K8sReleaseEntity();
            entity.setId(releaseId);
            entity.setNamespace(namespace);
            entity.setReleaseName(releaseName);
            entity.setCreatedAt(Instant.now().toString());
        }

        entity.setManagedByUi(true);
        if (serviceKey != null && !serviceKey.isBlank()) entity.setServiceKey(serviceKey);
        if (platformContextId != null && !platformContextId.isBlank()) entity.setPlatformContextId(platformContextId);
        if (chartRef != null && !chartRef.isBlank()) entity.setChartRef(chartRef);
        if (repoId != null && !repoId.isBlank()) entity.setRepoId(repoId);
        if (version != null && !version.isBlank()) entity.setVersion(version);
        if (deploymentId != null && !deploymentId.isBlank()) entity.setDeploymentId(deploymentId);

        if (globalConfigVersion != null && !globalConfigVersion.isBlank()) {
            entity.setGlobalConfigVersion(globalConfigVersion);
        }
        if (securityProfile != null && !securityProfile.isBlank()) {
            entity.setSecurityProfile(securityProfile);
        }
        if (securityProfileHash != null && !securityProfileHash.isBlank()) {
            entity.setSecurityProfileHash(securityProfileHash);
        }
        if (deploymentMode != null && !deploymentMode.isBlank()) {
            entity.setDeploymentMode(deploymentMode);
        }
        if (gitCommitSha != null && !gitCommitSha.isBlank()) {
            entity.setGitCommitSha(gitCommitSha);
        }
        if (gitBranch != null && !gitBranch.isBlank()) {
            entity.setGitBranch(gitBranch);
        }
        if (gitPath != null && !gitPath.isBlank()) {
            entity.setGitPath(gitPath);
        }
        if (gitRepoUrl != null && !gitRepoUrl.isBlank()) {
            entity.setGitRepoUrl(gitRepoUrl);
        }
        if (gitCredentialAlias != null && !gitCredentialAlias.isBlank()) {
            entity.setGitCredentialAlias(gitCredentialAlias);
        }
        if (gitCommitMode != null && !gitCommitMode.isBlank()) {
            entity.setGitCommitMode(gitCommitMode);
        }
        if (gitPrUrl != null && !gitPrUrl.isBlank()) {
            entity.setGitPrUrl(gitPrUrl);
        }
        if (gitPrNumber != null && !gitPrNumber.isBlank()) {
            entity.setGitPrNumber(gitPrNumber);
        }
        if (gitPrState != null && !gitPrState.isBlank()) {
            entity.setGitPrState(gitPrState);
        }

        // store endpoints snapshot as JSON
        if (endpoints != null && !endpoints.isEmpty()) {
            try {
                LOG.info("Endpoint detected, storing them");
                entity.setEndpointsJson(objectMapper.writeValueAsString(endpoints));
            } catch (Exception ex) {
                LOG.warn("Failed to serialize endpoints for {}:{}", namespace, releaseName, ex);
            }
        } else {
            entity.setEndpointsJson(null);
        }
        entity.setUpdatedAt(Instant.now().toString());

        if (isNewEntity) {
            // What the deploy registered before the record existed comes with it.
            synchronized (PROVISIONING_LOCK) {
                adoptPendingProvisioning(entity);
                releaseRepository.create(entity);
                forgetPendingProvisioning(namespace, releaseName);
            }
        } else {
            releaseRepository.update(entity);
        }
    }

    /**
     * Annotates the latest Helm-managed secret for a release with the provided key-value pairs.
     * Failures are logged but not propagated.
     *
     * @param namespace   the Kubernetes namespace of the release
     * @param releaseName the Helm release name whose secret should be annotated
     * @param annotations the annotations to merge into the secret's metadata
     */
    public void annotateHelmSecret(String namespace, String releaseName, Map<String,String> annotations) {
        try {
            KubernetesService kubernetesService = KubernetesService.get(viewContext, cluster);
            KubernetesClient kubernetesClient = kubernetesService.getClient();
            
            if (kubernetesClient == null) {
                LOG.info("Kubernetes client not configured; skip helm secret annotation");
                return;
            }

            List<Secret> secrets = kubernetesClient.secrets()
                    .inNamespace(namespace)
                    .withLabel("owner", "helm")
                    .list().getItems();

            // Find the secret "sh.helm.release.v1.<release>.vN" with max N
            String secretPrefix = "sh.helm.release.v1." + releaseName + ".v";
            Secret latestSecret = secrets.stream()
                    .filter(secret -> secret.getMetadata() != null && secret.getMetadata().getName() != null)
                    .filter(secret -> secret.getMetadata().getName().startsWith(secretPrefix))
                    .max(Comparator.comparingInt(secret -> parseRevision(secret.getMetadata().getName(), secretPrefix)))
                    .orElse(null);

            if (latestSecret == null) {
                LOG.warn("No helm secret found for {} in namespace {}", releaseName, namespace);
                return;
            }

            final String secretName = latestSecret.getMetadata().getName();
            kubernetesClient.secrets().inNamespace(namespace).withName(secretName).edit(secret -> {
                Map<String,String> existingAnnotations = secret.getMetadata().getAnnotations();
                if (existingAnnotations == null) {
                    existingAnnotations = new HashMap<>();
                }
                existingAnnotations.putAll(annotations);
                secret.getMetadata().setAnnotations(existingAnnotations);
                return secret;
            });

            LOG.info("Annotated helm secret {} with {}", secretName, annotations);
        } catch (Exception ex) {
            LOG.warn("Failed to annotate helm secret for {}:{} -> {}", namespace, releaseName, ex.toString());
        }
    }

    private static int parseRevision(String secretName, String prefix) {
        try {
            String revisionSuffix = secretName.substring(prefix.length());
            return Integer.parseInt(revisionSuffix);
        } catch (Exception e) {
            return -1;
        }
    }

    private String canonicalJson(Map<String,Object> values) throws JsonProcessingException {
        // Stable canonical JSON (ObjectMapper's default key order is suitable for simple hashing)
        return objectMapper.writeValueAsString(values);
    }

    private static String sha256Hex(String input) {
        try {
            MessageDigest messageDigest = MessageDigest.getInstance("SHA-256");
            byte[] hashBytes = messageDigest.digest(input.getBytes(StandardCharsets.UTF_8));
            StringBuilder hexString = new StringBuilder();
            for (byte b : hashBytes) {
                hexString.append(String.format("%02x", b));
            }
            return hexString.toString();
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }


    /**
     * Persists an updated endpoint snapshot for an existing release metadata record.
     *
     * @param namespace   the Kubernetes namespace of the release
     * @param releaseName the Helm release name
     * @param endpoints   the new list of endpoint maps to store; {@code null} is a no-op
     */
    public void recordEndpoints(String namespace,
                                String releaseName,
                                List<Map<String,Object>> endpoints) {
        if (endpoints == null) {
            return;
        }
        try {
            String releaseId = K8sReleaseEntity.idOf(cluster, namespace, releaseName);
            K8sReleaseEntity entity = releaseRepository.findById(releaseId);
            if (entity == null) {
                LOG.warn("recordEndpoints: no metadata entity found for {}/{}; skipping endpoints", namespace, releaseName);
                return;
            }

            String json = objectMapper.writeValueAsString(endpoints);
            entity.setEndpointsJson(json);
            entity.setUpdatedAt(Instant.now().toString());
            releaseRepository.update(entity);

            LOG.info("Recorded {} endpoints for release {}/{}", endpoints.size(), namespace, releaseName);
        } catch (Exception e) {
            LOG.warn("Failed to record endpoints for {}/{}: {}", namespace, releaseName, e.toString());
        }
    }

    /**
     * Discover external endpoints (Ingress / LoadBalancer services) for a given release.
     * No new service class, just piggybacks on KubernetesService.
     */
    public List<ReleaseEndpointDTO> discoverExternalClusterEndpoints(String namespace, String releaseName) {
        List<ReleaseEndpointDTO> result = new ArrayList<>();

        try {
            KubernetesService ks = KubernetesService.get(viewContext, cluster);
            KubernetesClient client = ks.getClient();
            if (client == null) {
                LOG.info("discoverClusterEndpoints: no Kubernetes client, skipping discovery");
                return result;
            }

            // Helm sets app.kubernetes.io/instance=<releaseName> on all its stuff
            Map<String, String> selector = Map.of("app.kubernetes.io/instance", releaseName);

            // 1) Ingresses (vanilla Kubernetes)
            List<Ingress> ingresses = client.network()
                    .v1()
                    .ingresses()
                    .inNamespace(namespace)
                    .withLabels(selector)
                    .list()
                    .getItems();
            // A release applied from Git by Argo CD carries Argo CD's application name in that label: KDPS's own label.
            if (ingresses.isEmpty()) {
                ingresses = client.network().v1().ingresses()
                        .inNamespace(namespace)
                        .withLabel(KubernetesService.GITOPS_RELEASE_LABEL, releaseName)
                        .list()
                        .getItems();
            }
            // Fallback: if no labeled ingress, try name-based contains releaseName
            if (ingresses.isEmpty()) {
                ingresses = client.network().v1().ingresses()
                        .inNamespace(namespace)
                        .list()
                        .getItems()
                        .stream()
                        .filter(i -> i.getMetadata() != null && i.getMetadata().getName() != null
                                && i.getMetadata().getName().toLowerCase(Locale.ROOT).contains(releaseName.toLowerCase(Locale.ROOT)))
                        .collect(Collectors.toList());
            }

            for (Ingress ing : ingresses) {
                if (ing.getSpec() == null) continue;

                // Precompute TLS hosts declared on this ingress. If any TLS block exists,
                // we prefer https even when host is null/missing to avoid serving http links
                // when TLS is configured at the ingress level.
                Set<String> tlsHosts = new HashSet<>();
                List<IngressTLS> tlsList = ing.getSpec().getTls();
                if (tlsList != null) {
                    for (IngressTLS tls : tlsList) {
                        if (tls.getHosts() != null) {
                            tlsHosts.addAll(tls.getHosts());
                        }
                    }
                }
                boolean ingressHasTls = tlsList != null && !tlsList.isEmpty();

                if (ing.getSpec().getRules() == null) continue;
                for (IngressRule rule : ing.getSpec().getRules()) {
                    String host = rule.getHost();
                    HTTPIngressRuleValue http = rule.getHttp();
                    if (http == null || http.getPaths() == null) continue;

                    boolean useHttps = (host != null && tlsHosts.contains(host)) || ingressHasTls;
                    String scheme = useHttps ? "https" : "http";

                    for (HTTPIngressPath p : http.getPaths()) {
                        String path = (p.getPath() != null) ? p.getPath() : "/";
                        String url = scheme + "://" + host + path;

                        ReleaseEndpointDTO dto = new ReleaseEndpointDTO();
                        dto.setId("ingress-" + safeId(host, path));
                        // The path tells two entries of one host apart; the root needs none.
                        dto.setLabel("Ingress " + (host != null ? host : "") + ("/".equals(path) ? "" : path));
                        dto.setUrl(url);
                        dto.setKind("public");
                        dto.setDescription("Discovered from Ingress " +
                                (ing.getMetadata() != null ? ing.getMetadata().getName() : ""));
                        result.add(dto);
                    }
                }
            }

            // 1b) OpenShift Routes — on OpenShift charts emit Routes instead of Ingresses, so the
            // Ingress scan above finds nothing. Surface the release's Routes as public endpoints too.
            if (ks.isOpenShiftCluster()) {
                for (Map<String, Object> r : ks.listRoutes(namespace)) {
                    String name = r.get("name") != null ? String.valueOf(r.get("name")) : null;
                    String url = r.get("url") != null ? String.valueOf(r.get("url")) : null;
                    if (name == null
                            || !name.toLowerCase(Locale.ROOT).contains(releaseName.toLowerCase(Locale.ROOT))
                            || url == null || url.isBlank()) {
                        continue;
                    }
                    ReleaseEndpointDTO dto = new ReleaseEndpointDTO();
                    dto.setId("route-" + name);
                    dto.setLabel("Route " + (r.get("host") != null ? r.get("host") : name));
                    dto.setUrl(url);
                    dto.setKind("public");
                    dto.setDescription("Discovered from OpenShift Route " + name);
                    result.add(dto);
                }
            }

            // 2) Services of type LoadBalancer
            List<Service> services = client.services()
                    .inNamespace(namespace)
                    .withLabels(selector)
                    .list()
                    .getItems();
            if (services.isEmpty()) {
                services = client.services()
                        .inNamespace(namespace)
                        .list()
                        .getItems()
                        .stream()
                        .filter(s -> s.getMetadata() != null && s.getMetadata().getName() != null
                                && s.getMetadata().getName().toLowerCase(Locale.ROOT).contains(releaseName.toLowerCase(Locale.ROOT)))
                        .collect(Collectors.toList());
            }

            for (Service svc : services) {
                if (svc.getSpec() == null) continue;
                if (!"LoadBalancer".equalsIgnoreCase(svc.getSpec().getType())) continue;

                String externalHost = null;
                if (svc.getStatus() != null
                        && svc.getStatus().getLoadBalancer() != null
                        && svc.getStatus().getLoadBalancer().getIngress() != null
                        && !svc.getStatus().getLoadBalancer().getIngress().isEmpty()) {
                    var ingress = svc.getStatus().getLoadBalancer().getIngress().get(0);
                    if (ingress.getHostname() != null) {
                        externalHost = ingress.getHostname();
                    } else if (ingress.getIp() != null) {
                        externalHost = ingress.getIp();
                    }
                }

                if (externalHost == null) {
                    continue;
                }

                // pick first port or a port named "http"
                ServicePort chosen = null;
                List<ServicePort> ports = svc.getSpec().getPorts();
                if (ports != null && !ports.isEmpty()) {
                    for (ServicePort sp : ports) {
                        if ("http".equalsIgnoreCase(sp.getName())) {
                            chosen = sp;
                            break;
                        }
                    }
                    if (chosen == null) {
                        chosen = ports.get(0);
                    }
                }

                String url = "http://" + externalHost
                        + (chosen != null ? ":" + chosen.getPort() : "");

                ReleaseEndpointDTO dto = new ReleaseEndpointDTO();
                dto.setId("lb-" + svc.getMetadata().getName());
                dto.setLabel("LoadBalancer " + svc.getMetadata().getName());
                dto.setUrl(url);
                dto.setKind("public");
                dto.setDescription("Discovered from Service of type LoadBalancer");
                result.add(dto);
            }

        } catch (Exception ex) {
            LOG.warn("discoverClusterEndpoints failed for {}/{}: {}", namespace, releaseName, ex.toString());
        }

        return result;
    }

    private static String safeId(String host, String path) {
        String h = (host == null ? "nohost" : host.replaceAll("[^a-zA-Z0-9]", "-"));
        String p = (path == null ? "" : path.replaceAll("[^a-zA-Z0-9]", "-"));
        return (h + "-" + p).replaceAll("-+", "-");
    }
}
