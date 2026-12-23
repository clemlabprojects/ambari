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

import React, { useEffect, useMemo, useRef, useState } from 'react';
import { Layout, Steps, Button, message, notification, Spin, theme, Row, Col, Card, Segmented, Switch, Alert, Typography, Space, Progress, Modal, Select, Descriptions, Tag, Divider, Input } from 'antd';
import { ApiOutlined, PlusOutlined, WarningOutlined, DatabaseOutlined, SafetyCertificateOutlined } from '@ant-design/icons';
import { useLocation, useNavigate, useParams } from 'react-router-dom';
import Editor from '@monaco-editor/react';
import RepositoryPreview from '../components/gitops/RepositoryPreview';
import { serverMessage } from '../utils/serverMessage';
import { GITOPS_LAYOUT, submittedDeployment, wizardMode } from '../utils/deploymentModes';
import yaml from 'yaml';

import { previewGitOpsProfile, previewPlatformGrants, getPlatformGrantsGroups, getRecordedOptions, type GitOpsPreview, getStackService, getStackConfigs, submitHelmDeploy, getHelmRepos, getSecurityConfig, type SecurityProfiles, getReleaseValues, getReleaseTlsState, getContexts, getResolvedContext, getContextAdvice, type PlatformContext, type ResolvedContext, listTruststores, type TruststoreSummary, listKubernetesClusters, type KubernetesCluster, getPolarisReachability } from '../api/client';
import { TargetClusterContext } from '../context/TargetClusterContext';
import { CANCELLED, confirmingProtectedCluster } from '../components/common/protectedCluster';
import type { HelmRepo } from '../types';
import InstallStep from '../components/wizard/InstallStep';
import ConfigurationStep from '../components/wizard/ConfigurationStep';
import ReviewStep from '../components/wizard/ReviewStep';
import { deepMerge, getAtStr, setAtStr } from '../components/ServiceInstallationModal/bindings';
import { hiveWriteErrors, hiveWriteWarnings, withFieldErrors, withFieldWarnings } from '../components/ServiceInstallationModal/hiveWarehouse';
import { lockedOnFields, userSyncDirectoryErrors, withLockedOnLocks } from '../components/ServiceInstallationModal/groupsFromDirectory';
import { seedFieldsFromRelease } from '../components/ServiceInstallationModal/seedFromRelease';
import { inapplicableOptions, recordedOptionFields, seedRecordedOptions, withApplicabilityLocks, withConfigurationRightLocks } from '../components/ServiceInstallationModal/recordedOptions';
import { PermissionsContext } from '../context/PermissionsContext';
import {
  platformGrantGroupFields, seedPlatformGrantGroups, withPlatformGrantGroupFields,
} from '../components/ServiceInstallationModal/platformGrantGroups';
import { gitOptionsToSubmit } from '../utils/gitOpsBranches';
import { deploySubmittedMessage } from '../components/common/operationOutcome';
import { showRefusal } from '../components/common/refusalDialog';
import { useClusterCapabilities, fieldCapabilityAvailable } from '../components/ServiceInstallationModal/capabilities';
import { applyFormDefaults, buildChartValues, seedFieldsFromValues } from '../components/ServiceInstallationModal/chartValues';
import { resourceCheckErrors } from '../components/ServiceInstallationModal/resourceChecks';
import { needsOneOfErrors, requiredFieldErrors, requiredUnlessAnyErrors } from '../components/ServiceInstallationModal/requiredUnless';
import { followReleaseName, keytabSecretName, tlsSecretName } from '../components/ServiceInstallationModal/derivedSecretNames';
import { buildTlsPayload } from '../components/ServiceInstallationModal/tlsPayload';
import { buildIngressTlsPayload, describeCurrentIngressTls, describeExistingSecretReplacement, describeIngressTlsChange, ingressTlsChange, ingressTlsNotice, keptCertificateExtraHostProblem, keptCertificateHostProblem, KEEP_CURRENT_TLS, offersKeepCurrentTls, securityProfileIngress, seedKeepCurrentTls, unconfirmedTlsReplacement, upgradeChartFormValues, type CurrentIngressTls } from '../components/ServiceInstallationModal/ingressTls';
import { unauthenticatedExposure } from '../components/ServiceInstallationModal/unauthenticatedExposure';
import { deployFormValues } from './deployFormValues';
import { askOutdatedServiceRestarts } from '../components/common/outdatedServices';
import { isSharedTruststore, normalizeTruststoreRefs, selectableTruststores, truststoreRef } from './truststoreRefs';
import SizingCard from '../components/wizard/SizingCard';
import { formWithout, sizingOf } from '../components/wizard/sizing';
import { sharedCertificateHosts } from '../components/ServiceInstallationModal/extraIngressHosts';
import { formWithoutStorageStep } from '../components/wizard/storageStep';
import { contextChoiceNeeded } from './contextChoice';
import { federationManualGrantNotice, federationMayTurnOnFileAuth, federationRefusalNotice, federationWritesAtlasUserStore } from './atlasFederationAuth';
import BackgroundOperationsModal from '../components/common/BackgroundOperationsModal';
import { useClusterStatus } from '../context/ClusterStatusContext';
import { autoEnableFields, planContextAutoEnable } from '../utils/contextAutoEnable';
import { useViewedCluster } from '../context/ViewedClusterContext';
import { focusFirstFieldInError } from '../utils/fieldsInError';

/** The Trino form field that picks a Polaris release KDPS installed for the Iceberg catalog. */
const POLARIS_RELEASE_FIELD = 'icebergCatalog.polarisRelease';

const { Text } = Typography;

