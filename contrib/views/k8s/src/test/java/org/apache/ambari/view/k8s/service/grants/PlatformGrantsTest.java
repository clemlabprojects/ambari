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

package org.apache.ambari.view.k8s.service.grants;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Test;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.reflect.TypeToken;

/**
 * The rules a {@code platformGrants} block must follow, on the block the Clemlab Assistant add-on carries
 * (docs/addon-example) and on blocks that ask for more than a release may be given.
 */
public class PlatformGrantsTest {

    static Map<String, Object> assistantBlock() throws Exception {
        String json = Files.readString(Path.of("docs/addon-example/clemlab-assistant-platform-grants.json"));
        Map<String, Object> file = new Gson().fromJson(json, new TypeToken<LinkedHashMap<String, Object>>() {}.getType());
        @SuppressWarnings("unchecked")
        Map<String, Object> block = (Map<String, Object>) file.get("platformGrants");
        return block;
    }

    static PlatformGrants.Release release(Map<String, Object> form) {
        PlatformGrants.Release r = new PlatformGrants.Release();
        r.releaseName = "assistant";
        r.namespace = "analytics";
        r.realm = "EXAMPLE.COM";
        r.account = "aigov-analytics";
        r.formValues = form;
        r.contextFields = Map.of("ozone.rangerServiceName", "c1_ozone", "hadoop.hdfsRangerServiceName", "c1_hadoop");
        r.clusterAddresses = List.of("10.0.0.11", "10.0.0.12");
        return r;
    }

