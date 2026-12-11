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

import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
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
 * Trino's storage rights: the policies of the Hive warehouses its Hive catalog uses, read and write and no more,
 * driven by the catalog's switch, from the platform context's locations only. The policies are shared by KDPS per
 * location: each release adds its own account, and takes back only that one.
 */
public class StorageAccessTest {

    private static final String MARKER = "(KDPS default/analytics/trino)";

    private static PlatformGrantsRunner.Journal journal() {
        return PlatformGrantsRunner.Journal.of(new PlatformGrantsRecord());
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> trinoBlock() throws Exception {
        try (var in = StorageAccessTest.class.getClassLoader().getResourceAsStream("KDPS/services/TRINO/service.json")) {
            Map<String, Object> def = new Gson().fromJson(new InputStreamReader(in, StandardCharsets.UTF_8),
                    new TypeToken<LinkedHashMap<String, Object>>() {}.getType());
            return (Map<String, Object>) def.get("platformGrants");
        }
    }

    static PlatformGrants.Release trino(boolean hiveCatalog, String managed, String external) {
        return trino("analytics", hiveCatalog, managed, external);
    }

    static PlatformGrants.Release trino(String namespace, boolean hiveCatalog, String managed, String external) {
        PlatformGrants.Release r = new PlatformGrants.Release();
        r.releaseName = "trino";
        r.namespace = namespace;
        r.realm = "EXAMPLE.COM";
        r.account = "trino-" + namespace;
        r.formValues = Map.of("hiveCatalog", Map.of("enabled", hiveCatalog));
        Map<String, String> context = new LinkedHashMap<>();
        context.put("hadoop.hdfsRangerServiceName", "c1_hadoop");
        context.put("ozone.rangerServiceName", "c1_ozone");
        if (managed != null) context.put("hive.warehouseDir", managed);
        if (external != null) context.put("hive.externalWarehouseDir", external);
        r.contextFields = context;
        return r;
    }

    private static List<String> accesses(JsonObject policy) {
        List<String> out = new ArrayList<>();
        policy.getAsJsonArray("policyItems").get(0).getAsJsonObject().getAsJsonArray("accesses")
                .forEach(a -> out.add(a.getAsJsonObject().get("type").getAsString()));
        return out;
    }

    @Test
    public void theHiveCatalogOnHdfsGetsReadAndWriteOnBothWarehouses() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(trinoBlock(), trino(true,
                "hdfs://nameservice1/warehouse/tablespace/managed/hive", "/warehouse/tablespace/external/hive"));

        assertNull(plan.refusal(), plan.refusal());
        assertTrue(plan.settings.isEmpty() && plan.tproxy.isEmpty());
        assertEquals(1, plan.policySets.size());
        PlatformGrants.PolicySet hdfs = plan.policySets.get(0);
        assertEquals("c1_hadoop", hdfs.serviceName());
        assertEquals("hdfs", hdfs.serviceType());
        assertEquals(2, hdfs.policies().size());
        JsonObject managed = hdfs.policies().get(0);
        assertEquals("/warehouse/tablespace/managed/hive", managed.getAsJsonObject("resources").getAsJsonObject("path")
                .getAsJsonArray("values").get(0).getAsString());
        assertTrue(managed.getAsJsonObject("resources").getAsJsonObject("path").get("isRecursive").getAsBoolean());
        assertEquals(List.of("read", "write", "execute"), accesses(managed));
        assertEquals("trino-analytics", managed.getAsJsonArray("policyItems").get(0).getAsJsonObject()
                .getAsJsonArray("users").get(0).getAsString());
        assertEquals("kdps:storage/hdfs rw: /warehouse/tablespace/managed/hive", managed.get("name").getAsString());
        assertTrue(managed.get("description").getAsString().endsWith(" (KDPS storage)"));
        assertEquals("the release adds its account to the shared policies", "trino-analytics", hdfs.storageUser());
        assertTrue("shared policies keep no volume of the release", hdfs.volumes().isEmpty());
        assertNull(StoragePolicies.problem(arrayOf(hdfs.policies()), "hdfs", "trino-analytics"));
    }

    @Test
    public void aWarehouseOnOzoneGetsTheVolumeTheBucketAndItsKeys() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(trinoBlock(), trino(true,
                "ofs://ozone1/hive/warehouse/managed", "o3fs://warehouse.hive.ozone1/external"));

