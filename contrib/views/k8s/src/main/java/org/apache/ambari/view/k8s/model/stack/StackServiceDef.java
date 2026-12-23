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

package org.apache.ambari.view.k8s.model.stack;

import org.apache.ambari.view.k8s.model.FormField;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

@JsonIgnoreProperties(ignoreUnknown = true)
public class StackServiceDef {
    public String name;          // "SUPERSET"
    public String label;         // "Apache Superset"
    public String chart;         // "apache/superset"
    /**
     * Names the chart was published under before, each with the first version published as {@link #chart}: from that
     * version on, a release installed from the former name is deployed with {@link #chart}, below it with the name it
     * has (Trino: "clemlab-trino" until 1.43.x, "trino" from 1.44.0, whose nameOverride keeps the names of the
     * release's resources).
     */
    public Map<String, String> formerCharts;
    /**
     * Add-on definitions only: the oldest KDPS view version this definition works with ("1.0.0.10"). A view older than
     * that does not offer the add-on, and says why ({@code GET /services/addons}).
     */
    public String requiresKdps;
    /**
     * Set by KDPS for a definition read from the add-on directory, never from the file: {@code source} ("addon"),
     * {@code icon} (true when the add-on ships icon.svg or icon.png, served at {@code /services/<KEY>/icon}).
     * Null for the services built into the view.
     */
    @com.fasterxml.jackson.annotation.JsonProperty(access = com.fasterxml.jackson.annotation.JsonProperty.Access.READ_ONLY)
    public Map<String, Object> addon;
    public String description;
    public String version;
    /** Default Helm repo id this catalog entry expects the chart to come from.
     *  Read by the /catalog/app-versions endpoint to construct an OCI/HTTP
     *  chartRef for `helm show chart`. Optional — when null the resolver tries
     *  the raw chart name (works if helm has it cached locally). */
    public String defaultRepo;
    public List<FormField> form; // Reuses your existing dynamic form definitions

    // Additional fields used by bindings/variables/etc.
    public String secretName;
    public Map<String, Object> dependencies;
    /**
     * OpenShift SCC grants this service's pods require — declared when bundled subcharts pin a
     * UID/GID or run as root and can't run under the default {@code restricted-v2} SCC. Each entry
     * is {@code {"scc": "anyuid", "serviceAccounts": ["default", "{{releaseName}}-airflow-scheduler", ...]}}.
     *
     * <p>Grants are PER-SERVICEACCOUNT, never to the whole {@code system:serviceaccounts:<ns>} group.
     * A group grant is subtly wrong: it also makes SAs that must stay on {@code restricted-v2} (e.g.
     * the OpenMetadata server, whose pods set {@code runAsNonRoot} with no UID and rely on the
     * platform to inject a namespace-range UID) PREFER {@code anyuid} — which injects no UID, so the
     * image runs as root and the pod fails "container has runAsNonRoot and image will run as root".
     * Listing only the SAs that genuinely need the elevated SCC leaves every other SA (server,
     * postgres) on {@code restricted-v2}. {@code {{releaseName}}} is expanded to the release name.
     *
     * <p>On an OpenShift target the deploy preflight ({@code ensureSccGrants}) leaves service accounts
     * that may already use their SCC alone, grants the others through one RoleBinding per release
     * and SCC when the view's account may, else blocks with the {@code oc adm policy add-scc-to-user}
     * commands and how to let the account grant SCCs. A GitOps deploy only checks
     * ({@code checkSccGrants}); an uninstall removes the release's RoleBindings. Ignored on vanilla
     * Kubernetes.
     */
    public List<Map<String, Object>> openshiftScc;

    /**
     * How the release runs every pod with one UID of the OpenShift project's range, so that it needs no SCC grant:
     * {@code field} is the form field and value the operator may give the UID in ({@code runAsUser}),
     * {@code valuePaths} the chart values that take it (the bundled charts' UIDs and fsGroups), {@code falsePaths}
     * the chart values turned off with it (an init container running as root). Left blank on a first install, KDPS
     * takes the first UID of the project's range. See {@code CommandService#applyOpenShiftRunAsUser}.
     */
    public Map<String, Object> openshiftRunAsUser;

