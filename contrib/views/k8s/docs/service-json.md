<!---
Licensed to the Apache Software Foundation (ASF) under one or more
contributor license agreements.  See the NOTICE file distributed with
this work for additional information regarding copyright ownership.
The ASF licenses this file to You under the Apache License, Version 2.0
(the "License"); you may not use this file except in compliance with
the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# Service Definition (`service.json`) – Developer Guide

This document describes how to author a KDPS `service.json` so the Ambari K8S view can render the install wizard, collect values, and drive Helm deployments.

## Top-level layout
- `label`: Human-friendly name.
- `chart`: Helm chart name (without repo prefix).
- `repoId`: Default Helm repo id to use (must exist or be discoverable).
- `version` (optional): Chart version pin.
- `dependencies` (optional): Array of child artifacts (e.g., webhooks) to deploy before the main chart.
- `mounts`, `requiredConfigMaps`, `dynamicValues`, `ranger` (optional): See “Advanced features”.
- `retiredValues` (optional): Values an earlier version of the definition wrote and this one no longer does, keyed by
  dotted path, with the reason. An upgrade or a redeploy starts from the release's values, so the wizard and the server
  remove these from every deploy (a chart upgrade from the Releases page and a catalog saved on the Trino Catalogs page
  included); for a list of configuration lines, `{ "reason": ..., "linesStartingWith": ["key="] }`
  removes only those lines; with `"whenValueContains": { "<dotted path>": "<text>" }` only once the value at that path
  contains that text (a setting that moved elsewhere: values an earlier version wrote, redeployed without the wizard,
  keep the old line until the new place holds it). Several such entries for one list come as an array. Keys starting
  with `_` are comments. Use it when a binding stops copying a secret somewhere
  visible (a plain environment variable, a line of a configuration file kept in a ConfigMap). A value that only moves
  takes a `valueAliases` entry as well (old path to new path): the server applies the aliases first, so a redeploy
  without the wizard keeps it (the Superset SECRET_KEY moved from `extraEnv` to `extraSecretEnv` that way).
- `secretChartVersions` (optional): The chart version from which the chart keeps a secret in a Kubernetes Secret, keyed
  by the dotted path that carries it (a value, a form field, or a value the security profile adds):
  `{ "range": ">=0.12.49", "label": "the security profile's LDAP bind password" }`. With an older chart, a deploy from
  the wizard that carries it is refused (the operator picks a later chart under 'Version (override)'), and a resync or a
  security refresh writes a warning into its operation log. Keys starting with `_` are comments. Use it rather than
  raising `requiredChartVersion`, which would refuse the resync of every release still on an older chart.
- `openshiftScc` (optional): OpenShift security context constraints the release's service accounts need; see “OpenShift SCCs”.
- `platforms` (optional): The platforms the service can be deployed on, as the cluster capabilities name them:
  `"kubernetes"` (plain Kubernetes) and `"openshift"`. Absent or empty means both. Once the cluster is known to be a
  platform the list leaves out, the catalog hides the service and the server refuses its deploy (HTTP 400), whether it
  comes from the wizard, straight from the API or in GitOps mode, before anything is created for it. Use it for a chart
  that cannot run on a platform at all: such a service declares `["kubernetes"]` when its upstream chart pins user IDs that
  OpenShift's default SCC rejects. `unsupportedPlatformMessage` (optional) is the refusal: why, and what to do
  instead; the default names the service and the platform.
- `generatedSecrets` (optional): Secrets of credentials KDPS creates for the release before Helm installs it (an
  administrator password, the passwords of bundled databases). See "Generated credentials" below.
- `form`: Array of form fields shown in the wizard.
- `variables`: Values derived from the form (and other sources) by `renderConfig`.
- `bindings`: Mapping rules that push variables/mounts into Helm values.
- `renderConfig`: Optional templates or additional transforms.

## Form field types
Basic types: `string`, `number`, `boolean`, `select`, `group` (for nesting).

