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

package org.apache.ambari.view.k8s.model;

import com.marcnuri.helm.Release;

import java.util.List;

public class HelmReleaseDTO {
    public String id;
    public String name;
    public String namespace;
    public String chart;
    public String version;
    public String appVersion;
    public String status;
    public String updated;

    public boolean managedByUi;
    public String serviceKey;
    public java.util.Map<String, java.util.Map<String, String>> catalogRefs; // reusable Trino catalogs attached: name -> {id, hash}
    public Boolean catalogManagement; // Trino: whether the Catalogs action can run on the release (null: not Trino, or unknown)
    public java.util.List<String> truststoreRefs; // truststores selected for the release (null: never recorded)
    public String platformContextId; // KDPS context the release was deployed against (for Upgrade/Config preselect)
    public String kubernetesCluster; // id of the Kubernetes cluster the release is on
    public String repoId;
    public String chartRef;
    public boolean restartRequired;
    public String securityProfile;
    public boolean securityProfileStale;
    /** The last deploy left the release without any source of people's groups: rules given to a group match nobody. */
    public boolean noGroupSource;
    public String message;
    public String lastAppliedRevision;
    public String lastAttemptedRevision;
    public String lastHandledReconcileAt;
    public String deploymentMode; // DIRECT_HELM (default) or FLUX_GITOPS
    public String gitCommitSha;
    public String gitBranch;
    public String gitBaseBranch; // the branch Flux reconciles, which every change of the release lands on
    public Boolean gitBaseBranchAssumed; // true when no base branch is recorded and main is only assumed
    public String gitCommitMode; // DIRECT_COMMIT or PR_MODE, as the release was last deployed
    public String gitProfile; // the GitOps profile the release is written with; null for the Flux layout
    public Boolean gitPendingDelete; // true while the uninstall waits for its removal pull request to be merged
    public Boolean installed; // false for a GitOps release Helm does not list (not installed by Flux yet, or removed)
    public String runningVersion; // GitOps profile release applied without Helm: the chart version its workloads run
    public String appliedBy; // GitOps profile release applied without Helm: what applied it, e.g. "Argo CD application x"
    public Boolean valuesHeldInGit; // GitOps release Helm does not list: whether KDPS keeps the values it committed for it, to redeploy from
    public String gitPath;
    public String gitRepoUrl;
    public String gitPrUrl;
    public String gitPrNumber;
    public String gitPrState;
    public String sourceStatus;
    public String sourceMessage;
    public String sourceName;
    public String sourceNamespace;
    public String reconcileState;
    public String reconcileMessage;
    public String observedGeneration;
    public String desiredGeneration;
    public boolean staleGeneration;
    public String lastTransitionTime;
    public java.util.List<java.util.Map<String, String>> conditions;
    public java.util.List<java.util.Map<String, String>> sourceConditions;
    public String conditionSummary;
    public String sourceConditionSummary;
    public List<ReleaseEndpointDTO> endpoints;
    /**
     * The Kerberos principals KDPS issued keytabs of for the release: principal, secret, kdcContextId (null for the
     * Ambari cluster's KDC), created (whether KDPS created the account), kvno, issuedAt, issuedBy.
     */
    public List<java.util.Map<String, Object>> kerberosPrincipals;

    private static String parseVersionFromChart(String chart) {
        if (chart == null || chart.isBlank()) return null;
        // Common helm string: "<name>-<version>" optionally with repo prefix already stripped.
        int idx = chart.lastIndexOf('-');
        if (idx > 0 && idx < chart.length() - 1) {
            String maybeVersion = chart.substring(idx + 1);
            // crude semver-ish check
            if (maybeVersion.matches("\\d+\\.\\d+.*")) {
                return maybeVersion;
            }
        }
        return null;
    }

    /** A row from what the Releases page reads of a release without Helm: the same columns as {@link #from(Release)}. */
    public static HelmReleaseDTO from(org.apache.ambari.view.k8s.service.HelmReleaseIndex.Listed r) {
        HelmReleaseDTO dto = new HelmReleaseDTO();
        dto.id = r.name;
        dto.name = r.name;
        dto.namespace = r.namespace;
        dto.chart = r.chart;
        dto.version = parseVersionFromChart(r.chart);
        dto.appVersion = r.appVersion;
        dto.status = r.status;
        dto.updated = null;
        return dto;
    }

    public static HelmReleaseDTO from(Release r) {
        HelmReleaseDTO dto = new HelmReleaseDTO();
        dto.id = r.getName();
        dto.name = r.getName();
        dto.namespace = r.getNamespace();
        dto.chart = r.getChart();
        dto.version = parseVersionFromChart(r.getChart()); // best-effort from chart string
        dto.appVersion = r.getAppVersion();
        dto.status = String.valueOf(r.getStatus());
        dto.updated = null;
        return dto;
    }
}