    /**
     * Chart values a deploy on OpenShift gets when it does not set them itself, keyed by dotted values path, e.g.
     * {@code {"scheduling.userScheduler.enabled": false}} for JupyterHub, whose user scheduler needs a ClusterRole
     * that an account limited to its own projects cannot create. The wizard sets the same values through bindings
     * gated on {@code isOpenShift}; this covers the deploys that do not run them (a request sent straight to the API,
     * a GitOps deploy driven from Git, a chart upgrade from the Releases page), in every deployment mode
     * ({@code CommandService.applyOpenShiftValueDefaults}).
     * A value the deploy already carries is kept. Keys starting with "_" are comments. Ignored on
     * plain Kubernetes.
     */
    public Map<String, Object> openshiftValueDefaults;

    /**
     * Platforms the service can be deployed on, as the cluster capabilities name them: {@code "kubernetes"} (plain
     * Kubernetes) and {@code "openshift"}. Absent or empty means every platform. The catalog hides a service once the
     * cluster is known to be a platform the list leaves out, and the deploy refuses it there
     * ({@code CommandService.checkSupportedPlatform}), so a deploy sent straight to the API or in GitOps mode is
     * refused too. For a chart that cannot run on a platform at all, e.g. GitLab, whose upstream chart pins user IDs
     * that OpenShift's default SCC rejects: without it the install waits for pods that are never created and fails
     * with a timeout that does not say why.
     */
    public List<String> platforms;

    /**
     * What the deploy answers on a platform {@link #platforms} leaves out: why, and what to do instead. Optional; the
     * default names the service and the platform.
     */
    public String unsupportedPlatformMessage;

    public List<Map<String, Object>> endpoints;
    public List<Map<String, Object>> mounts;
    public List<Map<String, Object>> variables;
    public List<Map<String, Object>> bindings;
    /**
     * Optional catalog enrichment specs. These are applied by the backend to augment
     * catalog content (e.g., Trino Hive catalog) with dynamic values such as
     * Kerberos principals from Ambari, without hardcoding service logic.
     */
    public List<Map<String, Object>> catalogEnrichments;
    public Map<String, Map<String, Object>> ranger;
    public List<Map<String, Object>> requiredConfigMaps;
    public List<String> dynamicValues;
    public List<Map<String, Object>> tls;
    public List<Map<String, Object>> kerberos;
    /**
     * OIDC client registration entries. Each entry drives an OIDC_REGISTER_CLIENT +
     * OIDC_CREATE_SECRET command pair during deploy (parallel to kerberos[]).
     * Fields per entry:
     *   key               – logical name (default: "default")
     *   clientIdTemplate  – template for the Keycloak client_id (tokens: {{releaseName}}, {{namespace}}, {{realm}})
     *   secretNameTemplate – K8s Secret name template (default: "{{releaseName}}-oidc-client")
     *   redirectUriTemplate – redirect URI template (tokens: {{ingressHost}}, {{releaseName}}, {{namespace}})
     *   vaultPath         – optional Vault KV path; when set credentials are also written to Vault
     *   publicClient      – boolean, default false
     *   standardFlowEnabled – boolean, default true
     *   implicitFlowEnabled – boolean, default false (set true for clients whose frontend
     *                         uses response_type=id_token, e.g. OpenMetadata custom-oidc)
     *   enabled           – boolean, default true
     */
    public List<Map<String, Object>> oidc;
    /**
     * Optional post-deploy actions run as command steps after the main Helm install.
     * Currently supports:
     *   postDeploy.ambariViewInstance — auto-provisions a linked Ambari view instance.
     */
    public Map<String, Object> postDeploy;

