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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import com.google.gson.JsonObject;

/**
 * The people of a Trino release: the groups the operator names may run queries and see the catalogs, through two
 * policies of the release's own Ranger service that KDPS owns, and nothing on data. A definition can ask for no more.
 */
public class TrinoPeopleGrantsTest {

    private static final String QUERIES = "kdps:east/analytics/trino: people run queries";
    private static final String CATALOGS = "kdps:east/analytics/trino: people see catalogs";

    private static PlatformGrants.Release trino(String groups, String accessControl) {
        PlatformGrants.Release r = StorageAccessTest.trino(false, null, null);
        r.kubernetesCluster = "east";
        Map<String, Object> form = new LinkedHashMap<>(r.formValues);
        if (groups != null) form.put("ui_trino_people_groups", groups);
        if (accessControl != null) form.put("accessControl", Map.of("type", accessControl));
        r.formValues = form;
        return r;
    }

    private static PlatformGrants.Plan plan(PlatformGrants.Release r) throws Exception {
        return PlatformGrants.plan(StorageAccessTest.trinoBlock(), r);
    }

    private static List<String> accesses(JsonObject policy) {
        List<String> out = new ArrayList<>();
        policy.getAsJsonArray("policyItems").get(0).getAsJsonObject().getAsJsonArray("accesses")
                .forEach(a -> out.add(a.getAsJsonObject().get("type").getAsString()));
        return out;
    }

    @Test
    public void theChosenGroupsRunQueriesAndSeeCatalogsInTheReleasesOwnService() throws Exception {
        PlatformGrants.Plan plan = plan(trino("analysts, data-engineers", "ranger"));

        assertNull(plan.refusal(), plan.refusal());
        assertEquals(1, plan.policySets.size());
        PlatformGrants.PolicySet set = plan.policySets.get(0);
        assertEquals("trino", set.serviceType());
        assertEquals("the release's own Ranger service", "trino-analytics", set.serviceName());
        assertEquals(List.of(QUERIES, CATALOGS), set.names());
        JsonObject queries = set.policies().get(0);
        assertEquals("{\"queryid\":{\"values\":[\"?*\"],\"isExcludes\":false,\"isRecursive\":false}}",
                queries.getAsJsonObject("resources").toString());
        assertEquals(List.of("execute"), accesses(queries));
        assertEquals(List.of("analysts", "data-engineers"), NamedRangerPolicy.strings(queries
                .getAsJsonArray("policyItems").get(0).getAsJsonObject().get("groups")));
        assertTrue(NamedRangerPolicy.strings(queries.getAsJsonArray("policyItems").get(0).getAsJsonObject()
                .get("users")).isEmpty());
        assertTrue(queries.get("description").getAsString().endsWith("(KDPS east/analytics/trino)"));
        JsonObject catalogs = set.policies().get(1);
        assertEquals(List.of("catalog"), new ArrayList<>(catalogs.getAsJsonObject("resources").keySet()));
        assertEquals(List.of("show", "use"), accesses(catalogs));
        assertNull(NamedRangerPolicy.problem(StorageAccessTestArrays.of(set.policies())));
    }

    @Test
    public void theServiceIsTheOneKdpsNamedTheReleasesRepositoryNeverOneTheRequestNames() throws Exception {
        PlatformGrants.Release r = trino("analysts", "ranger");
        Map<String, Object> form = new LinkedHashMap<>(r.formValues);
        form.put("ranger", Map.of("serviceName", "trino-finance"));
        r.formValues = form;
        assertEquals("a value of the request is not read", "trino-analytics", plan(r).policySets.get(0).serviceName());

        r.rangerService = "trino-prod";
        assertEquals("trino-prod", plan(r).policySets.get(0).serviceName());

        r.otherReleasesRangerServices = Map.of("trino-prod", "finance/trino");
        String refusal = plan(r).refusal();
        assertNotNull(refusal);
        assertTrue(refusal, refusal.contains("the repository of the release finance/trino"));
    }

    @Test
    public void blankGroupsOrNoRangerGiveNothing() throws Exception {
        assertTrue("nobody chosen: nobody may query, as before", plan(trino(null, "ranger")).policySets.isEmpty());
        assertTrue(plan(trino("", "ranger")).policySets.isEmpty());
        assertTrue("access control off: no Ranger service", plan(trino("analysts", "properties")).policySets.isEmpty());
        assertNotNull(plan(trino("public", "ranger")).refusal());
    }

    @Test
    public void emptyingTheFieldTakesTheRightBackANoFormRedeployKeepsIt() throws Exception {
        PlatformGrantsRunnerTest.FakeRanger ranger = new PlatformGrantsRunnerTest.FakeRanger();
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        PlatformGrants.Plan first = plan(trino("analysts", "ranger"));
        PlatformGrantsRunner.applyPolicies(first, record.copy(), null, first.ownerMarker, ranger,
                PlatformGrantsRunner.Journal.of(record), l -> { });
        record.groups().putAll(first.groups);
        assertEquals(2, ranger.policies.get("trino-analytics").size());

        PlatformGrants.Release noForm = trino(null, "ranger");
        noForm.recorded = record.copy();
        assertEquals("a redeploy without the wizard keeps the groups", 1, plan(noForm).policySets.size());

        PlatformGrants.Release emptied = trino("", "ranger");
        emptied.recorded = record.copy();
        PlatformGrants.Plan none = plan(emptied);
        assertNull(none.refusal());
        assertTrue(none.policySets.isEmpty());
        assertEquals("recorded as nobody", List.of(), none.groups.get("people"));
        PlatformGrantsRunner.applyPolicies(none, record.copy(), null, none.ownerMarker, ranger,
                PlatformGrantsRunner.Journal.of(record), l -> { });
        assertTrue("both policies taken back", ranger.policies.get("trino-analytics").isEmpty());
    }