const ServiceWizardPage: React.FC = () => {
  const { serviceName } = useParams<{ serviceName: string }>();
  const location = useLocation();
  const navigate = useNavigate();
  const { token } = theme.useToken();
  const [current, setCurrent] = useState(0);
  // The step shown: Next on a step with a field in error brings the first one into view and focuses it.
  const stepArea = useRef<HTMLDivElement>(null);
  
  // Data
  const [def, setDef] = useState<any>(null);
  const [configs, setConfigs] = useState<any[]>([]);
  const [loading, setLoading] = useState(true);
  const [submitting, setSubmitting] = useState(false);
  const [repos, setRepos] = useState<HelmRepo[]>([]);
  const [securityProfiles, setSecurityProfiles] = useState<SecurityProfiles>({ defaultProfile: undefined, profiles: {} });
  // Platform contexts (Atlas/Ranger integration target). Surfaced as a persistent
  // selector beside the YAML preview so the operator always sees/controls which ODP
  // platform a context-aware service (e.g. Atlas federation) integrates with.
  const [contexts, setContexts] = useState<PlatformContext[]>([]);
  const [resolvedSel, setResolvedSel] = useState<ResolvedContext | null>(null);
  const { permissions } = React.useContext(PermissionsContext);
  const [ctxDetailsOpen, setCtxDetailsOpen] = useState(false);
  // A new install with several platform contexts waits for the operator to choose one: the pre-selected one only
  // fills the preview until then. An upgrade keeps the context the release was deployed with.
  const [contextChosen, setContextChosen] = useState(true);

  // State
  const [installValues, setInstallValues] = useState<any>({}); // Step 1 & 2 data
  // The chart comes from the repository chosen in step 1: without one the deploy cannot even read the chart's values.
  const repoChosen = !!installValues?.repoId;
  // The Kubernetes clusters KDPS knows; with more than one, the wizard asks which one the service goes to.
  const [kubernetesClusters, setKubernetesClusters] = useState<KubernetesCluster[]>([]);
  useEffect(() => {
    let alive = true;
    listKubernetesClusters().then(c => { if (alive) setKubernetesClusters(c || []); }).catch(() => { /* default only */ });
    return () => { alive = false; };
  }, []);
  // What the wizard discovers is read on the cluster it deploys to; undefined is the default cluster.
  const chosenCluster: string | undefined = (installValues as any)?.kubernetesCluster;
  const targetCluster = chosenCluster && chosenCluster !== 'default' ? chosenCluster : undefined;
  // The platform (kubernetes|openshift) of the cluster deployed to, threaded into the binding engine so service.json
  // can branch on it (e.g. Trino KEDA: Thanos+bearer on OpenShift). Read here, outside the TargetClusterContext this
  // page provides, so it names the cluster itself.
  const caps = useClusterCapabilities(targetCluster);
  const platform = caps?.platform;
  const [managedTruststores, setManagedTruststores] = useState<TruststoreSummary[]>([]);
  useEffect(() => {
    // The shared truststores, and the project ones of the cluster the release goes to.
    let alive = true;
    listTruststores(undefined, targetCluster)
      .then((all) => { if (alive) setManagedTruststores(all.filter((t) => t.managed)); })
      .catch(() => { if (alive) setManagedTruststores([]); });
    return () => { alive = false; };
  }, [targetCluster]);
  const [configOverrides, setConfigOverrides] = useState<Record<string, any>>({}); // Step 3 data
  // Validity flag for each password-typed property, keyed by `${cfg}/${prop}`.
  // PropertyRenderer reports the boolean here whenever its local confirm state's
  // validity flips. The Next-button gate reads from this map to refuse advancing
  // when any password is empty, unconfirmed, or mismatched.
  //
  // We deliberately keep only the *boolean* in the wizard, not the confirm
  // string itself — lifting the string causes a re-render cascade through
  // Steps/Tabs on every keystroke and steals focus from the confirm input.
  const [passwordValidity, setPasswordValidity] = useState<Record<string, boolean>>({});
  // Whether Next was clicked on the Chart Settings step: its field checks then show their fields red.
  const [chartNextTried, setChartNextTried] = useState(false);

  // YAML preview / editor state (mirrors the modal behaviour)
  const [view, setView] = useState<'preview' | 'editor'>('preview');
  const [editorYaml, setEditorYaml] = useState('');
  const [editMode, setEditMode] = useState(false);
  const [parseError, setParseError] = useState<string | null>(null);
  const isDirtyRef = useRef(false);
  const parsedRef = useRef<Record<string, any> | null>(null);
  const [previewModalOpen, setPreviewModalOpen] = useState(false);
  // The Git repository as a deploy with a GitOps file profile would leave it (see runGitPreview).
  const [gitPreview, setGitPreview] = useState<GitOpsPreview | null>(null);
  const [gitPreviewOpen, setGitPreviewOpen] = useState(false);
  const [gitPreviewLoading, setGitPreviewLoading] = useState(false);

  // Command status drawer
  const [showOpsModal, setShowOpsModal] = useState(false);
  const [lastCommandId, setLastCommandId] = useState<string | undefined>(undefined);
  const { refresh: refreshCluster } = useClusterStatus();
  // A new release goes, unless the operator chooses otherwise, to the cluster shown in the top bar.
  const { cluster: viewedCluster } = useViewedCluster();

  const upgradeState = (location.state as any)?.mode === 'upgrade' ? (location.state as any) : undefined;
  const isUpgrade = !!upgradeState;

  // The Secret names derived from the release name follow it as the operator types it (an upgrade keeps the release's).
  const releaseNameSeen = React.useRef<string | undefined>(undefined);
  React.useEffect(() => {
    const previous = releaseNameSeen.current;
    releaseNameSeen.current = installValues?.releaseName;
    if (isUpgrade || previous === undefined) return;
    setInstallValues((current: any) => followReleaseName(def, current, previous));
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [installValues?.releaseName]);
  // Fields an upgrade seeds from the deployed release (service.json `seedFromValue`), filled or left at
  // the default the chart runs when the release has no value. They show what runs, so the auto-enable
  // defaults below must not switch them.
  const seededFromReleaseRef = useRef<Set<string>>(new Set());
  // Upgrade/Config: the certificate the release's Ingress serves now (from its TLS state), which the wizard keeps
  // unless the operator chooses another TLS mode.
  const [currentIngressTls, setCurrentIngressTls] = useState<CurrentIngressTls | null>(null);
  // Services whose ingress certificate the operator picks in the wizard (a TLS mode field offering to keep it).
  const upgradesIngressTls = isUpgrade && offersKeepCurrentTls(def?.form);

  useEffect(() => {
    if (!serviceName) return;
    const load = async () => {
        try {
            const svcDef = await getStackService(serviceName);
            const svcCfgs = await getStackConfigs(serviceName);
            setDef(svcDef);
            setConfigs(svcCfgs);
            // Repos are best-effort; don't fail the page if repo API errors
            try {
              const repoList = await getHelmRepos();
              const sorted = (repoList || []).slice().sort((a, b) => (a.name || a.id).localeCompare(b.name || b.id));
              setRepos(sorted);
              if (sorted.length > 0) {
                setInstallValues((prev: any) => ({ ...prev, repoId: prev.repoId || sorted[0].id }));
              }
            } catch (repoErr: any) {
              console.warn('Repo load failed', repoErr);
            }
            // Load security profiles
            try {
              const sec = await getSecurityConfig();
            setSecurityProfiles(sec);
            } catch (e: any) {
              console.warn('Security profiles load failed', e);
            }

            // Load platform contexts (best-effort) for the persistent context selector.
            let loadedContexts: PlatformContext[] = [];
            try {
              loadedContexts = await getContexts();
              setContexts(loadedContexts);
            } catch (e: any) {
              console.warn('Platform contexts load failed', e);
            }

            // Initialize defaults
            const initial: any = { releaseName: serviceName.toLowerCase(), namespace: 'dashboarding', deploymentMode: 'DIRECT_HELM' };
            // The selector renders `platformContextId || 'default'`, so it SHOWS a context before the
            // operator touches it. Seed the state to match, or the deploy goes out with no context id
            // and every valueFromContext resolves empty server-side — which is how a Hive catalog got
            // written with no connector.name and no metastore URI while the toggle was on.
            initial.platformContextId = loadedContexts.some(c => c.id === 'default') || !loadedContexts.length
              ? 'default'
              : loadedContexts[0].id;
            setContextChosen(!contextChoiceNeeded(!!upgradeState, loadedContexts.length));
            if (!upgradeState && viewedCluster) {
              initial.kubernetesCluster = viewedCluster;
            }
            if (upgradeState) {
              initial.releaseName = upgradeState.releaseName || initial.releaseName;
              initial.namespace = upgradeState.namespace || initial.namespace;
              // A release written with a file profile is shown in the "GitOps with a repository layout" mode.
              initial.deploymentMode = wizardMode(upgradeState.deploymentMode, upgradeState.git?.profile);
              if (upgradeState.repoId) {
                initial.repoId = upgradeState.repoId;
              }
              if (upgradeState.git) {
                initial.git = upgradeState.git;
              }
              if (upgradeState.securityProfile) {
                initial.securityProfile = upgradeState.securityProfile;
              }
              if (Array.isArray(upgradeState.truststoreRefs)) {
                initial.truststoreRefs = upgradeState.truststoreRefs;
              }
              // The release stays on its cluster: discovery, the values read back and the upgrade go there.
              if (upgradeState.kubernetesCluster && upgradeState.kubernetesCluster !== 'default') {
                initial.kubernetesCluster = upgradeState.kubernetesCluster;
              }
              // Re-select the KDPS context the release was deployed against so context bindings resolve
              // against the right target on upgrade, instead of the ambari-managed default seeded above.
              // Guard on existence: if that context was since deleted, keep the default rather than
              // showing a blank selector.
              if (upgradeState.platformContextId
                  && loadedContexts.some(c => c.id === upgradeState.platformContextId)) {
                initial.platformContextId = upgradeState.platformContextId;
              } else if (upgradeState.platformContextId) {
                console.warn('Deployed platform context', upgradeState.platformContextId,
                  'no longer exists; leaving the default selected.');
              }
            }
            if (Array.isArray(svcDef?.form)) applyFormDefaults(svcDef.form, initial);
            // Seed mount defaults from service definition (if any).
            // These defaults mirror the mounts section in service.json so the user sees a prefilled volume editor.
            if (Array.isArray((svcDef as any)?.mounts) && (svcDef as any).mounts.length > 0) {
              const mountObj: any = {};
              (svcDef as any).mounts.forEach((m: any) => {
                if (!m?.key) return;
                mountObj[m.key] = {
                  ...(m.defaults || {}),
                  mountPath: m.defaultMountPath || '/data'
                };
              });
              initial.mounts = mountObj;
            }
            // Seed TLS defaults from service definition (if any).
            // This keeps TLS entries visible in the form and makes bindings able to pick up default values,
            // including resolved secret names so the user sees sensible defaults.
            if (Array.isArray((svcDef as any)?.tls) && (svcDef as any).tls.length > 0) {
              const tlsObj: any = {};
              (svcDef as any).tls.forEach((t: any) => {
                if (!t?.key) return;
                const secretName = tlsSecretName(t, initial);
                const pwdSecret = (t.defaults && t.defaults.passwordSecretName)
                  ? t.defaults.passwordSecretName
                  : `${secretName}-pass`;
                tlsObj[t.key] = {
                  ...(t.defaults || {}),
                  secretName,
                  passwordSecretName: pwdSecret,
                  keystoreKey: (t.defaults && t.defaults.keystoreKey) || t.keystoreKey || 'keystore.p12',
                  passwordKey: (t.defaults && t.defaults.passwordKey) || t.passwordKey || 'truststore.password',
                  keystorePath: (t.defaults && t.defaults.keystorePath) || t.keystorePath || '/etc/security/tls/https-keystore.p12',
                  mountPath: (t.defaults && t.defaults.mountPath) || t.mountPath || '/etc/security/tls/https-keystore.p12'
                };
              });
              initial.tls = tlsObj;
            }
            // Seed Kerberos defaults (if any) so pre-provisioned mode can use them.
            if (Array.isArray((svcDef as any)?.kerberos) && (svcDef as any).kerberos.length > 0) {
              const kerberosObj: any = {};
              (svcDef as any).kerberos.forEach((k: any) => {
                if (!k?.key) return;
                const secretName = keytabSecretName(k, initial);
                kerberosObj[k.key] = {
                  ...(k.defaults || {}),
                  enabled: k.enabled !== false,
                  principalTemplate: k.principalTemplate || '',
                  serviceName: k.serviceName || '',
                  secretName,
                  keyNameInSecret: k.keyNameInSecret || 'service.keytab',
                  mountPath: k.mountPath || '/etc/security/keytabs',
                  // the chart value that pins the principal the keytab is issued for (e.g. Ranger's audit login)
                  ...(k.principalValuePath ? { principalValuePath: k.principalValuePath } : {})
                };
              });
              initial.kerberos = kerberosObj;
            }
            // UPGRADE mode: overlay the release's ACTUAL deployed values on top of the chart defaults so
            // the form reflects what is running in production, not defaults. Submitting an upgrade seeded
            // with defaults would silently overwrite the live config — so if we cannot read the current
            // values, ABORT rather than fall back to defaults.
            if (isUpgrade) {
              // Re-assert the release identity AFTER applyDefaults: the service.json form can declare
              // a `namespace` (and would a `releaseName`) defaultValue — e.g. TRINO defaults namespace
              // to 'trino-ns' — which applyDefaults writes over the real values passed from the
              // Releases page. Left unfixed, getReleaseValues queries the wrong namespace (empty →
              // false "could not load" abort) and a submitted upgrade would target the wrong namespace
              // and create a new release instead of upgrading the running one.
              if (upgradeState?.namespace) initial.namespace = upgradeState.namespace;
              if (upgradeState?.releaseName) initial.releaseName = upgradeState.releaseName;
              if (upgradeState?.kubernetesCluster && upgradeState.kubernetesCluster !== 'default') {
                initial.kubernetesCluster = upgradeState.kubernetesCluster;
              }
              // Preserve the DEPLOYED chart + version so the "Chart (override)" field is populated and
              // the upgrade re-uses the running chart (e.g. clemlab-trino) instead of the service.json
              // default (trinodb/trino), which would silently switch charts.
              if (upgradeState?.chart) initial.chartOverride = upgradeState.chart;
              if (upgradeState?.version) initial.version = upgradeState.version;
              // Re-select the reusable Trino catalogs the release was deployed with (ids) — AFTER
              // applyDefaults, which writes the field's [] default. A catalog deleted since still shows
              // up (flagged red by the picker) so the operator decides, rather than vanishing silently.
              if (upgradeState?.catalogRefs && typeof upgradeState.catalogRefs === 'object') {
                const ids = Object.values(upgradeState.catalogRefs as Record<string, { id?: string }>)
                  .map(r => r && r.id).filter(Boolean);
                if (ids.length) initial.customCatalogs = { ...(initial.customCatalogs || {}), refs: ids };
              }
              try {
                const deployed = await getReleaseValues(initial.namespace, initial.releaseName, initial.kubernetesCluster);
                if (deployed && typeof deployed === 'object' && Object.keys(deployed).length > 0) {
                  deepMerge(initial, deployed); // deployed values win over defaults
                  // Fields kept out of the values (the Superset SECRET_KEY) come back from where the release keeps them.
                  if (Array.isArray(svcDef?.form)) seedFieldsFromValues(svcDef.form, initial);
                  // The Hostname (DNS) form field is scalar `ingress.host`, but charts store the host
                  // under the `ingress.hosts[]` array — back-map so the field reflects the deployed host.
                  const deployedHost = initial?.ingress?.hosts?.[0]?.host;
                  if (deployedHost && !initial?.ingress?.host) {
                    initial.ingress = initial.ingress || {};
                    initial.ingress.host = deployedHost;
                  }
                  // Form-only fields standing for a chart value (e.g. 'Enable Ranger TagSync') start
                  // from the deployed value, not their default. After the host back-map: a seed may
                  // compare against the address derived from it.
                  seededFromReleaseRef.current = new Set(seedFieldsFromRelease(svcDef?.form, initial));
                  // The groups of people the platform grants were given to are not in the values: shown as the last
                  // deploy chose them, so that what the fields show is what applies (emptied: nobody).
                  if (platformGrantGroupFields(svcDef).length > 0) {
                    seedPlatformGrantGroups(svcDef, initial, await getPlatformGrantsGroups(initial.releaseName,
                      initial.namespace, initial.kubernetesCluster).catch(() => ({})));
                  }
                  // The options recorded with the release are not in the values either: shown as recorded, so that
                  // sending the form back keeps them (a read that fails aborts the upgrade below, never shows them off).
                  if (recordedOptionFields(svcDef?.form).length > 0) {
                    seedRecordedOptions(svcDef?.form, initial, await getRecordedOptions(initial.releaseName,
                      initial.namespace, initial.kubernetesCluster));
                  }
                  // The TLS mode is not in the values, so the field would show its default ("Sign with Ambari
                  // Internal CA") and the upgrade would replace the release's certificate with a testing one.
                  // Start on "Keep current certificate" instead, and say which certificate that is (an Ingress
                  // serving plain HTTP starts on "None": there is no certificate to keep).
                  if (seedKeepCurrentTls(svcDef?.form, initial, deployed)) {
                    const deployedTlsSecret = deployed?.ingress?.tlsSecret ? String(deployed.ingress.tlsSecret) : undefined;
                    getReleaseTlsState(initial.namespace, initial.releaseName, initial.kubernetesCluster)
                      .then((entries) => setCurrentIngressTls(describeCurrentIngressTls(entries, deployedTlsSecret)))
                      .catch(() => setCurrentIngressTls(null));
                  }
                } else {
                  throw new Error('empty values');
                }
              } catch (ve: any) {
                message.error(`Could not load the current values for ${initial.releaseName} — upgrade aborted to avoid overwriting the running config with defaults.`);
                setLoading(false);
                return;
              }
            }
            setInstallValues(initial);
        } catch(e) { message.error("Failed to load definition"); }
        finally { setLoading(false); }
    };
    load();
  }, [serviceName]);

  // Pre-fill form fields that declare "defaultFromProfile" using the selected Security Profile.
  // Walks the form schema looking for fields with a `defaultFromProfile` path (dotted, looked up
  // inside the selected profile's SecurityConfigDTO, e.g. "oidc.principalDomain"). The value is
  // applied only when the form field is currently empty/undefined, so explicit user input is
  // preserved and switching profiles is non-destructive.
  useEffect(() => {
    if (!def || !installValues) return;
    const profileName = (installValues as any)?.securityProfile;
    if (!profileName) return;
    const profile = (securityProfiles?.profiles as any)?.[profileName];
    if (!profile) return;

    const getByPath = (obj: any, path: string): any => {
      if (!obj || !path) return undefined;
      return path.split('.').reduce<any>((acc, p) => (acc == null ? undefined : acc[p]), obj);
    };

    const collectProfileBackfills = (fields: any[], out: Array<[string[], any]>) => {
      fields.forEach(f => {
        if (f?.type === 'group' && Array.isArray(f.fields)) {
          collectProfileBackfills(f.fields, out);
          return;
        }
        const pPath = (f as any)?.defaultFromProfile;
        if (!pPath || typeof pPath !== 'string') return;
        const v = getByPath(profile, pPath);
        if (v === undefined || v === null || v === '') return;
        const parts = String(f.name).replace(/\\\./g, '__DOT__').split('.').map((p: string) => p.replace(/__DOT__/g, '.'));
        out.push([parts, v]);
      });
    };
    const backfills: Array<[string[], any]> = [];
    if (Array.isArray((def as any)?.form)) collectProfileBackfills((def as any).form, backfills);
    if (backfills.length === 0) return;

    setInstallValues((prev: any) => {
      const next = JSON.parse(JSON.stringify(prev || {}));
      let mutated = false;
      backfills.forEach(([parts, value]) => {
        let cur = next;
        for (let i = 0; i < parts.length - 1; i++) {
          if (cur[parts[i]] == null || typeof cur[parts[i]] !== 'object') cur[parts[i]] = {};
          cur = cur[parts[i]];
        }
        const leaf = parts[parts.length - 1];
        const existing = cur[leaf];
        if (existing === undefined || existing === null || existing === '') {
          cur[leaf] = value;
          mutated = true;
        }
      });
      return mutated ? next : prev;
    });
  }, [def, securityProfiles, (installValues as any)?.securityProfile]);

  // Step 1 → Step 3 auth cascade. When a service.json declares
  // `securityCoupling.authModes` and the selected profile's mode is a key in
  // its mappings, push the cascaded value into installValues. Locked entries
  // ALWAYS overwrite (mirrors what `applySecurityOverrides` does server-side
  // via helm --set); unlocked entries only backfill empty values so manual
  // edits survive. No matching mode key → leave the field untouched (Step-1
  // incompatibility banner is rendered by InstallStep).
  useEffect(() => {
    if (!def || !installValues) return;
    const profileName = (installValues as any)?.securityProfile;
    if (!profileName) return;
    const profile = (securityProfiles?.profiles as any)?.[profileName];
    const mode = profile?.mode;
    if (!mode) return;
    const block = (def as any)?.securityCoupling?.authModes;
    if (!block?.field || !block?.mappings) return;
    const mapping = block.mappings[mode];
    if (!mapping || mapping.value === undefined) return;
    const parts = String(block.field)
      .replace(/\\\./g, '__DOT__')
      .split('.')
      .map((p: string) => p.replace(/__DOT__/g, '.'));
    setInstallValues((prev: any) => {
      const next = JSON.parse(JSON.stringify(prev || {}));
      let cur = next;
      for (let i = 0; i < parts.length - 1; i++) {
        if (cur[parts[i]] == null || typeof cur[parts[i]] !== 'object') cur[parts[i]] = {};
        cur = cur[parts[i]];
      }
      const leaf = parts[parts.length - 1];
      const existing = cur[leaf];
      const shouldWrite = mapping.locked
        ? existing !== mapping.value
        : (existing === undefined || existing === null || existing === '');
      if (!shouldWrite) return prev;
      cur[leaf] = mapping.value;
      return next;
    });
  }, [def, securityProfiles, (installValues as any)?.securityProfile]);

  // Auth profiles imply TLS: OAuth callbacks reject http:// and session cookies
  // need the Secure flag. The rule lives in service.json under `securityCoupling`
  // so individual services can opt out or change the default minimum TLS mode
  // without editing wizard code.
  //
  // tlsProvisioning values:
  //   "k8s-view"      (default) — view participates in the unified TLS dropdown;
  //                                we auto-flip ingress.enabled=true and pick a
  //                                sane tlsMode when an auth profile is selected.
  //   "chart-managed" — chart owns TLS (e.g. GitLab via gitlab.global.hosts.https
  //                                + cert-manager); the wizard does not touch
  //                                ingress.* values at all.
  //   "external"      — operator wires TLS entirely outside; same as above.
  //
  // requireIngress is independent: it controls only the ingress.enabled auto-flip.
  // Backward compat: legacy `requireTls: false` is still honoured for one cycle.
  // On Upgrade/Config, "Keep current certificate" of a release serving plain HTTP keeps
  // no certificate, so it counts as "None" here (see securityProfileIngress).
  useEffect(() => {
    if (!installValues) return;
    const required = securityProfileIngress((def as any)?.securityCoupling, installValues);
    if (!required) return;
    setInstallValues((prev: any) => {
      const next = { ...(prev || {}) };
      next.ingress = { ...(next.ingress || {}), ...required };
      return next;
    });
  }, [def, (installValues as any)?.securityProfile, (installValues as any)?.ingress?.enabled, (installValues as any)?.ingress?.tlsMode]);

  // NOTE: the deployed values are already merged into the form by the definition-load effect above
  // (`deepMerge(initial, deployed)`), so an upgrade starts from the running config and every wizard
  // control edits it. There used to be a second effect here that ALSO parked those values in
  // `parsedRef` and forced the YAML editor on, which made buildFinalValues() return
  // `{ ...form, ...deployedValues }` — a shallow spread in which each deployed top-level block
  // replaced the form's. Toggling "Expose the site" on a dbt upgrade therefore shipped the deployed
  // `ingress: { enabled: false }` and the operator's change vanished without a word. An upgrade is
  // an install with different inputs: the form drives the payload, and the editor overrides it only
  // when the operator actually edits it.

  // The chart version the deploy asks for. Version precedence: the "Version (override)" field wins over the
  // service.json catalog default. In upgrade mode it is pre-filled with the deployed version (so a config-only
  // upgrade keeps the running chart version); type e.g. 0.12.39 to bump the chart in place.
  const targetChartVersion = (): string =>
    (installValues?.version && String(installValues.version).trim())
      || ((def as any)?.version ? String((def as any).version) : '');

  // The chart values built from the wizard (see buildChartValues), with the YAML editor merged over them when
  // `editorValues` is given.
  const chartValues = (editorValues: Record<string, any> | null) => buildChartValues({
    form: Array.isArray(def?.form) ? def.form : undefined,
    bindings: (def as any)?.bindings,
    variables: (def as any)?.variables,
    // On an upgrade that replaces the ingress certificate, the deployed ingress.tls wiring starts over.
    formValues: upgradeChartFormValues(installValues, isUpgrade),
    resolvedFields: resolvedSel?.resolvedFields,
    platform,
    editorValues,
    chartVersion: targetChartVersion(),
    retiredValues: (def as any)?.retiredValues,
  });

  const previewYaml = useMemo(() => {
    if (!def) return '';
    try {
      return yaml.stringify(chartValues(null), { aliasDuplicateObjects: false });
    } catch (e) {
      return '# (preview unavailable)';
    }
  }, [installValues, def, resolvedSel, platform]);

  useEffect(() => {
    if (!editMode && !isDirtyRef.current) {
      setEditorYaml(previewYaml);
      setParseError(null);
    }
  }, [previewYaml, editMode]);

  const onEditorChange = (value?: string) => {
    isDirtyRef.current = true;
    const text = value ?? '';
    setEditorYaml(text);
    try {
      const parsed = yaml.parse(text || '') || {};
      parsedRef.current = parsed;
      setParseError(null);
    } catch (e: any) {
      parsedRef.current = null;
      setParseError(e?.message || 'Invalid YAML');
    }
  };

  // Hand-written YAML wins, but only once the operator has actually typed in the editor (isDirtyRef): merely opening
  // it must not freeze a stale snapshot over the form.
  const buildFinalValues = () =>
    chartValues(editMode && isDirtyRef.current && parsedRef.current && !parseError ? parsedRef.current : null);

  /**
   * Pre-submit validation: catch mode-specific missing fields BEFORE the deploy fires.
   * Without this, the backend silently planned no TLS step (the value was undefined,
   * code took the "skipping" branch with a WARN log) and OIDC failed downstream with
   * an unhelpful preflight error. Better to refuse here with a clear message.
   *
   * Returns null if the values are coherent, or an error string if not.
   */
  const validateTlsPayload = (): string | null => {
    const tlsMode: string | undefined = (installValues as any)?.ingress?.tlsMode;
    const ingressEnabled = (installValues as any)?.ingress?.enabled;
    if (!ingressEnabled) return null;
    // Keeping the certificate while the hostname changes: the certificate must be valid for the new hostname too.
    const hostProblem = upgradesIngressTls ? keptCertificateHostProblem(installValues, currentIngressTls) : null;
    if (hostProblem) return hostProblem;
    // Keeping it while a further hostname (the Airflow UI) starts sharing it: it must name that one as well.
    const extraHostProblem = upgradesIngressTls ? keptCertificateExtraHostProblem(installValues, currentIngressTls,
      sharedCertificateHosts((def as any)?.extraIngressHosts, installValues)) : null;
    if (extraHostProblem) return extraHostProblem;
    if (tlsMode === KEEP_CURRENT_TLS) return null;
    if (tlsMode === 'signedByClusterIssuer') {
      const issuerName = (installValues as any)?.ingress?.certManager?.issuerName;
      if (!issuerName) {
        return 'Pick a ClusterIssuer from the dropdown — TLS mode "Sign via cert-manager" needs one to issue the leaf.';
      }
    }
    if (tlsMode === 'sourcedFromExternalSecret') {
      const es = (installValues as any)?.ingress?.externalSecret || {};
      if (!es.secretStoreName || !es.remoteKey) {
        return 'TLS mode "Source from external Secret store" needs a SecretStore + a remote key (e.g. Vault PKI path).';
      }
    }
    if (tlsMode === 'signedByCompanyCA') {
      const caName = (installValues as any)?.ingress?.tlsSelfSign?.caName;
      if (!caName) {
        return 'TLS mode "Sign with Company CA" needs a CA picked from the PKI registry. Upload one via Configuration → Certificate Authorities first.';
      }
    }
    if (tlsMode === 'uploadLeaf') {
      const up = (installValues as any)?.ingress?.tlsUpload || {};
      // On an upgrade, nothing pasted keeps the certificate uploaded earlier.
      const keepsUploaded = isUpgrade && !up.cert && !up.key;
      if ((!up.cert || !up.key) && !keepsUploaded) {
        return 'TLS mode "Upload cert + key" needs both PEM cert and PEM key.';
      }
    }
    if (tlsMode === 'bringYourOwn') {
      const secretName = (installValues as any)?.ingress?.tlsSecret;
      if (!secretName) {
        return 'TLS mode "Bring your own Secret" needs the existing Secret name.';
      }
    }
    return null;
  };

  // Resolve the selected platform context (live for managed) so the wizard can show the
  // target + flag unmet requiresContext fields on an external context.
  const selectedCtxId = (installValues as any)?.platformContextId || 'default';
  useEffect(() => {
    let cancelled = false;
    getResolvedContext(selectedCtxId).then((r) => { if (!cancelled) setResolvedSel(r); })
      .catch(() => { if (!cancelled) setResolvedSel(null); });
    return () => { cancelled = true; };
  }, [selectedCtxId]);

  // Dotted-path get on the wizard form state (for evaluating requiresContext.when).
  const dotGet = (obj: any, path: string) =>
    path.split('.').reduce((o, k) => (o == null ? undefined : o[k]), obj);

  // Set a dotted-path value on a (cloned) object, creating intermediate objects.
  const dotSet = (obj: any, path: string, value: any) => {
    const parts = path.split('.');
    let o = obj;
    for (let i = 0; i < parts.length - 1; i++) {
      if (o[parts[i]] == null || typeof o[parts[i]] !== 'object') o[parts[i]] = {};
      o = o[parts[i]];
    }
    o[parts[parts.length - 1]] = value;
  };

  // Service-advisor: the form fields (incl. those nested in groups) that declare an `advisor`
  // key — these are the enable/disable toggles the advisor can recommend on/off.
  const advisorFields = useMemo(() => {
    const out: { name: string; advisor: string }[] = [];
    const walk = (fields: any[]) => (fields || []).forEach((f: any) => {
      if (f?.advisor && f?.name) out.push({ name: f.name, advisor: f.advisor });
      if (f?.type === 'group' && Array.isArray(f.fields)) walk(f.fields);
    });
    walk((def as any)?.form || []);
    return out;
  }, [def]);

  // When the operator selects a platform context, ask the (operator-editable) service advisor
  // which toggles to recommend on/off for what that context provides, apply them as defaults,
  // and surface the reasons. Advisory only + once per context selection; the operator can still
  // override any toggle afterwards.
  const advisedCtxRef = useRef<string | null>(null);
  useEffect(() => {
    // Not before the wizard's initial values are in place: they replace whatever was set earlier.
    if (!def || loading || advisorFields.length === 0) return;
    if (advisedCtxRef.current === selectedCtxId) return;
    let cancelled = false;
    getContextAdvice(selectedCtxId, (def as any)?.name || '', advisorFields)
      .then((res) => {
        if (cancelled) return;
        advisedCtxRef.current = selectedCtxId;
        const recs = res?.recommendations || [];
        if (!recs.length) return;
        setInstallValues((prev: any) => {
          const next = JSON.parse(JSON.stringify(prev || {}));
          recs.forEach((r) => dotSet(next, r.field, r.recommend));
          return next;
        });
        notification.info({
          message: 'Service advisor recommendations',
          description: (
            <div>
              {recs.map((r, i) => (
                <div key={i}>
                  <Tag color={r.recommend ? 'green' : 'default'}>{r.recommend ? 'ON' : 'OFF'}</Tag>
                  {r.reason}
                </div>
              ))}
            </div>
          ),
          duration: 8,
        });
      })
      .catch(() => { /* advisory only — never block the wizard */ });
    return () => { cancelled = true; };
  }, [def, loading, selectedCtxId, advisorFields]);

  // Required context fields not satisfied by the selected (external) context.
  const unmetContextReqs: string[] = React.useMemo(() => {
    const reqs = (def as any)?.requiresContext as any[] | undefined;
    if (!reqs || !resolvedSel || resolvedSel.kind === 'MANAGED') return [];
    const fields = resolvedSel.resolvedFields || {};
    const secretsSet = resolvedSel.secretFieldsSet || [];
    const missing: string[] = [];
    for (const r of reqs) {
      // `appliesTo` is a comma-list of context kinds (e.g. "EXTERNAL,CDP"); the requirement applies
      // when the selected context's kind is one of them.
      if (r.appliesTo && !r.appliesTo.split(',').map((s: string) => s.trim().toUpperCase()).includes(String(resolvedSel.kind).toUpperCase())) continue;
      if (r.when && !dotGet(installValues, r.when)) continue;
      // `unless`: a form field that, once filled, makes the requirement moot (e.g. a Polaris release picked instead of the
      // context's Polaris).
      if (r.unless && String(dotGet(installValues, r.unless) ?? '').trim() !== '') continue;
      for (const fn of (r.fields || [])) {
        const key = `${r.capability}.${fn}`;
        if (!(key in fields) && !secretsSet.includes(key)) missing.push(key);
      }
    }
    return Array.from(new Set(missing));
  }, [def, resolvedSel, installValues]);

  /**
   * The platform context selector: in step 1, where a new install with several contexts must choose one before going
   * on, and in the side panel of every step.
   */
  const renderContextCard = (inStepOne: boolean) => {
    const selectedId = (installValues as any)?.platformContextId || 'default';
    return (
      <Card style={{ marginBottom: 16 }}
        title={<span style={{ fontSize: 15 }}><ApiOutlined /> Platform context</span>}
        extra={<Button size="small" type="link" onClick={() => setCtxDetailsOpen(true)}>Details</Button>}>
        <Select
          size="large"
          style={{ width: '100%' }}
          // Empty until chosen: picking the pre-selected context again would not count as a choice otherwise.
          value={contextChosen ? selectedId : undefined}
          placeholder="Choose a platform context"
          onChange={(v) => { setContextChosen(true); setInstallValues((prev: any) => ({ ...prev, platformContextId: v })); }}
          options={[
            // First-class "no context": a standalone service wired to no backend at all.
            // Every context-dependent step (Hive/Ranger/Kerberos/OIDC wiring, Hadoop config
            // maps) is skipped — required on a standalone Ambari where no managed cluster
            // exists, and useful anywhere for a plain unwired deploy.
            { value: 'none', label: 'No platform context (standalone service)' },
            ...(contexts.length ? contexts : [{ id: 'default', name: 'Ambari-managed cluster', kind: 'MANAGED' } as PlatformContext])
              .map((c) => ({ value: c.id, label: `${c.name}${c.kind === 'MANAGED' ? ' (managed)' : ' (external)'}` })),
          ]}
          dropdownRender={(menu) => (
            <>
              {menu}
              <Divider style={{ margin: '6px 0' }} />
              <Button type="text" icon={<PlusOutlined />} style={{ width: '100%', textAlign: 'left' }}
                onMouseDown={(e) => e.preventDefault()}
                onClick={() => window.open('#/contexts', '_blank')}>
                Add / manage platform contexts
              </Button>
            </>
          )}
        />
        {inStepOne && !contextChosen && (
          <Alert style={{ marginTop: 10 }} type="info" showIcon
            message="Choose the platform context this release is wired to: its Kerberos, Ranger, Hive and single sign-on settings come from it." />
        )}
        {unmetContextReqs.length > 0 && (
          <Alert style={{ marginTop: 10 }} type="warning" showIcon
            message={<span>Context missing: <b>{unmetContextReqs.join(', ')}</b></span>} />
        )}
      </Card>
    );
  };


  // Auto-enable a toggle when the selected platform context provides its capability — e.g. the Hive
  // catalog turns ON when the context exposes Hive (resolvedFields has a `hive.*` value). Declared
  // per-field via `autoEnableWhenContext: "<capability>"`. Applied once per (context, field) so it
  // seeds a sensible default without fighting a later manual toggle by the operator.
  // A toggle the wizard switched on is switched off again when the operator picks a context that does not provide
  // its capability, see planContextAutoEnable.
  const autoEnabledRef = React.useRef<Set<string>>(new Set());
  const autoSwitchedOnRef = React.useRef<Set<string>>(new Set());
  React.useEffect(() => {
    // The definition is known several requests before the wizard's initial values are set, and those replace every
    // value: a toggle switched on in between was lost, and never switched on again since it is done once per context.
    if (!def || loading || !resolvedSel) return;
    const fields = autoEnableFields((def as any).form || []);
    if (!fields.length) return;
    const plan = planContextAutoEnable(fields, resolvedSel.resolvedFields || {}, selectedCtxId || 'default',
      { applied: autoEnabledRef.current, switchedOn: autoSwitchedOnRef.current }, seededFromReleaseRef.current);
    if (!plan.enable.length && !plan.disable.length) return;
    setInstallValues((prev: any) => {
      const next = { ...prev };
      const parent = (name: string, write: boolean) => {
        const parts = String(name).split('.');
        let o: any = next;
        for (let i = 0; i < parts.length - 1; i++) {
          if (write) o[parts[i]] = { ...(o[parts[i]] || {}) };
          o = o?.[parts[i]];
          if (o == null) break;
        }
        return { o, leaf: parts[parts.length - 1] };
      };
      for (const name of plan.enable) { const { o, leaf } = parent(name, true); o[leaf] = true; }
      for (const name of plan.disable) {
        // Only a toggle that is still on: the operator may have switched it off already.
        const read = parent(name, false);
        if (read.o?.[read.leaf] === true) { const { o, leaf } = parent(name, true); o[leaf] = false; }
      }
      return next;
    });
  }, [def, loading, resolvedSel, selectedCtxId]);

  // Auto-enable a toggle when the CLUSTER provides its capability — declared per-field via
  // `autoEnableWhenCapability: "ingress"`. Same contract as autoEnableWhenContext: applied once per
  // field so it seeds the default without fighting a later manual toggle. For ingress it also seeds
  // the class field with the detected default class, so a Kubernetes cluster with an nginx or
  // other controller gets a served Ingress, OpenShift gets a Route, and a cluster with neither is
  // left with the toggle off instead of a dead Ingress object.
  const capAutoEnabledRef = React.useRef<Set<string>>(new Set());
  React.useEffect(() => {
    // After the initial values, as for the context's toggles above.
    if (!def || loading || !caps) return;
    const provides = (cap: string) => cap === 'ingress' ? !!caps.ingress?.available : fieldCapabilityAvailable(cap, caps);
    const collect = (fields: any[], out: any[] = []): any[] => {
      for (const f of fields || []) {
        if (f && typeof f === 'object') {
          if (f.autoEnableWhenCapability && f.name) out.push(f);
          if (Array.isArray(f.fields)) collect(f.fields, out);
        }
      }
      return out;
    };
    const allFields = collect((def as any).form || []);
    const toEnable = allFields.filter((f) => provides(f.autoEnableWhenCapability) && !capAutoEnabledRef.current.has(f.name)
      && !seededFromReleaseRef.current.has(f.name));
    if (!toEnable.length) return;
    const classFields = ['ingress.ingressClassName', 'ingress.className'];
    const declared = new Set<string>();
    const walk = (fields: any[]) => { for (const f of fields || []) { if (f?.name) declared.add(f.name); if (Array.isArray(f?.fields)) walk(f.fields); } };
    walk((def as any).form || []);
    setInstallValues((prev: any) => {
      const next = { ...prev };
      const setPath = (name: string, value: any) => {
        const parts = String(name).split('.');
        let o: any = next;
        for (let i = 0; i < parts.length - 1; i++) { o[parts[i]] = { ...(o[parts[i]] || {}) }; o = o[parts[i]]; }
        o[parts[parts.length - 1]] = value;
      };
      for (const f of toEnable) {
        capAutoEnabledRef.current.add(f.name);
        setPath(f.name, true);
        if (f.autoEnableWhenCapability === 'ingress' && caps.ingress?.defaultClass) {
          for (const cf of classFields) if (declared.has(cf)) setPath(cf, caps.ingress.defaultClass);
        }
      }
      return next;
    });
  }, [def, loading, caps]);

  // Actual deploy submit. `atlasRestartAuthorized` carries the operator's choice from the
  // pre-deploy restart-confirmation modal (true = let KDPS restart Atlas to activate the OM
  // federation user; false = skip the restart, operator restarts manually). It is threaded to the
  // backend via formValues._atlasRestartAuthorized and only affects the Atlas-federation path.
  //
  // `replaceExistingTls` is set once the operator confirmed that the deploy replaces the ingress certificate Secret:
  // only then may the server overwrite a Secret it did not mint (an uploaded or brought certificate). Upgrade/Config
  // asks before it submits; an install asks when the server refuses for an existing Secret.
  // The form's own rules only show once a field is touched, and the steps do not validate the form: a field that must
  // be filled in unless another one is (JupyterHub's allowed groups, without which nobody can sign in) is checked
  // here, on what the wizard holds. True when the deploy may go ahead; otherwise each error is shown.
  // A Polaris release KDPS installed, picked for the Iceberg catalog, that the Ambari server cannot reach (it runs outside
  // the cluster and nothing publishes that Polaris): the field is refused on Chart Settings, with the reason, before any
  // operation starts. Unknown (the check failed) is not refused: the deploy step checks again.
  const pickedPolarisRaw = getAtStr(installValues, POLARIS_RELEASE_FIELD);
  const pickedPolaris = String((pickedPolarisRaw && typeof pickedPolarisRaw === 'object'
    ? (pickedPolarisRaw as any).value : pickedPolarisRaw) ?? '').trim();
  const icebergOn = getAtStr(installValues, 'icebergCatalog.enabled') === true;
  const [polarisErrors, setPolarisErrors] = useState<Record<string, string>>({});
  React.useEffect(() => {
    if (!pickedPolaris || !icebergOn) { setPolarisErrors({}); return; }
    let cancelled = false;
    getPolarisReachability(pickedPolaris, targetCluster)
      .then((r) => { if (!cancelled) setPolarisErrors(r.reachable ? {} : {
        [POLARIS_RELEASE_FIELD]: r.message || `The Ambari server cannot reach the Polaris release ${pickedPolaris}.` }); })
      .catch(() => { if (!cancelled) setPolarisErrors({}); });
    return () => { cancelled = true; };
  }, [pickedPolaris, icebergOn, targetCluster]);

  const formRulesPass = (): boolean => {
    const form = Array.isArray(def?.form) ? def.form : undefined;
    // Checks that turn a Chart Settings field red once Next was clicked there (see chartStepDefinition).
    setChartNextTried(true);
    const profileNameNow: string | undefined = (installValues as any)?.securityProfile || undefined;
    const profileNow = profileNameNow ? (securityProfiles?.profiles as any)?.[profileNameNow] : undefined;
    const fieldErrors = [...Object.values(hiveWriteErrors(def, resolvedSel as any, installValues)),
      ...Object.values(userSyncDirectoryErrors(def, installValues, profileNameNow, profileNow)),
      ...Object.values(needsOneOfErrors(form, installValues, (resolvedSel as any)?.resolvedFields)),
      ...Object.values(polarisErrors)];
    const errors = [...requiredFieldErrors(form, installValues, platform),
      ...requiredUnlessAnyErrors(form, installValues, platform), ...fieldErrors];
    errors.forEach(error => message.error(error, 10));
    return errors.length === 0;
  };

  // The deploy request, as submitted: also what the Git repository preview of a GitOps profile is computed from.
  const deployRequestBody = (finalValues: Record<string, any>, atlasRestartAuthorized: boolean, replaceExistingTls: boolean,
                             platformRestartDeclined: string[] = []) => {
      const chartRef = (installValues.chartOverride && String(installValues.chartOverride).trim()) || def.chart;
      const versionOverride = targetChartVersion();
      return {
        chart: chartRef,
        releaseName: installValues.releaseName,
        // The cluster the service is deployed to; none names the default cluster.
        kubernetesCluster: targetCluster,
        namespace: installValues.namespace,
        // In the body as well as the query: the GitOps backend writes them into the HelmRelease.
        repoId: (installValues.repoId as string) || undefined,
        version: versionOverride || undefined,
        values: finalValues, 
        // Send Step 3 data to backend
        stackConfigOverrides: configOverrides,
        // Required to trigger the Config Materialize step
        serviceKey: serviceName,
        // Pass image pull secret if defined by the service definition or form
        secretName: (def as any)?.secretName || (installValues as any)?.secretName || undefined,
        endpoints: (def as any)?.endpoints || undefined,
        // An upgrade is the install path with different inputs: every def-seeded block is sent
        // every time and the backend steps converge (PVCs, dependencies, Ranger, ConfigMaps are
        // all ensure-or-skip). Stripping them on upgrade meant a feature turned on in
        // Upgrade/Config never got the mounts, dependencies or values it needed.
        mounts: (installValues as any)?.mounts || (def as any)?.mounts || null,
        dependencies: (def as any)?.dependencies || null,
        // Context-dependent blocks are omitted only when the deploy is wired to NO platform
        // context (standalone service, 'none'): there is no backend to source Ranger or the
        // hadoop-conf site XML from. For a MANAGED context the backend materializes
        // requiredConfigMaps from the LOCAL cluster; for an EXTERNAL/CDP/REMOTE context it
        // sources them FROM the context (CDP → Cloudera Manager clientConfig, REMOTE → remote
        // Ambari, manual → pasted XML) per AMBARI-558 — so requiredConfigMaps MUST be sent for
        // every real context, not just MANAGED. Gating it to MANAGED-only left external deploys
        // with no trino-hadoop-conf ConfigMap while Trino still referenced /etc/hadoop/conf/*.xml,
        // failing with "file does not exist". Mirror the Ranger gate (context-agnostic).
        // Not gated on isUpgrade: an upgrade is how Ranger gets turned on for a release
        // installed without it, and dropping the block meant the policy repository was never
        // planned, so the chart rendered without ranger.serviceName. Re-running is supported
        // — the same path backs the Reapply Ranger repository action.
        ranger: selectedCtxId === 'none' ? null : ((def as any)?.ranger || null),
        // Same reasoning, and the other half of it: Trino's Ranger plugin reads
        // /etc/hadoop/conf/*.xml, which only exists if trino-hadoop-conf is materialised. Send
        // the Ranger block without this and the coordinator crashes on "file does not exist".
        requiredConfigMaps: selectedCtxId === 'none'
          ? null : ((def as any)?.requiredConfigMaps || null),
        dynamicValues: (def as any)?.dynamicValues || null,
        tls: buildTlsPayload((def as any)?.tls, installValues),
        kerberos: (installValues as any)?.kerberos || undefined,
        // The ingress certificate (see buildIngressTlsPayload): nothing for "Keep current certificate",
        // so the deployed ingress.tls stays as it is.
        ...buildIngressTlsPayload(installValues,
          sharedCertificateHosts((def as any)?.extraIngressHosts, installValues).map((h) => h.host)),
        ...(replaceExistingTls ? { replaceExistingTls: true } : {}),
        // Only send securityProfile if user explicitly picked one.
        securityProfile: (installValues as any)?.securityProfile || undefined,
        // Managed truststores selected to trust in this release (defaults are always merged
        // server-side), as <namespace>/<name> of the Truststores tab listing, so the server reads
        // the one picked. Always sent, empty included: the backend records the choice and reuses it
        // when the release is redeployed without one. A deploy stops when one cannot be read.
        truststoreRefs: Array.isArray((installValues as any)?.truststoreRefs)
          ? normalizeTruststoreRefs((installValues as any).truststoreRefs, managedTruststores) : [],
        // The server's mode and Git options for the mode chosen; a working branch left in the form names nothing for a
        // direct commit, which the server refuses.
        deploymentMode: submittedDeployment((installValues as any)?.deploymentMode, (installValues as any)?.git).deploymentMode,
        git: gitOptionsToSubmit(submittedDeployment((installValues as any)?.deploymentMode, (installValues as any)?.git).git) || undefined,
        // Snapshot of raw form state (envelope keys stripped) so backend can read
        // excludeFromValues form fields when rendering OIDC redirectUriTemplate etc.
        // Without this, JupyterHub's "{{jupyterHost}}" renders empty server-side and
        // Keycloak rejects the client registration with HTTP 400 invalid_input.
        formValues: withPlatformGrantGroupFields(def,
          deployFormValues(installValues, atlasRestartAuthorized, platformRestartDeclined)),
      };
  };

  // A GitOps deploy with a file profile: the repository can be previewed, and the files the profile creates once
  // edited before they are committed (git.fileEdits).
  const gitProfile: string | undefined = (installValues as any)?.git?.profile || undefined;
  const previewsGit = (installValues as any)?.deploymentMode === GITOPS_LAYOUT && !!gitProfile;
  const fileEdits: Record<string, string> = (installValues as any)?.git?.fileEdits || {};
  const setFileEdit = (path: string, content: string | null) => setInstallValues((prev: any) => {
    const edits = { ...(prev?.git?.fileEdits || {}) };
    if (content === null) delete edits[path]; else edits[path] = content;
    return { ...prev, git: { ...(prev?.git || {}), fileEdits: Object.keys(edits).length ? edits : undefined } };
  });
  const runGitPreview = async () => {
    setGitPreviewLoading(true);
    try {
      setGitPreview(await previewGitOpsProfile(deployRequestBody(buildFinalValues(), true, false)));
      setGitPreviewOpen(true);
    } catch (e: any) {
      message.error(serverMessage(e, 'The Git repository preview failed.'), 10);
    } finally {
      setGitPreviewLoading(false);
    }
  };

  const doDeploy = async (atlasRestartAuthorized: boolean = true, replaceExistingTls: boolean = false) => {
      if (!formRulesPass()) return;
      const validationError = validateTlsPayload();
      if (validationError) {
        message.error(validationError);
        return;
      }
      setSubmitting(true);
      try {
          const finalValues = buildFinalValues();
          // Checked on what is about to be sent, YAML editor included: a request above its limit is refused by
          // Kubernetes, and a Java heap too close to the memory limit gets the pods killed once they are busy.
          const resourceErrors = resourceCheckErrors(def?.form, finalValues, targetChartVersion());
          if (resourceErrors.length) {
            resourceErrors.forEach(error => message.error(error, 10));
            return;
          }
          const params = new URLSearchParams();
          if (installValues.repoId) params.set('repoId', installValues.repoId as string);
          const versionOverride = targetChartVersion();
          if (versionOverride) params.set('version', versionOverride);

          // A service whose definition gives its release rights on the platform (platformGrants): KDPS works out what
          // the deploy changes, and when cluster services would be left with outdated settings, asks which it
          // restarts. Nothing changes: no question.
          let platformRestartDeclined: string[] = [];
          if ((def as any)?.platformGrants) {
            const preview = await previewPlatformGrants(deployRequestBody(finalValues, atlasRestartAuthorized, replaceExistingTls));
            if (preview?.refusal) { showRefusal('Deploy not started', preview.refusal, 'The deploy was refused.'); return; }
            (preview?.notices || []).forEach((n) => message.warning(n, 12));
            const declined = await askOutdatedServiceRestarts(preview?.services);
            if (declined === null) return;
            platformRestartDeclined = declined;
          }

          // An upgrade on a protected cluster asks the operator the cluster's name.
          const accepted = await confirmingProtectedCluster((confirm) => {
            if (confirm) params.set('confirmCluster', confirm);
            return submitHelmDeploy(deployRequestBody(finalValues, atlasRestartAuthorized, replaceExistingTls,
              platformRestartDeclined), params);
          });
          if (accepted === CANCELLED) return;
      // A GitOps deploy says where its change goes in Git; the operations window then shows the commit and pull request.
      message.success(deploySubmittedMessage('Deployment', accepted), accepted?.mode === 'FLUX_GITOPS' ? 8 : undefined);
      setLastCommandId(accepted.id);
      setShowOpsModal(true);
  } catch(e: any) {
      // The ingress certificate would replace an existing Secret KDPS did not issue: on a first install, mostly the
      // one an earlier install of the release left behind. Say which, and deploy again once the operator confirms.
      const existingSecret = replaceExistingTls ? null : unconfirmedTlsReplacement(e);
      if (existingSecret) {
        Modal.confirm({
          title: `Replace the existing Secret ${existingSecret.secretName}?`,
          icon: <SafetyCertificateOutlined />,
          content: (
            <div>
              {describeExistingSecretReplacement(existingSecret, installValues).map((line, i) => (
                <p key={i} style={{ marginBottom: 8 }}>{line}</p>
              ))}
            </div>
          ),
          okText: 'Replace the certificate',
          okButtonProps: { danger: true },
          cancelText: 'Cancel',
          onOk: () => { void doDeploy(atlasRestartAuthorized, true); },
        });
        return;
      }
      // A refusal names what to change and on which step: it stays on screen until the operator closes it.
      showRefusal('Deploy not started', e, 'The deploy could not be submitted.');
      } finally {
          setSubmitting(false);
      }
  };

  // ② Pre-deploy restart confirmation. A federation deploy provisions the OM user in Atlas and must
  // restart ATLAS_SERVER for Atlas to load it (file/basic auth is read at startup). We warn the
  // operator and let them authorize the restart or skip it (deploy continues; they restart later).
  // Non-federation deploys and upgrades are unaffected — they deploy immediately, default authorized.
  const [atlasRestartModalOpen, setAtlasRestartModalOpen] = React.useState(false);
  const atlasFederationOn = !!((installValues as any)?.atlasFederation?.enabled);
  // On an Atlas that signs users in against LDAP, with a service account Secret, Atlas is not changed: no restart.
  const atlasFederationRestarts = atlasFederationOn
    && federationWritesAtlasUserStore(installValues as any, resolvedSel);
  // Turning Atlas file authentication on is confirmed on its own, on installs and upgrades alike.
  const atlasFileAuthMayTurnOn = federationMayTurnOnFileAuth(installValues as any, resolvedSel);
  // Federation is switched on by default on a context with Atlas, but a Kerberos-only Atlas, or an LDAP Atlas without
  // a service account Secret, refuses it unless the operator allows file authentication: say so before the deploy.
  const atlasFederationRefusal = useMemo(
    () => federationRefusalNotice(installValues as any, resolvedSel),
    [installValues, resolvedSel]);
  // An LDAP service account on Atlas's simple authorizer is left for the operator to grant: say so before the deploy.
  const atlasFederationManualGrant = useMemo(
    () => federationManualGrantNotice(installValues as any, resolvedSel),
    [installValues, resolvedSel]);

  // A service whose Ingress publishes it without sign-in (no security profile with an authentication mode): shown on
  // the Chart Settings step, and the deploy goes ahead only once the operator confirmed it.
  const exposure = useMemo(
    () => unauthenticatedExposure(def, installValues, securityProfiles.profiles, resolvedSel),
    [def, installValues, securityProfiles, resolvedSel]);
  const handleDeploy = () => {
      // Before any confirmation: the operator should not confirm a deploy that is then refused.
      if (!formRulesPass()) return;
      if (atlasFederationRefusal) {
        Modal.confirm({
          title: atlasFederationRefusal.title,
          icon: <WarningOutlined />,
          width: 560,
          content: (
            <div>
              {atlasFederationRefusal.lines.map((line, i) => (
                <p key={i} style={{ marginBottom: 8 }}>{line}</p>
              ))}
            </div>
          ),
          okText: 'Turn off Atlas federation',
          cancelText: 'Back',
          onOk: () => {
            setInstallValues((prev: any) => ({ ...prev, atlasFederation: { ...(prev?.atlasFederation || {}), enabled: false } }));
            message.info('Atlas federation is turned off. Click Deploy again to continue.');
          },
        });
        return;
      }
      if (!exposure) { proceedDeploy(); return; }
      const validationError = validateTlsPayload();
      if (validationError) { message.error(validationError); return; }
      Modal.confirm({
        title: exposure.title,
        icon: <WarningOutlined />,
        width: 560,
        content: (
          <div>
            {exposure.lines.map((line, i) => (
              <p key={i} style={{ marginBottom: 8 }}>{line}</p>
            ))}
          </div>
        ),
        okText: 'Deploy without sign-in',
        okButtonProps: { danger: true },
        cancelText: 'Cancel',
        onOk: () => { proceedDeploy(); },
      });
  };
  const proceedDeploy = (fileAuthConfirmed = false) => {
      if (atlasFileAuthMayTurnOn && !fileAuthConfirmed) {
        Modal.confirm({
          title: 'Turn on Atlas file authentication?',
          icon: <WarningOutlined />,
          width: 560,
          content: (
            <div>
              <p style={{ marginBottom: 8 }}>
                You allowed KDPS to turn on Atlas file authentication if it is off, so that OpenMetadata can sign in to
                Atlas with a dedicated non-administrator user.
              </p>
              <p style={{ marginBottom: 8 }}>
                With file authentication on, the Atlas scripts also add a local administrator account to Atlas: a
                password-based way in next to Kerberos or LDAP. Review that account once the deployment is done.
              </p>
              <p style={{ marginBottom: 0 }}>
                To keep Atlas as it is, cancel and untick "Allow Atlas file authentication".
              </p>
            </div>
          ),
          okText: 'Turn on file authentication',
          okButtonProps: { danger: true },
          cancelText: 'Cancel',
          onOk: () => { proceedDeploy(true); },
        });
        return;
      }
      if (atlasFederationRestarts && !isUpgrade) { setAtlasRestartModalOpen(true); return; }
      // An upgrade that replaces the release's ingress certificate says which Secret goes, and goes ahead only once
      // the operator confirmed it.
      const tlsChange = upgradesIngressTls ? ingressTlsChange(installValues, currentIngressTls) : null;
      if (tlsChange) {
        const validationError = validateTlsPayload();
        if (validationError) { message.error(validationError); return; }
        if (tlsChange.refusal) { message.error(tlsChange.refusal, 10); return; }
        Modal.confirm({
          title: `Replace the ingress certificate of ${installValues.releaseName}?`,
          icon: <SafetyCertificateOutlined />,
          content: (
            <div>
              {describeIngressTlsChange(tlsChange, installValues, currentIngressTls).map((line, i) => (
                <p key={i} style={{ marginBottom: 8 }}>{line}</p>
              ))}
            </div>
          ),
          okText: 'Replace the certificate',
          okButtonProps: { danger: true },
          cancelText: 'Cancel',
          onOk: () => { void doDeploy(true, true); },
        });
        return;
      }
      void doDeploy(true);
  };

  // Upgrade/Config: which ingress certificate the release keeps, or what the chosen TLS mode replaces.
  const ingressTlsInfo = ingressTlsNotice(installValues, currentIngressTls, upgradesIngressTls);
  const ingressTlsAlert = ingressTlsInfo ? (
    <Alert style={{ marginBottom: 12 }} type={ingressTlsInfo.type} showIcon icon={<SafetyCertificateOutlined />}
      message={ingressTlsInfo.title}
      description={ingressTlsInfo.lines.map((line, i) => <div key={i}>{line}</div>)} />
  ) : null;
  const atlasFederationRefusalAlert = atlasFederationRefusal ? (
    <Alert style={{ marginBottom: 12 }} type="warning" showIcon icon={<WarningOutlined />}
      message={atlasFederationRefusal.title}
      description={atlasFederationRefusal.lines.map((line, i) => <div key={i}>{line}</div>)} />
  ) : null;
  const atlasFederationManualGrantAlert = atlasFederationManualGrant ? (
    <Alert style={{ marginBottom: 12 }} type="warning" showIcon icon={<WarningOutlined />}
      message={atlasFederationManualGrant.title}
      description={atlasFederationManualGrant.lines.map((line, i) => <div key={i}>{line}</div>)} />
  ) : null;
  const exposureAlert = exposure ? (
    <Alert style={{ marginBottom: 12 }} type="warning" showIcon icon={<WarningOutlined />}
      message={exposure.title}
      description={exposure.lines.map((line, i) => <div key={i}>{line}</div>)} />
  ) : null;

  /** Index of the 'Chart Settings' step in `steps`. */
  const CHART_SETTINGS_STEP = 2;
  // The Chart Settings form: the sizing fields are in their own card, and an option KDPS would act on with the
  // context's stored Ranger administrator is greyed, with the reason, for a user without the configuration right.
  // An option whose platform change cannot be made on this context (applicableWhen) is greyed too, with the reason;
  // once Next was clicked on the step, a field its checks refuse is red with the reason.
  const typedPolarisUri = getAtStr(installValues, 'icebergCatalog.restUri');
  const hiveErrors = hiveWriteErrors(def, resolvedSel as any, installValues);
  const chartErrors = { ...hiveErrors, ...polarisErrors,
    ...needsOneOfErrors(Array.isArray(def?.form) ? def.form : undefined, installValues, (resolvedSel as any)?.resolvedFields),
    ...userSyncDirectoryErrors(def, installValues, (installValues as any)?.securityProfile || undefined,
      (installValues as any)?.securityProfile ? (securityProfiles?.profiles as any)?.[(installValues as any).securityProfile] : undefined) };
  const hiveErrorKey = JSON.stringify(chartNextTried ? chartErrors : {});
  // Said under the box as soon as it is ticked: no warehouse location named, so no location right will be given.
  const hiveWarnings = hiveWriteWarnings(def, resolvedSel as any, installValues);
  const hiveWarningKey = JSON.stringify(hiveWarnings);
  // The security profile chosen on the first step: one giving Trino a directory for groups keeps internal HTTPS ticked
  // and greyed (lockedOnWhen), with the reason.
  const chosenProfileName: string | undefined = (installValues as any)?.securityProfile || undefined;
  const chosenProfile = chosenProfileName ? (securityProfiles?.profiles as any)?.[chosenProfileName] : undefined;
  const chartStepDefinition = React.useMemo(() => {
    if (!def) return def;
    // The volume groups are at the Storage step, the sizes' fields in the Sizing card: neither is repeated here.
    const chartForm = formWithoutStorageStep((def as any)?.form);
    const base: any = { ...def, form: sizingOf(def) ? formWithout(chartForm, sizingOf(def)!.fields) : chartForm };
    const locked = withFieldWarnings(withFieldErrors(withLockedOnLocks(withApplicabilityLocks(
      withConfigurationRightLocks(base?.form, {
        canConfigure: !!permissions?.canConfigure, rangerAdminStored: !!resolvedSel?.rangerAdminStored }),
      resolvedSel as any, installValues), chosenProfileName, chosenProfile), chartNextTried ? chartErrors : {}),
      hiveWarnings);
    return locked === base?.form ? base : { ...base, form: locked };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [def, permissions, resolvedSel, typedPolarisUri, hiveErrorKey, hiveWarningKey, chosenProfileName, chosenProfile]);
  // Such an option is ticked, whatever it was: the deploy would otherwise leave a coordinator that does not start.
  React.useEffect(() => {
    if (!def) return;
    const unticked = lockedOnFields((def as any)?.form, chosenProfileName, chosenProfile)
      .filter((name) => getAtStr(installValues, name) !== true);
    if (unticked.length === 0) return;
    setInstallValues((prev: any) => {
      const next = JSON.parse(JSON.stringify(prev ?? {}));
      unticked.forEach((name) => setAtStr(next, name, true));
      return next;
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [def, chosenProfileName, chosenProfile, installValues]);
  // A greyed option of that kind left ticked (ticked before the context or the URI changed) is unticked: it would
  // change nothing, and the server would record it unticked anyway.
  React.useEffect(() => {
    if (!def) return;
    const ticked = inapplicableOptions((def as any)?.form, resolvedSel as any, installValues)
      .filter((name) => getAtStr(installValues, name) === true);
    if (ticked.length === 0) return;
    setInstallValues((prev: any) => {
      const next = JSON.parse(JSON.stringify(prev ?? {}));
      ticked.forEach((name) => setAtStr(next, name, false));
      return next;
    });
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [def, resolvedSel, typedPolarisUri, installValues]);

  const steps = React.useMemo(() => {
    if (!def) return [];
    return [
      { title: isUpgrade ? 'Upgrade – General' : 'General Info', content: (
        <>
          {renderContextCard(true)}
          <InstallStep definition={def} data={installValues} onChange={setInstallValues} mode="general" repos={repos} securityProfiles={securityProfiles.profiles} upgrade={!!isUpgrade} deployedMode={upgradeState?.deploymentMode} kubernetesClusters={kubernetesClusters} />
        </>
      ) },
      { title: 'Storage', content: <InstallStep definition={def} data={installValues} onChange={setInstallValues} mode="storage" repos={repos} securityProfiles={securityProfiles.profiles} /> },
      { title: 'Chart Settings', content: (
        <>
          {exposureAlert}
          {atlasFederationRefusalAlert}
          {atlasFederationManualGrantAlert}
          {ingressTlsAlert}
          {/* A service with sizes: they and the fields they fill are in the Sizing card, the rest stays in the form. */}
          {sizingOf(def) && (
            <SizingCard definition={def} sizing={sizingOf(def)!} data={installValues} onChange={setInstallValues} upgrade={!!isUpgrade} />
          )}
          <InstallStep
            definition={chartStepDefinition}
            data={installValues} onChange={setInstallValues} mode="chart" repos={repos} securityProfiles={securityProfiles.profiles} resolvedContext={resolvedSel as any} upgrade={!!isUpgrade} />
        </>
      ) },
      { title: 'Configuration', content: <ConfigurationStep configs={configs} overrides={configOverrides} onChange={setConfigOverrides} passwordValidity={passwordValidity} onPasswordValidityChange={setPasswordValidity} /> },
      { title: 'Review', content: <ReviewStep def={def} install={installValues} repoLabel={repos.find(r => r.id === installValues.repoId)?.name || installValues.repoId} contextLabel={resolvedSel ? `${resolvedSel.name}${resolvedSel.kind === 'MANAGED' ? ' (managed)' : ' (external)'}` : undefined} /> },
    ];
  }, [def, chartStepDefinition, installValues, repos, configs, configOverrides, isUpgrade, currentIngressTls, exposure, atlasFederationRefusal, atlasFederationManualGrant, contexts, contextChosen, unmetContextReqs]);

  // Disable Next if any password field reports invalid (empty, unconfirmed, or
  // mismatched). PropertyRenderer pushes the boolean validity here via its
  // onPasswordValidityChange callback whenever its local confirm state's validity
  // flips. We default *required* passwords with no entry yet to invalid; optional
  // fields default to valid until reported otherwise.
  const hasInvalidPasswords = React.useMemo(() => {
    for (const cfg of configs) {
      for (const prop of (cfg.properties || [])) {
        if (prop.type !== 'password') continue;
        const key = `${cfg.name}/${prop.name}`;
        if (key in passwordValidity) {
          if (!passwordValidity[key]) return true;
        } else if (prop.required) {
          // Field never touched but required → block by default.
          return true;
        }
      }
    }
    return false;
  }, [configs, passwordValidity]);

  return (
    <TargetClusterContext.Provider value={targetCluster}>
    <Layout style={{ padding: '24px', background: 'var(--panel)', maxHeight: 'calc(100vh - 120px)', overflowY: 'auto', position: 'relative' }}>
      {(loading || !def) && (
        <>
          <div style={{ position: 'absolute', top: 0, left: 0, right: 0, zIndex: 10 }}>
            <Progress percent={60} status="active" showInfo={false} strokeColor="#1677ff" />
          </div>
          <div style={{ position: 'absolute', inset: 0, background: 'rgba(255,255,255,0.65)', zIndex: 9, display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
            <Spin size="large" />
          </div>
        </>
      )}
      <Row gutter={16}>
        <Col span={16}>
          {(loading || !def) ? (
            <div style={{textAlign:'center', marginTop: 100}}><Spin size="large"/></div>
          ) : (
          <>
          <Card bordered style={{ marginBottom: 12, padding: '8px 12px' }} bodyStyle={{ padding: 0 }}>
            <Steps
              size="small"
              current={current}
              onChange={(v) => setCurrent(v)}
              items={steps.map(s => ({ title: s.title }))}
            />
          </Card>
          <div ref={stepArea} style={{ minHeight: 440, border: `1px solid ${token.colorBorderSecondary}`, padding: 16, borderRadius: 8, marginBottom: 76 }}>
            {steps[current].content}
          </div>
          {/* Inline nav buttons removed: navigation lives in the single sticky
              action bar below (see the fixed wizard-action-bar). Keeping both
              produced duplicate Previous/Next/Deploy and the inline set scrolled
              under the Ambari footer. The marginBottom above reserves space so
              the bar never covers the last form field. */}
          </>
          )}
        </Col>

        <Col span={8}>
          {/* The platform context is a GLOBAL KDPS concept: every service is deployed wired to one,
              and the engine resolves that context's capabilities (Atlas, Ranger, Hive, Kerberos,
              OIDC, …) into whichever fields the service's service.json declares as context-resolved.
              So the selector is shown for ALL services, not just those declaring atlasFederation. */}
          {renderContextCard(false)}

          {/* Trusted truststores: operator-created truststores (Truststores tab) to trust in this
              release. Defaults are always merged server-side, so this only adds extras. */}
          <Card style={{ marginBottom: 16 }}
            title={<span style={{ fontSize: 15 }}><DatabaseOutlined /> Trusted truststores</span>}>
            <Select
              mode="multiple"
              allowClear
              style={{ width: '100%' }}
              placeholder="Select truststore(s) to trust in this release"
              value={normalizeTruststoreRefs((installValues as any)?.truststoreRefs, managedTruststores)}
              onChange={(v) => setInstallValues((prev: any) => ({ ...prev, truststoreRefs: v }))}
              options={(() => {
                // Shared truststores, then those of the release's own project: the server refuses any other.
                const selectable = selectableTruststores(managedTruststores, (installValues as any)?.namespace);
                const option = (t: TruststoreSummary) => ({
                  value: truststoreRef(t),
                  label: `${t.name} (${t.namespace})${t.isDefault ? ' (default)' : ''} · ${t.caCount} CA${t.caCount === 1 ? '' : 's'}`,
                });
                const shared = selectable.filter(isSharedTruststore).map(option);
                const project = selectable.filter((t) => !isSharedTruststore(t)).map(option);
                return [
                  ...(shared.length ? [{ label: 'Shared', options: shared }] : []),
                  ...(project.length ? [{ label: `Project ${(installValues as any)?.namespace}`, options: project }] : []),
                ];
              })()}
              notFoundContent={<span style={{ fontSize: 12 }}>No truststore for this project — create one in the Truststores tab</span>}
              dropdownRender={(menu) => (
                <>
                  {menu}
                  <Divider style={{ margin: '6px 0' }} />
                  <Button type="text" icon={<PlusOutlined />} style={{ width: '100%', textAlign: 'left' }}
                    onMouseDown={(e) => e.preventDefault()}
                    onClick={() => window.open('#/truststores', '_blank')}>
                    Add / manage truststores
                  </Button>
                </>
              )}
            />
            <Typography.Text type="secondary" style={{ fontSize: 12, display: 'block', marginTop: 8 }}>
              Default truststores (the shared ones, and those of this release's project) are trusted automatically;
              selections here add to them.
            </Typography.Text>
          </Card>

          {/* Certificate subject for cert-manager mode — only when a strict CA requires a DN
              (e.g. "CN/OU is mandatory"). Optional; blank ⇒ cert-manager defaults CN to the host. */}
          {((installValues as any)?.ingress?.tlsMode === 'signedByClusterIssuer') && (
            <Card style={{ marginBottom: 16 }}
              title={<span style={{ fontSize: 15 }}><SafetyCertificateOutlined /> Certificate subject</span>}>
              <Typography.Paragraph type="secondary" style={{ marginTop: 0, fontSize: 12 }}>
                Only needed if your CA enforces a subject DN (e.g. "CN/OU is mandatory"). Leave blank otherwise.
              </Typography.Paragraph>
              {(() => {
                const cm = (installValues as any)?.ingress?.certManager || {};
                const setCM = (k: string, v: string) => setInstallValues((prev: any) => ({
                  ...prev,
                  ingress: { ...(prev.ingress || {}), certManager: { ...((prev.ingress || {}).certManager || {}), [k]: v } },
                }));
                return (
                  <Space direction="vertical" style={{ width: '100%' }} size={8}>
                    <Input placeholder="Common Name (default: host)" value={cm.commonName || ''}
                      onChange={(e) => setCM('commonName', e.target.value)} />
                    <Input placeholder="Organization (O) — comma-separated for multiple" value={cm.organization || ''}
                      onChange={(e) => setCM('organization', e.target.value)} />
                    <Input placeholder="Organizational Unit (OU) — comma-separated, e.g. dept, team" value={cm.organizationalUnit || ''}
                      onChange={(e) => setCM('organizationalUnit', e.target.value)} />
                    <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                      CN/O/OU are standard and need no cluster-admin changes. If your CA wants an extra
                      element like "Team", add it as a second OU (comma-separated).
                    </Typography.Text>
                    <Input.TextArea rows={2} value={cm.literalSubject || ''}
                      placeholder="Advanced (rarely needed): literal subject, e.g. CN=host,OU=x,O=y,2.5.4.72=team"
                      onChange={(e) => setCM('literalSubject', e.target.value)} />
                    <Typography.Text type="secondary" style={{ fontSize: 11 }}>
                      literalSubject overrides CN/O/OU and is only for custom DN OIDs — it requires the
                      cert-manager LiteralCertificateSubject feature gate (cluster-admin).
                    </Typography.Text>
                  </Space>
                );
              })()}
            </Card>
          )}

          {/* #6: context details on demand (replaces the inline undertitle) */}
          <Modal title={<span><ApiOutlined /> Platform context details</span>}
            open={ctxDetailsOpen} onCancel={() => setCtxDetailsOpen(false)}
            footer={<Button onClick={() => setCtxDetailsOpen(false)}>Close</Button>} width={560}>
            {resolvedSel ? (
              <Descriptions column={1} size="small" bordered>
                <Descriptions.Item label="Context">
                  {resolvedSel.name} {resolvedSel.kind === 'MANAGED' ? <Tag color="blue">Managed</Tag> : <Tag color="purple">External</Tag>}
                </Descriptions.Item>
                <Descriptions.Item label="Atlas">
                  {resolvedSel.atlasUrl
                    ? <span>{resolvedSel.atlasUrl}<br/><Text type="secondary" style={{ fontSize: 12 }}>auth: {resolvedSel.atlasAuthMode} · authz: {resolvedSel.atlasAclMode}</Text></span>
                    : <Text type="secondary">not present</Text>}
                </Descriptions.Item>
                <Descriptions.Item label="Ranger">
                  {resolvedSel.kind === 'MANAGED'
                    ? <Text type="secondary">managed by Ambari (policies applied server-side)</Text>
                    : (resolvedSel.rangerUrl || <Text type="secondary">—</Text>)}
                </Descriptions.Item>
                <Descriptions.Item label="Kerberos">
                  {resolvedSel.kerberosRealm ? <Tag color="geekblue">{resolvedSel.kerberosRealm}</Tag> : <Text type="secondary">none</Text>}
                </Descriptions.Item>
                {/* Generic view of every capability.field the KDPS engine resolved for this
                    context — so services beyond Atlas (Hive, Trino, OIDC, …) are visible too. */}
                {resolvedSel.resolvedFields && Object.keys(resolvedSel.resolvedFields).length > 0 && (
                  <Descriptions.Item label="Resolved fields">
                    <div style={{ display: 'flex', flexDirection: 'column', gap: 2 }}>
                      {Object.entries(resolvedSel.resolvedFields).map(([k, v]) => (
                        <Text key={k} style={{ fontSize: 12 }}>
                          <Text code style={{ fontSize: 11 }}>{k}</Text> {String(v)}
                        </Text>
                      ))}
                    </div>
                  </Descriptions.Item>
                )}
              </Descriptions>
            ) : <Text type="secondary">Resolving…</Text>}
          </Modal>
          <Card
            title={<span>values.yaml preview</span>}
            extra={<Button size="small" onClick={() => setPreviewModalOpen(true)}>Open large view</Button>}
          >
            <div style={{ marginBottom: 8, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
              <Segmented
                value={view}
                onChange={(v) => setView(v as 'preview' | 'editor')}
                options={[{ label: 'Preview', value: 'preview' }, { label: 'Editor', value: 'editor' }]}
              />
              <Space>
                <Text type="secondary">Editable</Text>
                <Switch checked={editMode} onChange={(v) => { setEditMode(v); if (!v) { setParseError(null); isDirtyRef.current = false; } }} />
              </Space>
            </div>
            {view === 'preview' && (
              <Editor
                height="420px"
                language="yaml"
                value={previewYaml}
                options={{ readOnly: true, minimap: { enabled: false }, lineNumbers: 'on', scrollBeyondLastLine: false }}
              />
            )}
            {view === 'editor' && (
              <>
                <Editor
                  height="420px"
                  language="yaml"
                  value={editorYaml || previewYaml}
                  onChange={onEditorChange}
                  options={{ readOnly: !editMode, minimap: { enabled: false }, lineNumbers: 'on', scrollBeyondLastLine: false, wordWrap: 'on' }}
                />
                {parseError && (
                  <Alert style={{ marginTop: 8 }} type="error" showIcon message="YAML error" description={<pre style={{ margin: 0 }}>{parseError}</pre>} />
                )}
              </>
            )}
          </Card>
        </Col>
      </Row>
    </Layout>
    {/* Single sticky action bar. bottom is lifted above Ambari's ~56px host
        footer overlay so the primary actions are never swallowed by it and the
        operator no longer has to scroll the page to reach Next/Deploy. The
        pill background + shadow make it read as a real action bar rather than
        buttons floating over content. */}
    <div
      style={{
        position: 'fixed', right: 24, bottom: 72, zIndex: 1000,
        display: 'flex', alignItems: 'center', gap: 10,
        background: 'var(--panel)', padding: '10px 14px', borderRadius: 10,
        border: '1px solid var(--line)', boxShadow: '0 6px 20px rgba(0,0,0,0.18)',
      }}
    >
      <Text type="secondary" style={{ fontSize: 12, marginRight: 2 }}>
        Step {current + 1} of {steps.length}
      </Text>
      {current > 0 && <Button onClick={() => setCurrent(current - 1)} disabled={submitting}>Previous</Button>}
      {current < steps.length - 1 &&
       <Button type="primary" onClick={() => {
         // The Chart Settings step holds the service's own form: its required fields are checked on leaving it.
         if (current === CHART_SETTINGS_STEP && !formRulesPass()) {
           focusFirstFieldInError(stepArea.current);
           return;
         }
         setCurrent(current + 1);
       }} disabled={(current === 3 && hasInvalidPasswords) || (current === 0 && (!contextChosen || !repoChosen))}
          title={current === 0 && !repoChosen ? 'Choose the repository the chart is deployed from' : undefined}>Next</Button>}
      {current === steps.length - 1 && previewsGit &&
       <Button onClick={runGitPreview} loading={gitPreviewLoading} disabled={submitting}>
         Preview Git repository{Object.keys(fileEdits).length ? ` (${Object.keys(fileEdits).length} edited)` : ''}
       </Button>}
      {current === steps.length - 1 &&
       <Button
         type="primary"
         style={{ backgroundColor: '#52c41a', borderColor: '#52c41a' }}
         onClick={handleDeploy}
         loading={submitting}
       >
         Deploy
       </Button>}
    </div>
    <Modal
      open={gitPreviewOpen}
      onCancel={() => setGitPreviewOpen(false)}
      width="90%"
      title={`Git repository after the deploy (profile ${gitProfile || ''})`}
      footer={[
        <Button key="refresh" onClick={runGitPreview} loading={gitPreviewLoading}>Refresh</Button>,
        <Button key="close" type="primary" onClick={() => setGitPreviewOpen(false)}>Close</Button>,
      ]}
    >
      <Typography.Paragraph type="secondary">
        Nothing has been written yet. Edits to files the profile creates once are committed with the deploy, and KDPS
        never rewrites those files afterwards.
      </Typography.Paragraph>
      {gitPreview && <RepositoryPreview preview={gitPreview} edits={fileEdits} onEdit={setFileEdit} />}
    </Modal>
    <Modal
      open={previewModalOpen}
      onCancel={() => setPreviewModalOpen(false)}
      footer={null}
      width="90%"
      bodyStyle={{ height: '80vh' }}
      title="values.yaml preview (full view)"
      destroyOnClose={false}
    >
      <div style={{ marginBottom: 12, display: 'flex', justifyContent: 'space-between', alignItems: 'center' }}>
        <Segmented
          value={view}
          onChange={(v) => setView(v as 'preview' | 'editor')}
          options={[{ label: 'Preview', value: 'preview' }, { label: 'Editor', value: 'editor' }]}
        />
        <Space>
          <Text type="secondary">Editable</Text>
          <Switch checked={editMode} onChange={(v) => { setEditMode(v); if (!v) { setParseError(null); isDirtyRef.current = false; } }} />
        </Space>
      </div>
      {view === 'preview' && (
        <Editor
          height="68vh"
          language="yaml"
          value={previewYaml}
          options={{ readOnly: true, minimap: { enabled: false }, lineNumbers: 'on', scrollBeyondLastLine: false }}
        />
      )}
      {view === 'editor' && (
        <>
          <Editor
            height="68vh"
            language="yaml"
            value={editorYaml || previewYaml}
            onChange={onEditorChange}
            options={{ readOnly: !editMode, minimap: { enabled: false }, lineNumbers: 'on', scrollBeyondLastLine: false, wordWrap: 'on' }}
          />
          {parseError && (
            <Alert style={{ marginTop: 8 }} type="error" showIcon message="YAML error" description={<pre style={{ margin: 0 }}>{parseError}</pre>} />
          )}
        </>
      )}
    </Modal>
    <BackgroundOperationsModal
      open={showOpsModal}
      onClose={() => setShowOpsModal(false)}
      watchCommandId={lastCommandId}
      onAutoClose={() => {
        setShowOpsModal(false);
        refreshCluster();
        navigate('/helm');
      }}
    />
    <Modal
      open={atlasRestartModalOpen}
      title={<span><WarningOutlined style={{ color: '#faad14' }} /> Apache Atlas restart required</span>}
      onCancel={() => setAtlasRestartModalOpen(false)}
      footer={[
        <Button key="cancel" onClick={() => setAtlasRestartModalOpen(false)}>Cancel</Button>,
        <Button key="skip" onClick={() => { setAtlasRestartModalOpen(false); void doDeploy(false); }}>
          Deploy, skip restart
        </Button>,
        <Button key="go" type="primary" onClick={() => { setAtlasRestartModalOpen(false); void doDeploy(true); }}>
          Authorize restart &amp; deploy
        </Button>,
      ]}
    >
      <Typography.Paragraph>
        This deployment enables <strong>OpenMetadata → Apache Atlas federation</strong>. KDPS provisions a
        federation user in Atlas, but Atlas loads its user store only at startup — so <strong>ATLAS_SERVER
        must be restarted</strong> for ingestion to authenticate. Without it, ingestion gets HTTP&nbsp;401
        and no metadata is federated.
      </Typography.Paragraph>
      <Alert
        type="warning" showIcon
        message="Restarting Atlas briefly interrupts it on this Hadoop cluster"
        description="The restart runs as an Ambari operation during the post-deploy steps (a couple of minutes) and only if Atlas config actually changed (idempotent). Other running OpenMetadata releases are unaffected."
      />
      <ul style={{ marginTop: 12, marginBottom: 0 }}>
        <li><strong>Authorize restart &amp; deploy</strong> — KDPS restarts ATLAS_SERVER automatically once the federation user is written.</li>
        <li><strong>Deploy, skip restart</strong> — the user is still provisioned, but federation stays inactive until you restart ATLAS_SERVER yourself (e.g. from Ambari).</li>
      </ul>
    </Modal>
    </TargetClusterContext.Provider>
  );
};
export default ServiceWizardPage;