    /**
     * Maps a canonical form-field path to the chart-specific values.yaml path it must
     * be written to. Use this when the shared form schema (e.g. KDPS/_shared/ingress.json)
     * declares <code>ingress.ingressClassName</code> but the chart's values.yaml reads
     * <code>ingress.className</code>. At deploy time the backend rewrites every value
     * map and every <code>_ov</code> override key matching the LHS to the RHS path.
     * Example:
     * <pre>
     *   "valueAliases": {
     *     "ingress.ingressClassName": "ingress.className"
     *   }
     * </pre>
     */
    public Map<String, String> valueAliases;

    /**
     * Values an earlier version of this definition wrote and this one no longer does, keyed by dotted path: the
     * reason they were retired (the value is removed), or, for a list of lines,
     * {@code {"reason": ..., "linesStartingWith": [...]}} (only those lines are removed). An upgrade or a redeploy
     * starts from the release's values, so without this they would be sent again, e.g. a secret a binding used to copy
     * into a plain environment variable or a configuration line. The wizard leaves them out of the values it sends and
     * the server removes them from every set of release values it sends to Helm (a deploy, a chart upgrade from the
     * Releases page, a catalog saved on the Trino Catalogs page: {@code CommandService.applyDefinitionValueRewrites}),
     * after the {@link #valueAliases}; keys starting with "_" are comments.
     */
    public Map<String, Object> retiredValues;

    /**
     * Further hostnames the release exposes next to its main Ingress, e.g. the Airflow UI of OpenMetadata:
     * {@code [{label, enabledFields, hostField, tlsSecretField, defaultHostSuffix}]}. While every one of
     * {@code enabledFields} is on and {@code tlsSecretField} is blank, the hostname shares the certificate of the main
     * Ingress: the wizard adds it to the names of the certificate KDPS or cert-manager issues. A blank
     * {@code hostField} stands for the main hostname with {@code defaultHostSuffix} added to its first label, which is
     * also what the chart falls back to.
     */
    public List<Map<String, Object>> extraIngressHosts;

    /**
     * Sizes the deploy wizard offers at its chart step: {@code {default, fields, presets: [{key, label, summary,
     * values}]}}. A size fills the listed form fields with its values; the fields are edited in the wizard's sizing
     * dialog instead of the form. Read by the UI only.
     */
    public Map<String, Object> sizing;

    /**
     * Chart values that always carry the release's name, as dotted paths, e.g. {@code ["fullnameOverride"]} for
     * OpenMetadata. The chart names its Service after the release only when the release name contains
     * "openmetadata", so KDPS pins the name: the post-install steps (ingestion, Atlas federation, Ranger TagSync)
     * and the endpoint shown for the release all address the Service by the release name. The wizard sets the same
     * values through a binding; the server sets them on every set of release values it sends to Helm, so a request
     * sent straight to the API, a GitOps deploy and a chart upgrade end up with the same Service name
     * ({@code CommandService.applyDefinitionValueRewrites}). An operator's own value for such a path is replaced.
     */
    public List<String> releaseNameValues;

    /**
     * Declarative rule for how the wizard couples auth profile selection with ingress
     * + TLS settings. The wizard reads this at step 1 → step 3 transition to enforce
     * the rule visibly (banner + auto-defaults) instead of hardcoding it in TypeScript.
     *
     * Fields:
     *   requireIngress  – when true and an auth profile is picked, force ingress.enabled=true (default true)
     *   requireTls      – when true and an auth profile is picked, bump ingress.tlsMode off "none" (default true)
     *   minTlsMode      – default TLS mode to apply when auto-bumping (default "signedByAmbariCA")
     *
     * Backwards compatibility: if absent, the wizard applies requireIngress=true,
     * requireTls=true, minTlsMode="signedByAmbariCA" — matching the legacy behavior.
     */
    public Map<String, Object> securityCoupling;

