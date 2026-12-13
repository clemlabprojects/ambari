<!--
Licensed to the Apache Software Foundation (ASF) under one
or more contributor license agreements.  See the NOTICE file
distributed with this work for additional information
regarding copyright ownership.  The ASF licenses this file
to you under the Apache License, Version 2.0 (the
"License"); you may not use this file except in compliance
with the License.  You may obtain a copy of the License at

    http://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# Ranger policies and tag flows for Trino (KDPS)

How tags set in OpenMetadata or Atlas end up as Ranger rules on a KDPS Trino release, and how an
operator creates Ranger policies from KDPS without opening the Ranger console.

## 1. The chain

```
OpenMetadata tag ──TagSync (OpenMetadata source)──▶ Ranger tag store ──▶ tag policies ──▶ Trino plugin
Atlas classification ──TagSync (Atlas source)──────▶ Ranger tag store ──┘
```

Ranger stores a tagged *resource* with the shape of the component it belongs to. For Trino that is
`catalog / schema / table / column`. OpenMetadata names every asset `service.database.schema.table.column`,
so the mapper that turns an OpenMetadata asset into a Ranger resource only works when the OpenMetadata
service **is a Trino service**: `trino-sec.tpch.sf1.customer.name` becomes
`catalog=tpch, schema=sf1, table=customer, column=name`. A Hive service (`hive-clemlabtest.default.customer`)
would produce `catalog=default`, which matches nothing in Trino.

That is why the OpenMetadata wizard registers the Trino release itself (section 2).

## 2. OpenMetadata wizard — "Enable Trino base ingestion"

Group *Base Metadata Ingestion (Hive / Trino)*:

| Field | Meaning |
|---|---|
| Enable Trino base ingestion | KDPS registers the coordinator selected under *Trino Coordinator* as an OpenMetadata **Trino** service and schedules a metadata ingestion. |
| OM database service name (Trino) | Blank = `trino-<release>` (a release already named `trino…` is used as-is). |
| Trino ingestion schedule | Cron, default every 12 h. |
| Catalog / schema include patterns | Optional regexes. The `system` catalog is always excluded. |

What KDPS does at deploy time:

1. Resolves the KDPS Trino release behind the coordinator Service and refuses at submit when that
   release has no KDPS service user (`kdps.serviceUser.enabled`, chart ≥ 1.43.13) or HTTPS off.
2. Writes the TagSync mapping into the release values: `ranger.tagSync.trinoIngestionServiceFqn`
   (the OpenMetadata service) and `ranger.tagSync.rangerTrinoServiceName` (the Trino release's Ranger
   repository, `ranger.serviceName`, default `<release>-<namespace>`). Ranger TagSync then uploads the
   tags to the right repository instead of a non-existent `<service>_trino`.
3. Grants the `kdps` service user metadata-only rights on the Trino repository through the Ambari
   `ranger_policy` action: `queryid execute`; `catalog show,use`; `schema show`; `table show`;
   `column show` (without it Ranger hides every column and tables arrive without columns);
   `information_schema` and `system.metadata` `select`. No data read is granted.
4. Registers the OpenMetadata service (basic auth with the service user over **verified** HTTPS: the
   coordinator certificate comes from the Ambari internal CA, which the ingestion pods trust) and the
   pipeline, deploys it and triggers the first run.

Releases page → *Re-register Trino ingestion* / *Re-register Hive ingestion* replay these steps from
the deployed values.