    @Test
    public void aDefinitionMayAskForNothingMore() throws Exception {
        List<Map<String, Object>> tooMuch = List.of(
                policy(Map.of("table", List.of("?*")), List.of("select")),
                policy(Map.of("catalog", List.of("?*"), "schema", List.of("?*")), List.of("show")),
                policy(Map.of("catalog", List.of("*")), List.of("show")),
                policy(Map.of("catalog", List.of("hive")), List.of("show")),
                policy(Map.of("queryid", List.of("?*")), List.of("execute", "select")),
                policy(Map.of("catalog", List.of("?*")), List.of("select")),
                policy(Map.of("queryid", List.of("?*")), List.of("all")),
                policy(Map.of("trinouser", List.of("?*")), List.of("impersonate")),
                policy(Map.of("sysinfo", List.of("?*")), List.of("read_sysinfo")),
                policy(Map.of("queryid", Map.of("values", List.of("?*"), "isRecursive", true)), List.of("execute")));
        for (Map<String, Object> p : tooMuch) {
            assertNotNull(p.toString(), plan(trino("analysts", "ranger"), action(p, null)).refusal());
        }
        Map<String, Object> users = new LinkedHashMap<>(policy(Map.of("queryid", List.of("?*")), List.of("execute")));
        users.put("items", List.of(Map.of("users", List.of("{{account}}"), "accesses", List.of("execute"))));
        assertNotNull("no users", plan(trino("analysts", "ranger"), action(users, null)).refusal());
        Map<String, Object> delegate = new LinkedHashMap<>(policy(Map.of("queryid", List.of("?*")), List.of("execute")));
        delegate.put("items", List.of(Map.of("groups", List.of("{{groups.people}}"), "accesses", List.of("execute"),
                "delegateAdmin", true)));
        assertNotNull("no delegation", plan(trino("analysts", "ranger"), action(delegate, null)).refusal());
        assertNotNull("never another service", plan(trino("analysts", "ranger"),
                action(policy(Map.of("queryid", List.of("?*")), List.of("execute")), "ranger.serviceName")).refusal());
        assertNull("the allowed form passes", plan(trino("analysts", "ranger"),
                action(policy(Map.of("queryid", List.of("?*")), List.of("execute")), null)).refusal());
    }

    @Test
    public void appliedTwiceWritesOnceAndTheUninstallTakesThemBack() throws Exception {
        PlatformGrantsRunnerTest.FakeRanger ranger = new PlatformGrantsRunnerTest.FakeRanger();
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        PlatformGrants.Plan plan = plan(trino("analysts", "ranger"));
        String marker = plan.ownerMarker;

        PlatformGrantsRunner.applyPolicies(plan, record.copy(), null, marker, ranger,
                PlatformGrantsRunner.Journal.of(record), l -> { });
        assertEquals(2, ranger.policies.get("trino-analytics").size());
        int writes = ranger.writes;
        PlatformGrantsRunner.applyPolicies(plan(trino("analysts", "ranger")), record.copy(), null, marker, ranger,
                PlatformGrantsRunner.Journal.of(record), l -> { });
        assertEquals("a second deploy writes nothing", writes, ranger.writes);

        PlatformGrantsRunner.applyPolicies(new PlatformGrants.Plan(), record.copy(), null, marker, ranger,
                PlatformGrantsRunner.Journal.of(record), l -> { });
        assertTrue(ranger.policies.get("trino-analytics").isEmpty());
        assertTrue(record.policies().isEmpty());
    }

    private static Map<String, Object> policy(Map<String, Object> resources, List<String> accesses) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("name", "extra");
        p.put("resources", resources);
        p.put("items", List.of(Map.of("groups", List.of("{{groups.people}}"), "accesses", accesses)));
        return p;
    }

    private static Map<String, Object> action(Map<String, Object> policy, String serviceNameField) {
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("key", "extra");
        a.put("kind", "rangerPolicies");
        a.put("serviceType", "trino");
        if (serviceNameField != null) a.put("serviceNameField", serviceNameField);
        a.put("policies", List.of(policy));
        return a;
    }

    @SuppressWarnings("unchecked")
    private static PlatformGrants.Plan plan(PlatformGrants.Release r, Map<String, Object> action) throws Exception {
        Map<String, Object> block = new LinkedHashMap<>(StorageAccessTest.trinoBlock());
        block.put("actions", List.of(action));
        return PlatformGrants.plan(block, r);
    }

    /** JSON arrays of policies. */
    static final class StorageAccessTestArrays {
        static com.google.gson.JsonArray of(List<JsonObject> policies) {
            com.google.gson.JsonArray a = new com.google.gson.JsonArray();
            policies.forEach(a::add);
            return a;
        }
    }
}