    /**
     * Optional chart version range this service.json was tested against (semver
     * range, e.g. "&gt;=0.12.24"). The deploy controller compares the resolved chart
     * version against this range and refuses the install with a clear error if it
     * doesn't match. Prevents silent breakage when the chart and the service.json
     * drift apart.
     */
    public String requiredChartVersion;

    /**
     * Optional per-FEATURE chart version ranges, keyed by the dotted path of the toggle that turns
     * the feature on (e.g. <code>{"tagSync.enabled": "&gt;=1.43.11"}</code>). The range is enforced
     * only when that toggle is actually on, so a service can keep a permissive
     * {@link #requiredChartVersion} for everyone while still refusing a combination that would be a
     * silent no-op — a toggle whose chart-side template only exists in a later chart.
     *
     * <p>Without this, enabling such a toggle against an older chart deploys cleanly and simply does
     * nothing, which is far worse than an error: Atlas tag sync did exactly that when the wizard
     * still defaulted to a chart with no tag-projector template.
     */
    public Map<String, String> featureChartVersions;

    /**
     * Optional chart version ranges from which the chart keeps a secret in a Kubernetes Secret, keyed by the dotted
     * path that carries it: {@code {"range": ">=0.12.49", "label": "the security profile's LDAP bind password"}}.
     * An older chart writes it into a ConfigMap or a plain environment variable, which anyone allowed to read
     * ConfigMaps or Deployments can read. The path is looked up in the deploy's values, its form and the values its
     * security profile adds. Raising {@link #requiredChartVersion} instead would refuse a resync or a security refresh
     * of every release on an older chart, so a deploy that carries the wizard's form is refused (the operator picks a
     * later chart there) and any other one is warned in its operation log
     * ({@code CommandService.checkSecretChartVersions}). Keys starting with "_" are comments.
     */
    public Map<String, Object> secretChartVersions;

    /**
     * How a GitOps deploy with a repository-layout profile keeps each secret value out of Git: KDPS writes it into a
     * Secret of the release namespace and commits only that Secret's name, so whatever applies the repository (Argo CD,
     * a pipeline) needs nothing but the files. Each rule: {@code secret} (the Secret, named {@code <release>-<secret>}),
     * then either {@code keys} (value path to Secret key; all present values move together) or {@code map} (a map of
     * values whose entries become the keys); {@code reference} (the value path given the Secret's name) or
     * {@code referenceList} (a list the name is added to); optional {@code range}, the chart versions that read it, and
     * {@code label}. A rule with {@code omit} only keeps its values out of Git: KDPS's own steps read them. See
     * {@code GitOpsSecretReferences}. Entries starting with "_" are comments.
     */
    public List<Map<String, Object>> gitOpsSecretReferences;

    /**
     * Secrets of credentials KDPS creates for the release before Helm installs it (an administrator password, the
     * passwords of the bundled databases), with random values kept from one deploy to the next and across an
     * uninstall; the chart only gets their names. See {@link GeneratedSecret} and {@code GeneratedSecretService}.
     */
    public List<GeneratedSecret> generatedSecrets;

    /**
     * Declarative external-service auth wiring. See
     * {@code docs/EXTERNAL_SERVICE_TARGETS.md} for the full contract.
     *
     * <p>Each entry models one outbound connection the chart can make to a service
     * that is either Ambari-managed (no URL override → internal pipeline fires)
     * or external (URL override set → operator picks an auth mode and Secret,
     * KDPS resolves the Secret and writes helm overrides per the mode's
     * {@code applyTo} block).
     *
     * <p>The wizard reads this block to render auth-mode dropdowns + conditional
     * Secret pickers. The deploy pipeline reads it to resolve credentials and
     * apply helm overrides.
     *
     * <p>No-op when null — services that don't need external integrations
     * (e.g. GITLAB) simply omit the block.
     */
    public java.util.Map<String, ExternalServiceTarget> externalServiceTargets;

