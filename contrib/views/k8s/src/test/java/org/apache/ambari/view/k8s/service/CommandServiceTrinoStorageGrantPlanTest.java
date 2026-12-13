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

package org.apache.ambari.view.k8s.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.ambari.view.k8s.model.CommandType;
import org.apache.ambari.view.k8s.requests.HelmDeployRequest;
import org.apache.ambari.view.k8s.store.CommandEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Trino's storage rights follow its catalogs: a deploy with the Hive catalog plans the Ranger policies of the Hive
 * warehouses before the chart, one without plans nothing, and no cluster setting is ever planned for Trino.
 */
@EnableKubernetesMockClient(crud = true)
class CommandServiceTrinoStorageGrantPlanTest {

    @TempDir
    Path workDir;

    KubernetesMockServer server;
    KubernetesClient client;

    private DeployPlanningFixture fixture;

    @BeforeEach
    void setUp() throws Exception {
        fixture = new DeployPlanningFixture(workDir, ctx -> new KubernetesService(ctx, client, true));
        fixture.secureCluster();
        fixture.ambari.config("hive-site", Map.of("hive.metastore.uris", "thrift://hms.example.com:9083",
                "hive.metastore.warehouse.dir", "/warehouse/tablespace/managed/hive",
                "hive.metastore.warehouse.external.dir", "ofs://ozone1/hive/warehouse/external"));
        fixture.ambari.component("HIVE/HIVE_METASTORE", "hms.example.com");
        fixture.ambari.config("ranger-hdfs-plugin-properties", Map.of("ranger-hdfs-plugin-enabled", "Yes"));
        fixture.ambari.config("ranger-hdfs-security", Map.of("ranger.plugin.hdfs.service.name", "{{repo_name}}"));
        fixture.ambari.config("ranger-ozone-plugin-properties", Map.of("ranger-ozone-plugin-enabled", "Yes"));
        fixture.ambari.config("ranger-ozone-security", Map.of("ranger.plugin.ozone.service.name", "c1_ozone"));
    }

    @AfterEach
    void tearDown() throws Exception {
        fixture.close();
    }

    private HelmDeployRequest trino(boolean hiveCatalog) throws Exception {
        HelmDeployRequest request = fixture.trino(true);
        request.getFormValues().put("hiveCatalog", Map.of("enabled", hiveCatalog,
                "metastoreUri", "thrift://hms.example.com:9083"));
        request.getValues().put("hiveCatalog", Map.of("enabled", hiveCatalog));
        return request;
    }