Discovery/select types:
- `service-select`: Pulls options from Ambari (`serviceType` required, e.g. `"HIVE_METASTORE"`).
- `hadoop-discovery`: Alias of `service-select` for Hadoop services.
- `k8s-discovery`: Pulls options from Kubernetes by label (`lookupLabel` required).
- `monitoring-discovery`: Calls `/discovery/monitoring/prometheus` to auto-fill monitoring namespace/release.
- `secret-discovery`: Lists Secrets, by `lookupLabel` or, without one, the Secrets of the release namespace. With
  `"multiple": true` several can be picked and the value is their list (Trino's catalog credential Secrets).

Other field properties:
- `required`: Boolean validation.
- `defaultValue`: Initial value.
- `excludeFromValues`: If true, the field value is **not** sent to Helm; use for helper/lookup fields.
- `sensitive`: For a text field that holds a secret without being typed `password` (an S3 access key, free-text
  properties that may carry a connection password). Like a `password` or `content` field (a pasted file such as a TLS
  private key), its value is never logged and is not kept with the deploy's operation once it is planned.
- `recordWithRelease`: For a boolean option that is not a chart value (it makes KDPS act on the platform): recorded with the release each time a deploy carries the service form (left out: unticked). A redeploy without the form (Resync / restart, Refresh security profile, autoscaling, a GitOps catalog save) uses the record, so it never undoes the option; Upgrade/Config shows the recorded value (the upgrade does not start when it cannot be read). A release with nothing recorded keeps the option off.
- `configurationRightWhen`: `"storedRangerAdmin"`: the option makes KDPS act with the Ranger administrator a platform context stores, so on such a context only a user with the view's configuration right may tick it; the wizard greys it for the others with the reason, and the server refuses it from them. Keeping what the release records, or unticking, is never refused.
- `applicableWhen`: `"managedPolarisWithOneRealm"`: what the option changes can only be changed on the Polaris of the cluster this Ambari manages, while it serves a single realm (`polaris.realms` of the context), and when the catalog uses the context's Polaris (the REST URI is the context's). Otherwise the wizard greys it with the reason and unticks it (when the context's Polaris could not be read at that moment, it greys it saying so and keeps its value); a deploy carrying the form on which it changes nothing records it unticked, so that it never acts later on a redeploy without the form.
- `lockedOnWhen`: `"groupsFromDirectory"`: the box must be on when the release takes people's groups from a directory (the security profile's "Directory for groups", or its ticked sign-in directory, see `ldapGroupProvider`). The wizard then ticks it and greys it with the reason; the server refuses the deploy without it (naming the field and the step), also for a request that does not come from the form and for a redeploy without the form. Used by Trino's "Enable internal HTTPS": KDPS's group file goes into the coordinator's configuration folder, which the chart makes writable (an emptyDir) only with internal HTTPS on. The `ldapGroupProvider` block may name the chart values that make the folder writable (`writableConfigDirValues`, default the three `server.config.https` values the Trino chart reads) and the field (`writableConfigDirField`, default "Enable internal HTTPS").
- `seedFromValue`: For an `excludeFromValues` field whose effect is a chart value (a switch or an input that bindings copy into the values): the values path holding it, e.g. `"ranger.tagSync.enabled"`. On an upgrade the wizard fills the field from the deployed release's value at that path instead of the field's default, and the auto-enable defaults leave it alone, also when the release has no value there (it then runs the chart default), so an unchanged upgrade re-sends what runs.
- `seedUnlessEquals`: With `seedFromValue`, a `${path}` template of the value the chart gets when the field is blank (e.g. `"https://${ingress.host}/api"`). A deployed value equal to it is not copied, so the field stays blank and the derived value keeps following its inputs.
- `seedValueMap`: With `seedFromValue`, translates the deployed value (as text) into the field's value, for a choice
  whose options are not the chart value itself: JupyterHub's "Who can sign in" maps `allow_all` `true` to `all` and
  `false` to `groups`. A deployed value the map does not name leaves the field at its default.
- `seedFromValues`: Value paths an upgrade fills the field from when it is blank, first non-blank wins. For an
  excluded field whose value a binding copies elsewhere: the Superset SECRET_KEY is kept out of the values and sent
  in `extraSecretEnv.SUPERSET_SECRET_KEY`, so an upgrade fills it back from there and the key does not change. A list
  found there comes back as comma-separated text: JupyterHub's allowed groups are filled from
  `hub.config.GenericOAuthenticator.allowed_groups`.
- `seedFromSnippet`: The value path of a configuration snippet holding the list a comma-separated field wrote, e.g.
  JupyterHub's admin users in `hub.extraConfig.20-clemlab-admins`. An upgrade fills the blank field with the entries
  of the snippet's `set([...])` (written from a `jsonList` variable) or of the quoted comma-separated text earlier
  versions wrote; a snippet in any other shape (edited by hand) leaves the field blank.
- `condition`: `{ "field": "<otherField>", "value": <expected> }` to show/hide.
- `capability`: On a field or a `group`, shows it on one platform only: `"kubernetes"` (anything but a confirmed
  OpenShift cluster) or `"openshift"` (only once the cluster is confirmed to be OpenShift). On the other platform the
  field is hidden and its value, default included, is left out of the Helm values. Bindings still read it, and a
  binding may still set the same path (OpenMetadata turns its ServiceMonitor on for OpenShift that way). A path that a
  field shown on the platform declares as well is kept.