The Hive base-ingestion service name defaults to `hive-<cluster>` (the platform context's cluster),
and the Atlas federation target list follows it when left blank.

### Hive access of each identity

On the context's Hive Ranger repository, each service identity gets the following access:

| Identity | Access | Why |
|---|---|---|
| OpenMetadata ingestion (`oma-ing-<namespace>`) | `select` on every database, table and column | Ranger's Hive plugin authorizes describing a table and `SHOW CREATE TABLE` as `select`. Without it, tables arrive without columns, views without their definition and lineage, and the column-level tags that OpenMetadata passes to Ranger (and on to Trino) have no columns to land on. `select` also lets the account read Hive data, so treat `oma-ing-<namespace>` as a privileged service account. |
| Superset's Hive connection | none | Every query, and the schema and column reflection, runs as the logged-in user (impersonation), so Ranger authorizes that user. |
| Trino's Hive catalog | `select` on every database, table and column | The Hive metastore authorizes the identity Trino connects as, and Trino cannot act as the end user there; the end user is still checked by Trino's own Ranger policies. |

#### Narrowing the OpenMetadata grant

To stop `oma-ing-<namespace>` from reading Hive data, replace its `select` with `read` in Ranger and set
`xasecure.hive.describetable.showcolumns.authorization.option=show-all` on the Hive Ranger plugin (in
`ranger-hive-security`, then restart Hive) so tables keep their columns. View definitions, and the lineage
OpenMetadata builds from them, are still authorized as `select` whatever that option says: grant
`select` on the views only to keep them. KDPS adds its grant again on a redeploy or a re-registration of
the Hive ingestion and never takes access away, so remove the `select` it re-adds after each one.

## 3. The Atlas tag sync account of a Trino release

The tag projector of a Trino release ("Sync Atlas tags to Trino", chart `tagSync`) writes tags into
Ranger with an account of the release's own: `kdps-tagsync-<namespace>_<release>_<hash>`, an
internal Ranger user with a password KDPS generates on every deploy that carries Ranger wiring (below).
The projector runs, and the release gets an account, only when tag sync is on **and** access control is
`Ranger` (`accessControl.type: ranger`), the same test as the chart's CronJob; with access control
disabled, an account an earlier deploy gave the release is taken back.
`<hash>` is a short hash of the KDPS instance (a random id KDPS keeps in its settings), of the
Kubernetes API server URL and of the platform context. Releases of the same name deployed by two KDPS
that use the same Ranger therefore get different accounts, even when both reach their cluster at the
same URL (`https://kubernetes.default.svc` in-cluster, `https://api.crc.testing:6443` on every CRC) and
name their platform contexts alike; and a release moved to another platform context gets another
account even when both contexts reach the same Ranger. The account is recorded on the platform context
whose Ranger it was created on: a deploy naming a context deleted from KDPS falls back to the managed
cluster, and so does its account. The managed cluster is the same context whether a deploy names the
default context or none. The underscores
cannot occur in a namespace or a release name, so no two releases share a name. The account's Ranger
description names the release it belongs to, and KDPS neither resets nor disables an account whose
description names something else.

Only that account reaches the release's project, as the Secret `<release>-tagsync-ranger` (`user`,
`password`); `tagSync.ranger.url` and `tagSync.ranger.existingSecret` point the chart at it. The
platform context's Ranger administrator credentials never leave KDPS. KDPS also records, in the view,
which account it gave each release and on which platform context: that record, not the Secret, decides
what is disabled later, so editing or deleting the Secret in the project changes nothing.

* **Managed context**: the Ambari server, which holds the Ranger administrator, creates or resets the
  account (`ranger_plugin_repository` in user-only mode). `tagSync.ranger.url` comes from the context or
  from `admin-properties/policymgr_external_url`.
* **External context** (CDP, manual) with Ranger administrator credentials: the view creates or resets
  the account in that Ranger directly. With auto-configuration off for the context, KDPS creates no
  account and the deploy is refused unless the values name the operator's own Secret (below).
* **Your own account**: values naming another Secret in `tagSync.ranger.existingSecret` (keys `user` and
  `password`) make KDPS create nothing; it only fills in `tagSync.ranger.url` when it is empty. Give
  that Secret a name other than `<release>-tagsync-ranger`, which KDPS keeps for the accounts it
  creates. A Secret of that name that KDPS did not write (it lacks KDPS's `managed-by: ambari-k8s-view`
  annotation and `app.kubernetes.io/managed-by: kdps` label) is still treated as yours: KDPS neither
  replaces nor deletes it.
* A context without Ranger is refused at submit.

