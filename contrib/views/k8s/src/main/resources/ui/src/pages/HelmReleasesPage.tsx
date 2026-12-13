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

// ui/src/pages/HelmReleasesPage.tsx
import React, { useCallback, useEffect, useMemo, useState } from 'react';
import { Alert, Typography, Button, Table, Input, Space, Modal, message, Dropdown, Skeleton, Result, Tag, Tooltip, Switch, Descriptions, Row, Col, Progress, Radio, Select, Checkbox } from 'antd';
import { useLocation, useNavigate } from 'react-router-dom';
import { getServiceSummaries, getReleaseValues, uninstallHelm, getReleaseKdpsObjects, getReleaseKeptOnUninstall, type KeptOnUninstallEntry, getReleaseExternalRegistrations, getPlatformGrantsRemoval, type ExternalCleanupMode, type ExternalCleanupReport, getHelmReleases, getReleaseStatus, submitHelmDeploy, regenerateReleaseKeytabs, reapplyReleaseRangerRepository, registerReleaseOidcClient, getReleaseActionRefusals, upgradeReleaseChart, rollbackReleaseToRevision, getReleaseHistory, getReleaseTlsState, renewReleaseTls, triggerReplayableAction, checkReleaseAtlasFederation, fixRestartAtlasFederation, getAmbariRequestProgress, adoptRelease, retryReleaseReconcile, type AtlasFederationCheck, type ReleaseTlsEntry, type ReplayableAction } from '../api/client';
import { EXTERNAL_CLEANUP_CHOICES, UNINSTALL_POLARIS_REVOCATION, uninstallExternalRemovals, uninstallFollowUps, uninstallKdpsObjectRemovals, uninstallSignInRemovals } from '../utils/uninstallFollowUps';
import type { HelmHistoryEntry } from '../api/client';
import { getPods, listDeployments, type DeploymentRow } from '../api/client';
import type { KubePod } from '../types/KubeTypes';
import type { AvailableServices } from '../types/ServiceTypes';
import type { HelmRelease } from '../types';
import { deployedBy } from './deployedBy';
import ReleasePrincipals from './ReleasePrincipals';
import { gitOptionsForRelease, NOT_INSTALLED_BY_FLUX, notInstalledByFlux, releaseRedeployPayload, rollbackHeldInGit, ROLLBACK_IN_GIT } from './releaseRedeploy';
import { deploySubmittedMessage } from '../components/common/operationOutcome';
import { offersCatalogs } from './releaseCatalogs';
import { repairActionState, type RepairAction, type RepairActionState } from './releaseRepairActions';
import { offeredOnPlatform } from './catalogPlatforms';
import type { MenuProps } from 'antd';
import { PlusOutlined, MoreOutlined, SyncOutlined, DeleteOutlined, ReloadOutlined, InfoCircleOutlined, KeyOutlined, SafetyCertificateOutlined, ExperimentOutlined, ArrowUpOutlined, RollbackOutlined, DatabaseOutlined } from '@ant-design/icons';
import { useClusterStatus } from '../context/ClusterStatusContext';
import { useViewedCluster } from '../context/ViewedClusterContext';
import ClusterLoadProgress from '../components/releases/ClusterLoadProgress';
import { ALL_CLUSTERS, RELEASES_PER_CLUSTER, listReleasesAcrossClusters, releaseRowKey, type ClusterProgress, type UnlistedCluster } from './releasesAcrossClusters';
import StatusTag from '../components/common/StatusTag';
import PermissionGuard from '../components/common/PermissionGuard';
import BackgroundOperationsModal from '../components/common/BackgroundOperationsModal';
import { serviceIcon } from '../assets/services';
import { getAtStr } from '../components/ServiceInstallationModal/bindings';
import { useCapabilities } from '../components/ServiceInstallationModal/capabilities';

import TrinoCatalogsModal from '../components/common/TrinoCatalogsModal';
import RangerPolicyModal from '../components/common/RangerPolicyModal';
import TrinoAutoscalingModal from '../components/common/TrinoAutoscalingModal';
import { CANCELLED, confirmingProtectedCluster } from '../components/common/protectedCluster';
import { askOutdatedServiceRestarts } from '../components/common/outdatedServices';
import { showRefusal } from '../components/common/refusalDialog';
import { atlasFixRestartOffered } from './atlasFederationAuth';
import './Page.css';
import { startVisibleInterval } from '../utils/visibleInterval';


/** What a release left without any source of people's groups shows (the server records it at its deploy). */
const NO_GROUP_SOURCE = 'This release has no source of groups: rules given to a group match nobody';
const { Title, Text } = Typography;
const { Search } = Input;

/**
 * The uninstall confirmation's choice of how far KDPS goes outside Kubernetes (Keycloak, Ranger, Atlas, Ranger TagSync,
 * Ambari views, Vault), with what the chosen way removes and keeps.
 */
const ExternalCleanupChoice: React.FC<{
  previews: Partial<Record<ExternalCleanupMode, ExternalCleanupReport | null>>;
  onChange: (mode: ExternalCleanupMode) => void;
}> = ({ previews, onChange }) => {
  const [mode, setMode] = useState<ExternalCleanupMode>('credentials');
  const lines = uninstallExternalRemovals(previews[mode]);
  return (
    <Space direction="vertical">
      <Radio.Group
        value={mode}
        onChange={(e) => { setMode(e.target.value); onChange(e.target.value); }}
      >
        <Space direction="vertical">
          {EXTERNAL_CLEANUP_CHOICES.map((c) => <Radio key={c.value} value={c.value}>{c.label}</Radio>)}
        </Space>
      </Radio.Group>
      {(lines || []).map((line) => <span key={line}>{line}</span>)}
    </Space>
  );
};