        assertNull(plan.refusal());
        PlatformGrants.PolicySet ozone = plan.policySets.get(0);
        assertEquals("c1_ozone", ozone.serviceName());
        assertEquals("the two locations share the volume and the bucket", 4, ozone.policies().size());
        JsonObject volume = ozone.policies().get(0);
        assertEquals(List.of("read", "list"), accesses(volume));
        JsonObject keys = ozone.policies().get(2);
        assertEquals(List.of("managed", "managed/*"), NamedRangerPolicy.strings(keys.getAsJsonObject("resources")
                .getAsJsonObject("key").get("values")));
        assertEquals(List.of("read", "write", "create", "list", "delete"), accesses(keys));
        assertNull(StoragePolicies.problem(arrayOf(ozone.policies()), "ozone", "trino-analytics"));
        assertEquals(List.of("kdps:storage/ozone volume: hive", "kdps:storage/ozone bucket: hive/warehouse",
                "kdps:storage/ozone keys rw: hive/warehouse/managed", "kdps:storage/ozone keys rw: hive/warehouse/external"),
                ozone.names());
    }

    @Test
    public void withoutTheHiveCatalogNothingIsGiven() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(trinoBlock(), trino(false, "/warehouse/managed/hive", null));

        assertTrue(plan.isEmpty());
    }

    /** Deploys a Trino release (catalog on or off) against {@code ranger}, its record kept in {@code record}. */
    private static void deploy(PlatformGrantsRunnerTest.FakeRanger ranger, PlatformGrantsRecord record, String namespace,
                               boolean hiveCatalog) throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(trinoBlock(), trino(namespace, hiveCatalog,
                "/warehouse/managed/hive", null));
        assertNull(plan.refusal());
        PlatformGrantsRunner.applyPolicies(plan, record.copy(), null, "(KDPS default/" + namespace + "/trino)", ranger,
                PlatformGrantsRunner.Journal.of(record), l -> { });
    }

    /** Uninstalls the release whose record is {@code record}. */
    private static void uninstall(PlatformGrantsRunnerTest.FakeRanger ranger, PlatformGrantsRecord record,
                                  String namespace) throws Exception {
        PlatformGrantsRunner.applyPolicies(new PlatformGrants.Plan(), record.copy(), null,
                "(KDPS default/" + namespace + "/trino)", ranger, PlatformGrantsRunner.Journal.of(record), l -> { });
    }

    private static final String WAREHOUSE = "kdps:storage/hdfs rw: /warehouse/managed/hive";

    private static java.util.Set<String> users(PlatformGrantsRunnerTest.FakeRanger ranger) {
        JsonObject p = ranger.policies.get("c1_hadoop").get(WAREHOUSE);
        return p == null ? null : StoragePolicies.users(p);
    }

    @Test
    public void turningTheCatalogOffTakesTheAccountBack() throws Exception {
        PlatformGrantsRunnerTest.FakeRanger ranger = new PlatformGrantsRunnerTest.FakeRanger();
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(ranger, record, "analytics", true);
        assertEquals(Set.of("trino-analytics"), users(ranger));
        assertEquals("the record says which account was added to which policy", "trino-analytics",
                record.policies().get(0).storageUser());

        int writes = ranger.writes;
        deploy(ranger, record, "analytics", true);
        assertEquals("a second deploy writes nothing", writes, ranger.writes);

        deploy(ranger, record, "analytics", false);
        assertNull("the last account gone, the policy goes", users(ranger));
        assertTrue(record.policies().isEmpty());
    }

    @Test
    public void twoReleasesShareTheWarehousePolicyAndEachTakesBackOnlyItsAccount() throws Exception {
        PlatformGrantsRunnerTest.FakeRanger ranger = new PlatformGrantsRunnerTest.FakeRanger();
        PlatformGrantsRecord first = new PlatformGrantsRecord();
        PlatformGrantsRecord second = new PlatformGrantsRecord();
        deploy(ranger, first, "analytics", true);
        deploy(ranger, second, "finance", true);
        assertEquals(1, ranger.policies.get("c1_hadoop").size());
        assertEquals(Set.of("trino-analytics", "trino-finance"), users(ranger));

        uninstall(ranger, first, "analytics");
        assertEquals("the second release keeps its access", Set.of("trino-finance"), users(ranger));

        uninstall(ranger, second, "finance");
        assertNull("the last one deletes the policy", users(ranger));
    }

    @Test
    public void aPolicyKdpsDoesNotShareIsNeverTouched() throws Exception {
        PlatformGrantsRunnerTest.FakeRanger ranger = new PlatformGrantsRunnerTest.FakeRanger();
        JsonObject byHand = PlatformGrants.plan(trinoBlock(), trino("finance", true, "/warehouse/managed/hive", null))
                .policySets.get(0).policies().get(0).deepCopy();
        byHand.addProperty("description", "made by hand");
        ranger.policies.computeIfAbsent("c1_hadoop", s -> new LinkedHashMap<>()).put(WAREHOUSE, byHand);

        try {
            deploy(ranger, new PlatformGrantsRecord(), "analytics", true);
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertEquals(0, ranger.writes);
        }
        PlatformGrantsRecord recorded = new PlatformGrantsRecord();
        recorded.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs", List.of(WAREHOUSE), false,
                List.of(), "trino-finance"));
        try {
            uninstall(ranger, recorded, "finance");
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertEquals(Set.of("trino-finance"), users(ranger));
        }
    }

    @Test
    public void aSharedPolicyAnAdministratorChangedIsNeitherJoinedNorLeft() throws Exception {
        PlatformGrantsRunnerTest.FakeRanger ranger = new PlatformGrantsRunnerTest.FakeRanger();
        PlatformGrantsRecord first = new PlatformGrantsRecord();
        deploy(ranger, first, "analytics", true);
        JsonObject p = ranger.policies.get("c1_hadoop").get(WAREHOUSE);
        p.getAsJsonArray("policyItems").add(com.google.gson.JsonParser.parseString(
                "{\"users\":[\"alice\"],\"accesses\":[{\"type\":\"read\",\"isAllowed\":true}]}"));
        JsonObject before = p.deepCopy();
        int writes = ranger.writes;

        try {
            deploy(ranger, new PlatformGrantsRecord(), "finance", true);
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("was changed outside KDPS"));
        }
        try {
            uninstall(ranger, first, "analytics");
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("was changed outside KDPS"));
        }
        assertEquals(writes, ranger.writes);
        assertEquals(before, ranger.policies.get("c1_hadoop").get(WAREHOUSE));
    }

    @Test
    public void theSameAccountRecordedUnderAnotherContextIdStillHoldsIt() {
        PlatformGrantsRecord mine = new PlatformGrantsRecord();
        mine.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs", List.of(WAREHOUSE), false,
                List.of(), "trino-analytics"));
        PlatformGrantsRecord other = new PlatformGrantsRecord();
        other.policies().add(new PlatformGrantsRecord.Policies("managed-c1", "c1_hadoop", "hdfs", List.of(WAREHOUSE),
                false, List.of(), "trino-analytics"));

        List<String> kept = new ArrayList<>();
        assertTrue(mine.withoutStorageGrantsHeldBy(List.of(other), kept).policies().isEmpty());
        assertEquals(List.of(WAREHOUSE), kept);
    }

    @Test
    public void anotherReleaseWithTheSameAccountKeepsItInTheSharedPolicies() {
        PlatformGrantsRecord mine = new PlatformGrantsRecord();
        mine.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs", List.of(WAREHOUSE), false,
                List.of(), "trino-analytics"));
        mine.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs", List.of("kdps:c/analytics/trino: x"),
                false, List.of()));
        PlatformGrantsRecord sameAccount = mine.copy();
        PlatformGrantsRecord otherAccount = new PlatformGrantsRecord();
        otherAccount.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs", List.of(WAREHOUSE), false,
                List.of(), "trino-finance"));

        List<String> kept = new ArrayList<>();
        assertEquals("another account there does not hold mine", 2,
                mine.withoutStorageGrantsHeldBy(List.of(otherAccount), kept).policies().size());
        assertTrue(kept.isEmpty());
        PlatformGrantsRecord left = mine.withoutStorageGrantsHeldBy(List.of(otherAccount, sameAccount), kept);
        assertEquals(1, left.policies().size());
        assertNull("the release's own policies are not shared", left.policies().get(0).storageUser());
        assertEquals(List.of(WAREHOUSE), kept);
        assertEquals("unknown others: the shared ones stay", 1,
                mine.withoutStorageGrantsHeldBy(null, new ArrayList<>()).policies().size());
    }

    @Test
    public void theRecordKeepsWhichAccountWasAddedWhere() {
        PlatformGrantsRecord r = new PlatformGrantsRecord();
        r.policies().add(new PlatformGrantsRecord.Policies("ctx", "c1_hadoop", "hdfs", List.of(WAREHOUSE), false,
                List.of(), "trino-analytics"));

        com.fasterxml.jackson.databind.node.ObjectNode node =
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        r.write(node);
        PlatformGrantsRecord read = PlatformGrantsRecord.read(node);

        assertEquals("trino-analytics", read.policies().get(0).storageUser());
    }

    @Test
    public void aLocationTooWideOrUnknownGivesNothingButSaysSo() throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(trinoBlock(), trino(true, "hdfs://ns1/", "s3a://bucket/x"));

        assertNull(plan.refusal());
        assertTrue(plan.policySets.isEmpty());
        assertEquals(2, plan.notices.size());

        PlatformGrants.Plan blank = PlatformGrants.plan(trinoBlock(), trino(true, null, null));
        assertTrue(blank.policySets.isEmpty());
        assertTrue(blank.notices.get(0).contains("does not say where"));
    }

    @Test
    public void aFileSystemRangerDoesNotProtectGetsNoPolicy() throws Exception {
        PlatformGrants.Release r = trino(true, "/warehouse/managed/hive", null);
        r.contextFields = Map.of("hive.warehouseDir", "/warehouse/managed/hive");

        PlatformGrants.Plan plan = PlatformGrants.plan(trinoBlock(), r);

        assertNull(plan.refusal());
        assertTrue(plan.policySets.isEmpty());
        assertTrue(plan.notices.toString(), plan.notices.stream().anyMatch(n -> n.contains("not protected by Ranger")));
    }

    @Test
    public void aLocationMustComeFromThePlatformContext() {
        for (String location : List.of("/warehouse", "{{form.path}}", "{{namespace}}")) {
            Map<String, Object> block = Map.of("actions", List.of(Map.of("key", "s", "kind", "storageAccess",
                    "locations", List.of(location), "access", "readWrite")));
            assertNotNull(location, PlatformGrants.plan(block, trino(true, null, null)).refusal());
        }
        Map<String, Object> all = Map.of("actions", List.of(Map.of("key", "s", "kind", "storageAccess",
                "locations", List.of("{{context.hive.warehouseDir}}"), "access", "all")));
        assertNotNull(PlatformGrants.plan(all, trino(true, "/w/h", null)).refusal());
    }

    @Test
    public void locationsAreReadStrictly() {
        assertEquals("/a/b", StorageLocation.parse("hdfs://ns/a/b/").path());
        assertEquals("hdfs", StorageLocation.parse("viewfs://cluster/a/b").type());
        assertNotNull(StorageLocation.parse("/a").problem());
        assertNotNull(StorageLocation.parse("/a/*/b").problem());
        assertNotNull(StorageLocation.parse("/a/../b").problem());
        assertNotNull(StorageLocation.parse("a/b").problem());
        assertNotNull(StorageLocation.parse("ofs://om/vol").problem());
        assertNotNull(StorageLocation.parse("ofs://om/Vol/bucket").problem());
        StorageLocation bucket = StorageLocation.parse("ofs://om/vol/bucket");
        assertEquals("", bucket.path());
        assertEquals(Set.of("*"), Set.copyOf(NamedRangerPolicy.strings(bucket.policies("trino-a", true).get(2)
                .getAsJsonObject("resources").getAsJsonObject("key").get("values"))));
        assertEquals(List.of("read", "execute"), accesses(StorageLocation.parse("/a/b")
                .policies("trino-a", false).get(0)));
    }

    @Test
    public void anotherPolicyOverTheSameWarehouseStopsWithAPlainMessage() {
        String message = org.apache.ambari.view.k8s.service.om.OmAtlasProvisioning.namedPolicyConflict(
                "hive warehouse", WAREHOUSE);
        assertTrue(message.contains("'hive warehouse'"));
        assertTrue(message.contains("does not change a policy it did not write"));
    }

    private static com.google.gson.JsonArray arrayOf(List<JsonObject> policies) {
        com.google.gson.JsonArray a = new com.google.gson.JsonArray();
        policies.forEach(a::add);
        return a;
    }
}