Only a deploy that carries the Ranger wiring of the service definition gives the release its account
and a new password: **Upgrade / Config** on the Releases page, or the install wizard, with a platform
context selected. **Resync / restart**, **Refresh security profile**, **Worker autoscaling** and an upgrade
from the YAML editor carry none: while the values keep tag sync on with KDPS's Secret, the release keeps
its account and password as they are; with tag sync off, or values naming your own Secret, the account
is taken back (below).

**The account is a Ranger administrator.** Ranger lets only `ROLE_SYS_ADMIN` import tags
(`importServiceTags`, and every other tag-store write); it has no narrower role and no per-repository
right for it, so the account holds that role. Anyone who can read Secrets in the release's project can
sign in to the platform context's Ranger with it and do anything a Ranger administrator can, such as
change any policy or create other users. Grant the right to read Secrets in that project only to people
you would make Ranger administrators, or leave tag sync off. A new password on every deploy, and
disabling the account when the release stops using it, end access through this account; they do not
undo what was done with it.

**When KDPS takes the account back.** The account is disabled (status disabled, role `ROLE_USER` only,
a password nobody is told; Ranger keeps it, so its audit trail still names it) and the Secret deleted:

* on **uninstall**;
* on a **deploy that gives the projector no KDPS account**: tag sync turned off, values naming your own
  Secret, or a context with auto-configuration off (the deploy is then refused, and the message says
  what was taken back); the deploy log says what was done;
* when a **first install is refused** after the account was created, or **fails or is canceled before
  the release is installed** (no Helm release, nothing committed to Git), since there is then no release
  to uninstall; resuming the failed deploy gives the account again, with a new password. While a Helm
  call of a canceled deploy still runs, KDPS waits for it (up to 30 minutes) before deciding. A deploy
  interrupted by a restart of the Ambari server is failed when the view starts again, and its account
  taken back the same way. Only the deploy the account was last given to takes it back: when the release
  is deployed again in the meantime, the new deploy keeps it, and takes it back should it end without
  installing the release;
* when a deploy gives the release an account under another name (another platform context, another
  Kubernetes API server URL), the previous one is disabled.

When the account cannot be disabled (Ranger unreachable, no administrator access, an Ambari request
that timed out), the deploy or the uninstall still completes and says which account to disable by hand:
in the deploy log, or in the `tagSyncCleanup` note of the uninstall, shown on the Releases page. KDPS
keeps the account recorded, tries again on the next deploy or uninstall of the release, and says so
again each time until it succeeds. An account on a platform context deleted from KDPS, which KDPS can
no longer reach, or one not found where KDPS created it, is reported once.

**Releases deployed by earlier KDPS versions.** Their `<release>-tagsync-ranger` Secret holds either the
account `kdps-tagsync-<release>` (managed context), or, on an external context, **the context's own
Ranger administrator account and password**. Redeploy each such release with **Upgrade / Config** on
the Releases page, its platform context selected, whatever its tag sync setting: with tag sync on, the
Secret then holds the release's new account; otherwise it is deleted. Either way the old
`kdps-tagsync-<release>` account is disabled, and a copied administrator account is reported in the
deploy log (or in the refusal of a context with auto-configuration off).
Then **change the password of that administrator account in Ranger and on the platform context**:
anyone who could read Secrets in the project may have kept a copy. Uninstalling such a release instead
disables the old `kdps-tagsync-<release>` account, or, for a copied administrator account, deletes the
Secret and gives the same advice in its `tagSyncCleanup` note. The `kdps-tagsync-<release>` account was
shared by every release of that name: redeploy the others too, since it no longer logs in once one of
them has been redeployed. Resync / restart, Refresh security profile and Worker autoscaling leave the
Secret of a release that still syncs tags as it is, and their deploy log says to use Upgrade / Config.
The old `kdps-tagsync-<release>` account is disabled on the Ranger of the platform context the release
was deployed on before the redeploy, even when Upgrade / Config moves it to another context; if that
Ranger has no such account, the deploy log says so, and the account must be disabled by hand where it is.