    static Map<String, Object> form(Object... pairs) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("platformMcp.enabled", true);
        m.put("spaces.enabled", true);
        m.put("ui_people_groups", "analysts, admins");
        m.put("ui_auditor_group", "admins");
        for (int i = 0; i < pairs.length; i += 2) m.put((String) pairs[i], pairs[i + 1]);
        return m;
    }

    @Test
    public void theAssistantBlockGivesWhatThePlaybookGave() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), release(form()));

        assertNull(plan.refusal(), plan.refusal());
        Map<String, PlatformGrants.Want> ranger = plan.settings.get("ranger-admin-site");
        assertEquals("true", ranger.get("ranger.authentication.allow.trustedproxy").value());
        assertTrue(ranger.get("ranger.authentication.allow.trustedproxy").shared());
        assertEquals("10.0.0.11,10.0.0.12", ranger.get("ranger.proxyuser.aigov-analytics.hosts").value());
        assertEquals("analysts,admins", ranger.get("ranger.proxyuser.aigov-analytics.groups").value());
        PlatformGrants.Want rule = plan.settings.get("ranger-ugsync-site")
                .get("ranger.usersync.group.based.role.assignment.rules");
        assertEquals("ROLE_ADMIN_AUDITOR:g:admins", rule.value());
        assertEquals("&", rule.separator());
        assertEquals(2, plan.settings.get("ozone-httpfs-site").size());
        assertEquals("*", plan.tproxy.get("ambari.tproxy.proxyuser.aigov-analytics.users").value());
        assertEquals("analysts,admins", plan.tproxy.get("ambari.tproxy.proxyuser.aigov-analytics.groups").value());

        assertEquals(1, plan.policySets.size());
        PlatformGrants.PolicySet set = plan.policySets.get(0);
        assertEquals("c1_ozone", set.serviceName());
        assertTrue(set.keepWithData());
        assertEquals(7, set.policies().size());
        assertEquals("kdps:default/analytics/assistant: volume", set.names().get(0));
        assertEquals(List.of("aigov-analytics"), set.volumes());
        assertTrue(set.policies().stream().allMatch(p -> p.get("description").getAsString()
                .endsWith("(KDPS default/analytics/assistant)")));
        JsonObject workspaces = set.policies().get(3);
        assertTrue(workspaces.getAsJsonArray("policyItems").get(0).getAsJsonObject().get("delegateAdmin").getAsBoolean());
        JsonObject personal = set.policies().get(5);
        assertEquals("home-{USER}", personal.getAsJsonObject("resources").getAsJsonObject("bucket")
                .getAsJsonArray("values").get(0).getAsString());
        assertNull("every policy is well formed for Ranger", NamedRangerPolicy.problem(arrayOf(set.policies())));
    }

    @Test
    public void theVolumeIsTheAccountsWhateverTheFormSays() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), release(form("spaces.volume", "finance-data")));

        assertEquals(List.of("aigov-analytics"), plan.policySets.get(0).volumes());
    }

    @Test
    public void policyNamesAndMarkersNameTheKubernetesCluster() throws Exception {
        PlatformGrants.Release r = release(form());
        r.kubernetesCluster = "east";

        PlatformGrants.PolicySet set = PlatformGrants.plan(assistantBlock(), r).policySets.get(0);

        assertTrue(set.names().get(0).startsWith("kdps:east/analytics/assistant: "));
        assertTrue(set.policies().get(0).get("description").getAsString().contains("(KDPS east/analytics/assistant)"));
    }

    @Test
    public void actionsThatAreOffGiveNothing() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(),
                release(form("platformMcp.enabled", false, "spaces.enabled", false)));

        assertNull(plan.refusal());
        assertTrue(plan.isEmpty());
    }

    @Test
    public void withoutAuditorGroupNoRoleRuleIsAdded() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), release(form("ui_auditor_group", "")));

        assertNull(plan.refusal());
        assertFalse(plan.settings.containsKey("ranger-ugsync-site"));
    }

    @Test
    public void theGroupsOfTheLastDeployStayOnlyWhenNoFormIsSent() throws Exception {
        Map<String, Object> noField = form("ui_auditor_group", "");
        noField.remove("ui_people_groups");
        PlatformGrants.Release r = release(noField);
        r.recorded = new PlatformGrantsRecord();
        r.recorded.groups().put("people", List.of("analysts"));

        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), r);

        assertNull(plan.refusal());
        assertEquals("a redeploy without the wizard keeps them", "analysts",
                plan.settings.get("ranger-admin-site").get("ranger.proxyuser.aigov-analytics.groups").value());
    }

    @Test
    public void anEmptiedRequiredGroupFieldIsRefusedPlainly() throws Exception {
        PlatformGrants.Release r = release(form("ui_people_groups", "", "ui_auditor_group", ""));
        r.recorded = new PlatformGrantsRecord();
        r.recorded.groups().put("people", List.of("analysts"));

        String refusal = PlatformGrants.plan(assistantBlock(), r).refusal();

        assertNotNull("emptied in the wizard: not taken for the last groups", refusal);
        assertTrue(refusal, refusal.contains("Name the groups in 'Groups of people who use the assistant'"));
    }

    @Test
    public void groupsAreRequiredAndMustBeNames() throws Exception {
        assertNotNull(PlatformGrants.plan(assistantBlock(), release(form("ui_people_groups", ""))).refusal());
        assertNotNull(PlatformGrants.plan(assistantBlock(), release(form("ui_people_groups", "a;b"))).refusal());
        assertNotNull("the auditor group must be one of the people's groups",
                PlatformGrants.plan(assistantBlock(), release(form("ui_auditor_group", "others"))).refusal());
        assertNotNull("one auditor group only",
                PlatformGrants.plan(assistantBlock(), release(form("ui_auditor_group", "admins,analysts"))).refusal());
        assertTrue(PlatformGrants.plan(assistantBlock(), release(form("ui_people_groups", "analysts,public")))
                .refusal().contains("Ranger's group of every user"));
        assertTrue(PlatformGrants.plan(assistantBlock(), release(form("ui_people_groups", "Public")))
                .refusal().contains("Ranger's group of every user"));
        assertNotNull("never * as groups", PlatformGrants.plan(assistantBlock(), release(form("ui_people_groups", "*")))
                .refusal());
    }

    @Test
    public void addressesAreTheNodesUnlessTypedAndNetworksOrStarOnlyWhenTyped() throws Exception {
        PlatformGrants.Release fromCluster = release(form());
        fromCluster.clusterAddresses = List.of("10.0.0.11", "*", "10.244.0.0/24");
        assertEquals("10.0.0.11", PlatformGrants.plan(assistantBlock(), fromCluster).settings.get("ranger-admin-site")
                .get("ranger.proxyuser.aigov-analytics.hosts").value());
        assertEquals("10.0.0.11,10.244.0.0/24", PlatformGrants.plan(assistantBlock(),
                release(form("ui_proxy_hosts", "10.0.0.11, 10.244.0.0/24"))).settings.get("ranger-admin-site")
                .get("ranger.proxyuser.aigov-analytics.hosts").value());

        PlatformGrants.Plan typed = PlatformGrants.plan(assistantBlock(), release(form("ui_proxy_hosts", "*")));
        assertEquals("*", typed.settings.get("ranger-admin-site").get("ranger.proxyuser.aigov-analytics.hosts").value());

        PlatformGrants.Release none = release(form());
        none.clusterAddresses = List.of();
        assertNotNull(PlatformGrants.plan(assistantBlock(), none).refusal());
        assertNotNull(PlatformGrants.plan(assistantBlock(), release(form("ui_proxy_hosts", "10.0.0.1;rm -rf"))).refusal());
    }

    @Test
    public void aContextThisAmbariDoesNotManageGetsNoSettingsButANotice() throws Exception {
        PlatformGrants.Release r = release(form());
        r.managedCluster = false;
        r.contextName = "cdp";

        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), r);

        assertTrue(plan.settings.isEmpty());
        assertTrue(plan.tproxy.isEmpty());
        assertEquals(1, plan.policySets.size());
        assertTrue(plan.notices.stream().anyMatch(n -> n.contains("ranger.proxyuser.aigov-analytics.hosts")));
    }

    // ---------------------------------------------------------------- refusals

    @Test
    public void aSettingOutsideTheAllowedOnesIsRefused() {
        assertRefused(config("hive-site", "hive.server2.enable.doAs", "false"), "does not let a definition change");
        assertRefused(config("core-site", "hadoop.proxyuser.{{account}}.hosts", "{{proxyHosts}}"),
                "ranger-admin-site/ranger.proxyuser.{{account}}.hosts|groups");
        assertRefused(config("polaris-application-properties", "polaris.realm-context.realms", "A"), "does not let");
        assertRefused(config("ranger-admin-site", "ranger.proxyuser.hive.hosts", "{{proxyHosts}}"), "does not let");
        assertRefused(config("ranger-admin-site", "ranger.proxyuser.{{account}}.users", "*"), "does not let");
        assertRefused(config("ranger-admin-site", "{{form.prefix}}.proxyuser.{{account}}.hosts", "{{proxyHosts}}"),
                "does not let");
        assertRefused(config("ozone-httpfs-site", "ranger.proxyuser.{{account}}.hosts", "{{proxyHosts}}"),
                "does not let");
        assertRefused(config("ranger-ugsync-site", "ranger.proxyuser.{{account}}.hosts", "{{proxyHosts}}"),
                "does not let");
        // Atlas: its own prefix in its own type only, the account's hosts and groups, never users or another account.
        assertRefused(config("application-properties", "ranger.proxyuser.{{account}}.hosts", "{{proxyHosts}}"), "does not let");
        assertRefused(config("application-properties", "atlas.proxyuser.{{account}}.users", "*"), "does not let");
        assertRefused(config("application-properties", "atlas.proxyuser.knox.hosts", "{{proxyHosts}}"), "does not let");
        assertRefused(config("application-properties", "atlas.authorizer.impl", "simple"), "does not let");
        assertRefused(config("ranger-admin-site", "atlas.proxyuser.{{account}}.hosts", "{{proxyHosts}}"), "does not let");
    }

    @Test
    public void atlasAcceptsTheReleasesAccountForTheChosenGroupsFromTheChosenAddresses() {
        Map<String, Object> block = Map.of("groups", groups(), "actions", List.of(Map.of("key", "atlas-proxy",
                "kind", "ambariConfig", "configs", Map.of("application-properties", Map.of(
                        "atlas.proxyuser.{{account}}.hosts", "{{proxyHosts}}",
                        "atlas.proxyuser.{{account}}.groups", "{{groups.people}}")))));

        PlatformGrants.Plan plan = PlatformGrants.plan(block, release(form()));

        assertNull(plan.refusal());
        Map<String, PlatformGrants.Want> atlas = plan.settings.get("application-properties");
        assertEquals(2, atlas.size());
        assertEquals("analysts,admins", atlas.get("atlas.proxyuser.aigov-analytics.groups").value());
        assertNotNull(atlas.get("atlas.proxyuser.aigov-analytics.hosts"));
        assertEquals(Set.of("ATLAS_SERVER"), PlatformGrants.READERS.get("application-properties"));
    }

    @Test
    public void proxyUserValuesComeFromTheClusterAndTheOperatorOnly() {
        assertRefused(config("ranger-admin-site", "ranger.proxyuser.{{account}}.hosts", "*"), "exactly {{proxyHosts}}");
        assertRefused(config("ozone-httpfs-site", "httpfs.proxyuser.{{account}}.groups", "everyone"),
                "{{groups.<name>}}");
        assertRefused(config("application-properties", "atlas.proxyuser.{{account}}.hosts", "*"), "exactly {{proxyHosts}}");
        assertRefused(config("application-properties", "atlas.proxyuser.{{account}}.groups", "public"), "{{groups.<name>}}");
    }

    @Test
    public void aSharedSwitchTakesItsOneValueOnly() {
        assertRefused(config("ranger-admin-site", "ranger.authentication.allow.trustedproxy", "false"), "only be set");
        assertRefused(config("polaris-application-properties", "polaris.realm-context.require-header", "true"),
                "only be set to false");
    }

    @Test
    public void infraSolrTakesTheReleasesAccountAsAnAuditUserAndNothingElse() {
        Map<String, Object> entry = Map.of("addEntry", "{{account}}", "separator", ",");
        PlatformGrants.Plan plan = PlatformGrants.plan(
                config("infra-solr-security-json", "infra_solr_ranger_audit_service_users", entry), release(form()));
        assertNull(plan.refusal(), plan.refusal());
        PlatformGrants.Want user = plan.settings.get("infra-solr-security-json")
                .get("infra_solr_ranger_audit_service_users");
        assertEquals("aigov-analytics", user.value());
        assertEquals(",", user.separator());
        assertFalse("taken back with the release", user.shared());
        assertEquals(java.util.Set.of("INFRA_SOLR"), PlatformGrants.READERS.get("infra-solr-security-json"));

        assertRefused(config("infra-solr-security-json", "infra_solr_ranger_audit_service_users",
                Map.of("addEntry", "hive", "separator", ",")), "only the release's account");
        assertRefused(config("infra-solr-security-json", "infra_solr_ranger_audit_service_users",
                Map.of("addEntry", "{{account}}", "separator", "&")), "only the release's account");
        assertRefused(config("infra-solr-security-json", "infra_solr_role_ranger_admin", "{{account}}"),
                "does not let");
    }

    @Test
    public void aRoleRuleGivesTheAuditorRoleOnly() {
        Map<String, Object> entry = Map.of("addEntry", "ROLE_SYS_ADMIN:g:{{groups.auditors}}", "separator", "&");
        assertRefused(config("ranger-ugsync-site", "ranger.usersync.group.based.role.assignment.rules", entry),
                "only entries");
    }

    @Test
    public void aPolicyNamesTheAccountAndChosenGroupsOnly() {
        assertRefused(policy(Map.of("volume", List.of("{{account}}")), item(List.of("hive"), null, "read")),
                "may name only {{account}}");
        assertRefused(policy(Map.of("volume", List.of("{{account}}")), item(null, List.of("public"), "read")),
                "may name only {{groups.<name>}}");
    }

    @Test
    public void aPolicyGrantsKnownAccessesAndDelegatesToTheAccountAloneOnly() {
        assertRefused(policy(Map.of("volume", List.of("{{account}}")), item(List.of("{{account}}"), null, "all")),
                "not one of");
        Map<String, Object> delegated = new LinkedHashMap<>(item(null, List.of("{{groups.people}}"), "read"));
        delegated.put("delegateAdmin", true);
        assertRefused(policy(Map.of("volume", List.of("{{account}}")), delegated), "delegated administrator");
    }

    @Test
    public void aPolicyStaysOnTheReleasesOwnVolume() {
        Map<String, Object> account = item(List.of("{{account}}"), null, "read");
        for (String volume : List.of("*", "finance", "{{form.vol}}", "{{form.vol|namespace}}", "{{namespace}}",
                "{{releaseName}}", "x-{{releaseName}}", "{{account}}-x", "-{{namespace}}", "{{account}}{{namespace}}")) {
            assertRefused(policy(Map.of("volume", List.of(volume)), account), "must be {{account}}");
        }
        assertRefused(policy(Map.of("bucket", List.of("*")), account), "must name the release's volume");
        for (String volume : List.of("{{account}}", "docs-{{namespace}}", "docs-{{account}}")) {
            assertNull(volume, PlatformGrants.plan(policy(Map.of("volume", List.of(volume)), account),
                    release(form())).refusal());
        }

        PlatformGrants.Release r = release(form());
        r.otherReleasesVolumes = Map.of("c1_ozone|aigov-analytics", "other/assistant");
        PlatformGrants.Plan plan = PlatformGrants.plan(policy(Map.of("volume", List.of("{{account}}")), account), r);
        assertTrue(plan.refusal(), plan.refusal().contains("another release already has policies"));
        assertFalse("the refusal does not name the other release", plan.refusal().contains("other/assistant"));
    }

    @Test
    public void anHdfsPolicyStaysUnderADirectoryOfTheRelease() {
        Map<String, Object> account = item(List.of("{{account}}"), null, "read");
        for (String path : List.of("/", "/{{account}}", "/warehouse/*/x", "/user/../etc", "/user/{{account}}/../x",
                "/user/{{form.dir}}", "/user/{{releaseName}}", "/user/x{{account}}", "/kdps/{{account}}/*",
                "user/{{account}}")) {
            assertRefused(hdfsPolicy(path, account), "must be a directory of the definition");
        }
        for (String path : List.of("/user/{{namespace}}", "/tmp/{{namespace}}/x", "/apps/{{namespace}}",
                "/warehouse/{{namespace}}", "/warehouse/tablespace/managed/{{namespace}}", "/apps/hive/{{namespace}}",
                "/elsewhere/{{namespace}}", "/kdpsx/{{namespace}}")) {
            assertRefused(hdfsPolicy(path, account), "may only be under [/kdps]");
        }
        for (String path : List.of("/user/./{{namespace}}", "/user/./{{account}}", "/kdps/./{{namespace}}",
                "/kdps/{{namespace}}/.")) {
            assertRefused(hdfsPolicy(path, account), "must be a directory of the definition");
        }
        for (String path : List.of("/user/{{account}}/data", "/kdps/{{namespace}}", "/kdps/spaces/{{namespace}}/x",
                "/kdps/spaces/{{account}}")) {
            assertNull(path, PlatformGrants.plan(hdfsPolicy(path, account), release(form())).refusal());
        }
    }

    @Test
    public void aDescriptionCannotEndWithAMarkerOfItsOwn() {
        Map<String, Object> account = item(List.of("{{account}}"), null, "read");
        Map<String, Object> fromForm = Map.of("groups", Map.of(), "actions", List.of(Map.of("key", "p",
                "kind", "rangerPolicies", "serviceType", "ozone", "policies", List.of(Map.of("name", "one",
                        "description", "{{form.note}}", "resources", Map.of("volume", List.of("{{account}}")),
                        "items", List.of(account))))));
        assertTrue(PlatformGrants.plan(fromForm, release(form("note", "(KDPS default/x/y)"))).refusal()
                .contains("may not hold form values"));
        Map<String, Object> literal = Map.of("groups", Map.of(), "actions", List.of(Map.of("key", "p",
                "kind", "rangerPolicies", "serviceType", "ozone", "policies", List.of(Map.of("name", "one",
                        "description", "(KDPS default/x/y)", "resources", Map.of("volume", List.of("{{account}}")),
                        "items", List.of(account))))));
        assertTrue(PlatformGrants.plan(literal, release(form())).refusal().contains("may not hold '(KDPS'"));
    }

    @Test
    public void anAccountTemplateIsAConstantServiceAndTheNamespaceOnly() {
        assertNull(PlatformGrants.accountProblem("{{service}}-{{namespace}}@{{realm}}", "aigov"));
        assertNull(PlatformGrants.accountProblem("trino-{{namespace}}@{{realm}}", "trino-coordinator"));
        assertNotNull("{{service}} needs a serviceName",
                PlatformGrants.accountProblem("{{service}}-{{namespace}}@{{realm}}", null));
        assertNotNull(PlatformGrants.accountProblem("{{service}}-{{namespace}}@{{realm}}", "Bad_Name"));
        assertNotNull(PlatformGrants.accountProblem("{{service}}@{{realm}}", "aigov"));
        assertNotNull(PlatformGrants.accountProblem("{{kerberosUser}}-{{namespace}}@{{realm}}", "aigov"));
        assertNotNull(PlatformGrants.accountProblem("HTTP/{{namespace}}@{{realm}}", "aigov"));
        assertNotNull(PlatformGrants.accountProblem("{{releaseName}}-{{namespace}}@{{realm}}", "aigov"));
        assertNotNull(PlatformGrants.accountProblem("aigov-{{namespace}}-{{releaseName}}@{{realm}}", "aigov"));
        assertNotNull(PlatformGrants.accountProblem("aigov-{{namespace}}@EXAMPLE.COM", "aigov"));

        PlatformGrants.Release r = release(form());
        r.account = null;
        r.accountProblem = "it declares no Kerberos account";
        assertTrue(PlatformGrants.plan(config("core-site", "hadoop.proxyuser.{{account}}.hosts", "{{proxyHosts}}"), r)
                .refusal().contains("no Kerberos account"));
    }

    @Test
    public void aKeytabTheOperatorChoseGetsNothingAndTheDeployGoesOn() throws Exception {
        PlatformGrants.Release r = release(form());
        r.accountOperatorOwned = true;

        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), r);

        assertNull(plan.refusal());
        assertTrue(plan.isEmpty());
        assertTrue(plan.notices.get(0).contains("give them yourself"));
    }

    @Test
    public void onlyTheFormValuesTheBlockReadsTravelWithTheSteps() throws Exception {
        assertEquals(List.of("ui_people_groups", "ui_auditor_group", "ui_proxy_hosts", "platformMcp.enabled",
                "spaces.enabled", "ui_ranger_ozone"),
                new ArrayList<>(PlatformGrants.formPaths(assistantBlock())));
    }

    // ---------------------------------------------------------------- Atlas policies

    private static Map<String, Object> atlasBlock(Map<String, Object> resources, Map<String, Object> item) {
        Map<String, Object> groups = new LinkedHashMap<>(groups());
        groups.put("officers", Map.of("field", "ui_catalogue_groups"));
        return Map.of("groups", groups, "actions", List.of(Map.of("key", "atlas-catalogue", "kind", "rangerPolicies",
                "serviceType", "atlas", "policies", List.of(Map.of("name", "catalogue", "description", "d",
                        "resources", resources, "items", List.of(item))))));
    }

    private static PlatformGrants.Release atlasRelease() {
        PlatformGrants.Release r = release(form("ui_catalogue_groups", "stewards"));
        r.contextFields = Map.of("atlas.atlasRangerServiceName", "c1_atlas");
        return r;
    }

    private static Map<String, Object> hiveEntities(String... extra) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("entity-type", List.of("hive_table", "hive_column"));
        m.put("entity-classification", List.of("*"));
        m.put("entity", List.of("*"));
        for (String e : extra) m.put(e, List.of("*"));
        return m;
    }

    @Test
    public void anAtlasPolicyLetsTheChosenGroupsDescribeAndTagHiveEntitiesOnly() {
        PlatformGrants.Plan plan = PlatformGrants.plan(atlasBlock(hiveEntities("classification"),
                item(null, List.of("{{groups.officers}}"), "entity-add-classification")), atlasRelease());

        assertNull(plan.refusal(), plan.refusal());
        PlatformGrants.PolicySet set = plan.policySets.get(0);
        assertEquals("atlas", set.serviceType());
        assertEquals("c1_atlas", set.serviceName());
        String policy = set.policies().get(0).toString();
        assertTrue(policy, policy.contains("\"stewards\"") && policy.contains("entity-add-classification"));
        assertTrue(policy, policy.contains("hive_table") && !policy.contains("aigov-analytics\"]"));

        assertNull(PlatformGrants.plan(atlasBlock(hiveEntities(),
                item(null, List.of("{{groups.officers}}"), "entity-read", "entity-update")), atlasRelease()).refusal());
        assertNull(PlatformGrants.plan(atlasBlock(hiveEntities("entity-label"),
                item(null, List.of("{{groups.officers}}"), "entity-add-label")), atlasRelease()).refusal());
    }

    @Test
    public void anAtlasPolicyGivesNothingElse() {
        Map<String, Object> officers = item(null, List.of("{{groups.officers}}"), "entity-update");
        // Any entity type, Atlas's own types, a relationship, business metadata: refused.
        Map<String, Object> every = hiveEntities();
        every.put("entity-type", List.of("*"));
        assertAtlasRefused(every, officers, "an Atlas policy names");
        Map<String, Object> profile = hiveEntities();
        profile.put("entity-type", List.of("hive_table", "__AtlasUserProfile"));
        assertAtlasRefused(profile, officers, "an Atlas policy names");
        assertAtlasRefused(hiveEntities("entity-business-metadata"), officers, "an Atlas policy names");
        assertAtlasRefused(hiveEntities("classification", "entity-label"), officers, "an Atlas policy names");
        assertAtlasRefused(Map.of("type-category", List.of("*"), "type", List.of("*")), officers, "an Atlas policy names");
        Map<String, Object> one = hiveEntities();
        one.put("entity", List.of("sales.people@c1"));
        assertAtlasRefused(one, officers, "an Atlas policy names");
        // An access that goes with another resource, or that removes, creates or deletes: refused.
        assertAtlasRefused(hiveEntities(), item(null, List.of("{{groups.officers}}"), "entity-add-classification"), "is not one of");
        assertAtlasRefused(hiveEntities("classification"), item(null, List.of("{{groups.officers}}"), "entity-remove-classification"), "is not one of");
        assertAtlasRefused(hiveEntities(), item(null, List.of("{{groups.officers}}"), "entity-delete"), "is not one of");
        assertAtlasRefused(hiveEntities(), item(null, List.of("{{groups.officers}}"), "type-update"), "is not one of");
        // Groups of people only: never the account, never a delegated administration.
        assertAtlasRefused(hiveEntities(), item(List.of("{{account}}"), null, "entity-update"), "groups of people only");
        Map<String, Object> delegated = new LinkedHashMap<>(officers);
        delegated.put("delegateAdmin", true);
        assertAtlasRefused(hiveEntities(), delegated, "delegates no administration");
    }

    @Test
    public void anAtlasPolicyGoesInThePlatformContextsAtlasServiceOnly() {
        Map<String, Object> action = new LinkedHashMap<>((Map<String, Object>) ((List<?>) atlasBlock(hiveEntities(),
                item(null, List.of("{{groups.officers}}"), "entity-update")).get("actions")).get(0));
        action.put("serviceNameField", "ui_ranger_ozone");
        Map<String, Object> groups = new LinkedHashMap<>(groups());
        groups.put("officers", Map.of("field", "ui_catalogue_groups"));
        PlatformGrants.Plan named = PlatformGrants.plan(Map.of("groups", groups, "actions", List.of(action)), atlasRelease());
        assertTrue(named.refusal(), named.refusal().contains("names no serviceNameField"));

        // No Atlas under Ranger on the platform context: KDPS does not know the service.
        PlatformGrants.Plan none = PlatformGrants.plan(atlasBlock(hiveEntities(),
                item(null, List.of("{{groups.officers}}"), "entity-update")), release(form("ui_catalogue_groups", "stewards")));
        assertTrue(none.refusal(), none.refusal().contains("Atlas is not under Ranger on the platform context"));

        // The optional group left blank: no policy, no refusal.
        PlatformGrants.Release blank = release(form());
        blank.contextFields = Map.of("atlas.atlasRangerServiceName", "c1_atlas");
        PlatformGrants.Plan empty = PlatformGrants.plan(atlasBlock(hiveEntities(),
                item(null, List.of("{{groups.officers}}"), "entity-update")), blank);
        assertNull(empty.refusal(), empty.refusal());
    }

    @Test
    public void anInputLeftEmptyTakesTheGroupsOfItsElseInputAndRecordsNothing() {
        Map<String, Object> groups = new LinkedHashMap<>(groups());
        groups.put("admins", Map.of("field", "ui_admin_groups"));
        groups.put("officers", Map.of("field", "ui_catalogue_groups", "else", "admins"));
        Map<String, Object> block = Map.of("groups", groups, "actions", List.of(Map.of("key", "atlas-catalogue",
                "kind", "rangerPolicies", "serviceType", "atlas", "policies", List.of(Map.of("name", "catalogue",
                        "description", "d", "resources", hiveEntities(),
                        "items", List.of(item(null, List.of("{{groups.officers}}"), "entity-update")))))));

        PlatformGrants.Release empty = release(form("ui_admin_groups", "platform-admins", "ui_catalogue_groups", ""));
        empty.contextFields = Map.of("atlas.atlasRangerServiceName", "c1_atlas");
        PlatformGrants.Plan plan = PlatformGrants.plan(block, empty);
        assertNull(plan.refusal(), plan.refusal());
        String policy = plan.policySets.get(0).policies().get(0).toString();
        assertTrue(policy, policy.contains("\"platform-admins\""));
        assertEquals(List.of(), plan.groups.get("officers"));

        PlatformGrants.Release typed = release(form("ui_admin_groups", "platform-admins", "ui_catalogue_groups", "stewards"));
        typed.contextFields = Map.of("atlas.atlasRangerServiceName", "c1_atlas");
        String mine = PlatformGrants.plan(block, typed).policySets.get(0).policies().get(0).toString();
        assertTrue(mine, mine.contains("\"stewards\"") && !mine.contains("platform-admins"));

        // Neither names anybody: no policy, no refusal. An else that is not a plain other input is refused.
        PlatformGrants.Release nobody = release(form());
        nobody.contextFields = Map.of("atlas.atlasRangerServiceName", "c1_atlas");
        PlatformGrants.Plan none = PlatformGrants.plan(block, nobody);
        assertNull(none.refusal(), none.refusal());
        assertTrue(none.policySets.isEmpty());
        groups.put("officers", Map.of("field", "ui_catalogue_groups", "else", "officers"));
        assertTrue(PlatformGrants.plan(Map.of("groups", groups, "actions", block.get("actions")), empty).refusal()
                .contains("as its else"));
    }

    @Test
    public void whatAnInputPromisesHoldsForTheGroupsItTakesFromItsElse() {
        Map<String, Object> action = Map.of("key", "atlas-catalogue", "kind", "rangerPolicies", "serviceType", "atlas",
                "policies", List.of(Map.of("name", "catalogue", "description", "d", "resources", hiveEntities(),
                        "items", List.of(item(null, List.of("{{groups.officers}}"), "entity-update")))));
        PlatformGrants.Release r = release(form("ui_admin_groups", "platform-admins, other-admins", "ui_catalogue_groups", ""));
        r.contextFields = Map.of("atlas.atlasRangerServiceName", "c1_atlas");

        Map<String, Object> one = new LinkedHashMap<>(groups());
        one.put("admins", Map.of("field", "ui_admin_groups", "label", "Administrators"));
        one.put("officers", Map.of("field", "ui_catalogue_groups", "label", "Officers", "else", "admins", "single", true));
        assertTrue(PlatformGrants.plan(Map.of("groups", one, "actions", List.of(action)), r).refusal()
                .contains("which are several"));

        Map<String, Object> inside = new LinkedHashMap<>(groups());
        inside.put("admins", Map.of("field", "ui_admin_groups", "label", "Administrators"));
        inside.put("officers", Map.of("field", "ui_catalogue_groups", "label", "Officers", "else", "admins", "within", "people"));
        assertTrue(PlatformGrants.plan(Map.of("groups", inside, "actions", List.of(action)), r).refusal()
                .contains("must also be one of the groups of"));

        Map<String, Object> self = new LinkedHashMap<>(groups());
        self.put("officers", Map.of("field", "ui_catalogue_groups", "within", "officers"));
        PlatformGrants.Release typed = release(form("ui_catalogue_groups", "stewards"));
        typed.contextFields = Map.of("atlas.atlasRangerServiceName", "c1_atlas");
        assertTrue(PlatformGrants.plan(Map.of("groups", self, "actions", List.of(action)), typed).refusal()
                .contains("names itself as its within"));
    }

    private static void assertAtlasRefused(Map<String, Object> resources, Map<String, Object> item, String why) {
        PlatformGrants.Plan plan = PlatformGrants.plan(atlasBlock(resources, item), atlasRelease());
        assertNotNull("refused: " + why, plan.refusal());
        assertTrue(plan.refusal(), plan.refusal().contains(why));
    }

    // ---------------------------------------------------------------- helpers

    private static void assertRefused(Map<String, Object> block, String why) {
        PlatformGrants.Plan plan = PlatformGrants.plan(block, release(form()));
        assertNotNull("refused: " + why, plan.refusal());
        assertTrue(plan.refusal(), plan.refusal().contains(why));
        assertTrue(plan.isEmpty() || plan.refusal() != null);
    }

    private static Map<String, Object> groups() {
        return Map.of("people", Map.of("field", "ui_people_groups", "required", true),
                "auditors", Map.of("field", "ui_auditor_group", "single", true, "within", "people"));
    }

    @Test
    public void ambarisTrustedProxyNamesTheChosenGroupsNeverEveryone() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), release(form()));

        assertEquals("analysts,admins", plan.tproxy.get("ambari.tproxy.proxyuser.aigov-analytics.groups").value());
        assertFalse(plan.tproxy.get("ambari.tproxy.proxyuser.aigov-analytics.groups").value().contains("*"));
        assertEquals("users=* is limited by the groups in Ambari", "*",
                plan.tproxy.get("ambari.tproxy.proxyuser.aigov-analytics.users").value());
    }

    static Map<String, Object> config(String type, String key, Object value) {
        return Map.of("groups", groups(), "actions", List.of(Map.of("key", "a", "kind", "ambariConfig",
                "configs", Map.of(type, Map.of(key, value)))));
    }

    static Map<String, Object> item(List<String> users, List<String> groups, String... accesses) {
        Map<String, Object> item = new LinkedHashMap<>();
        if (users != null) item.put("users", users);
        if (groups != null) item.put("groups", groups);
        item.put("accesses", List.of(accesses));
        return item;
    }

    private static Map<String, Object> policy(Map<String, Object> resources, Map<String, Object> item) {
        return Map.of("groups", groups(), "actions", List.of(Map.of("key", "p", "kind", "rangerPolicies",
                "serviceType", "ozone", "policies", List.of(Map.of("name", "one", "resources", resources,
                        "items", List.of(item))))));
    }

    private static Map<String, Object> hdfsPolicy(String path, Map<String, Object> item) {
        return Map.of("groups", groups(), "actions", List.of(Map.of("key", "p", "kind", "rangerPolicies",
                "serviceType", "hdfs", "policies", List.of(Map.of("name", "one",
                        "resources", Map.of("path", Map.of("values", List.of(path), "isRecursive", true)),
                        "items", List.of(item))))));
    }

    private static com.google.gson.JsonArray arrayOf(List<JsonObject> policies) {
        com.google.gson.JsonArray a = new com.google.gson.JsonArray();
        policies.forEach(a::add);
        return a;
    }

    @Test
    public void everyTypeKdpsMayChangeHasTheComponentsThatReadIt() {
        java.util.Set<String> types = new java.util.TreeSet<>(PlatformGrants.PROXY_USER_PREFIXES.keySet());
        PlatformGrants.SHARED_SWITCHES.keySet().forEach(k -> types.add(k.substring(0, k.indexOf('/'))));
        PlatformGrants.LIST_PROPERTIES.keySet().forEach(k -> types.add(k.substring(0, k.indexOf('/'))));

        for (String type : types) {
            org.junit.Assert.assertFalse(type, PlatformGrants.READERS.getOrDefault(type, java.util.Set.of()).isEmpty());
        }
        assertEquals(java.util.Set.of("RANGER_ADMIN"), PlatformGrants.READERS.get("ranger-admin-site"));
        assertEquals(java.util.Set.of("RANGER_USERSYNC"), PlatformGrants.READERS.get("ranger-ugsync-site"));
        assertEquals(java.util.Set.of("OZONE_HTTPFS_GATEWAY"), PlatformGrants.READERS.get("ozone-httpfs-site"));
    }
}