- `keepWhenHidden`: With `capability`, still sends the value where the field is hidden: for a field the wizard fills
  in by itself (the ingress class it detects), or a value the chart uses on both platforms (Trino's scrape interval).
- `options`: For `select`.
- `placeholder`: Hint shown in an empty `string` field.
- `pattern`, `validationHint`: A regular expression the whole value must match, and the message the field shows
  while it does not (the field's `help` then goes under the input). Every `releaseName` field declares Helm's rule
  for release names (at most 53 lower-case letters, digits, `-` and `.`, starting and ending with a letter or digit).
  The wizard only warns: the server refuses an invalid release, namespace, chart or chart version on its own.
- `requiredUnlessAny`: `{ "fields": ["<otherField>", ...], "message": "<error>" }` makes a text field mandatory
  while every one of the other fields is empty (a value counts once it has a non-blank comma-separated entry). The
  field shows `message` inline, is re-checked when the others change, and the wizard refuses the deploy until one is
  filled in (the deploy checks the wizard state itself, touched or not). Like `required`, it applies only while the
  field is shown (its `condition`, or its group's, holds). JupyterHub's allowed groups use it: a
  group-restricted hub must name an allowed group, an admin group or an admin user, or nobody could sign in.
- `omitWhenBlank`: If true and the field is left blank, the key is left out of the Helm values so the chart's own
  default applies, instead of sending an empty string an older chart may not understand.
- `resourceCheck`: `{ "kind": "javaHeap" | "memoryRequest" | "cpuRequest", "limitField": "<otherField>" }` compares
  the value with the limit held by another field. `javaHeap` refuses a Java heap size Java cannot read (`6Gi`,
  `5.5G`) or one of 85% of the memory limit or more (blank passes); `memoryRequest` / `cpuRequest` refuse a value
  that is not a Kubernetes quantity or is higher than its limit. The field shows the error inline and the wizard
  refuses the deploy, YAML editor included, until it is fixed. The field's `help` is shown under the input.
  A `javaHeap` check can add `"blankSizedByChartFrom": "<chart version>"`, the first chart version that sizes a
  blank heap from the memory limit itself. When the deploy targets an older chart (Upgrade / Config keeps the
  release's chart version, or a Version override names an older one) or a version the wizard cannot read, a blank
  heap is sent as 75% of the memory limit instead of being left to that chart's own fixed default.
  Blank values are resolved on the final values, after the YAML editor is merged: a key cleared in the editor
  (`""` or `key:`) is treated like a blank field, and a heap filled in is sized from the memory limit actually sent.
  As a last guard, the deploy is refused if an empty heap would still reach a chart older than that version.

The backend model (`model/FormField.java`) must declare every property the wizard reads: properties it does not
declare are dropped from the `/services` JSON and never reach the UI.

### Example (monitoring + Hive override)
```json
{
  "name": "monitoring.discovery",
  "label": "Discover monitoring stack",
  "type": "monitoring-discovery",
  "excludeFromValues": true
},
{ "name": "monitoring.namespace", "type": "string", "defaultValue": "monitoring" },
{ "name": "monitoring.release",   "type": "string", "defaultValue": "kube-prometheus-stack" },
{
  "name": "ui_hive_metastore_uri",
  "type": "service-select",
  "serviceType": "HIVE_METASTORE",
  "excludeFromValues": true
},
{
  "name": "ui_hive_metastore_uri_override",
  "type": "string",
  "defaultValue": "",
  "help": "If set, overrides the discovered metastore URI."
}
```
Frontend behavior: selecting discovery fills `monitoring.namespace/release`; typing the Hive override also updates the base field so bindings pick it up.

## Variables (`variables` section)
Defines named vars used by bindings/templates.
- `name`: Variable name.
- `from`: Source. Common sources:
  - `{ "type": "form", "field": "<formFieldName>" }`
  - `{ "type": "form", "field": "<formFieldName>", "format": "jsonList" }`: the comma-separated (or one-per-line)
    entries of the field as a JSON array, e.g. `["alice","bob"]`, and `[]` when it holds none, so emptying the field
    empties the list. A template made of the variable alone writes a YAML list (JupyterHub's allowed groups). The array
    is also a Python list literal: JupyterHub writes its admin users into a `hub.extraConfig` snippet as
    `set(${var})`, so a quote in the field cannot break the hub configuration.
  - `{ "type": "equals", "var": "<earlier variable>", "value": "<constant>", "negate": false }`: `"true"` when the
    variable equals the constant (or differs from it, with `negate`), blank otherwise; a gate for `skipIfVarEmpty`.
  - `{ "type": "template", "template": "http://${monitoring.release}.${monitoring.namespace}.svc:9090" }`
  - `{ "type": "mountPath", "mountKey": "<key>", "suffix": "/data" }`
  - `{ "type": "lookup", "path": "<jsonPath>" }` (when pulling from discovery objects)
- Optional `defaultValue`.

## Bindings (`bindings` section)
Push variables/mounts into Helm values.
- `role` (optional): Scope to specific chart role (e.g., coordinator).
- `field` (optional): Connects to mount bindings (see Mounts).
- `targets`: Array of mutations:
  - `path`: JSON path in values (supports `[]` for append).
  - `op`: `set` (default), or special `kind` for volumes/mounts.
  - `value`: Literal value.
  - `from`: Source object (same shape as in variables).
- `skipIfVarEmpty`: Skip entire binding if the named variable is empty/null. Useful for optional catalogs (e.g., Hive).

### Example (Hive catalog only when URI is set)
```json
{
  "name": "hive-catalog",
  "skipIfVarEmpty": "hiveMetastoreUri",
  "targets": [
    {
      "path": "additionalCatalogs.hive",
      "op": "set",
      "from": {
        "type": "template",
        "template": "connector.name=hive\nhive.metastore.uri=${hiveMetastoreUri}\nhive.security=allow-all\n"
      }
    }
  ]
}
```

## Mounts
Declarative PVC/volume requests the backend can materialize.
- `mounts` array entries typically include `key`, `size`, `class`, `mode`.
- Bindings can reference mounts using `mountKey` and `kind: volume` or `kind: mount`.
- `mountKey` + `suffix` lets you build paths relative to the created mount.

## Dependencies
Use `dependencies` for pre-install components (e.g., webhooks). The backend will run them before the main deploy.

## Ranger
`ranger` object is parsed by the backend to inject Ranger-related overrides (service/user/policy configs). Keep the structure intact; the backend merges it during deployment.

A `ranger-tagsync-settings` entry marks a service that can register itself as a Ranger TagSync source (OpenMetadata). The registration runs only when the release's values turn it on at `enabled_helm_prop`: the wizard sends the `ranger` block for every release attached to a platform context, so the block alone never means "register". With the switch off, on a platform KDPS configures, the deploy still runs the step as a check ("Ranger: check TagSync configuration") that only reads `ranger-tagsync-site` and warns about what earlier KDPS versions left there (the Atlas tag source turned off while Atlas is installed, an OpenMetadata source with a bot token stored in clear); it writes nothing and restarts nothing. With the switch on, a deploy is refused before Helm runs unless the values at `airflow_enabled_helm_prop` are `true` and `endpoint_helm_prop` is set. The check is skipped when the registration would not run: a GitOps deploy, or a platform context with auto-configuration off. The registration never changes the cluster's other tag sources (Atlas included; it warns when the Atlas source is off while Atlas is installed, also when it cannot go on), and stores the OpenMetadata bot token as a password property (Ambari's Ranger service then keeps it on the Ranger TagSync host in a credential store, not in `ranger-tagsync-site.xml`, which Ranger TagSync prints in its log on each start). OpenMetadata creates the bot with a token that never expires and does not let KDPS rotate it: such a token is registered with a warning that says how to replace it with one that expires; an expired token is refused. It writes only when something changed, and restarts Ranger TagSync only right after it wrote: Ambari does not say which configuration change a pending restart is for, so a pending restart is reported, not made.

## Platform grants
`platformGrants` declares what the release's own Kerberos account needs on the platform: settings of the cluster this
Ambari manages (proxy-user rights), Ambari's own trusted proxy, and Ranger policies. KDPS applies them with every
deploy, upgrade and reconfiguration, before the chart is installed, and takes back at uninstall what it added. Built-in
services and add-ons use the same block; an add-on's is read only from a definition the add-on directory trusts (see
ADDONS.md). The example the Clemlab Assistant add-on carries is in
[addon-example/clemlab-assistant-platform-grants.json](addon-example/clemlab-assistant-platform-grants.json); Trino's
(`storageAccess` on the Hive warehouses while its Hive catalog is on) is in `KDPS/services/TRINO/service.json`.

```json
"platformGrants": {
  "account": "platform",
  "groups": {
    "people":   { "field": "ui_people_groups", "label": "Groups of people who use the assistant", "required": true },
    "auditors": { "field": "ui_auditor_group", "label": "Group whose members read Ranger's audits", "single": true, "within": "people" }
  },
  "hosts": { "field": "ui_proxy_hosts" },
  "actions": [
    { "key": "ranger-proxy", "kind": "ambariConfig", "when": "platformMcp.enabled",
      "configs": { "ranger-admin-site": { "ranger.authentication.allow.trustedproxy": "true",
                                          "ranger.proxyuser.{{account}}.hosts": "{{proxyHosts}}",
                                          "ranger.proxyuser.{{account}}.groups": "{{groups.people}}" },
                   "ranger-ugsync-site": { "ranger.usersync.group.based.role.assignment.rules":
                                           { "addEntry": "ROLE_ADMIN_AUDITOR:g:{{groups.auditors}}", "separator": "&" } } } },
    { "key": "ambari-proxy", "kind": "ambariTrustedProxy", "when": "platformMcp.enabled", "groups": "{{groups.people}}" },
    { "key": "ozone-spaces", "kind": "rangerPolicies", "when": "spaces.enabled", "serviceType": "ozone",
      "serviceNameField": "ui_ranger_ozone", "keepWithData": true,
      "policies": [ { "name": "volume", "description": "...",
                      "resources": { "volume": ["{{account}}"] },
                      "items": [ { "users": ["{{account}}"], "accesses": ["read", "list"] },
                                 { "groups": ["{{groups.people}}"], "accesses": ["read"] } ] } ] }
  ]
}
```

Fields:
- `account`: the `key` of the `kerberos` entry whose principal is the release's account; the first entry when absent.
  The entry's `principalTemplate` must be exactly `<service>-{{namespace}}@{{realm}}`, the form the Ambari server's
  keytab policy issues for one namespace, with a constant service name (lower-case letters, digits and inner dashes,
  30 at most) written in the template or, for `{{service}}`, given by the entry's `serviceName` (never the release
  name). `{{account}}` is its short name (`aigov-<namespace>`), rendered and shortened exactly as the keytab step does.
  Anything else, and a release that signs in with the keytab of a Secret the operator chose, gets no grant: the first
  is refused with the rule named, the second only noted.
- `groups`: the group inputs, by name. `field` is the form field (comma-separated) the operator fills in; `label` names
  it in messages; `required` refuses the deploy while it is empty and an action uses it; `single` allows one group only;
  `within` names another input the group must belong to; `else` names another input (itself without an `else`)
  whose groups this one takes while its own field is empty: only what was typed is recorded, so an empty field keeps
  following the other input at each deploy. `single` and `within` hold for the groups taken that way too (several
  groups for a `single` input, or one outside its `within` input, refuse the deploy); `required` is not met by them.
  `seed: false` is for an input whose field the definition already fills from the release's values (for example the
  administrators' groups, also a chart value): Upgrade/Config never refills it from the last deploy's record. Group names are letters, digits, `.`, `_`, `@`, `-` and
  spaces; `*` and Ranger's `public` (every user) are refused. Upgrade/Config shows in each field the groups the
  release's last deploy chose (they are kept out of the chart values), and the field as sent decides: emptied, an input
  names nobody (refused when `required`); only a deploy without the wizard, which sends no form, keeps the last groups.
  The release can act for every member of these groups: say so in the field's help.
- `hosts`: `field` is a form field where the operator may type the addresses the release connects from (addresses,
  networks such as `10.0.0.0/24`, host names, or `*` for any). Blank: the internal addresses of the Kubernetes nodes, as
  KDPS reads them; pod networks are added only when typed (they matter only when pods reach the platform without address
  translation). With neither, the deploy is refused. The addresses are not recorded.
- `actions`: what is given, each with a unique `key` (lower-case letters, digits, `-`), a `kind`, an optional `label`
  and an optional `when` (a form field path; the action applies only while it is true; `path=value`: only while the
  field holds that value, e.g. `accessControl.type=ranger`; a list: all of them). `sameAsContext` (`{"field": <form field>,
  "contextField": <capability.field>}`) applies the action only while the form leaves that target to the platform
  context (the field blank, or the context's own value): an override pointing elsewhere gets a notice naming the
  settings to make there by hand instead. An action that stops applying
  on an upgrade (its `when` turned off, a group removed) has what KDPS added for it taken back. A redeploy without the
  service form (resync, security refresh, autoscaling, GitOps catalog save) reads each `when` field it does not carry
  from the release's values, and the options recorded with the release (`recordWithRelease` form fields) from the
  release's record, so it never takes back what the last deploy gave.

Templates: `{{releaseName}}`, `{{namespace}}`, `{{realm}}`, `{{account}}`, `{{proxyHosts}}`, `{{groups.<name>}}`,
`{{form.<path>}}` (the form value, a list joined with commas), `{{context.<capability>.<field>}}` (the resolved
platform context). `{{a|b}}` takes the first that is not blank. `{USER}` (single braces) is Ranger's macro, left as is.
Where a resource or a property name must be the release's own (below), only the forms listed there are accepted.

Kinds (`ambariConfig`, `ambariTrustedProxy`, `rangerPolicies`, `storageAccess`), and what KDPS accepts in each (anything else refuses the deploy, with the rule broken):
- `ambariConfig`: `configs` maps a configuration type of the cluster to properties. A property is one of:
  - a proxy-user property of the release's own account in one of the types KDPS allows, exactly
    `ranger-admin-site/ranger.proxyuser.{{account}}.hosts|groups` or
    `ozone-httpfs-site/httpfs.proxyuser.{{account}}.hosts|groups` or
    `application-properties/atlas.proxyuser.{{account}}.hosts|groups` (Atlas): `.hosts` set to exactly `{{proxyHosts}}`, `.groups`
    set to exactly one `{{groups.<name>}}` (no `.users`, which would let through users without the group check).
    Allowing another type is a change of KDPS;
  - a shared switch with its one value: `ranger-admin-site/ranger.authentication.allow.trustedproxy` = `true`, or
    `polaris-application-properties/polaris.realm-context.require-header` = `false` (Polaris then serves requests
    without its `Polaris-Realm` header, which Trino's Iceberg REST catalog cannot send, in its only realm; left as it is,
    with a notice in the wizard and the log, while `polaris.realm-context.realms` lists several realms, since the header
    is what separates them; Trino's definition asks for it only when "Let KDPS turn off Polaris's realm header
    requirement" is ticked, off by default). The trusted-proxy switch is never recorded nor taken back, other
    releases may rely on it. The Polaris switch is recorded with each release that needs it, with the value KDPS
    found, and put back (with a proposed Polaris restart) once no recorded release needs it, only while it still holds
    the value KDPS wrote;
  - an entry added to a list property, `{"addEntry": ..., "separator": ...}`:
    `ranger-ugsync-site/ranger.usersync.group.based.role.assignment.rules`, separator `&`, entry
    `ROLE_ADMIN_AUDITOR:g:{{groups.<single input>}}` only; and
    `infra-solr-security-json/infra_solr_ranger_audit_service_users`, separator `,`, entry `{{account}}` only (Ambari
    Infra Solr accepts Ranger audit events only from the users listed there; Infra Solr is restarted). The other entries
    stay as they are; an empty optional group adds nothing. An entry KDPS added is taken back on untick or uninstall; one
    that was there already is left alone.

  Only for the cluster this Ambari manages: with another platform context the wizard says what to set there by hand.
- `ambariTrustedProxy`: `groups` is exactly one `{{groups.<name>}}`. KDPS sets `ambari.tproxy.authentication.enabled`
  (shared, never taken back) and the account's `.hosts` ({{proxyHosts}}), `.users` and `.groups` in Ambari's
  `tproxy-configuration`. KDPS writes `.users=*`: Ambari accepts a proxied user only when the user and one of its groups
  match, so whoever holds the release's keytab can act in Ambari as any member of the chosen groups, with that member's
  Ambari rights, from the chosen addresses. Ambari reads the change at once: no restart.
- `rangerPolicies`: policies kept by name in the Ranger service of `serviceType` (`ozone`, `hdfs`, `trino` or `atlas`): the context's
  `ozone.rangerServiceName` or `hadoop.hdfsRangerServiceName`, unless `serviceNameField` names a form field the operator
  filled in. KDPS checks the service is of that type. `keepWithData: true` marks policies that let people reach data the
  release leaves behind (see Uninstall). Each policy: `name` (letters, digits, spaces, `.`, `_`, `,`, `(`, `)`, `-`),
  `description`, `resources` (a list of values, or `{"values": [...], "isRecursive": true}`) and `items`: `users` may hold
  only `{{account}}`, `groups` only `{{groups.<name>}}`, `accesses` only those of the type (ozone: read, write, create,
  list, delete, read_acl, write_acl; hdfs: read, write, execute), `delegateAdmin` only on an item naming the account
  alone; no roles. Resources must be the release's own, checked on the templates before anything is rendered:
  - an Ozone policy names its `volume` as exactly `{{account}}`, or a name followed by `-{{namespace}}` or
    `-{{account}}` (no form value, no fallback: the account is the release's alone, so is the volume); never `s3v`, a
    name Ozone refuses, or a volume another release's policies are on. Buckets and keys below it are free;
  - an HDFS `path` is a fixed directory of the definition followed by `/{{account}}`, or by `/{{namespace}}` only at
    or under a directory KDPS keeps for its releases (`/kdps`), never at or under one other users share (`/user`,
    `/tmp`, `/apps`, `/warehouse`, `/data`...), then fixed directories only: no other token, no wildcard, no `.` or `..`;
  - an Atlas policy goes in the Ranger service of the platform context's Atlas (`atlas.atlasRangerServiceName`, never a
    `serviceNameField`) and gives groups only (no user, no delegated administration) rights on what Atlas records of
    Hive: `entity-type` holds `hive_db`, `hive_table` or `hive_column` only, `entity-classification` and `entity` hold
    `*`, and at most one more resource holds `*`: none (accesses: entity-read, entity-update: reading an entity and
    changing its own attributes, such as a description), `classification` (entity-add-classification) or `entity-label`
    (entity-add-label). Never removing a classification or a label, creating or deleting an entity, anything on
    types, relationships, business metadata or Atlas's administration. Ranger's default policies hold `*` for the
    entity type, so a policy naming Hive's types stands beside them. As for Trino, the groups must be ones Ranger
    already knows: a name typed wrong is refused, never created. The service is the one Atlas's Ranger plugin
    reads; with the plugin off the deploy is refused, saying so. Ranger accepts one policy per set of resources in a
    service: a second release asking the same Atlas policies on the same cluster, or a policy of your own over the
    same three Hive types, makes the policies step fail with the conflict named (one release per Atlas holds them);
  - a Trino policy goes in the release's own Ranger service: the name KDPS gave its repository when it planned the
    deploy, never a value of the request (no `serviceNameField`), and never a service another release records as its
    repository (refused). It names one resource alone, `queryid` (accesses: execute) or
    `catalog` (show, use), with the single value `?*`, not recursive, and gives it to groups only (no user, no
    delegated administration): running queries and seeing catalogs, never anything on schemas, tables, columns, users,
    functions or system information. `?*` because Ranger refuses a second policy over the same resources as one already
    there (error 3010) and the service's default policies hold `*` for both; `?*` (one character or more) reaches every
    query id and catalog name all the same, and the default policies stay untouched. Trino's definition uses it for
    "Groups of people who use this Trino".

  KDPS names each policy `kdps:<cluster>/<namespace>/<release>: <name>` (the Kubernetes cluster's id; `:` and `/`
  cannot appear in a namespace) and ends its description with `(KDPS <cluster>/<namespace>/<release>)`; a description
  may hold neither form values nor `(KDPS`. A policy is the release's only when its name has that prefix and its
  description ends with the marker the prefix names: one made by hand, or by another release, is never changed, and
  the step stops naming it. A policy changed by hand (items, deny items, exceptions, conditions,
  validity schedules, priority, deny-all-else, zone, labels, enabled) is put back as KDPS wants it.

- `storageAccess`: read (`"access": "read"`) or read and write (`"readWrite"`) for the release's account on storage the
  platform context names: `locations` is a list of exactly `{{context.<capability>.<field>}}` each (Trino:
  `{{context.hive.warehouseDir}}`, `{{context.hive.externalWarehouseDir}}`), never a form value or a literal, so a
  definition cannot point at storage of its choosing. Each location becomes policies in the Ranger service that
  protects it (`hadoop.hdfsRangerServiceName` for `hdfs://`, `viewfs://` or a plain path; `ozone.rangerServiceName` for
  `ofs://` and `o3fs://`), as the `hive` user has on its warehouse and no more: on HDFS the path, recursively, with
  read, write and execute (read: read, execute); on Ozone read and list on the volume and on the bucket (Ozone checks
  them before a key) and read, write, create, list and delete on the keys under the location (read: read, list). No
  ACL rights, no volume or bucket creation or deletion. Whoever holds the release's keytab then reads and writes
  those files directly, outside table-level policies. These policies are shared between releases, one per location
  (every release on a warehouse needs the same files): named `kdps:storage/hdfs rw|ro: <path>`,
  `kdps:storage/ozone volume: <volume>`, `kdps:storage/ozone bucket: <volume>/<bucket>` and
  `kdps:storage/ozone keys rw|ro: <volume>/<bucket>/<prefix or *>`, their description ending with `(KDPS storage)`.
  A deploy adds the release's account to the policy (creating it when missing) and records that it did; turning the
  action off or uninstalling takes that account out, and only it, unless another release records the same account
  there; the last account out deletes the policy. A policy of that name without the marker is never touched, the
  accesses are put back to the fixed set when changed by hand, and a policy changed otherwise outside KDPS (deny
  items, another item, groups, roles, conditions...) is refused with a message naming it, nothing changed. Another policy over the same resources (Ranger error
  3010, such as one an administrator made) stops the deploy with a message naming it. Details, concurrency included,
  in RANGER_POLICIES_AND_TAGS.md (Trino's storage rights). A location the context leaves blank, one KDPS cannot grant on (the root or a
  directory right under it, a wildcard, `..`, `s3a://`), or a file system Ranger does not protect on the context (its
  plugin off) gives nothing and a notice in the wizard and in the operation log: HDFS or Ozone permissions then apply.

How it runs:
- Before the deploy is submitted, the wizard asks the server what would change (`POST commands/helm/platform-grants/preview`:
  the settings by cluster service with their value before and after, Ambari's own settings, the policies, the notices
  and the refusal, if any). When a cluster service would have components restarted (below), it shows one dialog,
  "Automatically restart outdated services": each service by the name Ambari shows, all ticked, with select all and
  the changes of each. Nothing changes: no dialog. Policies and Ambari's own settings need no restart and are not in it.
- Two steps run before the chart: "Ranger: policies of the release" (each policy created when missing, updated when
  different, left alone when equal; those an earlier deploy made and no longer wanted are deleted), then "Ambari:
  settings of the release, and restarts". Each configuration type is read right before it is written, and written
  (one new version tagged `kdps-grants`, merged into the properties already there) only when one of its values differs
  and only while that version is still the current one: changed meanwhile, it is read again once, then the step stops
  with nothing written there. Ambari has no compare-and-set, so a change in the instant between that check and the
  write is still merged, not lost. Removing one of Ambari's trusted-proxy properties replaces that category from a read
  made right before. Then each changed service that was left ticked has restarted, in one Ambari request the step
  follows to its end in its log: its running components that read a changed type, whether or not Ambari marks them
  as waiting for a restart (`ranger-admin-site`: Ranger Admin; `ranger-ugsync-site`: Ranger Usersync;
  `ozone-httpfs-site`: Ozone's HttpFS gateway; `application-properties`: the Atlas server (Ambari also marks Oozie
  and Sqoop, which list that type, as waiting for a restart: KDPS restarts Atlas only), as the ODP stack declares them; Ambari's REST API does not serve
  these declarations, so KDPS keeps them for each type it may change), and every component Ambari marks as waiting
  for a restart (as its "Restart all required" does, so also for changes made earlier by others). Ambari sets those
  marks a little after a write, and never for some components (Ranger Admin after `ranger-admin-site`): KDPS reads
  them again for up to about 15 seconds, until they cover the components that read the changed types. A service with
  no such component running is not restarted (its settings apply at its next start) and is not in the dialog. An
  unticked service is written, not restarted. A deploy that changes nothing writes nothing and restarts nothing.
- What is recorded with the release is only what KDPS added or changed: a property it wrote (with a short hash of the
  value it wrote), an entry it added, a trusted-proxy property it wrote, the policies it keeps, the groups chosen. A
  property or an entry that already had the wanted value is not recorded, and so is never taken back. Each change is
  recorded before it is written, so that a step that fails half-way still has it taken back; when it cannot be
  recorded (the record cannot be stored, or would no longer fit), the change is not made and the step stops saying
  so. A write refused because the settings changed meanwhile withdraws what it recorded before reading again. A
  deploy whose record would not fit what a release can record is refused before anything is written.
- The platform context the deploy names must still exist and be readable, at deploy and at uninstall; KDPS never falls
  back to the managed cluster.
- Ranger is reached with what KDPS already uses: through the Ambari server (`ranger_policy`, `namedPolicies` mode, with
  the Ranger administrator Ambari holds) for a managed context, with the context's own Ranger administrator for an
  external one. Ambari is reached with the deploying user's session. No new credential is stored. The steps log the
  properties they set and the policies' names, never a secret.

Uninstall: with "Remove access and credentials" (the default), what KDPS recorded is taken back: a property only while
it still holds the value KDPS wrote (one changed since by someone else stays), an entry from its list, the trusted-proxy
properties, the policies (only those carrying the release's marker), except those marked `keepWithData`, which are
listed as kept: removing them would leave the data in the volume unreachable. "Remove everything" deletes those too.
"Keep everything" changes nothing. Shared switches stay; so does what another release of the same account records, or a
policy name another release records. When settings are taken back, the same restart dialog is shown first; restarts
then run as Ambari background operations. Data volumes, buckets and files are never deleted.

## OpenShift SCCs
`openshiftScc` lists `{ "scc": "<name>", "serviceAccounts": [...] }` entries for pods that the default `restricted-v2` SCC refuses (a pinned UID/GID, root). Name only the service accounts that need the SCC, never the whole project; `{{releaseName}}` is expanded. Ignored on plain Kubernetes. On OpenShift:
- A direct deploy first checks whether each service account may already use its SCC (LocalSubjectAccessReview, then PodSecurityPolicySubjectReview for grants in the SCC's own users/groups). When all may, nothing is written.
- Otherwise it grants them only when the account may (`bind` on ClusterRole `system:openshift:scc:<scc>`, or `use` of the SCC, in the project), through one RoleBinding per release and SCC: `kdps-scc-<scc>-<release>` (hashed to 63 characters), labelled `app.kubernetes.io/managed-by=ambari-kdps`, `ambari.clemlab.com/release` and `ambari.clemlab.com/scc`. It only ever adds subjects, never deletes, and leaves the shared `kdps-scc-<scc>` binding of earlier versions alone.
- A service account that may use its SCC only through a binding KDPS made for another release, or the shared binding of earlier versions, gets the release's own binding as well when the account may grant it. When it may not, the deploy goes on and its log warns, naming that binding and the `oc adm policy add-scc-to-user` command that gives the release a grant of its own.
- When the account may not, the deploy stops with both remedies: the platform team's `oc adm policy add-scc-to-user` command, or the one-time project grant that lets the account bind the SCC ClusterRoles (ClusterRole `kdps-grant-scc`).
- A GitOps deploy started from KDPS runs the same preparation as a direct deploy (AMBARI-742): it checks, grants when the account may, and otherwise stops before anything is committed to Git.
- Uninstall deletes the release's labelled RoleBindings once the release is gone, and lists `oc adm policy remove-scc-from-user` commands for grants KDPS did not make. The other KDPS releases of the project (from their recorded service) keep what they use: their service accounts are never in those commands, the shared `kdps-scc-<scc>` binding is suggested for deletion only once none of them depends on it, and a binding of the uninstalled release that is another release's only grant is first handed over to that release's own binding, when the account may grant it, or else kept, with the commands that grant it to that release and then delete it.

## Dynamic values and required ConfigMaps
- `dynamicValues`: lets you generate values server-side based on templating/external discovery.
- `requiredConfigMaps`: instructs the backend to create/update ConfigMaps before deploy.

## Discovery and bootstrap notes
- Monitoring discovery/auto-bootstrap: The backend will attempt to ensure kube-prometheus-stack exists (using configured/first repo or default Harbor settings). Discovery returns `namespace`, `release`, `url`, plus `state/message` of the bootstrap.
- Service discovery (Ambari): `service-select` with `serviceType` fetches from Ambari APIs. Ensure `client.api.url`/`ambari.cluster.preferred` are set if auto-discovery fails.

## Excluding helper fields from values
Any field with `excludeFromValues: true` is not sent to Helm. Use this for lookups (service-select, monitoring discovery) and helper inputs. Bindings should reference the desired variable or a sibling field that you populate from the helper.

A variable reads such a field by its own name (`"from": {"type": "form", "field": "<field name>"}`), not by the chart path the binding writes to: the form state holds the field under its name. Give it a `seedFromValue` when a binding copies it into the values, or an upgrade shows the default and overwrites what runs.

## Replayable actions
`replayableActions` lists post-deploy steps the operator can run again from the release row on the Releases page (`key`, `label`, `endpoint`). Add `"warnUnlessValueTrue": {"path": "<values path>", "message": "..."}` to ask the operator to confirm first when that value of the deployed release is not `true` (e.g. re-registering Ranger TagSync on a release that has it turned off).

## Secrets
A password or key must reach the pods from a Kubernetes Secret, never from a ConfigMap or a plain `value:` of an
environment variable: anyone allowed to read ConfigMaps or Deployments in the namespace (the OpenShift `view` role)
could read it there. Bind such fields to a values key the chart keeps in a Secret (Superset `extraSecretEnv`, Trino
`polarisCredential`, the security profile's `global.security.auth.*` credentials), mark the field
`excludeFromValues` when the chart does not read it under its own name, and add `seedFromValues` so an upgrade keeps
it. Do not template a secret into a configuration line (`additionalConfigProperties[]`): reference an environment
variable read from a Secret instead (`${ENV:NAME}` in Trino). When only a later chart keeps the value in a Secret,
declare that version in `secretChartVersions`, and say so in the field's help.

### Generated credentials
A chart default such as admin/admin, or a database password written in the chart's values, is the same on every
release. Declare such credentials in `generatedSecrets` instead: before the Helm install (or the GitOps commit, or a
chart upgrade from the Releases page), KDPS creates each Secret in the release namespace with random values (letters
and digits), reads them back on every later deploy, and passes only the Secret's name to the chart. The Secret is not
part of the Helm release, so an uninstall leaves it and a reinstall on the kept volumes finds the passwords its
databases were initialized with.

```json
"generatedSecrets": [
  {
    "key": "database",
    "secretNameTemplate": "{{releaseName}}-superset-db",
    "label": "the passwords of the Superset PostgreSQL database",
    "chartVersion": ">=0.12.50",
    "dataVolume": "data-{{releaseName}}-postgresql-0",
    "keys": {
      "password": {
        "adoptFrom": [{ "secret": "{{releaseName}}-postgresql", "key": "password" }],
        "keptByVolume": true,
        "formerDefault": "superset"
      },
      "postgres-password": { "adoptFrom": [{ "secret": "{{releaseName}}-postgresql", "key": "postgres-password" }] },
      "connection": { "template": "postgresql://superset:${password}@{{releaseName}}-postgresql:5432/superset" }
    },
    "values": { "postgresql.auth.existingSecret": "{{secretName}}" },
    "notice": "..."
  }
]
```
- `secretNameTemplate`: the Secret's name (`{{releaseName}}`, `{{namespace}}`). Pick a name the chart does not use.
- `keys`: each key gets a random value (`length`, 32 by default) the first time, unless `adoptFrom` finds one first:
  the key of another Secret, e.g. the one the chart created for its database before it read this one, so a release
  installed before keeps the password its database runs with. A `template` key is made of the others instead
  (`${key}` is the URL-encoded value of that key) and follows them.
- `dataVolume`: the database's volume claim. The database keeps the passwords it was initialized with, so when the
  claim exists and a key is found neither in the Secret nor where `adoptFrom` points:
  - a `keptByVolume` key (the password the release signs in with) takes its `formerDefault`, the value the chart used
    to set for every release before it read the Secret: a release installed before, uninstalled (which deletes the
    chart's own Secret) and installed again still runs with it. Without a `formerDefault` the deploy is refused: a new
    password would lock the release out of its database. The operation log warns, on every deploy, while the Secret
    holds a `formerDefault`: anyone who reads the chart knows it.
  - any other key (e.g. `postgres-password`, which the release never signs in with) is generated, with a warning that
    the database keeps the value it was initialized with.

  When KDPS cannot read the claim (its account may not get `persistentvolumeclaims` in the namespace, or the API did
  not answer), it cannot tell a new install from a database initialized before: a `keptByVolume` key found nowhere
  refuses the deploy, and any other key is generated with a warning.

  A refused deploy, like one whose Secret cannot be written, runs none of its steps: its operation ends failed with
  the reason, and it cannot be resumed. Deploy again once the cause is fixed.
- `values`: chart values the deploy sets (dotted paths, list indexes allowed for lists the chart does not set itself):
  `{{secretName}}`, and `{{generated}}`, e.g. to set the password of an account created before
  (`init.adminUser.resetPassword`). It is `true` from the deploy that generated a value until a deploy that carried it
  succeeds (the Secret carries the annotation `ambari.clemlab.com/pending-apply` meanwhile), so a deploy that failed,
  was refused or waits for its GitOps merge does not leave the chart's default password in place. Later deploys get
  `false` and leave the account alone. Use it only when the chart sets the value on every deploy that carries it and
  the application never gives the account its default back by itself. Otherwise set the value to `true`, so every
  deploy sets it: OpenMetadata's administrator Job runs in basic authentication only, and OpenMetadata clears the
  administrators' passwords while it runs with another mode, then gives them its default once basic authentication
  is back.
- `chartVersion`: the chart versions that read the Secret. With an older chart nothing is created and the operation
  log warns that the release keeps the credentials of its chart.
- `when`: a values path that must be true, e.g. `dependencies.enabled` for a bundled component.
- `notice`: what the operator is told in the operation log and when the deploy ends (`{{secretName}}`,
  `{{namespace}}`, `{{readCommand}}`, the command that prints the first key), e.g. where to read an administrator
  password. Never put a value in it.

## Common patterns
- **Conditional display:** Use `condition` to hide/show fields based on another field’s value.
- **Optional catalogs/secrets:** Combine `variables` + `skipIfVarEmpty` to avoid emitting empty sections.
- **Overrides vs. discovery:** Provide a discovery field plus a manual override; in bindings, prefer the override when non-empty.
- **Mount-backed paths:** Use `mountKey` and `mountPath` sources to build consistent data/log paths without hardcoding.

## Testing checklist
- Form renders without React hook order issues (watch conditions).
- Submit payload includes all required fields; helper fields marked `excludeFromValues` don’t leak.
- Bindings produce the expected `values.yaml` (check the preview in the wizard).
- Optional sections disappear when inputs are empty (`skipIfVarEmpty`).
- Discovery endpoints reachable (Ambari/K8s/monitoring); handle offline cases gracefully.

## Adding a new service
1. Copy an existing `service.json` as a base.
2. Set `label`, `chart`, `repoId`, and defaults.
3. Define `form` fields (group logically).
4. Map `variables` from form/discovery.
5. Add `bindings` to populate Helm values; use `skipIfVarEmpty` for optional pieces.
6. Declare `mounts`, `dependencies`, `ranger`, `requiredConfigMaps`, `dynamicValues` if needed.
7. Verify with the wizard preview and a dry-run install.