**Releases uninstalled with an earlier KDPS version.** Uninstalling a release never deleted its
`<release>-tagsync-ranger` Secret before this version, and nothing KDPS does now finds those leftovers
(only a new install of the same name in the same project does). For every Trino release that ever had
tag sync on:

1. List the leftover Secrets in every project, for example `oc get secret -A | grep tagsync-ranger`
   (or `kubectl get secret -A | grep tagsync-ranger`), and delete those of releases that no longer exist.
2. In the Ranger of the managed cluster, disable the `kdps-tagsync-<release>` users (no underscore in
   the name: earlier versions created them) of releases that are no longer installed (Ranger → Settings →
   Users: set them disabled and remove their administrator role).
3. Change the Ranger administrator password of **every external platform context that ever had a Trino
   release with tag sync on**, in Ranger and then on the platform context in KDPS, whether or not those
   releases are still installed: earlier versions copied it into their projects.

## 4. Tag services

Tags flow *into a tag service*, and a tag policy applies to every repository linked to that tag
service. Ranger links a repository created without `tagService` to a default service named `tag`,
which nothing else uses. KDPS therefore links every Trino repository it creates (Ambari path and
direct-REST path) to **the Hive repository's tag service** (`<cluster>_tag` on an Ambari cluster), and
moves an existing repository still sitting on `tag` on its next deploy. `RangerPlugin/tagService` on
the Ambari API overrides the choice.

### A person's groups in Trino

Trino has no group provider in a KDPS release, so it knows no group of the person who signs in. The release's
Ranger plugin takes the groups from Ranger itself instead: `ranger.plugin.trino.use.rangerGroups=true` and
`ranger.plugin.trino.use.only.rangerGroups=true` in `ranger-trino-security.xml`. The plugin downloads Ranger's user
store (the users and groups Ranger Usersync reads from the directory) beside its policies, and a person's groups are
those Ranger has for that user name, and only those. Rules given to a group (access, row filter, mask, tag rules)
then apply in Trino as they do in Hive, with the groups Ranger shows. A Kerberized plugin downloads the store from
Ranger's secure endpoint: KDPS names the plugin's account in the Ranger service's `userstore.download.auth.users`,
next to `policy.download.auth.users`. This fails closed: until the plugin has the store (Ranger unreachable, the
download refused, a Ranger older than 2.5 that has no such store), a person has no group, so a rule given to a group
matches nobody; a rule naming the user still applies. What follows from it:

- The store is the platform's whole map of users to groups, not only the release's people: the release's account may
  download it, so whoever holds the release's keytab (anyone allowed to read its Secret) can read that map.
- A person removed from a group in the directory keeps the group in Trino for up to Usersync's next run plus about 60
  seconds, the plugin's polling interval for the store (`userStoreRefresherPollingInterval`, 60 s by default; not the
  policy refresh interval).
- The plugin keeps the store in its cache directory in the pod (`<policy cache dir>/<app>_<service>_userstore.json`)
  and uses that copy after a restart while Ranger is unreachable, as it does with policies.
- User names are matched exactly, case included: the name Trino signs a person in with must be the one Usersync gives
  that person, as for rules naming users.
- On a cluster without Kerberos KDPS does not set up the store download, and people get no groups.

No secret is added: the plugin uses the login it already has for its policies.

## 5. Creating policies from KDPS

Releases page → *Ranger policy…* on a Trino release opens a form:

* **Applies to**: a Trino resource (`catalog / schema / table / column`, `*` allowed) or everything
  carrying a **tag** (the tag as Ranger stores it — OpenMetadata `PII.Sensitive` arrives as `Sensitive`).
* **Policy**: allow access (pick access types), mask a column (Ranger mask types; `CUSTOM` takes a
  Trino expression over `{col}`), or filter rows (SQL predicate).
* **User / Groups**: one Ranger user and/or a comma-separated group list (`public` = everyone).

