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

    private void recordedRelease(String release) {
        ReleaseMetadataService metadata = new ReleaseMetadataService(fixture.view.context);
        if (metadata.find(DeployPlanningFixture.NS, release) == null) {
            metadata.recordInstallOrUpgrade(DeployPlanningFixture.NS, release, "TRINO", null, "trino", null, "1.0", null,
                    null, null, null, null, null, "DIRECT_HELM", null, null, null, null, null, null, null, null, null);
        }
    }

    /** A redeploy of the release with its values and no service form (Resync / restart, Refresh security profile). */
    private HelmDeployRequest withoutForm() throws Exception {
        HelmDeployRequest request = trino(true);
        request.setFormValues(new java.util.LinkedHashMap<>());
        return request;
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
    void withoutTheHiveCatalogNothingIsPlanned() throws Exception {
        List<String> types = DeployPlanningFixture.types(fixture.steps(fixture.plan(trino(false))));

        assertFalse(types.contains(CommandType.PLATFORM_GRANTS_POLICIES.name()), types.toString());
    }
}