    /**
     * Extra helm value paths where the image-pull secret name must be written, in
     * addition to the two universal paths KDPS always sets
     * (<code>imagePullSecrets[0].name</code> and <code>global.imagePullSecrets[0]</code>).
     *
     * <p>Needed because not every sub-chart honors <code>global.imagePullSecrets</code>.
     * For example, the airflow sub-chart used by OpenMetadata reads its own
     * <code>registry.secretName</code> field; without an entry here the airflow pods
     * spawn with no pull secret and ImagePullBackOff against the private Harbor.
     * The opensearch sub-chart has a similar carve-out using
     * <code>imagePullSecrets[0].name</code> nested under its own key.
     *
     * <p>Example in service.json:
     * <pre>
     *   "imagePullSecretTargets": [
     *     "dependencies.airflow.registry.secretName"
     *   ]
     * </pre>
     *
     * <p>This keeps the secret name a single source of truth (resolved server-side
     * from the repo binding via <code>ensureImagePullSecretFromRepo</code>) and avoids
     * hard-coding it in chart values.yaml.
     */
    public List<String> imagePullSecretTargets;

    /**
     * Value paths that hold plain image references (name or name:tag) in charts that ignore
     * {@code global.imageRegistry}, e.g. Z2JH's {@code hub.image.name} or
     * {@code singleuser.extraContainers[0].image}. At deploy time the view rewrites the registry
     * prefix of each listed value to the effective image registry of the selected Helm repository,
     * so a private mirror works without touching the wizard (AMBARI-690). An entry is either the
     * path itself or {@code {"path": ..., "default": ...}}; the default is used when the request
     * carries no value for the path (API-driven deploys that skip the wizard bindings), so the
     * chart's upstream default image is never pulled.
     */
    public List<Object> imageRegistryPaths;

    /**
     * Platform-context requirements (see docs/CONTEXT_FRAMEWORK.md). Each entry declares a
     * capability + the fields the service needs from its resolved context, optionally gated
     * by a {@code when} form-value path and scoped by {@code appliesTo} (EXTERNAL|MANAGED).
     * Drives dynamic requiredness on external contexts + the deploy-time satisfaction gate.
     * Example entry: {@code {"capability":"atlas","fields":["federationUser","federationPassword"],
     * "when":"atlasFederation.enabled","appliesTo":"EXTERNAL"}}.
     */
    public List<Map<String, Object>> requiresContext;

    /**
     * Declarative platform integration operations run post-deploy against the resolved
     * context (see docs/CONTEXT_FRAMEWORK.md). Each entry: {@code {"op":"atlas.federation",
     * "when":"atlasFederation.enabled"}}. Generalizes the previously-bespoke ranger/atlas gates.
     */
    public List<Map<String, Object>> platformOps;

    /**
     * What the release's own Kerberos account needs on the platform (docs/service-json.md, "Platform grants"):
     * {@code {"account": "<kerberos entry key>", "groups": {name: {"field", "label", "required", "single", "within"}},
     * "hosts": {"field"}, "actions": [{"key", "kind": "ambariConfig" | "ambariTrustedProxy" | "rangerPolicies", "when",
     * ...}]}}. KDPS applies it before the chart is installed, writing only what differs, and refuses a definition that
     * asks for more than the rules of {@code service.grants.PlatformGrants} allow. Read from the server's own copy of
     * the definition only (an add-on under the trust conditions of the add-on directory), never from a request.
     */
    public Map<String, Object> platformGrants;

    /**
     * Whether KDPS keeps the coordinator's plain HTTP port to the release's own pods while the ingress is on and the
     * coordinator terminates TLS (a NetworkPolicy, see {@code CoordinatorHttpGuard}).
     */
    public Boolean coordinatorHttpGuard;

    /**
     * The component reads a person's groups itself, from the security profile's directory (see
     * {@code GroupDirectoryProvider}): the provider name and member-of attribute, and, when the chart differs from the
     * reference one, where it takes its configuration directory, the coordinator's Secret mounts and pod annotations,
     * and the group file values KDPS must not override.
     */
    public Map<String, Object> ldapGroupProvider;

