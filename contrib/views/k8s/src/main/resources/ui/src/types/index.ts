// ui/src/types/index.ts
export type UserRole = "ADMIN" | "OPERATOR" | "VIEWER";

export interface UserPermissions {
  role: UserRole;
  canConfigure: boolean;
  canWrite: boolean;
}

export interface ReleaseEndpoint {
  id: string;
  label?: string;
  url?: string;
  kind?: 'service' | 'ingress' | 'route';
  protocol?: 'http' | 'https';
  internal?: boolean;
}

/** A Kerberos principal KDPS issued a keytab of for a release, and the Secret holding it. */
export interface ReleasePrincipal {
  principal: string;
  secret?: string | null;
  /** The platform context whose KDC issued it; none for the Ambari cluster's KDC. */
  kdcContextId?: string | null;
  /** Whether KDPS created the account, rather than issued a keytab of one that existed; unknown when absent. */
  created?: boolean | null;
  kvno?: number | null;
  issuedAt?: string | null;
  issuedBy?: string | null;
}

export interface HelmRelease {
  id: string;
  name: string;
  namespace: string;
  chart: string;
  version: string;
  appVersion?: string;
  status: 'deployed' | 'pending_upgrade' | 'failed' | 'uninstalling';
  updated?: string;

  // --- champs enrichis par le backend (BDD/annotations) ---
  managedByUi?: boolean;
  serviceKey?: string;   // ex: "trino", "prometheus"
  platformContextId?: string; // KDPS context the release was deployed against (Upgrade/Config preselect)
  catalogRefs?: Record<string, { id: string; hash: string }>; // reusable Trino catalogs attached at deploy time (name -> ref)
  catalogManagement?: boolean | null; // Trino: false when the Catalogs action cannot run (no 'Let KDPS manage catalogs' or no internal HTTPS)
  truststoreRefs?: string[]; // truststores selected at deploy time (absent: never recorded)
  kubernetesCluster?: string; // id of the Kubernetes cluster the release is on; every action on it is sent there
  repoId?: string;
  chartRef?: string;
  securityProfile?: string;
  securityProfileStale?: boolean;
  /** The last deploy left the release without any source of people's groups (rules given to a group match nobody). */
  noGroupSource?: boolean;
  restartRequired?: boolean;
  deploymentMode?: string; // DIRECT_HELM | FLUX_GITOPS
  gitCommitSha?: string;
  gitBranch?: string;
  gitBaseBranch?: string; // the branch Flux reconciles, which every change of the release lands on
  gitBaseBranchAssumed?: boolean; // no base branch is recorded: main is only assumed, and never sent back as one
  gitCommitMode?: string; // DIRECT_COMMIT | PR_MODE, as the release was last deployed
  gitPendingDelete?: boolean; // the uninstall waits for its removal pull request to be merged
  installed?: boolean; // false: a GitOps release Helm does not list (not installed by Flux yet, or removed by it)
  /** A GitOps profile release applied without Helm: the chart version its workloads run. */
  runningVersion?: string;
  /** A GitOps profile release applied without Helm: what applied it, e.g. "Argo CD application x". */
  appliedBy?: string;
  /** A GitOps release Helm does not list: whether KDPS keeps the values it committed to Git for it, which its redeploy actions start from. */
  valuesHeldInGit?: boolean;
  gitPath?: string;
  gitRepoUrl?: string;
  /** The GitOps profile the release is written with; absent for the Flux layout. */
  gitProfile?: string;
  gitPrUrl?: string;
  gitPrNumber?: string;
  gitPrState?: string;
  sourceStatus?: string;
  sourceMessage?: string;
  sourceName?: string;
  sourceNamespace?: string;
  reconcileState?: string;
  reconcileMessage?: string;
  observedGeneration?: string;
  desiredGeneration?: string;
  staleGeneration?: boolean;
  lastTransitionTime?: string;
  conditions?: Array<Record<string, string>>;
  sourceConditions?: Array<Record<string, string>>;
  message?: string;
  lastAppliedRevision?: string;
  lastAttemptedRevision?: string;
  lastHandledReconcileAt?: string;
  // ---- mapping from chart definition to release ----
  endpoints?: ReleaseEndpoint[];
  /** The Kerberos principals KDPS issued keytabs of for the release (its provisioning ledger). */
  kerberosPrincipals?: ReleasePrincipal[];
}

export interface ClusterNode {
    id: string;
    name: string;
    status: 'Ready' | 'NotReady' | 'SchedulingDisabled';
    roles: string[];
    cpuUsage: number; // 0 to 1
    memoryUsage: number; // 0 to 1
}

/** One dashboard figure; `basis` (project scope only) says what `total` is. */
export interface UsageFigure { used: number; total: number; basis?: 'quota' | 'requests' | 'none' }

export interface ClusterStats {
  cpu: UsageFigure;
  memory: UsageFigure;
  pods: UsageFigure;
  nodes: { used: number; total: number };
  helm: { deployed: number; pending: number; failed: number; total: number };
  /** "projects" when the account may not read the whole cluster: the figures cover the projects it may use. */
  scope?: 'cluster' | 'projects';
  /** For the "projects" scope: how many projects were measured. */
  projects?: number;
}

// NOUVEAUX TYPES
export type ClusterEventType = 'Alert' | 'Info' | 'Warning';
export interface ClusterEvent {
    id: string;
    type: ClusterEventType;
    message: string;
    timestamp: string;
}

export interface FormField {
  name: string;
  label: string;
  type: 'string' | 'number' | 'boolean';
  required?: boolean;
  defaultValue?: any;
  help?: string;
}
export interface ServiceDefinition {
  label: string;
  chart: string;
  form: FormField[];
  defaultRepo?: string;
  // Optional backend-driven metadata for post-install actions (e.g., keytab/ranger replay).
  kerberos?: Array<Record<string, any>>;
  ranger?: Record<string, Record<string, any>>;
  oidc?: Array<Record<string, any>>;
}

export type ComponentStatusType = 'Healthy' | 'Unhealthy';
export interface ComponentStatus {
    name: string;
    status: ComponentStatusType;
}

export interface HelmRepo {
  id: string;
  name: string;
  type: "HTTP" | "OCI";
  url: string;
  authMode: "anonymous" | "basic" | "token";
  username?: string;
  authInvalid?: boolean;
  imageProject?: string;
  imageRegistryHostOverride?: string;
  /** GitOps: an existing Secret Flux pulls charts with, in place of the one KDPS writes. */
  fluxSecretName?: string;
  /** GitOps: an existing Secret holding the ca.crt of the repository's server. */
  fluxCertSecretName?: string;
  /** GitOps: KDPS truststores (comma-separated) holding the CA of the repository's server. */
  caTruststores?: string;
}

export interface HelmReleasePage {
  items: HelmRelease[];
  total: number;
}