Resource policies are created on the release's repository; tag policies on its tag service, with the
component-prefixed spellings Ranger expects there (`trino:select`, `trino:MASK_HASH`). On a managed
context the request goes through the Ambari `ranger_policy` action; on an external context straight to
the context's Ranger. A policy name that already exists is appended to (for masks and filters, the
item of the same principals is replaced). Trino applies new policies within its refresh interval.

REST equivalent: `POST …/helm/releases/{ns}/{release}/actions/ranger-policy` with the body described
in `CommandService.createReleaseRangerPolicy`.

### Policies a service definition gives its release

A definition's `platformGrants` (service-json.md, "Platform grants") makes KDPS keep named policies for the release's
own account in an Ozone or HDFS Ranger service, such as the Clemlab Assistant's seven policies on its volume. Unlike
the grants above, these are found by name, `kdps:<cluster>/<namespace>/<release>: <name>`, and each carries
`(KDPS <cluster>/<namespace>/<release>)` at the end of its description (the marker the name's prefix names): created
when missing, updated when different (deny items,
exceptions, conditions, schedules, priority, deny-all-else, zone or labels added by hand make it different), untouched
when equal. A policy of that name whose description does not end with that marker is never updated or deleted: the step
stops naming it. No other policy is read or changed. One whose resources another policy already covers exactly is refused by Ranger
(error 3010): the step stops with "Ranger already has the policy '<name>' over the same resources...", to be resolved by
giving the account what it needs in that policy, or removing it (for one made by hand or by a playbook earlier). On a
managed context they go through the Ambari `ranger_policy` action (`namedPolicies` mode, below), on an external one
straight to the context's Ranger with its administrator. Uninstalling removes them, except those marked `keepWithData`
unless the uninstall removes everything.

### People who use a Trino release

A new Trino release's Ranger service holds rules for Trino's own accounts only, so every statement of a person is
refused ("Access Denied: Cannot execute query"). The Trino wizard asks for "Groups of people who use this Trino"
(with Ranger access control). For those groups KDPS keeps two policies of its own in the release's Ranger service:

| Policy | Resource | Accesses |
| --- | --- | --- |
| `kdps:<cluster>/<namespace>/<release>: people run queries` | `queryid` = `?*` | execute |
| `kdps:<cluster>/<namespace>/<release>: people see catalogs` | `catalog` = `?*` (alone) | show, use |

Nothing on data: what the people may read or change is up to the operator's own policies on catalogs, schemas, tables
and columns (or tags). `?*` matches every query id and every catalog name; it is not `*` because Ranger refuses a second
policy over exactly the same resources as the service's default `all - queryid` and `all - catalog` policies (error
3010), which KDPS leaves as they are. The policies carry the release's marker, are written again only when they differ
(a second deploy writes nothing), and go at uninstall, before the release's Ranger service itself. Left blank, nobody
but Trino's own accounts may run queries. Upgrade/Config shows the groups of the last deploy; emptying the field
removes the two policies, so nobody but Trino's own accounts may run queries again. The groups must be ones Ranger
knows (Usersync): a name Ranger does not know is refused with a message naming it, never created. The groups are
those Ranger knows, through Usersync, which is also where Trino takes a person's groups from (above).

### Hive through Trino

Trino's Hive catalog reaches the Hive metastore as the release's own account, `trino-<namespace>`: it does not act
for the person (no metastore impersonation). The person's rights are decided once, by the policies of this Trino's own
Ranger service; Hive's Ranger then sees only Trino's account. So, through Trino:

- Hive's Ranger policies for people are not evaluated; Trino's are. A person allowed to read a table, or to create a
  view or a table, in Trino's service does it, whatever Hive's service says about that person, and the other way round.
- While the Hive catalog is on, KDPS gives `trino-<namespace>` `select` on `database=*`, `table=*`, `column=*` in Hive's
  Ranger service (added to the service's `all - database, table, column` policy as an item of the account's own, or in
  a policy `kdps-<release>-hive-read` when that one is gone): reading, as before.