const HelmReleasesPage: React.FC = () => {
  const { status, refresh, nodes, events } = useClusterStatus();
  // The releases of every cluster KDPS knows, unless the operator picks one in the page's filter (the top bar's
  // cluster selector is not shown on this page).
  const { clusters } = useViewedCluster();
  const severalClusters = clusters.length > 1;
  const [listedScope, setListedScope] = useState<string>(() => {
    try { return localStorage.getItem('kdps.releases.cluster') || ALL_CLUSTERS; } catch { return ALL_CLUSTERS; }
  });
  const chooseListedScope = (scope: string) => {
    setListedScope(scope);
    try { localStorage.setItem('kdps.releases.cluster', scope); } catch { /* remembered for this page only */ }
  };
  // A remembered cluster that KDPS no longer knows: every cluster is listed.
  const scope = !severalClusters ? 'default'
    : (listedScope === ALL_CLUSTERS || clusters.some(c => c.id === listedScope) ? listedScope : ALL_CLUSTERS);
  const listsAllClusters = scope === ALL_CLUSTERS;
  // Every release of every cluster, read at once, paged here (one request per cluster).
  const [allClusterRows, setAllClusterRows] = useState<HelmRelease[]>([]);
  const [unlistedClusters, setUnlistedClusters] = useState<UnlistedCluster[]>([]);
  // Where each cluster's listing stands while every cluster is listed, and which listing is the current one.
  const [clusterProgress, setClusterProgress] = useState<ClusterProgress[]>([]);
  const listingRef = React.useRef(0);
  const clusterName = (id?: string) => {
    const c = clusters.find(k => k.id === (id || 'default'));
    return c?.name || id || 'default';
  };
  const navigate = useNavigate();
  const [serviceDefinitions, setServiceDefinitions] = useState<AvailableServices>({});
  const [servicesLoaded, setServicesLoaded] = useState(false);
  const [isCommandDrawerOpen, setIsCommandDrawerOpen] = useState(false);
  const [watchedCommandId, setWatchedCommandId] = useState<string | undefined>(undefined);
  const [isInstallPickerOpen, setIsInstallPickerOpen] = useState(false);
  const [helmReleases, setHelmReleases] = useState<HelmRelease[]>([]);
  const [totalReleases, setTotalReleases] = useState(0);
  const [pageIndex, setPageIndex] = useState(1);
  const [pageSize, setPageSize] = useState(10);
  const [isLoading, setIsLoading] = useState(false);
  const [showAllReleases, setShowAllReleases] = useState(false);
  const [releaseSearch, setReleaseSearch] = useState('');
  const [statusByRelease, setStatusByRelease] = useState<Record<string, HelmRelease>>({});
  const [statusRefreshing, setStatusRefreshing] = useState<Record<string, boolean>>({});
  // TLS state per release, keyed by "<namespace>/<releaseName>". Loaded lazily after the
  // release list arrives so the page doesn't stall waiting for cert parses on large lists.
  const [tlsByRelease, setTlsByRelease] = useState<Record<string, ReleaseTlsEntry[]>>({});
  const [autoRefreshEnabled, setAutoRefreshEnabled] = useState(false);
  const [statusModalRelease, setStatusModalRelease] = useState<HelmRelease | null>(null);
  // Live workload snapshot for the release-detail modal (fetched on open; k8s + OpenShift alike).
  const [releaseDetail, setReleaseDetail] = useState<{ pods: KubePod[]; deployments: DeploymentRow[]; loading: boolean }>(
    { pods: [], deployments: [], loading: false });
  const [historyModalRelease, setHistoryModalRelease] = useState<HelmRelease | null>(null);
  const [catalogsRelease, setCatalogsRelease] = useState<HelmRelease | null>(null);
  const [autoscalingRelease, setAutoscalingRelease] = useState<HelmRelease | null>(null);
  const [policyRelease, setPolicyRelease] = useState<HelmRelease | null>(null);
  // Why the repair actions of a release cannot run, by "<namespace>/<name>", read when its menu opens.
  const [actionRefusals, setActionRefusals] = useState<Record<string, Record<string, string>>>({});

  // When the detail modal opens, pull the release's live pods + deployments (by the Helm instance
  // label) so the modal shows real health/workloads instead of mostly-empty Flux reconcile metadata.
  useEffect(() => {
    const rel = statusModalRelease;
    if (!rel) { setReleaseDetail({ pods: [], deployments: [], loading: false }); return; }
    let alive = true;
    setReleaseDetail((d) => ({ ...d, loading: true }));
    const selector = `app.kubernetes.io/instance=${rel.name}`;
    Promise.allSettled([getPods(rel.namespace, selector), listDeployments(rel.namespace)])
      .then(([podsRes, depRes]) => {
        if (!alive) return;
        const pods = podsRes.status === 'fulfilled' ? podsRes.value : [];
        const allDeps = depRes.status === 'fulfilled' ? depRes.value : [];
        const rx = rel.name.toLowerCase();
        const deployments = allDeps.filter((d) => (d.name || '').toLowerCase().includes(rx));
        setReleaseDetail({ pods, deployments, loading: false });
      });
    return () => { alive = false; };
  }, [statusModalRelease]);
  const [historyEntries, setHistoryEntries] = useState<HelmHistoryEntry[]>([]);
  const [historyLoading, setHistoryLoading] = useState(false);
  const [historyError, setHistoryError] = useState<string | undefined>(undefined);
  const [rollingBackRevision, setRollingBackRevision] = useState<number | undefined>(undefined);
  // Why the last rollback picked in the history dialog did not happen: shown in the dialog, where the revision was
  // picked, until another one is picked or the dialog is closed.
  const [rollbackRefusal, setRollbackRefusal] = useState<string | undefined>(undefined);

  useEffect(() => {
    /**
     * Fetch service definitions once so we can render friendly labels and
     * service metadata (including managed-by-UI hints). Errors are swallowed
     * because the page can still render releases without this data; we avoid
     * blocking the UI on non-critical metadata.
     */
    getServiceSummaries().then((defs) => { setServiceDefinitions(defs); setServicesLoaded(true); }).catch(() => {});
    // The background-operations count is now polled globally by the app header
    // (AppLayout), so this page no longer tracks it.
  }, []);

  // The install picker is a second service catalog, so it leaves out the services that cannot run on the cluster's
  // platform (GitLab on OpenShift), like the Catalog page. serviceDefinitions itself stays complete: the releases
  // already deployed still need their labels and versions.
  const capabilities = useCapabilities();
  const offeredServiceKeys = useMemo(
    () => Object.keys(serviceDefinitions).filter((key) => offeredOnPlatform(serviceDefinitions[key], capabilities?.platform)),
    [serviceDefinitions, capabilities?.platform]);

  const releaseKey = useCallback((release: HelmRelease) => releaseRowKey(release), []);

  /**
   * Merge live status (queried separately) into a base release record without
   * mutating originals. This allows us to cache statuses by key and keep the
   * table source stable while refreshing statuses in the background.
   */
  const mergeReleaseStatus = useCallback((release: HelmRelease) => {
    const key = releaseKey(release);
    const liveStatus = statusByRelease[key];
    return liveStatus ? { ...release, ...liveStatus } : release;
  }, [releaseKey, statusByRelease]);

  /**
   * Refresh a single release status from the backend and merge it into the
   * cached map. Caller can request toast on failure. Status-refresh state is
   * tracked per release to drive inline spinners for the action buttons.
   */
  const refreshReleaseStatus = useCallback(async (release: HelmRelease, options?: { notifyOnError?: boolean }) => {
    const key = releaseKey(release);
    setStatusRefreshing((previous) => ({ ...previous, [key]: true }));
    try {
      const latestStatus = await getReleaseStatus(release.namespace, release.name, release.kubernetesCluster);
      setStatusByRelease((previous) => ({ ...previous, [key]: latestStatus }));
    } catch (err: any) {
      if (options?.notifyOnError) {
        message.error(err?.message || `Unable to refresh status for ${release.name}`);
      }
    } finally {
      setStatusRefreshing((previous) => ({ ...previous, [key]: false }));
    }
  }, [releaseKey]);

  /**
   * Batch-refresh statuses for releases that we manage (UI-installed) or that
   * are GitOps-managed. This avoids spamming the API for releases the user
   * might not care about while keeping visible items fresh. The calls are
   * fire-and-forget to avoid blocking the UI; individual refresh handles its
   * own spinner state per row.
   */
  const refreshAllStatuses = useCallback(() => {
    if (helmReleases.length === 0) return;
    helmReleases
      .filter((release) => release.deploymentMode === 'FLUX_GITOPS' || release.managedByUi)
      .forEach((release) => { void refreshReleaseStatus(release); });
  }, [helmReleases, refreshReleaseStatus]);

  useEffect(() => {
    if (!helmReleases.length) return;
    refreshAllStatuses();
  }, [helmReleases, refreshAllStatuses]);

  useEffect(() => {
    if (!autoRefreshEnabled) return undefined;
    // Only while the tab is visible: a hidden tab polls nothing and catches up when shown again.
    return startVisibleInterval(() => {
      refreshAllStatuses();
    }, 30_000);
  }, [autoRefreshEnabled, refreshAllStatuses]);

  /**
   * Retrieve releases from the backend with paging, update the table source,
   * and reset pagination state. Errors are surfaced to the user and we clear
   * stale data on failure to avoid displaying outdated rows.
   */
  const fetchReleases = React.useCallback(async (pageNum = pageIndex, size = pageSize, managedOnly = !showAllReleases,
                                                 listed: string = scope) => {
    setIsLoading(true);
    try {
      const offset = (pageNum - 1) * size;
      let items: HelmRelease[];
      if (listed === ALL_CLUSTERS && clusters.length > 1) {
        // Every cluster at once, paged here: a release deployed to another cluster is not missing from the list.
        // Rows are shown as each cluster answers: a cluster that is slow or down does not hold back the others.
        const listing = ++listingRef.current;
        const across = await listReleasesAcrossClusters<HelmRelease>(clusters,
          (cluster) => getHelmReleases(RELEASES_PER_CLUSTER, 0, managedOnly, cluster),
          (progress, soFar) => {
            if (listing !== listingRef.current) return; // a newer listing took over
            setClusterProgress(progress);
            if (progress.every(p => p.state === 'loading')) return;
            setAllClusterRows(soFar.items);
            setUnlistedClusters(soFar.unlisted);
            setHelmReleases(soFar.items.slice(offset, offset + size));
            setTotalReleases(soFar.items.length);
            setPageIndex(pageNum);
            setPageSize(size);
            setIsLoading(false);
          });
        if (listing !== listingRef.current) return;
        setAllClusterRows(across.items);
        setUnlistedClusters(across.unlisted);
        items = across.items.slice(offset, offset + size);
        setTotalReleases(across.items.length);
      } else {
        // Filter to KDPS-managed releases server-side (before pagination) unless "Show all" is on, so
        // managed releases that sort onto a later page are not hidden by a page-local filter.
        const releasesResponse = await getHelmReleases(size, offset, managedOnly,
          listed === 'default' || listed === ALL_CLUSTERS ? undefined : listed);
        items = (releasesResponse.items || []) as HelmRelease[];
        listingRef.current++;
        setClusterProgress([]);
        setAllClusterRows([]);
        setUnlistedClusters([]);
        setTotalReleases(releasesResponse.total || 0);
      }
      setHelmReleases(items);
      setPageIndex(pageNum);
      setPageSize(size);
      // Kick off per-release TLS state lookups in parallel — non-blocking, populates
      // the badges as results arrive. A failure on any single release just leaves
      // that row showing the empty placeholder.
      // Only fetch TLS badges for KDPS-managed releases (the default view). A cluster can hold many
      // non-KDPS releases; firing a /tls call for every one of them makes the page slow (and they don't
      // show a TLS badge anyway). Releases revealed under "Show all" simply show the empty placeholder.
      items
        .filter((r) => r.managedByUi || r.deploymentMode === 'FLUX_GITOPS')
        .forEach((r) => {
          const key = releaseRowKey(r);
          getReleaseTlsState(r.namespace, r.name, r.kubernetesCluster)
            .then((entries) => setTlsByRelease((prev) => ({ ...prev, [key]: entries })))
            .catch(() => setTlsByRelease((prev) => ({ ...prev, [key]: [] })));
        });
    } catch (e: any) {
      const errorMessage = e?.message || 'Failed to load releases';
      console.error('Failed to fetch Helm releases:', e);
      message.error(errorMessage);
      // Set empty state on error to prevent showing stale data
      setHelmReleases([]);
      setTotalReleases(0);
    } finally {
      setIsLoading(false);
    }
  }, [pageIndex, pageSize, showAllReleases, scope, clusters]);

  // Sent here by an operation that ended elsewhere (the header's Operations modal): the list is read again.
  const refreshAsked = (useLocation().state as { refreshReleases?: number } | null)?.refreshReleases;
  useEffect(() => {
    if (refreshAsked) void fetchReleases(1, pageSize, !showAllReleases, scope);
  }, [refreshAsked]); // eslint-disable-line react-hooks/exhaustive-deps

  // The releases listed again, from the first page, when the clusters are known or another scope is chosen.
  const clusterIds = clusters.map(c => c.id).join(',');
  useEffect(() => {
    void fetchReleases(1, pageSize, !showAllReleases, scope);
  }, [scope, clusterIds]); // eslint-disable-line react-hooks/exhaustive-deps

  /** Another page of the list: cut from the rows already read when every cluster is listed. */
  const showPage = (pageNum: number, size: number) => {
    if (listsAllClusters && clusters.length > 1) {
      const offset = (pageNum - 1) * size;
      setHelmReleases(allClusterRows.slice(offset, offset + size));
      setPageIndex(pageNum);
      setPageSize(size);
      return;
    }
    void fetchReleases(pageNum, size);
  };

  /** Redeploys a release from this page: an upgrade, for which a protected cluster asks the operator its name. */
  const redeploy = (payload: ReturnType<typeof releaseRedeployPayload>) =>
    confirmingProtectedCluster((confirm) => {
      const params = new URLSearchParams();
      if (confirm) params.set('confirmCluster', confirm);
      return submitHelmDeploy(payload as any, params);
    });

    /**
     * Re-apply the security profile for a release by re-submitting its current
     * values, at its current chart version and platform context. This triggers
     * backend logic to regenerate secrets/config required by the selected
     * profile. Command is tracked via the background ops modal when an ID is
     * returned.
     */
    const refreshSecurityProfile = async (release: HelmRelease) => {
      const hide = message.loading('Refreshing security profile...', 0);
      try {
        const currentValues = await getReleaseValues(release.namespace, release.name, release.kubernetesCluster);
        const payload = releaseRedeployPayload(release, currentValues, gitOptionsForRelease(release));
        const response = await redeploy(payload);
        if (response === CANCELLED) return;
        if (response?.id) {
          setWatchedCommandId(response.id);
          setIsCommandDrawerOpen(true);
          message.success(deploySubmittedMessage('Security refresh', response));
        } else {
          message.success('Security refresh submitted');
        }
      } catch (e: any) {
        // A refusal names what to change and where: it stays on screen until the operator closes it.
        showRefusal(`Security refresh of ${release.name} not started`, e, 'Failed to refresh security profile');
      } finally {
        hide();
      }
    };

  /**
   * Redeploys a release with new values at its current chart version, tracked in the operations drawer.
   * Used by the worker autoscaling action.
   */
  const redeployWithValues = async (release: HelmRelease, values: any) => {
    const response = await redeploy(releaseRedeployPayload(release, values, gitOptionsForRelease(release)));
    if (response === CANCELLED) return;
    if (response?.id) {
      setWatchedCommandId(response.id);
      setIsCommandDrawerOpen(true);
    }
    message.success(deploySubmittedMessage('Redeploy', response));
  };

  /**
   * Re-sync a release (or trigger a restart) by re-submitting current values, at its current chart version and
   * platform context.
   * This is used when restartRequired or securityProfileStale flags are set.
   * The request is tracked in the background ops modal when an ID is returned.
   */
  const resyncRelease = async (release: HelmRelease, reason: string) => {
    const hide = message.loading(reason, 0);
    try {
      const currentValues = await getReleaseValues(release.namespace, release.name, release.kubernetesCluster);
      const payload = releaseRedeployPayload(release, currentValues, gitOptionsForRelease(release));
      const response = await redeploy(payload);
      if (response === CANCELLED) return;
      if (response?.id) {
        setWatchedCommandId(response.id);
        setIsCommandDrawerOpen(true);
        message.success(deploySubmittedMessage('Resync', response));
      } else {
        message.success('Resync submitted');
      }
    } catch (e: any) {
      // A refusal names what to change and where: it stays on screen until the operator closes it.
      showRefusal(`Resync of ${release.name} not started`, e, 'Failed to resync release');
    } finally {
      hide();
    }
  };

  /**
   * Re-run keytab generation for a release without redeploying Helm.
   * This schedules a background command and opens the operations drawer for tracking.
   */
  /**
   * Adopt a release into the KDPS view: stamps the KDPS managed-by label on its Helm release Secret
   * so it appears in the default Releases filter (for releases installed before automatic tagging).
   * Refreshes the list on success so the row moves into the default view.
   */
  const triggerAdopt = async (release: HelmRelease) => {
    const hide = message.loading(`Adopting ${release.name}...`, 0);
    try {
      await adoptRelease(release.namespace, release.name, release.kubernetesCluster);
      message.success(`Adopted ${release.name} into the KDPS view`);
      await fetchReleases();
    } catch (e: any) {
      message.error(e?.message || 'Failed to adopt release');
    } finally {
      hide();
    }
  };

  /**
   * Ask Flux to try a GitOps release again without a new commit: for a release it gave up on (a first install that
   * timed out, a prerequisite fixed outside Git). Refreshes the status of the row so the new attempt shows.
   */
  const triggerRetryReconcile = async (release: HelmRelease) => {
    const hide = message.loading(`Asking Flux to retry ${release.name}...`, 0);
    try {
      await retryReleaseReconcile(release.namespace, release.name, release.kubernetesCluster);
      message.success(`Flux was asked to retry ${release.name}`);
      void refreshReleaseStatus(release, { notifyOnError: true });
    } catch (e: any) {
      message.error(e?.message || 'Failed to ask Flux to retry the release');
    } finally {
      hide();
    }
  };

  const triggerKeytabRegeneration = async (release: HelmRelease) => {
    const hide = message.loading(`Regenerating keytabs for ${release.name}...`, 0);
    try {
      const response = await regenerateReleaseKeytabs(release.namespace, release.name, release.kubernetesCluster);
      if (response?.id) {
        setWatchedCommandId(response.id);
        setIsCommandDrawerOpen(true);
        message.success('Keytab regeneration started');
      } else {
        message.success('Keytab regeneration submitted');
      }
    } catch (e: any) {
      message.error(e?.message || 'Failed to regenerate keytabs');
    } finally {
      hide();
    }
  };

  /**
   * Replay an arbitrary service.json-declared post-deploy action. The action
   * carries its own endpoint suffix (e.g. {@code actions/om-atlas-federation}),
   * so adding a new replayable step is purely a service.json change — no UI
   * code touches when a new service surfaces one. An action declaring `warnUnlessValueTrue` first
   * asks the operator to confirm when that value of the deployed release is not true (e.g.
   * re-registering Ranger TagSync on a release that has it turned off).
   */
  const triggerServiceReplayableAction = async (release: HelmRelease, action: ReplayableAction) => {
    const warning = action.warnUnlessValueTrue;
    if (warning?.path) {
      let values: any = null;
      try {
        values = await getReleaseValues(release.namespace, release.name, release.kubernetesCluster);
      } catch {
        // Values unreadable: run without the question; the step reports the switch state itself.
      }
      const current = values ? getAtStr(values, warning.path) : true;
      if (current !== true && current !== 'true') {
        Modal.confirm({
          title: `${action.label}?`,
          content: warning.message,
          okText: 'Run anyway',
          cancelText: 'Cancel',
          onOk: () => runServiceReplayableAction(release, action),
        });
        return;
      }
    }
    await runServiceReplayableAction(release, action);
  };

  const runServiceReplayableAction = async (release: HelmRelease, action: ReplayableAction) => {
    const hide = message.loading(`${action.label} for ${release.name}...`, 0);
    try {
      const response = await triggerReplayableAction(release.namespace, release.name, action.endpoint, release.kubernetesCluster);
      if (response?.id) {
        setWatchedCommandId(response.id);
        setIsCommandDrawerOpen(true);
        message.success(`${action.label}: started`);
      } else {
        message.success(`${action.label}: submitted`);
      }
    } catch (e: any) {
      message.error(e?.message || `Failed: ${action.label}`);
    } finally {
      hide();
    }
  };

  /**
   * Re-apply the Ranger repository configuration for a release.
   * This mirrors the install-time Ranger setup without touching the chart.
   */
  const triggerRangerRepositoryReapply = async (release: HelmRelease) => {
    const hide = message.loading(`Reapplying Ranger repository for ${release.name}...`, 0);
    try {
      const response = await reapplyReleaseRangerRepository(release.namespace, release.name, release.kubernetesCluster);
      if (response?.id) {
        setWatchedCommandId(response.id);
        setIsCommandDrawerOpen(true);
        message.success('Ranger repository reapply started');
      } else {
        message.success('Ranger repository reapply submitted');
      }
    } catch (e: any) {
      message.error(e?.message || 'Failed to reapply Ranger repository');
    } finally {
      hide();
    }
  };

  // Read-only Atlas-federation config-drift check. Surfaces operator-side Atlas changes (file auth
  // off, federation user removed/renamed, password rotated, pending restart) that break federation.
  const [atlasCheck, setAtlasCheck] = useState<{ open: boolean; loading: boolean; releaseName: string; report: AtlasFederationCheck | null; cluster?: string }>(
    { open: false, loading: false, releaseName: '', report: null });
  // Live progress of the one-click "Fix & restart Atlas" action (re-assert config + ATLAS_SERVER restart).
  const [fixRestart, setFixRestart] = useState<{ running: boolean; requestId: number | null; percent: number; status: string }>(
    { running: false, requestId: null, percent: 0, status: '' });
  const runAtlasFederationCheck = async (release: HelmRelease) => {
    setFixRestart({ running: false, requestId: null, percent: 0, status: '' });
    setAtlasCheck({ open: true, loading: true, releaseName: release.name, report: null, cluster: release.kubernetesCluster });
    try {
      const report = await checkReleaseAtlasFederation(release.namespace, release.name, release.kubernetesCluster);
      setAtlasCheck({ open: true, loading: false, releaseName: release.name, report, cluster: release.kubernetesCluster });
    } catch (e: any) {
      message.error(e?.message || 'Atlas federation config check failed');
      setAtlasCheck({ open: false, loading: false, releaseName: '', report: null });
    }
  };
  const runFixRestart = async (namespace: string, releaseName: string, cluster?: string) => {
    setFixRestart({ running: true, requestId: null, percent: 0, status: 'submitting' });
    try {
      const res = await fixRestartAtlasFederation(namespace, releaseName, cluster);
      setFixRestart({ running: true, requestId: res.requestId, percent: 0, status: 'IN_PROGRESS' });
      const poll = async () => {
        try {
          const p = await getAmbariRequestProgress(namespace, releaseName, res.requestId, cluster);
          const st = (p.status || '').toUpperCase();
          const pct = Math.round(p.progressPercent || 0);
          if (['COMPLETED', 'FAILED', 'ABORTED', 'TIMEDOUT'].includes(st)) {
            setFixRestart({ running: false, requestId: res.requestId, percent: pct, status: st });
            if (st === 'COMPLETED') {
              message.success('Atlas restarted — re-checking federation…');
            } else {
              message.error(`Atlas restart ${st}`);
            }
            try {
              const report = await checkReleaseAtlasFederation(namespace, releaseName, cluster);
              setAtlasCheck((prev) => ({ ...prev, open: true, loading: false, report }));
            } catch { /* leave prior report */ }
            return;
          }
          setFixRestart({ running: true, requestId: res.requestId, percent: pct, status: st || 'IN_PROGRESS' });
          setTimeout(poll, 4000);
        } catch (e: any) {
          setFixRestart({ running: false, requestId: res.requestId, percent: 0, status: 'ERROR' });
          message.error(e?.message || 'Failed to poll Atlas restart progress');
        }
      };
      setTimeout(poll, 3000);
    } catch (e: any) {
      setFixRestart({ running: false, requestId: null, percent: 0, status: 'ERROR' });
      message.error(e?.message || 'Fix & restart failed');
    }
  };

    const triggerOidcRegistration = async (release: HelmRelease) => {
    const hide = message.loading(`Registering OIDC client for ${release.name}...`, 0);
    try {
      const response = await registerReleaseOidcClient(release.namespace, release.name, release.kubernetesCluster);
      if (response?.id) {
        setWatchedCommandId(response.id);
        setIsCommandDrawerOpen(true);
        message.success('OIDC client registration started');
      } else {
        message.success('OIDC client registration submitted');
      }
    } catch (e: any) {
      message.error(e?.message || 'Failed to register OIDC client');
    } finally {
      hide();
    }
  };

  /**
   * Return the chart version published in the service catalog (service.json) for a release,
   * or undefined when the release is not bound to a known service.
   */
  const catalogVersionFor = useCallback((release: HelmRelease): string | undefined => {
    if (!release.serviceKey) return undefined;
    return serviceDefinitions[release.serviceKey]?.version;
  }, [serviceDefinitions]);

  /**
   * Detect a chart version drift between what is deployed and what the catalog ships with.
   * Returns the catalog version when an in-place upgrade is offered, otherwise undefined.
   */
  // Semantic-version compare: returns >0 when a>b, <0 when a<b, 0 when equal. Missing/segment-less
  // parts count as 0. Used so we only ever offer an UPGRADE (catalog newer than deployed), never a
  // downgrade dressed up as one — downgrades are done from Revision History.
  const cmpSemver = (a?: string, b?: string): number => {
    const pa = String(a || '').split('.').map((n) => parseInt(n, 10) || 0);
    const pb = String(b || '').split('.').map((n) => parseInt(n, 10) || 0);
    for (let i = 0; i < Math.max(pa.length, pb.length); i++) {
      const d = (pa[i] || 0) - (pb[i] || 0);
      if (d !== 0) return d > 0 ? 1 : -1;
    }
    return 0;
  };

  const upgradeAvailableFor = useCallback((release: HelmRelease): string | undefined => {
    const catalogVersion = catalogVersionFor(release);
    if (!catalogVersion) return undefined;
    if (!release.version) return undefined;
    if (release.deploymentMode === 'FLUX_GITOPS') return undefined;
    // Only when the catalog ships a STRICTLY NEWER version than what is deployed.
    if (cmpSemver(catalogVersion, release.version) <= 0) return undefined;
    return catalogVersion;
  }, [catalogVersionFor]);

  /**
   * Open the Revision History modal for a release. The modal fetches `helm history`
   * via the backend and lets the operator pick a concrete revision to roll back to,
   * removing the "what does previous mean?" ambiguity of the old action.
   */
  const openHistoryModal = useCallback(async (release: HelmRelease) => {
    setHistoryModalRelease(release);
    setHistoryEntries([]);
    setHistoryError(undefined);
    setRollbackRefusal(undefined);
    setHistoryLoading(true);
    try {
      const entries = await getReleaseHistory(release.namespace, release.name, release.kubernetesCluster);
      // Newest first so the current revision sits at the top.
      const sorted = [...(entries || [])].sort((a, b) => (b.revision ?? 0) - (a.revision ?? 0));
      setHistoryEntries(sorted);
    } catch (e: any) {
      setHistoryError(e?.message || 'Failed to load revision history');
    } finally {
      setHistoryLoading(false);
    }
  }, []);

  /**
   * Roll back to a specific revision picked from the history modal. Used by the per-row
   * action button inside the modal; closes the modal on success.
   */
  const performRollbackToRevision = useCallback(async (release: HelmRelease, revision: number) => {
    setRollingBackRevision(revision);
    setRollbackRefusal(undefined);
    try {
      // A rollback the platform refuses (a revision reading a directory for groups the profile no longer gives) is
      // refused before the protected-cluster confirmation is asked, and said in this dialog, not in a passing toast.
      const done = await confirmingProtectedCluster((confirm) =>
        rollbackReleaseToRevision(release.namespace, release.name, revision, release.kubernetesCluster, confirm));
      if (done === CANCELLED) return;
      message.success(`Rolled back ${release.name} to revision ${revision}`);
      setHistoryModalRelease(null);
      // What the rollback changed in the release's source of groups (a directory taken away, no source left).
      if (done && typeof done === 'object' && (done as any).notice) {
        Modal.warning({ title: `${release.name}: revision ${revision}`, content: String((done as any).notice) });
      }
      void refreshReleaseStatus(release, { notifyOnError: false });
    } catch (e: any) {
      setRollbackRefusal(`Revision ${revision} was not rolled back to: ${e?.message || 'the rollback failed'}`);
    } finally {
      setRollingBackRevision(undefined);
    }
  }, [refreshReleaseStatus]);

  /**
   * Trigger an in-place chart upgrade for a release after explicit user confirmation.
   * The backend preserves deployed values and only bumps the chart version.
   */
  const triggerChartUpgrade = async (release: HelmRelease, targetVersion: string) => {
    Modal.confirm({
      title: `Upgrade ${release.name} to chart ${targetVersion}?`,
      content: (
        <Space direction="vertical" size={4}>
          <Text>This will run a Helm upgrade preserving the values currently deployed.</Text>
          <Text type="secondary">Current chart version: {release.version || 'unknown'}</Text>
          <Text type="secondary">Target chart version: {targetVersion}</Text>
        </Space>
      ),
      okText: 'Upgrade',
      cancelText: 'Cancel',
      onOk: async () => {
        const hide = message.loading(`Upgrading ${release.name} to ${targetVersion}...`, 0);
        try {
          const response = await confirmingProtectedCluster((confirm) =>
            upgradeReleaseChart(release.namespace, release.name, targetVersion, release.kubernetesCluster, confirm));
          if (response === CANCELLED) return;
          if (response?.id) {
            setWatchedCommandId(response.id);
            setIsCommandDrawerOpen(true);
            message.success('Chart upgrade started');
          } else {
            message.success('Chart upgrade submitted');
          }
        } catch (e: any) {
          message.error(e?.message || 'Failed to upgrade chart');
        } finally {
          hide();
        }
      }
    });
  };

  // legacy commandHistory kept for label building; actual statuses fetched via shared modal

    const renderServiceCell = (releaseRecord: HelmRelease) => {
        const serviceKey = releaseRecord.serviceKey;
        const serviceLabel = serviceKey && serviceDefinitions[serviceKey]?.label ? serviceDefinitions[serviceKey].label : (serviceKey || '—');

        return (
            <Space size={4} direction="vertical" align="start">
              <span>{serviceLabel}</span>
              {releaseRecord.managedByUi ? (
                  <Tooltip title="Deployed via this UI">
                  <Tag color="blue">UI</Tag>
                  </Tooltip>
              ) : null}
            </Space>
        );
    };

    // All hooks must be called before any early returns.
    // Default view = releases KDPS manages, PLUS any release in a transitional/in-progress status
    // (pending-install/upgrade/rollback, uninstalling) — those are exactly what an operator is actively
    // debugging and must never be hidden behind the "Show all" toggle (this was the reported bug where a
    // pending-upgrade release only appeared under "Show all"). "Show all" additionally reveals releases
    // deployed outside KDPS. A name/namespace search filters whichever set is shown.
    const displayed = useMemo(() => {
        // Any non-"deployed" lifecycle state an operator needs to watch. Normalized to be format-proof
        // across Helm status spellings (pending-install / PENDING_INSTALL / pending_upgrade / ...).
        const transitional = (s?: string) => {
            const v = String(s || '').toLowerCase().replace(/_/g, '-');
            return v.startsWith('pending') || v === 'uninstalling' || v === 'uninstalled'
                || v === 'superseded' || v === 'unknown';
        };
        let base = showAllReleases
            ? helmReleases
            : helmReleases.filter(r => r.managedByUi || transitional(r.status));
        const q = releaseSearch.trim().toLowerCase();
        if (q) {
            base = base.filter(r =>
                (r.name || '').toLowerCase().includes(q) || (r.namespace || '').toLowerCase().includes(q));
        }
        return base;
    }, [helmReleases, showAllReleases, releaseSearch]);

    if (status === 'error') {
        return <Result status="warning" title="Helm releases data not available." subTitle="Unable to retrieve cluster information." />;
    }

    if (isLoading && helmReleases.length === 0) {
      return <Skeleton active paragraph={{ rows: 6 }} style={{ padding: 16 }} />;
    }

    /** Whether the service of a release declares any of the repair actions (keytabs, OIDC client, Ranger repository). */
    const offersRepairActions = (record: HelmRelease) => {
      const serviceDefinition = record.serviceKey ? serviceDefinitions[record.serviceKey] : undefined;
      return !!((serviceDefinition?.kerberos && serviceDefinition.kerberos.length > 0)
        || (serviceDefinition?.oidc && serviceDefinition.oidc.length > 0)
        || (serviceDefinition?.ranger && Object.keys(serviceDefinition.ranger).length > 0));
    };

    // Asks the backend, when the menu of a release opens, which repair actions its platform context cannot perform.
    const loadActionRefusals = async (record: HelmRelease) => {
      try {
        const answer = await getReleaseActionRefusals(record.namespace, record.name, record.kubernetesCluster);
        setActionRefusals(prev => ({ ...prev, [releaseRowKey(record)]: answer?.refusals || {} }));
      } catch {
        // The actions stay enabled; running one says why it cannot run.
      }
    };

    const repairItem = (key: string, icon: React.ReactNode, label: string, state: RepairActionState, onClick: () => void) => ({
      key,
      icon,
      disabled: state.disabled,
      label: state.reason
        ? <Tooltip title={state.reason} placement="left"><span>{label}</span></Tooltip>
        : label,
      onClick,
    });

    const SERVICE_RETIRED = 'This service is not part of this release; its releases can only be uninstalled.';
    const serviceRetiredFor = (record: HelmRelease) =>
      servicesLoaded && !!record.serviceKey && !serviceDefinitions[record.serviceKey];

    // An action that redeploys the release from the values the cluster holds, which a GitOps release Flux has not
    // installed has none of: disabled on it, with the reason.
    // A release of a service this build no longer ships (JupyterHub) cannot be redeployed either, whatever its
    // platform: only its history and its uninstall stay (keepForRetired).
    const redeployItem = <T extends { label: React.ReactNode; disabled?: boolean }>(record: HelmRelease, item: T,
                                                                                    keepForRetired = false): T =>
      !keepForRetired && serviceRetiredFor(record)
        ? {
          ...item,
          disabled: true,
          label: <Tooltip title={SERVICE_RETIRED} placement="left"><span>{item.label}</span></Tooltip>,
        }
        : notInstalledByFlux(record)
        ? {
          ...item,
          disabled: true,
          label: <Tooltip title={NOT_INSTALLED_BY_FLUX} placement="left"><span>{item.label}</span></Tooltip>,
        }
        : item;

    const buildMenuItems = (record: HelmRelease): MenuProps['items'] => {
      // Resolve the service definition to know which post-install actions are supported.
      const serviceDefinition = record.serviceKey ? serviceDefinitions[record.serviceKey] : undefined;
      const supportsKerberosRegeneration = !!(serviceDefinition?.kerberos && serviceDefinition.kerberos.length > 0);
      const supportsRangerReapply = !!(serviceDefinition?.ranger && Object.keys(serviceDefinition.ranger).length > 0);
      const supportsOidcRegistration = !!(serviceDefinition?.oidc && serviceDefinition.oidc.length > 0);
      const upgradeTargetVersion = upgradeAvailableFor(record);
      const refusals = actionRefusals[releaseRowKey(record)];
      const repairState = (action: RepairAction) => repairActionState(refusals, action);

      return ([
        ...(upgradeTargetVersion ? [{
          key: 'upgrade-chart',
          icon: <ArrowUpOutlined />,
          label: `Upgrade chart to ${upgradeTargetVersion}`,
          onClick: () => triggerChartUpgrade(record, upgradeTargetVersion),
        }] : []),
        redeployItem(record, {
          key: 'rollback',
          icon: <RollbackOutlined />,
          // A GitOps release goes back to an earlier version through Git: its history is shown, not rolled back.
          label: rollbackHeldInGit(record) ? 'Revision history (read-only)…' : 'Revision history…',
          onClick: () => { void openHistoryModal(record); },
        }, true),
        // Live catalog management, on the Trino releases where it can run: runs on the coordinator as the operator.
        ...(offersCatalogs(record) ? [{
          key: 'catalogs',
          icon: <DatabaseOutlined />,
          label: 'Catalogs…',
          onClick: () => setCatalogsRelease(record),
        }] : []),
        ...((record.serviceKey || '').toUpperCase() === 'TRINO' ? [{
          // One Ranger policy (allow / mask / row filter) without leaving KDPS; the backend routes to
          // the Ambari server (managed context) or to the context's Ranger (external context).
          key: 'ranger-policy',
          icon: <SafetyCertificateOutlined />,
          label: 'Ranger policy…',
          onClick: () => setPolicyRelease(record),
        }, redeployItem(record, {
          key: 'autoscaling',
          icon: <SyncOutlined />,
          label: 'Worker autoscaling…',
          onClick: () => setAutoscalingRelease(record),
        })] : []),
        redeployItem(record, {
          key: 'update',
          icon: <SyncOutlined />,
          label: 'Upgrade / Config',
          disabled: !record.serviceKey,
          onClick: () => {
            if (!record.serviceKey) {
              message.warning('Upgrade wizard is only available for UI-managed services.');
              return;
            }
            navigate(`/services/${record.serviceKey}`, {
              state: {
                mode: 'upgrade',
                releaseName: record.name,
                namespace: record.namespace,
                repoId: record.repoId,
                // Preserve the DEPLOYED chart on upgrade — otherwise the wizard falls back to the
                // service.json default chart (e.g. trinodb/trino) instead of the running one
                // (clemlab-trino), silently switching charts.
                chart: (record as any).chartRef || record.chart,
                version: (record as any).version,
                deploymentMode: record.deploymentMode,
                git: gitOptionsForRelease(record),
                securityProfile: record.securityProfile,
                // Preserve the DEPLOYED KDPS context so Upgrade/Config re-selects it instead of the
                // ambari-managed default (which would resolve every context binding against the wrong target).
                platformContextId: record.platformContextId,
                // Reusable Trino catalogs attached at deploy time, so Upgrade/Config re-selects them.
                catalogRefs: record.catalogRefs,
                // Truststores selected at deploy time, so Upgrade/Config re-selects them.
                truststoreRefs: record.truststoreRefs,
                // The cluster the release is on: the upgrade goes there.
                kubernetesCluster: record.kubernetesCluster,
              },
            });
          }
        }),
        ...(record.securityProfile ? [redeployItem(record, {
          key: 'refresh-security',
          icon: <ReloadOutlined />,
          disabled: !record.securityProfileStale,
          label: record.securityProfileStale ? 'Refresh security profile' : 'Refresh security profile (up-to-date)',
          onClick: () => refreshSecurityProfile(record)
        })] : []),
        ...((record.serviceKey && (record.restartRequired || record.securityProfileStale)) ? [redeployItem(record, {
          key: 'resync',
          icon: <ReloadOutlined />,
          label: 'Resync / restart',
          onClick: () => resyncRelease(record, 'Resyncing release...')
        })] : []),
        ...(record.deploymentMode === 'FLUX_GITOPS' ? [{
          key: 'retry-reconcile',
          icon: <ReloadOutlined />,
          label: 'Retry reconcile',
          onClick: () => {
            Modal.confirm({
              title: `Ask Flux to retry ${record.name}?`,
              content: 'Flux runs the Helm install or upgrade of this release again, chart hooks such as database '
                + 'migrations included. Use it for a release Flux gave up on; on a healthy release it creates a new '
                + 'revision.',
              okText: 'Retry',
              cancelText: 'Cancel',
              onOk: () => triggerRetryReconcile(record)
            });
          }
        }] : []),
        ...(!record.managedByUi ? [{
          key: 'adopt',
          icon: <PlusOutlined />,
          label: 'Adopt into KDPS view',
          onClick: () => triggerAdopt(record)
        }] : []),
        ...(supportsKerberosRegeneration ? [repairItem('regenerate-keytabs', <KeyOutlined />, 'Regenerate keytabs',
          repairState('keytabs'), () => triggerKeytabRegeneration(record))] : []),
        ...(supportsOidcRegistration ? [repairItem('register-oidc', <SafetyCertificateOutlined />, 'Re-register OIDC client',
          repairState('oidc'), () => triggerOidcRegistration(record))] : []),
        ...(supportsRangerReapply ? [repairItem('reapply-ranger', <SafetyCertificateOutlined />, 'Reapply Ranger repository',
          repairState('ranger'), () => triggerRangerRepositoryReapply(record))] : []),
        ...(record.serviceKey === 'OPENMETADATA' ? [{
          key: 'check-atlas-federation',
          icon: <SafetyCertificateOutlined />,
          label: 'Check Atlas federation config',
          onClick: () => runAtlasFederationCheck(record)
        }] : []),
        // Service.json-declared replayable post-deploy actions. The list is empty
        // for services that don't surface any — gate the spread on length so we
        // don't drop an undefined into the menu items array.
        ...((serviceDefinition?.replayableActions ?? []).map(action => ({
          key: `replay-${action.key}`,
          icon: <SafetyCertificateOutlined />,
          label: action.label,
          onClick: () => triggerServiceReplayableAction(record, action),
        }))),
        ...(record.serviceKey === 'SQL-ASSISTANT' ? [{
          key: 'open-sql-assistant',
          icon: <ExperimentOutlined />,
          label: 'Open SQL Assistant',
          onClick: () => {
            const url = `${window.location.origin}/views/SQL-ASSISTANT-VIEW/1.0.0.0/SQL_ASSISTANT_INSTANCE/`;
            window.open(url, '_blank', 'noreferrer');
          }
        }] : []),
        {
          type: 'divider',
        },
        {
          key: 'uninstall',
          icon: <DeleteOutlined />,
          danger: true,
          label: 'Uninstall',
          onClick: async () => {
            // Names what goes with the release: its single sign-on client and the Secrets holding its client secret,
            // and the other objects KDPS created for it outside its chart, as they are on the cluster now.
            const signInRemovals = uninstallSignInRemovals(record, serviceDefinition?.oidc);
            let kdpsObjects: string[] = [];
            try {
              kdpsObjects = await getReleaseKdpsObjects(record.name, record.namespace, record.kubernetesCluster);
            } catch {
              // Not listed: the uninstall still removes them, and its result says which.
            }
            const objectRemovals = uninstallKdpsObjectRemovals(kdpsObjects);
            // What the chart leaves in place on purpose (a database, say): kept unless the operator unticks it.
            let keptEntries: KeptOnUninstallEntry[] = [];
            try {
              keptEntries = await getReleaseKeptOnUninstall(record.name, record.namespace, record.kubernetesCluster);
            } catch {
              // Not offered: the chart keeps them, and the uninstall's result says so.
            }
            const removeKept = new Set<string>();
            // What KDPS registered outside Kubernetes, as each choice of the confirmation would leave it.
            const modes: ExternalCleanupMode[] = ['credentials', 'all', 'none'];
            const previewOf = async (m: ExternalCleanupMode) => {
              try {
                return await getReleaseExternalRegistrations(record.name, record.namespace, m, record.kubernetesCluster);
              } catch {
                return null; // Not listed: the uninstall still does it, and its result says what was done.
              }
            };
            const previews = Object.fromEntries(await Promise.all(modes.map(async (m) => [m, await previewOf(m)] as const)));
            const choice: { mode: ExternalCleanupMode } = { mode: 'credentials' };
            Modal.confirm({
              title: `Uninstall ${record.name}?`,
              content: (
                <Space direction="vertical">
                  <span>This action will remove the release in namespace {record.namespace}.</span>
                  <span>{UNINSTALL_POLARIS_REVOCATION}</span>
                  {signInRemovals ? <span>{signInRemovals}</span> : null}
                  {objectRemovals ? <span>{objectRemovals}</span> : null}
                  {keptEntries.map((entry) => (
                    <Space key={entry.key} direction="vertical" size={0}>
                      <Checkbox defaultChecked onChange={(e) => {
                        if (e.target.checked) removeKept.delete(entry.key); else removeKept.add(entry.key);
                      }}>
                        Keep {entry.label} ({entry.object})
                      </Checkbox>
                      {entry.help ? <Typography.Text type="secondary">{entry.help}</Typography.Text> : null}
                    </Space>
                  ))}
                  <ExternalCleanupChoice previews={previews} onChange={(m) => { choice.mode = m; }} />
                </Space>
              ),
              width: 640,
              okText: 'Uninstall',
              okButtonProps: { danger: true },
              cancelText: 'Cancel',
              onOk: async () => {
                try {
                  // Settings the release was given on the cluster (platformGrants) are taken back: the services left
                  // with outdated settings are restarted unless the operator unticks them. Nothing changes: no question.
                  const removal = choice.mode === 'none' ? { services: [] }
                    : await getPlatformGrantsRemoval(record.name, record.namespace, choice.mode, record.kubernetesCluster);
                  const declined = await askOutdatedServiceRestarts(removal.services);
                  if (declined === null) return;
                  const notes = await confirmingProtectedCluster((confirm) => {
                    const params = new URLSearchParams();
                    if (record.repoId) params.set('repoId', record.repoId);
                    if (record.deploymentMode) params.set('deploymentMode', record.deploymentMode);
                    params.set('externalCleanup', choice.mode);
                    if (declined.length > 0) params.set('platformRestartDeclined', declined.join(','));
                    removeKept.forEach((key) => params.append('removeKept', key));
                    if (confirm) params.set('confirmCluster', confirm);
                    return uninstallHelm(record.name, record.namespace, params, record.kubernetesCluster);
                  });
                  if (notes === CANCELLED) return;
                  if (notes?.pendingDelete) {
                    // A GitOps release removed through a pull request keeps running until it is merged.
                    Modal.info({
                      title: `Removal of ${record.name} proposed in a pull request`,
                      width: 640,
                      content: (
                        <Space direction="vertical">
                          <span>{notes.message}</span>
                          {notes.pullRequestUrl ? (
                            <a href={notes.pullRequestUrl} target="_blank" rel="noreferrer">{notes.pullRequestUrl}</a>
                          ) : null}
                        </Space>
                      ),
                    });
                    await fetchReleases();
                    return;
                  }
                  message.success(`Release ${record.name} uninstalled successfully.`);
                  // What KDPS took back (the Polaris principal, the single sign-on client and its Secrets, the objects
                  // it created for the release) and what it did not (an SCC grant made by an administrator or still
                  // used by another release, a Ranger account, a client or an object it could not remove): what to do,
                  // and the commands that do it.
                  const followUps = uninstallFollowUps(notes);
                  if (followUps.length > 0) {
                    Modal.info({
                      title: followUps.length === 1 ? followUps[0].title : `After uninstalling ${record.name}`,
                      width: 760,
                      content: (
                        <div>
                          {followUps.map((f) => (
                            <div key={f.title}>
                              {followUps.length > 1 && <h4>{f.title}</h4>}
                              <pre style={{ whiteSpace: 'pre-wrap', fontSize: 12, margin: 0 }}>{f.text}</pre>
                            </div>
                          ))}
                        </div>
                      ),
                    });
                  }
                  await fetchReleases();
                  await refresh();
                } catch (e: any) {
                  // The server says why the release could not be removed. It is still installed, and keeps its
                  // record and its catalog access, so the list is reloaded to show it is still there.
                  Modal.error({
                    title: `${record.name} was not uninstalled`,
                    width: 640,
                    content: (
                      <pre style={{ whiteSpace: 'pre-wrap', fontSize: 12, margin: 0 }}>
                        {e?.message || 'Error during uninstallation'}
                      </pre>
                    ),
                  });
                  await fetchReleases();
                }
              }
            });
          }
        },
      ]);
    };

    /** The host of an address, or the address itself when it is not a URL. */
    const endpointHost = (url: string): string => {
      try { return new URL(url).host; } catch { return url; }
    };

    const renderEndpoints = (release: HelmRelease) => {
    if (!release.endpoints || release.endpoints.length === 0) {
        return '—';
    }

    return (
        <Space size={4} direction="vertical">
        {release.endpoints.map(ep => (
            <div key={ep.id || ep.url}>
            {ep.url ? (
                <a href={ep.url} target="_blank" rel="noreferrer" title={ep.url}>
                {ep.label || ep.id || ep.url}
                </a>
            ) : (
                <span>{ep.label || ep.id}</span>
            )}

            {ep.internal && (
                <Tag style={{ marginLeft: 4 }} color="default">
                internal
                </Tag>
            )}
            </div>
        ))}
        </Space>
    );
    };

    /**
     * Render a small badge per TLS entry of a release: green/yellow/red on expiry,
     * grey on "no TLS" / external, with a tooltip carrying issuer + SAN + source +
     * a "Renew" button when the source is renew-capable.
     */
    const renderTlsBadges = (release: HelmRelease) => {
      const key = releaseRowKey(release);
      const entries = tlsByRelease[key];
      if (entries === undefined) return <Text type="secondary">…</Text>;
      if (entries.length === 0) return <Text type="secondary">—</Text>;
      const renewable = entries.some(e =>
        e.source === 'k8s-view-self-signed' || e.source === 'cert-manager' || e.source === 'external-secrets'
      );
      const onRenew = async () => {
        try {
          const body = await renewReleaseTls(release.namespace, release.name, release.kubernetesCluster);
          message.success('TLS renewal scheduled');
          setWatchedCommandId(body.id);
          setIsCommandDrawerOpen(true);
        } catch (e: any) {
          message.error('Failed to schedule renewal: ' + (e?.message || e));
        }
      };
      return (
        <Space size={4} direction="vertical" style={{ width: '100%' }}>
          {entries.map((e, i) => {
            const tone: Record<string, 'success' | 'warning' | 'error' | 'default'> = {
              valid: 'success',
              'expiring-warning': 'warning',
              'expiring-soon': 'warning',
              expired: 'error',
              'no-tls': 'default',
              passthrough: 'default',
              'secret-missing': 'error',
              'no-tls-crt': 'error',
              'no-cert-in-secret': 'error',
              'read-error': 'error',
            };
            const sourceLabel: Record<string, string> = {
              'k8s-view-self-signed': 'self-signed (k8s-view)',
              'cert-manager': 'cert-manager',
              'external-secrets': 'external-secrets',
              'external': 'operator-managed',
            };
            const txt = e.status === 'valid'
              ? `${e.daysUntilExpiry}d`
              : e.status === 'expiring-warning' || e.status === 'expiring-soon'
                ? `Expires ${e.daysUntilExpiry}d`
                : e.status;
            const tip = (
              <div>
                {e.kind === 'Route' && <div><b>OpenShift Route:</b> {e.routeName}</div>}
                <div><b>Status:</b> {e.status === 'passthrough' ? 'passthrough: the service serves its own certificate' : e.status}</div>
                {e.copiedToRoute && <div>The Route holds a copy of this certificate: after a renewal, Resync the release so that it serves the new one.</div>}
                {e.source && <div><b>Source:</b> {sourceLabel[e.source] ?? e.source}</div>}
                {e.issuer && <div><b>Issuer:</b> {e.issuer}</div>}
                {e.notAfter && <div><b>Expires:</b> {new Date(e.notAfter).toLocaleString()}</div>}
                {e.sans && e.sans.length > 0 && <div><b>SANs:</b> {e.sans.join(', ')}</div>}
                {e.secretName && <div><b>Secret:</b> {e.namespace}/{e.secretName}</div>}
              </div>
            );
            return (
              <Tooltip key={i} title={tip}>
                <Tag color={tone[e.status] || 'default'}>{txt}</Tag>
              </Tooltip>
            );
          })}
          {renewable && (
            <PermissionGuard requires="canWrite">
              <Button size="small" type="link" onClick={onRenew} style={{ padding: 0 }}>
                Renew
              </Button>
            </PermissionGuard>
          )}
        </Space>
      );
    };

    const columns = [
        {
          title: 'Name',
          dataIndex: 'name',
          key: 'name',
          sorter: (a: any, b: any) => a.name.localeCompare(b.name),
          render: (_: any, r: HelmRelease) => (
            <Space>
              <Text
                strong
                style={{ cursor: 'pointer' }}
                onClick={() => navigate('/workloads', {
                  state: {
                    namespace: r.namespace,
                    // Helm's standard release label — `release=<name>` matched nothing (charts don't set it).
                    labelSelector: `app.kubernetes.io/instance=${r.name}`
                  }
                })}
              >
                {r.name}
              </Text>
            </Space>
          )
        },
        // With several clusters the cluster of a release is shown under its namespace rather than in a column of
        // its own, which kept the table wider than the page.
        severalClusters ? {
          title: 'Namespace / Cluster', key: 'namespace',
          render: (_: any, r: HelmRelease) => (
            <Space size={2} direction="vertical" align="start">
              <span className="kdps-mono">{r.namespace}</span>
              <Tag style={{ marginInlineEnd: 0 }}>{clusterName(r.kubernetesCluster)}</Tag>
            </Space>
          ),
          sorter: (a: any, b: any) => clusterName(a.kubernetesCluster).localeCompare(clusterName(b.kubernetesCluster))
            || a.namespace.localeCompare(b.namespace),
        } : { title: 'Namespace', dataIndex: 'namespace', key: 'namespace', className: 'kdps-mono', sorter: (a: any, b: any) => a.namespace.localeCompare(b.namespace) },
        {
          title: 'Chart',
          dataIndex: 'chart',
          key: 'chart',
          className: 'kdps-mono',
          render: (_: any, r: HelmRelease) => {
            const upgradeTargetVersion = upgradeAvailableFor(r);
            return (
              <Space size={4} direction="vertical" align="start">
                <span style={{ whiteSpace: 'nowrap' }}>{String(r.chart || '').trim()}</span>
                {r.version ? (
                  <Text type="secondary" style={{ fontSize: 12, whiteSpace: 'nowrap' }}>v{String(r.version).trim()}</Text>
                ) : null}
                {r.version && upgradeTargetVersion ? (
                  <Tooltip title={`Catalog ships chart v${upgradeTargetVersion}. Click the row menu to upgrade in place.`}>
                    <Tag color="gold" style={{ marginInlineEnd: 0 }}>Upgrade → v{upgradeTargetVersion}</Tag>
                  </Tooltip>
                ) : null}
              </Space>
            );
          }
        },
        { title: 'App Version', dataIndex: 'appVersion', key: 'appVersion', className: 'kdps-mono', render: (v: any) => v || '—' },
        { title: 'Service', key: 'service', width: 130, render: (_: any, releaseRecord: HelmRelease) => renderServiceCell(releaseRecord) },
        { title: 'Security', key: 'securityProfile', width: 140, render: (_: any, r: HelmRelease) => (
          <Space size={4} direction="vertical" align="start">
            <span>{r.securityProfile || '—'}</span>
            {r.securityProfileStale ? <Tag color="orange">Stale</Tag> : null}
          </Space>
        ) },
        { title: 'Status', dataIndex: 'status', key: 'status', width: 220, render: (_: any, record: HelmRelease) => {
            const key = releaseKey(record);
            const combined = mergeReleaseStatus(record);
            const fluxTip = combined.deploymentMode === 'FLUX_GITOPS'
              ? [
                  combined.gitRepoUrl ? `Repo: ${combined.gitRepoUrl}` : null,
                  combined.gitBaseBranch ? `Base branch (Flux): ${combined.gitBaseBranch}` : null,
                  combined.gitCommitMode ? `Commit mode: ${combined.gitCommitMode === 'PR_MODE' ? 'pull request' : 'direct commit'}` : null,
                  combined.gitBranch ? `Branch: ${combined.gitBranch}` : null,
                  combined.gitPath ? `Path: ${combined.gitPath}` : null,
                  combined.gitCommitSha ? `Commit: ${combined.gitCommitSha}` : null,
                  combined.gitPrNumber ? `PR: ${combined.gitPrNumber}` : null,
                  combined.gitPrUrl ? `PR URL: ${combined.gitPrUrl}` : null,
                  combined.gitPrState ? `PR State: ${combined.gitPrState}` : null,
                  combined.sourceName ? `Source: ${combined.sourceNamespace || combined.namespace}/${combined.sourceName}` : null,
                  combined.sourceStatus ? `Source status: ${combined.sourceStatus}` : null,
                  combined.sourceMessage ? `Source msg: ${combined.sourceMessage}` : null,
                  combined.reconcileState ? `Reconcile: ${combined.reconcileState}` : null,
                  combined.reconcileMessage ? `Reconcile msg: ${combined.reconcileMessage}` : null,
                  combined.observedGeneration ? `ObservedGeneration=${combined.observedGeneration}` : null,
                  combined.desiredGeneration ? `DesiredGeneration=${combined.desiredGeneration}` : null,
                  combined.staleGeneration ? `Reconciling generation (observed ${combined.observedGeneration || '?'})` : null,
                  combined.lastTransitionTime ? `Last transition: ${combined.lastTransitionTime}` : null,
                  combined.conditions && combined.conditions.length ? `Conditions: ${combined.conditions.map((c: any) => `${c.type || '?'}=${c.status || '?'}`).join('; ')}` : null,
                  combined.sourceConditions && combined.sourceConditions.length ? `Repo: ${combined.sourceConditions.map((c: any) => `${c.type || '?'}=${c.status || '?'}`).join('; ')}` : null,
                  combined.lastAppliedRevision ? `LastApplied: ${combined.lastAppliedRevision}` : null,
                  combined.lastAttemptedRevision ? `LastAttempted: ${combined.lastAttemptedRevision}` : null,
                  combined.lastHandledReconcileAt ? `ReconciledAt: ${combined.lastHandledReconcileAt}` : null,
                  combined.message ? `Message: ${combined.message}` : null
                ].filter(Boolean).join(' · ')
              : undefined;
            const gitTooltip = combined.deploymentMode === 'FLUX_GITOPS'
              ? [
                  combined.gitRepoUrl ? `Repo: ${combined.gitRepoUrl}` : null,
                  combined.gitBaseBranch ? `Base branch (Flux): ${combined.gitBaseBranch}` : null,
                  combined.gitBranch ? `Branch: ${combined.gitBranch}` : null,
                  combined.gitPath ? `Path: ${combined.gitPath}` : null
                ].filter(Boolean).join('\n')
              : undefined;

            const extraTags: React.ReactNode[] = [];
            if (combined.staleGeneration) extraTags.push(<Tag key="reconciling" color="blue">Reconciling</Tag>);
            if (combined.restartRequired && combined.serviceKey) extraTags.push(<Tag key="restart" color="orange">Restart required</Tag>);
            if (combined.securityProfileStale) extraTags.push(<Tag key="security" color="orange">Security refresh</Tag>);
            if (combined.noGroupSource) extraTags.push(<Tooltip key="no-groups" title={NO_GROUP_SOURCE}><Tag color="red">No source of groups</Tag></Tooltip>);
            // How the release reaches the cluster, and for a GitOps profile where it stands in Git.
            const by = deployedBy(combined);
            extraTags.push(<Tooltip key="deployed-by" title={by.mark.label === 'Git · Flux' && fluxTip ? fluxTip : by.mark.tip}><Tag color={by.mark.color}>{by.mark.label}</Tag></Tooltip>);
            // A GitOps profile's release: where it stands (in Git, running, out of sync) rather than Helm's status.
            const showGitState = !!by.state && by.state.label !== 'Installed';
            if (combined.gitPendingDelete) extraTags.push(<Tooltip key="pending-delete" title={combined.message || 'The removal waits for its pull request to be merged'}><Tag color="volcano">Removal pending</Tag></Tooltip>);
            if (combined.deploymentMode === 'FLUX_GITOPS' && combined.sourceStatus) {
              const isReady = combined.sourceStatus?.toLowerCase() === 'true' || combined.sourceStatus?.toLowerCase() === 'ready';
              extraTags.push(<Tooltip key="repo" title={combined.sourceMessage || 'HelmRepository status'}><Tag color={isReady ? 'green' : 'orange'}>Repo {combined.sourceStatus}</Tag></Tooltip>);
            }
            if (combined.gitPrUrl) {
              const prColor = combined.gitPrState === 'merged' ? 'green' : combined.gitPrState === 'closed' ? 'red' : 'purple';
              extraTags.push(<Tooltip key="pr" title={combined.gitPrUrl}><Tag color={prColor}><a href={combined.gitPrUrl} target="_blank" rel="noreferrer" style={{ color: 'inherit' }}>PR {combined.gitPrNumber || ''}{combined.gitPrState ? ` (${combined.gitPrState})` : ''}</a></Tag></Tooltip>);
            } else if (combined.gitPrState) {
              const prColor = combined.gitPrState === 'merged' ? 'green' : combined.gitPrState === 'closed' ? 'red' : 'purple';
              extraTags.push(<Tag key="prstate" color={prColor}>PR {combined.gitPrState}</Tag>);
            }

            return (
              <Space size={4} direction="vertical" align="start">
                <Space size={4}>
                  {showGitState ? (
                    <Tooltip title={by.state!.tip}><Tag color={by.state!.color}>{by.state!.label}</Tag></Tooltip>
                  ) : (
                    <Tooltip title={combined.message || fluxTip || 'Release status'}>
                      <StatusTag status={combined.status} />
                    </Tooltip>
                  )}
                  <Button type="link" size="small" onClick={() => setStatusModalRelease(combined)}>Details</Button>
                  <Tooltip title="Refresh status">
                    <Button
                      type="text"
                      size="small"
                      icon={<SyncOutlined />}
                      loading={!!statusRefreshing[key]}
                      onClick={() => refreshReleaseStatus(record, { notifyOnError: true })}
                    />
                  </Tooltip>
                  {gitTooltip ? (
                    <Tooltip title={gitTooltip}>
                      <InfoCircleOutlined style={{ color: '#8c8c8c' }} />
                    </Tooltip>
                  ) : null}
                </Space>
                {extraTags.length > 0 && (
                  <Space size={2} wrap>
                    {extraTags[0]}
                    {extraTags.length > 1 && (
                      <Tooltip title={<Space direction="vertical" size={2}>{extraTags.slice(1)}</Space>}>
                        <Tag style={{ cursor: 'pointer' }}>+{extraTags.length - 1} more</Tag>
                      </Tooltip>
                    )}
                  </Space>
                )}
              </Space>
            );
          } },
        { title: 'TLS', key: 'tls', width: 140, render: (_: any, r: HelmRelease) => renderTlsBadges(r) },
        { title: 'Endpoints', key: 'endpoints', className: 'kdps-mono', render: (_: any, r: HelmRelease) => renderEndpoints(r) },
        {
        title: 'Actions',
        key: 'actions',
        width: 90,
        // Stays in view when the table scrolls sideways.
        fixed: 'right' as const,
        render: (_: any, record: any) => {
            const menuItems = buildMenuItems(record);
            return (
            <PermissionGuard requires="canWrite">
                <Dropdown menu={{ items: menuItems }} trigger={['click']}
                    onOpenChange={(open) => { if (open && offersRepairActions(record)) void loadActionRefusals(record); }}>
                    <Button type="text" icon={<MoreOutlined />} />
                </Dropdown>
            </PermissionGuard>
            );
        },
        },
    ];

    return (
        <div style={{ minHeight: '720px' }}>
            <div className="page-header">
                <Title level={2}>Releases</Title>
                <Space wrap>
                    <Search
                      placeholder="Search for a release..."
                      allowClear
                      style={{ width: 250 }}
                      value={releaseSearch}
                      onChange={(e) => setReleaseSearch(e.target.value)}
                    />
                    {severalClusters && (
                      <Select
                        aria-label="Cluster"
                        style={{ width: 200 }}
                        value={scope}
                        onChange={(value: string) => chooseListedScope(value)}
                        options={[
                          { value: ALL_CLUSTERS, label: 'All clusters' },
                          ...clusters.map(c => ({ value: c.id, label: c.name || c.id })),
                        ]}
                      />
                    )}
                    <Space>
                      <span>Show all</span>
                      <Switch size="small" checked={showAllReleases}
                        onChange={(checked) => { setShowAllReleases(checked); void fetchReleases(1, pageSize, !checked); }} />
                    </Space>
                    <Space align="center" size={4}>
                      <Switch size="small" checked={autoRefreshEnabled} onChange={setAutoRefreshEnabled} />
                      <span>Auto status refresh</span>
                    </Space>
                    {/* Background operations now lives in the global header (always
                        accessible on every page), so the redundant page-level button
                        was removed. The watcher modal below is still opened by each
                        deploy/upgrade/delete action handler. */}
                    <PermissionGuard requires="canWrite">
                      <Button type="primary" icon={<PlusOutlined />} onClick={() => setIsInstallPickerOpen(true)}>
                          Install Service
                      </Button>
                    </PermissionGuard>
                    <Button icon={<ReloadOutlined />} onClick={() => { fetchReleases(pageIndex, pageSize); refresh(); }}>
                        Refresh
                    </Button>
                </Space>
            </div>
            {/* KPI metric strip (matches the control-plane mockup). Numbers are real;
                the sparkline is a light decorative flourish. */}
            <div className="kdps-kpis">
              {(() => {
                const nsCount = new Set(displayed.map((r: any) => r.namespace)).size;
                const nodeCount = Array.isArray(nodes) ? nodes.length : null;
                const alertCount = Array.isArray(events)
                  ? events.filter((e: any) => /warn|error|fail/i.test(String(e?.type || e?.reason || e?.severity || ''))).length
                  : 0;
                const spark = (warn: boolean) => (
                  <svg className="kdps-kpi-spark" viewBox="0 0 80 28" preserveAspectRatio="none">
                    <polyline fill={warn ? 'rgba(251,191,36,0.14)' : 'rgba(var(--accent-rgb),0.15)'} stroke="none"
                      points="0,22 14,20 28,21 42,13 56,15 70,7 80,9 80,28 0,28" />
                    <polyline fill="none" stroke={warn ? '#fbbf24' : 'var(--accent)'} strokeWidth="1.6"
                      points="0,22 14,20 28,21 42,13 56,15 70,7 80,9" />
                  </svg>
                );
                const card = (label: string, value: React.ReactNode, target: string, warn = false) => (
                  <div
                    className="kdps-kpi kdps-kpi-clickable"
                    role="button"
                    tabIndex={0}
                    title={`Go to ${label}`}
                    onClick={() => navigate(target)}
                    onKeyDown={(e) => { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); navigate(target); } }}
                  >
                    <div className="kdps-kpi-label">{label}</div>
                    <div className={warn ? 'kdps-kpi-value kdps-kpi-warn' : 'kdps-kpi-value'}>{value}</div>
                    {spark(warn)}
                  </div>
                );
                return (
                  <>
                    {card('Releases', displayed.length, '/catalog')}
                    {card('Namespaces', nsCount, '/workloads')}
                    {card('Nodes', nodeCount ?? '—', '/nodes')}
                    {card('Alerts', alertCount, '/', alertCount > 0)}
                  </>
                );
              })()}
            </div>
            {listsAllClusters && unlistedClusters.length > 0 && (
              <Alert type="warning" showIcon style={{ marginBottom: 12 }}
                message={`The releases of ${unlistedClusters.map(c => c.name).join(', ')} could not be read: they are not listed.`}
                description={unlistedClusters.map(c => `${c.name}: ${c.error}`).join(' · ')} />
            )}
            <div style={{ position: 'relative' }}>
            {listsAllClusters && <ClusterLoadProgress progress={clusterProgress} />}
            <Table
              columns={columns}
              dataSource={displayed}
              rowKey={(releaseRecord:any) => releaseRowKey(releaseRecord)}
              loading={isLoading || status === 'loading'}
              size="small"
              // A table wider than the page scrolls inside its card instead of running past it. The automatic layout
              // is kept (a pinned column would otherwise switch the table to fixed column widths).
              scroll={{ x: true }}
              tableLayout="auto"
              onRow={(record: any) => ({
                style: { cursor: 'pointer' },
                // Click anywhere on the row (except an interactive cell — name link, action buttons,
                // menus, endpoint links) opens the detailed release-status view.
                onClick: (e: React.MouseEvent) => {
                  const el = e.target as HTMLElement;
                  // In-row interactive elements.
                  if (el.closest('a, button, .ant-btn, .ant-dropdown-trigger, .ant-switch, [role="button"], .ant-tag')) return;
                  // Portal popups (Dropdown menu, Popover, Modal, Select…) render at document.body but
                  // their React tree is nested under this row's Actions cell, so React synthetic events
                  // still bubble here — guard on the portal roots so a menu-item click never opens the
                  // details modal.
                  if (el.closest('.ant-dropdown, .ant-dropdown-menu, .ant-popover, .ant-modal, .ant-select-dropdown, .ant-picker-dropdown, .ant-tooltip')) return;
                  setStatusModalRelease(record);
                },
              })}
              pagination={{
                current: pageIndex,
                pageSize,
                total: totalReleases,
                onChange: (p, ps) => showPage(p, ps),
                showSizeChanger: true,
                showTotal: (t, range) => `${range[0]}-${range[1]} of ${t}`
              }}
            />
            </div>

            <Modal
              title={`Release status — ${statusModalRelease?.namespace || ''}/${statusModalRelease?.name || ''}`}
              open={!!statusModalRelease}
              onCancel={() => setStatusModalRelease(null)}
              footer={<Button onClick={() => setStatusModalRelease(null)}>Close</Button>}
              width={760}
            >
              {statusModalRelease && (() => {
                const rel = statusModalRelease;
                const pods = releaseDetail.pods;
                const podTotal = pods.length;
                const podRunning = pods.filter(p => (p.phase || '') === 'Running').length;
                const restarts = pods.reduce((sum, p) => sum + (p.containers || []).reduce((s, c) => s + (c.restartCount || 0), 0), 0);
                const isGitOps = rel.deploymentMode === 'FLUX_GITOPS';
                return (
                  <Space direction="vertical" size="middle" style={{ width: '100%' }}>
                    {/* Overview — the pertinent identity/health, same on k8s and OpenShift */}
                    <Descriptions column={1} size="small" bordered>
                      <Descriptions.Item label="Status">
                        <Space><StatusTag status={rel.status || 'unknown'} />{rel.message ? <span>{rel.message}</span> : null}</Space>
                      </Descriptions.Item>
                      <Descriptions.Item label="Chart">
                        <Text code style={{ fontSize: 12 }}>{rel.chart}</Text>
                        <Text type="secondary"> @ {rel.version}</Text>
                        {rel.appVersion ? <Text type="secondary"> · app {rel.appVersion}</Text> : null}
                      </Descriptions.Item>
                      <Descriptions.Item label="Deployment">
                        {isGitOps ? 'Flux GitOps' : 'Direct Helm'}
                        {rel.serviceKey ? <Tag style={{ marginLeft: 8 }}>{rel.serviceKey}</Tag> : null}
                      </Descriptions.Item>
                      <Descriptions.Item label="Updated">{rel.updated ? new Date(rel.updated).toLocaleString() : '—'}</Descriptions.Item>
                      {rel.securityProfile ? (
                        <Descriptions.Item label="Security profile">
                          {rel.securityProfile}{rel.securityProfileStale ? <Tag color="orange" style={{ marginLeft: 8 }}>stale</Tag> : null}
                        </Descriptions.Item>
                      ) : null}
                    </Descriptions>

                    {rel.noGroupSource ? (
                      <Alert type="warning" showIcon style={{ marginTop: 12 }} message={NO_GROUP_SOURCE}
                        description={rel.securityProfile
                          ? `Fill the directory for groups of its security profile '${rel.securityProfile}' (Global Security page), or give it groups through the chart's own values, then deploy it again.`
                          : "It has no security profile: give it one with a directory for groups (Upgrade / Config, 'Upgrade – General' step), or groups through the chart's own values, then deploy it again."} />
                    ) : null}

                    {/* Endpoints — the reachable URLs (Route on OpenShift, Ingress/LB on k8s) */}
                    <div>
                      <Text strong>Endpoints</Text>
                      <div style={{ marginTop: 6 }}>
                        {rel.endpoints && rel.endpoints.length ? (
                          <Space direction="vertical" size={2}>
                            {rel.endpoints.map(ep => (
                              <div key={ep.id || ep.url}>
                                {ep.url ? <a href={ep.url} target="_blank" rel="noreferrer">{ep.label || ep.url}</a> : <span>{ep.label || ep.id}</span>}
                                {/* A named address (the definition's quickLinks) does not say where it is: show it. */}
                                {ep.url && ep.label && !ep.label.includes(endpointHost(ep.url)) ? (
                                  <Text type="secondary" copyable={{ text: ep.url }} style={{ marginLeft: 8 }}>{ep.url}</Text>
                                ) : null}
                                {ep.internal ? <Tag style={{ marginLeft: 6 }}>internal</Tag> : null}
                              </div>
                            ))}
                          </Space>
                        ) : <Text type="secondary">No external endpoint (Route/Ingress) discovered.</Text>}
                      </div>
                    </div>

                    <ReleasePrincipals principals={rel.kerberosPrincipals} />

                    {/* Live workloads — real health from the cluster */}
                    <div>
                      <Space>
                        <Text strong>Workloads</Text>
                        {releaseDetail.loading ? <Tag>loading…</Tag> : (
                          <Space size={6}>
                            <Tag color={podTotal > 0 && podRunning === podTotal ? 'green' : podTotal === 0 ? 'default' : 'orange'}>{podRunning}/{podTotal} pods running</Tag>
                            {restarts > 0 ? <Tag color="orange">⟳ {restarts} restarts</Tag> : null}
                          </Space>
                        )}
                      </Space>
                      {releaseDetail.deployments.length ? (
                        <Table size="small" rowKey="name" pagination={false} style={{ marginTop: 8 }}
                          dataSource={releaseDetail.deployments}
                          columns={[
                            { title: 'Deployment', dataIndex: 'name', render: (v: string) => <Text code style={{ fontSize: 11 }}>{v}</Text> },
                            { title: 'Ready', key: 'ready', width: 80, render: (_: any, d: DeploymentRow) => { const r = d.readyReplicas ?? 0, t = d.replicas ?? 0; return <Tag color={t > 0 && r === t ? 'green' : r === 0 ? 'red' : 'orange'} style={{ margin: 0 }}>{r}/{t}</Tag>; } },
                            { title: 'Image', dataIndex: 'image', ellipsis: true, render: (v: string) => v ? <Text style={{ fontSize: 11 }}>{v}</Text> : null },
                          ] as any}
                        />
                      ) : null}
                      {pods.length ? (
                        <Table size="small" rowKey="name" style={{ marginTop: 8 }}
                          pagination={pods.length > 8 ? { pageSize: 8, size: 'small' } : false}
                          dataSource={pods}
                          columns={[
                            { title: 'Pod', dataIndex: 'name', render: (v: string) => <Text code style={{ fontSize: 11 }}>{v}</Text> },
                            { title: 'Phase', dataIndex: 'phase', width: 100, render: (v: string) => <Tag color={v === 'Running' ? 'green' : v === 'Pending' ? 'blue' : v === 'Succeeded' ? 'default' : 'red'} style={{ margin: 0 }}>{v || '?'}</Tag> },
                            { title: 'Restarts', key: 'rs', width: 90, render: (_: any, p: KubePod) => { const rs = (p.containers || []).reduce((s, c) => s + (c.restartCount || 0), 0); return rs > 0 ? <Tag color="orange" style={{ margin: 0 }}>{rs}</Tag> : <span>0</span>; } },
                            { title: 'Node', dataIndex: 'nodeName', ellipsis: true, render: (v: string) => v ? <Text style={{ fontSize: 11 }}>{v}</Text> : null },
                          ] as any}
                        />
                      ) : (!releaseDetail.loading ? <div style={{ marginTop: 8 }}><Text type="secondary">No pods matched app.kubernetes.io/instance={rel.name}.</Text></div> : null)}
                    </div>

                    {/* GitOps/reconcile — only shown when the release is actually Flux-managed */}
                    {isGitOps ? (
                      <Descriptions column={1} size="small" bordered>
                        <Descriptions.Item label="GitOps repo">{rel.gitRepoUrl || '—'}{rel.gitBaseBranch ? ` (${rel.gitBaseBranch})` : rel.gitBranch ? ` (${rel.gitBranch})` : ''}{rel.gitPath ? ` · ${rel.gitPath}` : ''}</Descriptions.Item>
                        <Descriptions.Item label="Reconcile">{rel.reconcileState || '—'}{rel.staleGeneration ? <Tag color="blue" style={{ marginLeft: 8 }}>reconciling</Tag> : null}{rel.lastHandledReconcileAt ? ` · ${rel.lastHandledReconcileAt}` : ''}</Descriptions.Item>
                        {rel.conditions?.length ? (
                          <Descriptions.Item label="Conditions">
                            {rel.conditions.map((cond, idx) => (<div key={`${idx}-${cond.type}`}><strong>{cond.type || 'Condition'}</strong> – {cond.status || 'Unknown'} {cond.message ? `· ${cond.message}` : ''}</div>))}
                          </Descriptions.Item>
                        ) : null}
                      </Descriptions>
                    ) : null}
                  </Space>
                );
              })()}
            </Modal>

            <TrinoCatalogsModal release={catalogsRelease} onClose={() => setCatalogsRelease(null)} />
            <RangerPolicyModal release={policyRelease} onClose={() => setPolicyRelease(null)} />
            <TrinoAutoscalingModal release={autoscalingRelease} onClose={() => setAutoscalingRelease(null)} onApply={redeployWithValues} />
            <Modal
              title={`Revision history — ${historyModalRelease?.namespace || ''}/${historyModalRelease?.name || ''}`}
              open={!!historyModalRelease}
              onCancel={() => { setHistoryModalRelease(null); setRollbackRefusal(undefined); }}
              footer={<Button onClick={() => { setHistoryModalRelease(null); setRollbackRefusal(undefined); }}>Close</Button>}
              width={820}
            >
              {historyModalRelease && rollbackHeldInGit(historyModalRelease) ? (
                <Alert type="info" showIcon style={{ marginBottom: 12 }}
                  message="Read-only: this release is deployed with Flux GitOps" description={ROLLBACK_IN_GIT} />
              ) : null}
              {rollbackRefusal ? (
                <Alert type="error" showIcon closable style={{ marginBottom: 12 }} message={rollbackRefusal}
                  onClose={() => setRollbackRefusal(undefined)} />
              ) : null}
              {historyError ? (
                <Text type="danger">{historyError}</Text>
              ) : (
                <Table
                  size="small"
                  rowKey="revision"
                  loading={historyLoading}
                  dataSource={historyEntries}
                  pagination={{ pageSize: 10, showSizeChanger: false, hideOnSinglePage: true }}
                  columns={[
                    { title: 'Rev', dataIndex: 'revision', key: 'revision', width: 60 },
                    { title: 'Chart', dataIndex: 'chart', key: 'chart' },
                    { title: 'App', dataIndex: 'app_version', key: 'app_version', width: 100 },
                    {
                      title: 'Status', dataIndex: 'status', key: 'status', width: 110,
                      render: (s: string) => {
                        const color = s === 'deployed' ? 'green'
                          : s === 'failed' ? 'red'
                          : s === 'superseded' ? 'default'
                          : 'blue';
                        return <Tag color={color}>{s || 'unknown'}</Tag>;
                      }
                    },
                    {
                      title: 'Updated', dataIndex: 'updated', key: 'updated', width: 170,
                      render: (v: string) => v ? new Date(v).toLocaleString() : '—'
                    },
                    { title: 'Description', dataIndex: 'description', key: 'description' },
                    {
                      title: '', key: 'actions', width: 160,
                      render: (_: any, entry: HelmHistoryEntry) => {
                        // Top revision is current deployment — disable rollback to self.
                        const isCurrent = entry.status === 'deployed';
                        if (isCurrent) {
                          return <Tag color="green">Current</Tag>;
                        }
                        // Flux installs what Git holds and would undo a Helm rollback: the history is read-only.
                        if (historyModalRelease && rollbackHeldInGit(historyModalRelease)) {
                          return (
                            <Tooltip title={ROLLBACK_IN_GIT}>
                              <Button size="small" icon={<RollbackOutlined />} disabled>
                                Rollback to {entry.revision}
                              </Button>
                            </Tooltip>
                          );
                        }
                        return (
                          <Button
                            danger
                            size="small"
                            icon={<RollbackOutlined />}
                            loading={rollingBackRevision === entry.revision}
                            onClick={() => {
                              if (!historyModalRelease) return;
                              Modal.confirm({
                                title: `Roll back to revision ${entry.revision}?`,
                                content: (
                                  <Space direction="vertical" size={4}>
                                    <Text>Chart: <b>{entry.chart || '—'}</b></Text>
                                    <Text>App version: {entry.app_version || '—'}</Text>
                                    <Text>Status: {entry.status || '—'}</Text>
                                    <Text type="secondary">{entry.description || ''}</Text>
                                  </Space>
                                ),
                                okText: 'Rollback',
                                okButtonProps: { danger: true },
                                cancelText: 'Cancel',
                                onOk: () => performRollbackToRevision(historyModalRelease, entry.revision)
                              });
                            }}
                          >
                            Rollback to {entry.revision}
                          </Button>
                        );
                      }
                    }
                  ]}
                />
              )}
            </Modal>

            <Modal
              title="Service catalog"
              open={isInstallPickerOpen}
              onCancel={() => setIsInstallPickerOpen(false)}
              footer={null}
              width={700}
            >
              <Row gutter={[12, 12]} style={{ marginTop: 8 }}>
                {offeredServiceKeys.length === 0 && (
                  <Col span={24}>
                    <Typography.Text type="secondary">No services available.</Typography.Text>
                  </Col>
                )}
                {offeredServiceKeys.map((key) => {
                  const svc = serviceDefinitions[key];
                  const icon = serviceIcon(key, svc);
                  return (
                    <Col key={key} xs={24} sm={12}>
                      <div
                        role="button"
                        tabIndex={0}
                        className="catalog-card"
                        onClick={() => { setIsInstallPickerOpen(false); navigate(`/services/${key}`); }}
                        onKeyDown={e => { if (e.key === 'Enter' || e.key === ' ') { setIsInstallPickerOpen(false); navigate(`/services/${key}`); } }}
                      >
                        <div style={{ width: 44, height: 44, flexShrink: 0, display: 'flex', alignItems: 'center', justifyContent: 'center', background: '#f5f7fa', borderRadius: 8 }}>
                          {icon
                            ? <img src={icon} alt="" aria-hidden="true" style={{ width: 28, height: 28, objectFit: 'contain' }} />
                            : <span style={{ fontSize: 20, fontWeight: 700, color: '#1677ff' }}>{(svc?.label || key).charAt(0)}</span>
                          }
                        </div>
                        <div style={{ flex: 1, minWidth: 0 }}>
                          <div style={{ display: 'flex', alignItems: 'baseline', gap: 6, marginBottom: 3 }}>
                            <span style={{ fontWeight: 600, fontSize: 14, color: '#1a1a1a' }}>{svc?.label || key}</span>
                            {svc?.version && <span style={{ fontSize: 11, color: '#8c8c8c' }}>v{svc.version}</span>}
                          </div>
                          {svc?.description && (
                            <span style={{ fontSize: 12, color: '#595959', lineHeight: '1.5', display: '-webkit-box', WebkitLineClamp: 2, WebkitBoxOrient: 'vertical', overflow: 'hidden' }}>
                              {svc.description}
                            </span>
                          )}
                        </div>
                      </div>
                    </Col>
                  );
                })}
              </Row>
            </Modal>

            <BackgroundOperationsModal
              open={isCommandDrawerOpen}
              onClose={() => {
                setIsCommandDrawerOpen(false);
                setWatchedCommandId(undefined);
              }}
              watchCommandId={watchedCommandId}
              onAutoClose={() => {
                // The operation ended applied: back to the releases, read again.
                setIsCommandDrawerOpen(false);
                setWatchedCommandId(undefined);
                fetchReleases(pageIndex, pageSize);
              }}
            />
            <Modal
              open={atlasCheck.open}
              title={`Atlas federation config — ${atlasCheck.releaseName}`}
              onCancel={() => setAtlasCheck({ open: false, loading: false, releaseName: '', report: null })}
              footer={[<Button key="close" onClick={() => setAtlasCheck({ open: false, loading: false, releaseName: '', report: null })}>Close</Button>]}
              width={680}
            >
              {atlasCheck.loading ? (
                <Skeleton active />
              ) : !atlasCheck.report ? (
                <Typography.Text type="secondary">No report.</Typography.Text>
              ) : !atlasCheck.report.federationConfigured ? (
                <Typography.Paragraph type="secondary">
                  No KDPS-provisioned Atlas federation user for this release — nothing to drift-check.
                </Typography.Paragraph>
              ) : (
                <>
                  <div style={{ marginBottom: 12 }}>
                    <Tag color={atlasCheck.report.ok ? 'green' : 'red'} style={{ fontSize: 13, padding: '2px 10px' }}>
                      {atlasCheck.report.ok ? 'CONFIG CONSISTENT' : 'DRIFT DETECTED'}
                    </Tag>
                    {atlasCheck.report.restartPending && <Tag color="orange">Atlas restart pending</Tag>}
                    {atlasCheck.report.federationUserActive === true && <Tag color="green">Federation LIVE</Tag>}
                    {atlasCheck.report.federationUserActive === false && <Tag color="red">Federation user NOT loaded</Tag>}
                  </div>
                  {atlasCheck.report.federationAuth === 'ldap' && (
                    <Typography.Paragraph type="secondary" style={{ marginBottom: 14 }}>
                      OpenMetadata signs in to Atlas through LDAP with a service account: KDPS keeps nothing in Atlas for
                      it, so a sign-in problem is fixed in LDAP or in the Secret, not by restarting Atlas.
                    </Typography.Paragraph>
                  )}
                  {atlasFixRestartOffered(atlasCheck.report)
                    && (atlasCheck.report.federationUserActive === false || atlasCheck.report.restartPending || !atlasCheck.report.ok) && (
                    <div style={{ marginBottom: 14 }}>
                      <Button
                        type="primary"
                        danger={atlasCheck.report.federationUserActive === false}
                        icon={<ReloadOutlined />}
                        loading={fixRestart.running}
                        disabled={fixRestart.running}
                        onClick={() => {
                          const ns = atlasCheck.report?.namespace;
                          if (ns) { runFixRestart(ns, atlasCheck.releaseName, atlasCheck.cluster); }
                          else { message.error('Release namespace unknown — reopen the check.'); }
                        }}
                      >
                        {fixRestart.running ? `Restarting Atlas… (${fixRestart.status})` : 'Fix & restart Atlas'}
                      </Button>
                      <Typography.Text type="secondary" style={{ marginLeft: 10, fontSize: 12 }}>
                        Re-asserts the federation config and restarts ATLAS_SERVER so the user is loaded.
                      </Typography.Text>
                      {fixRestart.requestId && (fixRestart.running || fixRestart.status === 'COMPLETED' || fixRestart.status === 'FAILED' || fixRestart.status === 'ABORTED') && (
                        <Progress
                          percent={fixRestart.percent}
                          size="small"
                          status={(fixRestart.status === 'FAILED' || fixRestart.status === 'ABORTED') ? 'exception' : (fixRestart.status === 'COMPLETED' ? 'success' : 'active')}
                          style={{ marginTop: 8 }}
                        />
                      )}
                    </div>
                  )}
                  <Space direction="vertical" style={{ width: '100%' }} size={10}>
                    {atlasCheck.report.checks.map((c) => (
                      <div key={c.id} style={{ borderLeft: `3px solid ${c.ok ? '#52c41a' : (c.severity === 'critical' ? '#ff4d4f' : '#faad14')}`, paddingLeft: 10 }}>
                        <Space size={8}>
                          <Tag color={c.ok ? 'green' : (c.severity === 'critical' ? 'red' : 'orange')}>{c.ok ? 'OK' : String(c.severity).toUpperCase()}</Tag>
                          <Typography.Text code>{c.id}</Typography.Text>
                        </Space>
                        <div><Typography.Text>{c.detail}</Typography.Text></div>
                        {!c.ok && c.remediation && <div><Typography.Text type="secondary">Fix: {c.remediation}</Typography.Text></div>}
                      </div>
                    ))}
                  </Space>
                </>
              )}
            </Modal>
        </div>
    );
};

export default HelmReleasesPage;