    @Test
    void theHiveCatalogPlansTheWarehousePoliciesBeforeTheChart() throws Exception {
        List<CommandEntity> steps = fixture.steps(fixture.plan(trino(true)));
        List<String> types = DeployPlanningFixture.types(steps);

        int policies = types.indexOf(CommandType.PLATFORM_GRANTS_POLICIES.name());
        assertTrue(policies >= 0, types.toString());
        assertTrue(policies < types.indexOf(CommandType.HELM_DEPLOY.name()), types.toString());
        assertFalse(types.contains(CommandType.PLATFORM_GRANTS_SETTINGS.name()), "Trino changes no cluster setting");
        Map<String, Object> params = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.PLATFORM_GRANTS_POLICIES.name()));
        assertEquals("TRINO", params.get("serviceKey"));
        @SuppressWarnings("unchecked")
        Map<String, Object> form = (Map<String, Object>) params.get(CommandService.PLATFORM_GRANTS_FORM);
        assertEquals(java.util.Set.of("hiveCatalog.enabled"), java.util.Set.copyOf(form.keySet()),
                "only the form values the block reads travel with the step");
        assertEquals("trino-analytics", params.get("_releaseRangerService"),
                "the release's own Ranger service, as its Ranger steps named the repository");
    }

    @Test
    void aKeytabTheOperatorChoseStaysUngrantedAtStepTime() throws Exception {
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("releaseName", "trino");
        params.put("namespace", DeployPlanningFixture.NS);
        params.put("serviceKey", "TRINO");
        params.put("_cluster", "c1");
        params.put("_baseUri", fixture.ambari.baseUri());
        params.put("_callerHeaders", DeployPlanningFixture.adminHeaders());
        // The step carries only what the block reads: the keytab choice travels in a parameter of its own.
        params.put(CommandService.PLATFORM_GRANTS_FORM, Map.of("hiveCatalog.enabled", true));
        params.put(CommandService.PLATFORM_GRANTS_OPERATOR_KEYTAB, "true");

        String result = fixture.service.runPlatformGrantPolicies(params, "step-1");

        assertEquals("{}", result);
        assertFalse(fixture.ambari.requests.stream().anyMatch(r -> r.contains("ranger_policy")),
                fixture.ambari.requests.toString());
    }

    private void recordedTrino(String release, String account) {
        ReleaseMetadataService metadata = new ReleaseMetadataService(fixture.view.context);
        metadata.recordInstallOrUpgrade(DeployPlanningFixture.NS, release, "TRINO", null, "trino", null, "1.0", null,
                null, null, null, null, null, "DIRECT_HELM", null, null, null, null, null, null, null, null, null);
        org.apache.ambari.view.k8s.service.grants.PlatformGrantsRecord r =
                new org.apache.ambari.view.k8s.service.grants.PlatformGrantsRecord();
        r.policies().add(new org.apache.ambari.view.k8s.service.grants.PlatformGrantsRecord.Policies(null,
                "c1_hadoop", "hdfs", List.of("kdps:storage/hdfs rw: /warehouse/tablespace/managed/hive"), false,
                List.of(), account));
        metadata.recordProvisioning(DeployPlanningFixture.NS, release, l -> l.setPlatformGrants(r));
    }

    @Test
    void turningTheCatalogOffLeavesTheAccountWhileAnotherReleaseOfTheNamespaceRecordsIt() throws Exception {
        String account = "trino-" + DeployPlanningFixture.NS;
        recordedTrino("trino", account);
        recordedTrino("trino-b", account);
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("releaseName", "trino");
        params.put("namespace", DeployPlanningFixture.NS);
        params.put("serviceKey", "TRINO");
        params.put("_cluster", "c1");
        params.put("_baseUri", fixture.ambari.baseUri());
        params.put("_callerHeaders", DeployPlanningFixture.adminHeaders());
        params.put(CommandService.PLATFORM_GRANTS_FORM, Map.of("hiveCatalog.enabled", false));

        String result = fixture.service.runPlatformGrantPolicies(params, "step-1");

        assertEquals("{}", result);
        assertFalse(fixture.ambari.requests.stream().anyMatch(r -> r.contains("ranger_policy")),
                "the account another release of the namespace records stays: " + fixture.ambari.requests);
    }

    @Test
    void turningTheCatalogOffAsksToTakeTheAccountBackWhenNoOtherReleaseRecordsIt() throws Exception {
        recordedTrino("trino", "trino-" + DeployPlanningFixture.NS);
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        params.put("releaseName", "trino");
        params.put("namespace", DeployPlanningFixture.NS);
        params.put("serviceKey", "TRINO");
        params.put("_cluster", "c1");
        params.put("_baseUri", fixture.ambari.baseUri());
        params.put("_callerHeaders", DeployPlanningFixture.adminHeaders());
        params.put(CommandService.PLATFORM_GRANTS_FORM, Map.of("hiveCatalog.enabled", false));

        try {
            fixture.service.runPlatformGrantPolicies(params, "step-1");
        } catch (Exception theFakeAmbariRunsNoAction) {
            // Only the request matters here.
        }

        assertTrue(fixture.ambari.requests.stream().anyMatch(r -> r.equals("POST /api/v1/clusters/c1/ranger_policy")),
                "the account is taken back through the Ambari server");
    }

    @Test
    void theGroupsOfPeopleGetTheirPoliciesOnceTheReleasesRangerServiceExists() throws Exception {
        HelmDeployRequest request = trino(false);
        request.getFormValues().put("ui_trino_people_groups", "analysts");
        request.getFormValues().put("accessControl", Map.of("type", "ranger"));

        List<String> types = DeployPlanningFixture.types(fixture.steps(fixture.plan(request)));

        int policies = types.indexOf(CommandType.PLATFORM_GRANTS_POLICIES.name());
        assertTrue(policies > types.indexOf(CommandType.RANGER_REPOSITORY_CREATION.name()), types.toString());
        assertTrue(policies < types.indexOf(CommandType.HELM_DEPLOY.name()), types.toString());
        assertTrue(types.indexOf(CommandType.RANGER_REPOSITORY_CREATION.name()) >= 0, types.toString());
    }

    @Test
    void aRangerServiceNamedInTheValuesIsTheOneThePeoplePoliciesGoTo() throws Exception {
        HelmDeployRequest request = trino(false);
        request.getFormValues().put("ui_trino_people_groups", "analysts");
        request.getFormValues().put("accessControl", Map.of("type", "ranger"));
        request.getValues().put("ranger", new java.util.LinkedHashMap<>(Map.of("serviceName", "trino-custom")));

        List<CommandEntity> steps = fixture.steps(fixture.plan(request));

        Map<String, Object> repository = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.RANGER_REPOSITORY_CREATION.name()));
        Map<String, Object> policies = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.PLATFORM_GRANTS_POLICIES.name()));
        assertEquals("trino-custom", repository.get("_rangerRepositoryName"));
        assertEquals("trino-custom", policies.get("_releaseRangerService"), "the same service as the repository step");
    }

    private static final String ACCOUNT = "trino-" + DeployPlanningFixture.NS;
    private static final String WRITE = "select,create,alter,drop";

    private void recordedRelease(String release) {
        ReleaseMetadataService metadata = new ReleaseMetadataService(fixture.view.context);
        if (metadata.find(DeployPlanningFixture.NS, release) == null) {
            metadata.recordInstallOrUpgrade(DeployPlanningFixture.NS, release, "TRINO", null, "trino", null, "1.0", null,
                    null, null, null, null, null, "DIRECT_HELM", null, null, null, null, null, null, null, null, null);
        }
    }

    /** A Hive data grant recorded for a release, as RANGER_POLICY_GRANT_HIVE_READ records it. */
    private void recordHiveGrant(String release, String access, String found) {
        recordedRelease(release);
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(DeployPlanningFixture.NS, release,
                l -> l.addRangerGrant(new org.apache.ambari.view.k8s.store.ProvisioningLedger.RangerGrant(null,
                        "c1_hive", ACCOUNT, access, CommandService.HIVE_ALL_RESOURCES,
                        fixture.service.hivePolicyName(DeployPlanningFixture.NS, release, "read"), true, true, found)));
    }

    private void recordWritesOption(String release, boolean on) {
        recordedRelease(release);
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(DeployPlanningFixture.NS, release,
                l -> l.setOption("hiveCatalog.allowWrites", on));
    }

    /** A redeploy of the release with its values and no service form (Resync / restart, Refresh security profile). */
    private HelmDeployRequest withoutForm() throws Exception {
        HelmDeployRequest request = trino(true);
        request.setFormValues(new java.util.LinkedHashMap<>());
        return request;
    }

    private Map<String, Object> hiveGrantStep(HelmDeployRequest request) throws Exception {
        List<CommandEntity> steps = fixture.steps(fixture.plan(request));
        return fixture.params(DeployPlanningFixture.step(steps, CommandType.RANGER_POLICY_GRANT_HIVE_READ.name()));
    }

    /** The service, with Ranger left alone: what each take-back would have revoked. */
    private List<org.apache.ambari.view.k8s.store.ProvisioningLedger.RangerGrant> revokedBy(CommandService spy)
            throws Exception {
        org.mockito.ArgumentCaptor<org.apache.ambari.view.k8s.store.ProvisioningLedger.RangerGrant> grants =
                org.mockito.ArgumentCaptor.forClass(org.apache.ambari.view.k8s.store.ProvisioningLedger.RangerGrant.class);
        org.mockito.Mockito.verify(spy, org.mockito.Mockito.atLeast(0)).revokeHiveGrant(org.mockito.ArgumentMatchers.any(),
                grants.capture());
        return grants.getAllValues();
    }

    private CommandService rangerLeftAlone() throws Exception {
        CommandService spy = org.mockito.Mockito.spy(fixture.service);
        org.mockito.Mockito.doNothing().when(spy).revokeHiveGrant(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
        return spy;
    }

    private Map<String, Object> revokeParams(boolean keepRead) {
        Map<String, Object> params = new java.util.LinkedHashMap<>(Map.of("releaseName", "trino",
                "namespace", DeployPlanningFixture.NS));
        if (keepRead) params.put(CommandService.HIVE_KEEP_READ_PARAM, "true");
        return params;
    }

    @Test
    void untickedTheHiveGrantIsTheReadOneItAlwaysWas() throws Exception {
        Map<String, Object> grant = hiveGrantStep(trino(true));

        assertFalse(grant.containsKey(CommandService.HIVE_ACCESS_PARAM), grant::toString);
        assertFalse(grant.containsKey(CommandService.HIVE_URL_ACCESS_PARAM), grant::toString);
    }

    @Test
    void tickedTheHiveGrantAddsTheWriteRightsAndTheWarehouses() throws Exception {
        HelmDeployRequest request = trino(true);
        request.getFormValues().put("hiveCatalog", Map.of("enabled", true, "allowWrites", true,
                "metastoreUri", "thrift://hms.example.com:9083"));

        Map<String, Object> grant = hiveGrantStep(request);

        assertEquals(WRITE, grant.get(CommandService.HIVE_ACCESS_PARAM));
        assertEquals("read,write", grant.get(CommandService.HIVE_URL_ACCESS_PARAM));
        assertEquals(Boolean.TRUE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("hiveCatalog.allowWrites"), "recorded with the release");
    }

    @Test
    void aRedeployWithoutTheFormKeepsTheRecordedHiveWrites() throws Exception {
        recordHiveGrant("trino", WRITE, null);
        recordWritesOption("trino", true);

        List<CommandEntity> steps = fixture.steps(fixture.plan(withoutForm()));
        List<String> types = DeployPlanningFixture.types(steps);
        Map<String, Object> grant = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.RANGER_POLICY_GRANT_HIVE_READ.name()));

        assertFalse(types.contains(CommandType.RANGER_POLICY_REVOKE_HIVE.name()), types.toString());
        assertEquals(WRITE, grant.get(CommandService.HIVE_ACCESS_PARAM));
        assertEquals("read,write", grant.get(CommandService.HIVE_URL_ACCESS_PARAM));
        assertEquals(Map.of("hiveCatalog.allowWrites", true),
                fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino"), "the record is kept");
    }

    @Test
    void aReleaseFromOriginMasterKeepsItsReadGrantOnARedeployWithoutTheForm() throws Exception {
        // As origin/master recorded it: select under the policy name it used, no option recorded.
        recordedRelease("trino");
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(DeployPlanningFixture.NS, "trino",
                l -> l.addRangerGrant(new org.apache.ambari.view.k8s.store.ProvisioningLedger.RangerGrant(null,
                        "c1_hive", ACCOUNT, "select", CommandService.HIVE_ALL_RESOURCES, "kdps-trino-hive-read", true,
                        true)));

        List<CommandEntity> steps = fixture.steps(fixture.plan(withoutForm()));
        List<String> types = DeployPlanningFixture.types(steps);
        Map<String, Object> grant = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.RANGER_POLICY_GRANT_HIVE_READ.name()));

        assertFalse(types.contains(CommandType.RANGER_POLICY_REVOKE_HIVE.name()), types.toString());
        assertFalse(grant.containsKey(CommandService.HIVE_ACCESS_PARAM), "read only, as before: " + grant);
        assertTrue(fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino").isEmpty(),
                "nothing new is recorded by a redeploy without the form");
    }

    @Test
    void untickingWritesInTheFormTakesThemBackBeforeTheReadGrantAndKeepsSelect() throws Exception {
        recordHiveGrant("trino", WRITE, null);
        recordWritesOption("trino", true);

        // The wizard's form, with the box unticked (left out: unticked).
        List<CommandEntity> steps = fixture.steps(fixture.plan(trino(true)));
        List<String> types = DeployPlanningFixture.types(steps);
        int revoke = types.indexOf(CommandType.RANGER_POLICY_REVOKE_HIVE.name());
        assertTrue(revoke >= 0 && revoke < types.indexOf(CommandType.RANGER_POLICY_GRANT_HIVE_READ.name()),
                types.toString());
        Map<String, Object> params = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.RANGER_POLICY_REVOKE_HIVE.name()));
        assertEquals("true", params.get(CommandService.HIVE_KEEP_READ_PARAM));
        assertEquals(Boolean.FALSE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("hiveCatalog.allowWrites"), "the untick is recorded");

        CommandService spy = rangerLeftAlone();
        spy.revokeRecordedHiveGrants(params, "step-1");

        assertEquals(List.of("create,alter,drop"), revokedBy(spy).stream().map(g -> g.access()).toList());
        var left = fixture.service.recordedHiveGrants(DeployPlanningFixture.NS, "trino");
        assertEquals(1, left.size());
        assertEquals("select", left.get(0).access(), "the read grant stays");
    }

    @Test
    void writesAnotherReleaseOfTheAccountDoesNotRecordAreTakenBackNotOrphaned() throws Exception {
        recordHiveGrant("trino", WRITE, null);
        recordHiveGrant("trino-b", "select", null); // same account, read only

        CommandService spy = rangerLeftAlone();
        spy.revokeRecordedHiveGrants(revokeParams(true), "step-1");

        assertEquals(List.of("create,alter,drop"), revokedBy(spy).stream().map(g -> g.access()).toList(),
                "trino-b does not need them: nobody would ever take them back");
        assertEquals("select", fixture.service.recordedHiveGrants(DeployPlanningFixture.NS, "trino").get(0).access());
        assertEquals("select", fixture.service.recordedHiveGrants(DeployPlanningFixture.NS, "trino-b").get(0).access());
    }

    @Test
    void writesAnotherReleaseOfTheAccountRecordsStayItsRecordHoldsThem() throws Exception {
        recordHiveGrant("trino", WRITE, null);
        recordHiveGrant("trino-b", WRITE, null);

        CommandService spy = rangerLeftAlone();
        String result = spy.revokeRecordedHiveGrants(revokeParams(true), "step-1");

        assertTrue(revokedBy(spy).isEmpty(), "Ranger untouched: " + result);
        assertTrue(result.contains("release " + DeployPlanningFixture.NS + "/trino-b records it"), result);
        assertEquals("select", fixture.service.recordedHiveGrants(DeployPlanningFixture.NS, "trino").get(0).access());
        assertEquals(WRITE, fixture.service.recordedHiveGrants(DeployPlanningFixture.NS, "trino-b").get(0).access(),
                "trino-b's own record takes them back once it no longer needs them");

        // trino-b unticks later: trino records select only now, so the writes go.
        Map<String, Object> b = revokeParams(true);
        b.put("releaseName", "trino-b");
        CommandService spyB = rangerLeftAlone();
        spyB.revokeRecordedHiveGrants(b, "step-2");
        assertEquals(List.of("create,alter,drop"), revokedBy(spyB).stream().map(g -> g.access()).toList());
    }

    @Test
    void anAccessTheAccountHeldByHandIsNeverTakenBack() throws Exception {
        recordHiveGrant("trino", WRITE, "alter");

        CommandService spy = rangerLeftAlone();
        String result = spy.revokeRecordedHiveGrants(revokeParams(true), "step-1");

        assertEquals(List.of("create,drop"), revokedBy(spy).stream().map(g -> g.access()).toList(), result);
        assertTrue(result.contains("alter: the account held it before KDPS granted"), result);
    }

    @Test
    void whatTheAccountHeldIsFoundOnlyWhenNoReleaseRecordsIt() throws Exception {
        String policy = fixture.service.hivePolicyName(DeployPlanningFixture.NS, "trino", "read");
        Map<String, Object> params = new java.util.LinkedHashMap<>(Map.of("releaseName", "trino",
                "namespace", DeployPlanningFixture.NS));
        recordedRelease("trino");
        // The operator gave alter by hand: found.
        assertEquals("alter", fixture.service.foundAccesses(params, "c1_hive", ACCOUNT, policy, WRITE,
                java.util.Set.of("alter")));
        // An earlier deploy of this release added select; another release records create: neither is found.
        recordHiveGrant("trino", "select", null);
        recordHiveGrant("trino-b", "select,create", null);
        assertNull(fixture.service.foundAccesses(params, "c1_hive", ACCOUNT, policy, WRITE,
                java.util.Set.of("select", "create")));
        // Found once, found again at the next grant.
        recordHiveGrant("trino", WRITE, "drop");
        assertEquals("drop", fixture.service.foundAccesses(params, "c1_hive", ACCOUNT, policy, WRITE, java.util.Set.of()));
    }

    @Test
    void turningTheHiveCatalogOffTakesTheHiveGrantsBack() throws Exception {
        recordHiveGrant("trino", "select", null);

        List<String> types = DeployPlanningFixture.types(fixture.steps(fixture.plan(trino(false))));

        assertTrue(types.contains(CommandType.RANGER_POLICY_REVOKE_HIVE.name()), types.toString());
        assertFalse(types.contains(CommandType.RANGER_POLICY_GRANT_HIVE_READ.name()), types.toString());
    }

    @Test
    void theHivePoliciesOfAReleaseCannotBeConfusedWithAnothersName() {
        assertNotEquals(CommandService.hivePolicyName("east", "data-eng", "trino", "url"),
                CommandService.hivePolicyName("east", "data", "eng-trino", "url"));
        assertEquals("kdps:east:data-eng:trino: hive-url", CommandService.hivePolicyName("east", "data-eng", "trino",
                "url"));
    }

    @Test
    void theWarehouseGrantReachesRangerUnderItsRealNameOnTheDirectPath() throws Exception {
        // Review 11, R9-1: the url policy's name is looked up inside a URL path (createOrFindPolicy), where Ranger's
        // Tomcat answers 400 to an encoded '/'. The stand-in refuses it the same way; the step runs over HTTP, twice.
        try (org.apache.ambari.view.k8s.service.om.FakeRangerAdmin ranger =
                     new org.apache.ambari.view.k8s.service.om.FakeRangerAdmin()) {
            org.apache.ambari.view.k8s.model.ResolvedContext rc = storedRangerAdmin();
            rc.setRangerUrl(ranger.url());
            rc.setResolvedFields(Map.of("hive.warehouseDir", "hdfs://ns1/warehouse/tablespace/managed/hive",
                    "hive.rangerServiceName", "c1_hive"));
            CommandService step = asDeployOnlyUser(rc, true);
            recordedRelease("trino");
            Map<String, Object> params = new java.util.LinkedHashMap<>(Map.of("releaseName", "trino",
                    "namespace", DeployPlanningFixture.NS, "_principal", ACCOUNT, "_cluster", "c1",
                    CommandService.HIVE_ACCESS_PARAM, WRITE, CommandService.HIVE_URL_ACCESS_PARAM, "read,write"));
            String name = step.hivePolicyName(DeployPlanningFixture.NS, "trino", "url");

            step.grantRangerHiveReadViaAmbari(new java.util.LinkedHashMap<>(params), null);
            step.grantRangerHiveReadViaAmbari(new java.util.LinkedHashMap<>(params), null);

            com.google.gson.JsonObject url = ranger.byName("c1_hive", name);
            assertTrue(url != null, "the url policy is in Ranger under " + name + ": " + ranger.requests);
            assertEquals(List.of("hdfs://ns1/warehouse/tablespace/managed/hive",
                    "hdfs://ns1/warehouse/tablespace/managed/hive/*"),
                    org.apache.ambari.view.k8s.service.om.FakeRangerAdmin.values(url, "url"));
            assertEquals(List.of(List.of(ACCOUNT)),
                    org.apache.ambari.view.k8s.service.om.FakeRangerAdmin.grantees(url, "write"));
            assertTrue(ranger.requests.contains("GET /service/public/v2/api/service/c1_hive/policy/" + name),
                    "looked up by name in the path: " + ranger.requests);
            assertEquals(2, ranger.policies.size(), "the second run creates nothing: " + ranger.policies.keySet());
            // The stand-in is the strict one: the name the first round gave (with '/') is what Ranger refuses.
            assertThrows(IllegalStateException.class, () -> org.apache.ambari.view.k8s.service.om.OmAtlasProvisioning
                    .ensureHiveGrant(org.apache.ambari.view.k8s.utils.TlsPolicy.JVM_DEFAULT, ranger.url(), "admin", "pw",
                            "c1_hive", null, "kdps:default/" + DeployPlanningFixture.NS + "/trino: hive-url",
                            Map.of("url", List.of("hdfs://ns1/elsewhere/a")), ACCOUNT, List.of("read"), 5_000));
        }
    }

    @Test
    void hiveWritesOnAContextNamingNoWarehouseLocationSayThatNoLocationRightWasGiven() throws Exception {
        // Review 16, R11-6: create, alter and drop are given, but no url policy can be: said, never skipped silently.
        try (org.apache.ambari.view.k8s.service.om.FakeRangerAdmin ranger =
                     new org.apache.ambari.view.k8s.service.om.FakeRangerAdmin()) {
            org.apache.ambari.view.k8s.model.ResolvedContext rc = storedRangerAdmin();
            rc.setRangerUrl(ranger.url());
            rc.setResolvedFields(Map.of("hive.rangerServiceName", "c1_hive"));
            CommandService step = asDeployOnlyUser(rc, true);
            recordedRelease("trino");
            Map<String, Object> params = new java.util.LinkedHashMap<>(Map.of("releaseName", "trino",
                    "namespace", DeployPlanningFixture.NS, "_principal", ACCOUNT, "_cluster", "c1",
                    CommandService.HIVE_ACCESS_PARAM, WRITE, CommandService.HIVE_URL_ACCESS_PARAM, "read,write"));

            String result = step.grantRangerHiveReadViaAmbari(new java.util.LinkedHashMap<>(params), null);

            assertTrue(result.contains("names no Hive warehouse location for hive.warehouseDir or"
                    + " hive.externalWarehouseDir: no write right was given on a location"), result);
            assertNull(ranger.byName("c1_hive", step.hivePolicyName(DeployPlanningFixture.NS, "trino", "url")),
                    "no url policy");
        }
    }

    @Test
    void aRedeployWithoutTheFormPlansThePlatformGrantsWithTheRecordedPolarisOptionAndTheDeployedSwitches()
            throws Exception {
        recordedRelease("trino");
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(DeployPlanningFixture.NS, "trino",
                l -> l.setOption("icebergCatalog.polarisRealmHeaderOff", true));
        HelmDeployRequest request = withoutForm();
        request.getValues().put("icebergCatalog", Map.of("enabled", true));
        request.getValues().put("accessControl", Map.of("type", "ranger"));

        List<CommandEntity> steps = fixture.steps(fixture.plan(request));
        Map<String, Object> params = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.PLATFORM_GRANTS_POLICIES.name()));
        @SuppressWarnings("unchecked")
        Map<String, Object> form = (Map<String, Object>) params.get(CommandService.PLATFORM_GRANTS_FORM);

        // The step re-plans from these: the option recorded with the release, and the switches its actions are gated
        // on as the release's values hold them (a form-less redeploy used to see none, so took everything back).
        assertEquals(Boolean.TRUE, form.get("icebergCatalog.polarisRealmHeaderOff"), form::toString);
        assertEquals(Boolean.TRUE, form.get("icebergCatalog.enabled"), form::toString);
        assertEquals(Boolean.TRUE, form.get("hiveCatalog.enabled"), form::toString);
        assertEquals("ranger", form.get("accessControl.type"), form::toString);
    }

    @Test
    void aDeployWithTheFormDecidesFromTheFormOnly() throws Exception {
        recordedRelease("trino");
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(DeployPlanningFixture.NS, "trino",
                l -> l.setOption("icebergCatalog.polarisRealmHeaderOff", true));
        HelmDeployRequest request = trino(true);
        request.getValues().put("icebergCatalog", Map.of("enabled", true));

        List<CommandEntity> steps = fixture.steps(fixture.plan(request));
        Map<String, Object> params = fixture.params(DeployPlanningFixture.step(steps,
                CommandType.PLATFORM_GRANTS_POLICIES.name()));
        @SuppressWarnings("unchecked")
        Map<String, Object> form = (Map<String, Object>) params.get(CommandService.PLATFORM_GRANTS_FORM);

        assertFalse(form.containsKey("icebergCatalog.polarisRealmHeaderOff"), form::toString);
        assertFalse(form.containsKey("icebergCatalog.enabled"), "a value is not a form field: " + form);
        assertEquals(Boolean.FALSE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("icebergCatalog.polarisRealmHeaderOff"), "the form left it unticked");
    }

    @Test
    void aPolarisOptionThatChangesNothingIsRecordedUnticked() throws Exception {
        // Review 11, R9-5: ticked on a context whose Polaris KDPS cannot change (here the managed cluster has no Polaris),
        // the option did nothing: recorded unticked, so a redeploy without the form never applies it later.
        HelmDeployRequest request = trino(true);
        request.getFormValues().put("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true));
        request.getValues().put("icebergCatalog", Map.of("enabled", true));

        String id = fixture.plan(request);

        assertEquals(Boolean.FALSE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("icebergCatalog.polarisRealmHeaderOff"));
        String log = "";
        for (int i = 0; i < 200 && !log.contains("changes nothing on this deploy"); i++) {
            log = CommandLogService.get(fixture.view.context).read(id, 0, 1_000_000).content;
            Thread.sleep(25);
        }
        assertTrue(log.contains("'Let KDPS turn off Polaris's realm header requirement' changes nothing on this deploy"),
                log);

        // A redeploy without the form keeps whatever the release records (rule 2), applicable or not.
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(DeployPlanningFixture.NS, "trino",
                l -> l.setOption("icebergCatalog.polarisRealmHeaderOff", true));
        HelmDeployRequest formless = withoutForm();
        formless.getValues().put("icebergCatalog", Map.of("enabled", true));
        fixture.plan(formless);
        assertEquals(Boolean.TRUE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("icebergCatalog.polarisRealmHeaderOff"));
    }

    /**
     * Ambari fails (not a 404) when asked for the managed cluster's Polaris hosts: the context's Polaris is unread. The
     * test's stream provider hands an error body over instead of throwing, so the answer is one the client cannot read.
     */
    private void polarisUnreadable() {
        fixture.ambari.answer("GET /api/v1/clusters/c1/services/POLARIS", r -> new okhttp3.mockwebserver.MockResponse()
                .setResponseCode(500).setBody("<html><body>Server Error</body></html>"));
    }

    private String awaitLog(String id, String expected) throws InterruptedException {
        String log = "";
        for (int i = 0; i < 200 && !log.contains(expected); i++) {
            log = CommandLogService.get(fixture.view.context).read(id, 0, 1_000_000).content;
            Thread.sleep(25);
        }
        return log;
    }

    @Test
    void aPolarisThatCannotBeReadKeepsTheTickedOptionOfADeployWithTheForm() throws Exception {
        // Review 20, R13-2: the option is not recorded unticked, and the log gives the true reason.
        polarisUnreadable();
        HelmDeployRequest request = trino(true);
        request.getFormValues().put("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true));
        request.getValues().put("icebergCatalog", Map.of("enabled", true));

        String id = fixture.plan(request);

        assertEquals(Boolean.TRUE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("icebergCatalog.polarisRealmHeaderOff"));
        String log = awaitLog(id, "could not be read");
        assertTrue(log.contains("the platform context's Polaris could not be read, so KDPS changes nothing there on"
                + " this deploy and decides again at the next one"), log);
        assertFalse(log.contains("changes nothing on this deploy (the platform grant lines"), log);
        assertFalse(log.contains("not the platform context's"), log);
    }

    @Test
    void aPolarisThatCannotBeReadKeepsTheRecordedOptionOfARedeployWithoutTheForm() throws Exception {
        polarisUnreadable();
        recordedRelease("trino");
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(DeployPlanningFixture.NS, "trino",
                l -> l.setOption("icebergCatalog.polarisRealmHeaderOff", true));
        HelmDeployRequest formless = withoutForm();
        formless.getValues().put("icebergCatalog", Map.of("enabled", true));

        String id = fixture.plan(formless);

        assertEquals(Boolean.TRUE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("icebergCatalog.polarisRealmHeaderOff"));
        String log = awaitLog(id, "could not be read");
        assertTrue(log.contains("the platform context's Polaris could not be read"), log);
        assertFalse(log.contains("not the platform context's"), log);
    }

    @Test
    void aPolarisServingSeveralRealmsMakesTheOptionChangeNothing() {
        var plan = new org.apache.ambari.view.k8s.service.grants.PlatformGrants.Plan();
        plan.switchGates.put("polaris-application-properties/polaris.realm-context.require-header",
                java.util.Set.of("icebergCatalog.polarisRealmHeaderOff"));
        Map<String, Object> params = new java.util.LinkedHashMap<>(Map.of("_cluster", "c1",
                "_baseUri", fixture.ambari.baseUri(), "_callerHeaders", DeployPlanningFixture.adminHeaders()));

        fixture.ambari.config("polaris-application-properties", Map.of("polaris.realm-context.realms", "POLARIS,FINANCE",
                "polaris.realm-context.require-header", "true"));
        assertEquals(java.util.Set.of("icebergCatalog.polarisRealmHeaderOff"),
                fixture.service.gatesWithoutEffect(plan, params));

        fixture.ambari.config("polaris-application-properties", Map.of("polaris.realm-context.realms", "POLARIS",
                "polaris.realm-context.require-header", "true"));
        assertTrue(fixture.service.gatesWithoutEffect(plan, params).isEmpty());
    }

    @Test
    void theOptionsAndTheFoundAccessesSurviveTheLedger() {
        var ledger = new org.apache.ambari.view.k8s.store.ProvisioningLedger();
        ledger.setOption("hiveCatalog.allowWrites", true);
        ledger.setOption("icebergCatalog.polarisRealmHeaderOff", false);
        ledger.addRangerGrant(new org.apache.ambari.view.k8s.store.ProvisioningLedger.RangerGrant(null, "c1_hive",
                ACCOUNT, WRITE, CommandService.HIVE_ALL_RESOURCES, "kdps:default:analytics:trino: hive-read", true, true,
                "alter"));

        var read = org.apache.ambari.view.k8s.store.ProvisioningLedger.parse(ledger.toJson());

        assertEquals(Map.of("hiveCatalog.allowWrites", true, "icebergCatalog.polarisRealmHeaderOff", false),
                read.options());
        assertEquals("alter", read.rangerGrants().get(0).found());
        assertEquals(java.util.Set.of("select", "create", "drop"), read.rangerGrants().get(0).added());
    }

    /** A context whose Ranger administrator KDPS stores. */
    private static org.apache.ambari.view.k8s.model.ResolvedContext storedRangerAdmin() {
        org.apache.ambari.view.k8s.model.ResolvedContext rc = new org.apache.ambari.view.k8s.model.ResolvedContext();
        rc.setName("cdp-prod");
        rc.setRangerUrl("https://ranger.cdp.example.com:6182");
        rc.setRangerAdminUsername("admin");
        rc.setRangerAdminPassword("Stored-Ranger-Pass-1");
        return rc;
    }

    private CommandService asDeployOnlyUser(org.apache.ambari.view.k8s.model.ResolvedContext rc, boolean mayConfigure) {
        CommandService spy = org.mockito.Mockito.spy(fixture.service);
        org.mockito.Mockito.doReturn(mayConfigure).when(spy).callerMayConfigure();
        org.mockito.Mockito.doReturn(rc).when(spy).resolvePlatformContextForStep(org.mockito.ArgumentMatchers.any());
        return spy;
    }

    private HelmDeployRequest tickedWrites() throws Exception {
        HelmDeployRequest request = trino(true);
        request.getFormValues().put("hiveCatalog", Map.of("enabled", true, "allowWrites", true));
        request.setServiceFormCarried(true);
        return request;
    }

    @Test
    void aDeployOnlyUserCannotTickHiveWritesWhereKdpsWouldActWithAStoredRangerAdministrator() throws Exception {
        Map<String, Boolean> ticked = Map.of("hiveCatalog.allowWrites", true);
        CommandService operator = asDeployOnlyUser(storedRangerAdmin(), false);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> operator.checkConfigurationRight(tickedWrites(), ticked, null, null));
        assertTrue(refused.getMessage().contains("'Let Trino create and change tables in Hive' (Chart Settings step)"),
                refused.getMessage());
        assertTrue(refused.getMessage().contains("cdp-prod"), refused.getMessage());

        // An administrator may; on a context without a stored administrator (the Ambari server acts) anyone may.
        asDeployOnlyUser(storedRangerAdmin(), true).checkConfigurationRight(tickedWrites(), ticked, null, null);
        asDeployOnlyUser(new org.apache.ambari.view.k8s.model.ResolvedContext(), false)
                .checkConfigurationRight(tickedWrites(), ticked, null, null);
        // Unticking, or keeping what an administrator ticked before, is never refused.
        operator.checkConfigurationRight(tickedWrites(), Map.of("hiveCatalog.allowWrites", false), null, null);
        recordWritesOption("trino", true);
        operator.checkConfigurationRight(tickedWrites(), ticked, null, null);
    }

    private String planAs(CommandService who, HelmDeployRequest request) {
        return who.planReleaseDeploy(request, "charts", request.getVersion(), "http://ambari.test/commands",
                DeployPlanningFixture.adminHeaders(), java.net.URI.create(fixture.ambari.baseUri()), null, false);
    }

    @Test
    void aFlatUntickedKeyBesideANestedTickedOneIsReadTheSameWayByTheCheckTheRecordAndTheGrant() throws Exception {
        // Review 11, R9-2, first crafted request: the check and the record read the flat key, the grant read the nested
        // one, so a deploy-only user passed the check and got the write rights. Now one reading decides all three.
        CommandService operator = asDeployOnlyUser(storedRangerAdmin(), false);
        HelmDeployRequest request = trino(true);
        request.getFormValues().put("hiveCatalog.allowWrites", false);
        request.getFormValues().put("hiveCatalog", Map.of("enabled", true, "allowWrites", true,
                "metastoreUri", "thrift://hms.example.com:9083"));

        String id = planAs(operator, request);

        Map<String, Object> grant = fixture.params(DeployPlanningFixture.step(fixture.steps(id),
                CommandType.RANGER_POLICY_GRANT_HIVE_READ.name()));
        assertFalse(grant.containsKey(CommandService.HIVE_ACCESS_PARAM), "not granted: " + grant);
        assertFalse(grant.containsKey(CommandService.HIVE_URL_ACCESS_PARAM), grant::toString);
        assertEquals(Boolean.FALSE, fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino")
                .get("hiveCatalog.allowWrites"), "recorded as the grant read it");
    }

    @Test
    void theConfigurationRightIsCheckedWhateverTheFormSaysOfTheHiveCatalog() throws Exception {
        // Review 11, R9-2, second crafted request: the Hive catalog on in the chart values only (which the grant reads
        // first) and the box ticked in a form that does not say the catalog is on. The check used to skip it as hidden.
        HelmDeployRequest request = trino(true);
        request.getFormValues().put("hiveCatalog", Map.of("allowWrites", true));

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> planAs(asDeployOnlyUser(storedRangerAdmin(), false), request));
        assertTrue(refused.getMessage().contains("'Let Trino create and change tables in Hive' (Chart Settings step)"),
                refused.getMessage());
        assertNull(fixture.service.recordedOptions(DeployPlanningFixture.NS, "trino").get("hiveCatalog.allowWrites"),
                "nothing recorded");

        // The same request from a KDPS administrator: the grant does read the catalog from the values and gives writes,
        // which is what the check protects.
        HelmDeployRequest again = trino(true);
        again.getFormValues().put("hiveCatalog", Map.of("allowWrites", true));
        Map<String, Object> grant = fixture.params(DeployPlanningFixture.step(fixture.steps(planAs(
                asDeployOnlyUser(storedRangerAdmin(), true), again)), CommandType.RANGER_POLICY_GRANT_HIVE_READ.name()));
        assertEquals(WRITE, grant.get(CommandService.HIVE_ACCESS_PARAM), grant::toString);
    }

    @Test
    void withoutTheHiveCatalogNothingIsPlanned() throws Exception {
        List<String> types = DeployPlanningFixture.types(fixture.steps(fixture.plan(trino(false))));

        assertFalse(types.contains(CommandType.PLATFORM_GRANTS_POLICIES.name()), types.toString());
    }
}