    /**
     * Ranger UserSync reads users and groups from the security profile's directory (see
     * {@code RangerUserSyncDirectory}): {@code enabledValue}, the chart value that switches UserSync on.
     */
    public Map<String, Object> rangerUserSync;

    /**
     * Post-deploy steps the operator can run again from the release's row on the Releases page,
     * e.g. {@code {"key":"om-ranger-tagsync","label":"Re-register Ranger TagSync source",
     * "endpoint":"actions/om-ranger-tagsync"}}. An entry may ask the operator to confirm first with
     * {@code "warnUnlessValueTrue": {"path": "<values path>", "message": "..."}} when that value of
     * the deployed release is not {@code true}. Declared here so the definition the UI receives keeps
     * them: properties this class does not declare are dropped when service.json is read.
     */
    public List<Map<String, Object>> replayableActions;

    /**
     * Names for the addresses a release exposes, as Ambari's quick links name a service's pages: each entry is
     * {@code {"path": "/mcp", "label": "Polaris MCP server"}}, with an optional {@code "urlPath"} when the address
     * worth showing is deeper than the exposed path ({@code "/api/catalog"} for the path {@code "/api"}). An Ingress
     * path or Route of the release whose path is the entry's gets its label on the Releases page, in place of
     * "Ingress &lt;host&gt;", which repeats for a release exposing several paths on one host. See
     * {@code ReleaseQuickLinks}.
     */
    public List<Map<String, Object>> quickLinks;

    /**
     * Objects the chart leaves in place when the release is uninstalled ({@code helm.sh/resource-policy: keep}), such as
     * Polaris' CloudNativePG database, so that a release installed again under the same name finds its data. Each entry:
     * {@code {"key": ..., "label": ..., "help": ..., "group": ..., "version": ..., "plural": ..., "kind": ...,
     * "nameTemplate": "{{releaseName}}-db", "whenValuesTrue": ["<values path>", ...]}}. The uninstall confirmation offers
     * to keep each one that the release's deployed values say exists and is kept (kept by default); one the operator
     * chooses not to keep is deleted after the release. See {@code KeptOnUninstall}.
     */
    public List<Map<String, Object>> keptOnUninstall;

    /**
     * Settings of the service's Flux HelmRelease in GitOps mode: {@code {"timeout": "20m"}} is how long Flux lets Helm
     * install or upgrade the release and wait for it to be ready, a Go duration such as {@code 600s}, {@code 20m} or
     * {@code 1h30m}. Absent, a HelmRelease gets the 15 minutes a direct deploy gives Helm. Set it for a chart that
     * needs longer, such as one that pulls many large images or runs long migrations during its first install.
     */
    public Map<String, Object> gitops;

    /**
     * The chart a release of this service is deployed with at {@code version}: {@link #chart} when {@code deployedChart}
     * is one of its {@link #formerCharts} and {@code version} was published under the current name (no version: Helm
     * takes the newest), the chart as given otherwise.
     */
    public String currentChart(String deployedChart, String version) {
        if (deployedChart == null || chart == null || formerCharts == null) {
            return deployedChart;
        }
        String since = formerCharts.get(deployedChart.trim());
        if (since == null) {
            return deployedChart;
        }
        return version == null || version.isBlank() || compareVersions(version.trim(), since) >= 0 ? chart : deployedChart;
    }

    /** Compares dotted chart versions numerically, part by part ("1.44.0" > "1.43.21"). */
    public static int compareVersions(String a, String b) {
        String[] pa = a.split("[.-]");
        String[] pb = b.split("[.-]");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            String sa = i < pa.length ? pa[i] : "0";
            String sb = i < pb.length ? pb[i] : "0";
            int c;
            try {
                c = Integer.compare(Integer.parseInt(sa), Integer.parseInt(sb));
            } catch (NumberFormatException e) {
                c = sa.compareTo(sb);
            }
            if (c != 0) {
                return c;
            }
        }
        return 0;
    }
}