- Writing is an option of the Hive catalog section, off by default (KDPS is used without the Clemlab assistant too):
  "Let Trino create and change tables in Hive". Ticked, the account also gets what the metastore's Ranger authorizer
  checks for creating, changing and dropping schemas, tables and views:
  - `create`, `alter` and `drop` on the same resources (Ranger's Hive mapping: CREATE SCHEMA/TABLE/VIEW are `create`;
    ALTER, an insert's new partitions and table statistics are `alter`; DROP is `drop`), only the accesses the account
    lacks being added;
  - `read` and `write` on the warehouse locations the context names (`url` = each location and `<location>/*`, in a
    policy of its own, never in the `all - url` policy, which covers
    every location; named `kdps:<cluster>:<namespace>:<release>: hive-url`, `:` being a character no cluster id,
    namespace or release name holds, and one Ranger accepts in the URL path the name is looked up in, where an encoded
    `/` is refused): the metastore checks them when a schema, a table or a partition names its
    location. When the context's warehouse locations change, the grant on the former ones is taken back first. A location
    KDPS gives no storage rights on (the root or a directory right under it, a wildcard, a space, `..`, a path without
    its file system) gets no url right, since Trino could not create tables there: with the box ticked, the wizard
    shows it red at Next on the Chart Settings step, naming the location and why; a deploy that does not come from the
    wizard (a redeploy without the form) skips that url right and says so in the step's log.

  The option is recorded with the release: a redeploy without the service form (Resync / restart, Refresh security
  profile, autoscaling, a GitOps catalog save) keeps it, and Upgrade/Config shows it as recorded. Only a deploy that
  carries the form with the box unticked unticks it: the write rights are then taken back at that deploy (step
  "Ranger: take back the service identity's Hive access", before the read grant) and `select` stays. On a platform
  context whose Ranger administrator KDPS stores (KDPS then acts with that account), only a KDPS administrator (the
  view's configuration right) may tick it: the box is greyed for the others, with the reason, and the server refuses it.
  Nothing else is ever given: no `all`, no grant or administration rights, nothing outside Hive's service. Each grant
  is recorded with the release and taken back at uninstall, at the first deploy with the Hive catalog off (its
  `select` included), or when writing is unticked, as far as KDPS may:
  - only the accesses KDPS added: an access the account already held when KDPS granted (given by hand), and that no
    release recorded, is recorded as found and never taken back (known when KDPS reaches Ranger with a stored
    administrator; through the Ambari server, whose grant does not say what was there, every access asked is taken as
    added);
  - none that another release records for the same account and service: that release's record holds it as its own,
    and its own untick or uninstall takes it back once nobody else records it. An access no other release records is
    taken back, so nothing is left behind without a record. The uninstall follows the same rule for every Ranger grant
    of the release.
- The metastore trusts the release account for reading Hive's metadata, and for writing it when the option is ticked:
  whoever holds the release's keytab (anyone allowed to read its Secret) has those rights, and, with the storage rights
  below, can read and write the files in the warehouses.
- The files are read and written by the same account, with the storage rights below: the Hive warehouses only. A table
  whose files lie elsewhere (an external table at its own location) needs an HDFS or Ozone policy for that account,
  and a `url` grant for it, written by an administrator.

### Trino's storage rights

Trino's Hive catalog opens table files itself, as `trino-<namespace>` (no impersonation), like the `hive` user. The
SELECT grant on the Hive repository (above) lets the metastore answer; reading and writing the files needs Ranger
rights on the storage too. The Trino definition's `platformGrants` (`storageAccess`) gives them while the Hive catalog
is on, on the Hive warehouses the platform context names (`hive.warehouseDir`, `hive.externalWarehouseDir`: for a
managed context `hive.metastore.warehouse.dir` and `hive.metastore.warehouse.external.dir` of hive-site, completed with
`fs.defaultFS`), as named policies in the HDFS service (`<cluster>_hadoop`, or `ranger.plugin.hdfs.service.name`) or the
Ozone service (`<cluster>_ozone`, or `ranger.plugin.ozone.service.name`) holding each:

| Storage | Resource | Accesses |
| --- | --- | --- |
| HDFS | the warehouse path, recursive | read, write, execute |
| Ozone | the volume | read, list |
| Ozone | the bucket | read, list |
| Ozone | the keys under the warehouse prefix (`<prefix>`, `<prefix>/*`; `*` for a whole bucket) | read, write, create, list, delete |

Nothing more: no ACL rights, no volume or bucket creation or deletion, no other path. These rights are on the files,
not on tables: whoever holds Trino's keytab reads and writes the warehouse files directly, outside the table-level
policies of the Hive and Trino services, as the `hive` user can.

**Shared policies.** Every Trino release on the same warehouse needs the same files, so KDPS shares these policies
between releases, one per location, instead of giving each release its own (Ranger refuses two policies over the same
resources). They are named `kdps:storage/<file system>: <location>`, with no Kubernetes cluster, namespace or release in
the name, and their description ends with `(KDPS storage)`:

| Policy name | Resource |
| --- | --- |
| `kdps:storage/hdfs rw: <path>` (`ro` for read only) | the HDFS path, recursive |
| `kdps:storage/ozone volume: <volume>` | the Ozone volume |
| `kdps:storage/ozone bucket: <volume>/<bucket>` | the Ozone bucket |
| `kdps:storage/ozone keys rw: <volume>/<bucket>/<prefix or *>` (`ro`) | the keys under the location |

- A deploy adds the release's account to the policy's users, and creates the policy when it is missing. The release
  records that it added that account to that policy, nothing more; the other accounts in the policy are never changed.
- Turning the Hive catalog off, or uninstalling, takes the release's account out of the policy, and only it. The
  release that takes out the last account deletes the policy, once it names no user, group or role at all. An account
  another release records in the same policy (compared by Ranger service and account, whatever platform context id
  each release recorded) stays: two Trino releases in namespaces of the same name (on two Kubernetes clusters, or a second release in the same
  namespace) use the same account `trino-<namespace>`. When KDPS cannot read the other releases, the account stays and
  the uninstall lists it as kept.
- A second deploy with the same catalogs writes nothing.
- KDPS changes only a policy whose name starts with `kdps:storage/` and whose description ends with `(KDPS storage)`.
  A policy of that name without the marker is never touched: the deploy (or the uninstall) stops and says so.
- A shared policy holds exactly what KDPS writes: one allow item naming users only, with the fixed accesses. The
  accesses and resources of that item are fixed by the location: changed by hand, they are put back (accesses wider
  than the fixed set are removed, never kept). A policy an administrator changed otherwise (deny items or exceptions,
  another item such as a read-only user, groups, roles, conditions, delegated administration, validity schedules,
  labels, a priority, deny-all-else, a zone) is not rewritten: joining or leaving it stops with a message naming the
  policy and saying it was changed outside KDPS, and nothing in it changes. The Ambari server checks this again before writing (see section 6), along with the account's shape
  (`<service>-<namespace>`, lower case), so a request cannot add any other user or widen a policy.
- Concurrent deploys: KDPS reads the policy before writing it, reads it again after, and tries once more when its
  account is not there (another release wrote the policy from an older read); a policy another release created
  meanwhile is read and joined. Just before deleting a policy whose last account it takes out, it reads it again: an
  account that joined meanwhile keeps the policy. The deploy fails, asking to deploy again, when the account still is
  not there after the second try.
- A policy an administrator made over the same resources (Ranger error 3010) stops the deploy with a message naming it:
  give `trino-<namespace>` access in that policy, or delete it and deploy again. A read-only and a read-and-write grant
  on the same HDFS path, or the same Ozone keys, are two policies over the same resources and conflict the same way
  (Trino always asks read and write).

Nothing is given on a file system whose Ranger plugin is off on the context (its own permissions apply), on a location
the context leaves blank, or on one too wide to grant (the root or a directory right under it, a wildcard, `s3a://`):
the wizard and the operation log say so. Tables of custom catalogs typed in "Additional Trino catalogs" are not covered;
the Iceberg catalog of Polaris reaches its tables with the catalog's own credentials.

## 6. Ambari API additions

`POST /api/v1/clusters/{c}/ranger_policy` — `RangerPolicy/policyType` (0 access, 1 mask, 2 row filter),
`maskType`, `maskConditionExpr`, `maskValueExpr`, `rowFilterExpr`, `groups`; `userName` is optional when
`groups` is given; `accessTypes` defaults to `select` for masks and filters.

`POST /api/v1/clusters/{c}/ranger_policy` with `RangerPolicy/namedPolicies` (a JSON array of policies:
`name`, `description`, `resources` as `{kind: {"values": [...], "isRecursive": bool}}`, `policyItems` with `users`,
`groups`, `accesses` and `delegateAdmin`) and/or `RangerPolicy/removeNamedPolicies` (a JSON array of names), with
`RangerPolicy/ownerMarker` (required, `(KDPS <cluster>/<namespace>/<release>)`) and the optional
`RangerPolicy/serviceType`: keeps those policies of `rangerServiceName` by name, nothing else. Every name, asked for or
to remove, must start with the prefix the marker owns (`kdps:<cluster>/<namespace>/<release>: `) and every policy asked
for must end its description with the marker; a stored policy is updated or deleted only when its description ends
with it. Refused with
`userName`, `groups`, `revoke`, `serviceAdmins` or a `policyType`. The task's structured output names the policies
`created`, `updated`, `unchanged` and `deleted`. An older Ambari server refuses the unknown properties.

`POST /api/v1/clusters/{c}/ranger_policy` with `RangerPolicy/storageUser` (instead of `ownerMarker`),
`RangerPolicy/serviceType` (`hdfs` or `ozone`, required) and `namedPolicies` and/or `removeNamedPolicies`: the shared
KDPS storage policies (section 5, Trino's storage rights). The server adds `storageUser` to the users of each policy
asked for, creating it when missing, and takes it out of each policy named for removal, deleting a policy no user is
left in; the other users stay. It refuses an account that is not `<service>-<namespace>` (lower case letters, digits
and single hyphens), a name that does not start with `kdps:storage/`, a policy asked for whose description does not end
with `(KDPS storage)`, with more than one item, with a user other than `storageUser`, a group, a role, delegated
administration, or an access outside the fixed set (HDFS: read, write, execute; Ozone: read, write, create, list,
delete). A stored policy is changed only when its name starts with `kdps:storage/` and its description ends with
`(KDPS storage)`. It reads before writing and after, and tries once more when the account is not there. Refused with
`ownerMarker`, `userName`, `groups`, `revoke`, `serviceAdmins` or a `policyType`. The task's structured output names
the policies the account was `added` to, those `unchanged`, those it was `removed` from and those `deleted`.

`POST /api/v1/clusters/{c}/ranger_plugin_repository` — `RangerPlugin/userOnly` (create or reset a user
without touching a repository), `userRoles` (comma-separated, default `ROLE_USER`), `resetPassword`
(reset an existing internal user's password and roles), `tagService` (tag service of the repository),
`disableUser` (with `userOnly`: disable an internal user, leave it only `ROLE_USER` and a random
password; no `pluginUserPassword` needed; a user Ranger does not have completes with `"found": false`;
external users and Ambari's own Ranger administrator are refused), `userDescription` (with `userOnly`:
the description a created user gets; an existing user whose description differs is neither reset nor
disabled).

## 7. Known limits

* The TagSync OpenMetadata source maps to one component type (Trino). Tags on a Hive OpenMetadata
  service keep producing an HTTP 400 for the non-existent `<service>_trino` target; harmless.
* Masking policies target exactly one column; Ranger refuses wildcards there.
* KDPS cannot list existing policies on a managed context (no Ranger read credential); use the Ranger
  console for that.
* The Atlas tag sync account of a Trino release is a Ranger administrator (Ranger has no narrower right
  to write tags), and it is in the release's project: see section 3.
