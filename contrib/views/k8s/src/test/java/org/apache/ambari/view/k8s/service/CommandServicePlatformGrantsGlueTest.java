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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.apache.ambari.view.k8s.service.grants.PlatformGrants;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * What KDPS checks around a definition's platformGrants before it plans anything: which account it gives rights to,
 * that the platform context still exists, and that the release can record what the deploy adds.
 */
@EnableKubernetesMockClient(crud = true)
class CommandServicePlatformGrantsGlueTest {

    @TempDir
    Path workDir;

    KubernetesMockServer server;
    KubernetesClient client;

    private DeployPlanningFixture fixture;

    @BeforeEach
    void setUp() throws Exception {
        fixture = new DeployPlanningFixture(workDir, ctx -> new KubernetesService(ctx, client, true));
        fixture.secureCluster();
    }

    @AfterEach
    void tearDown() throws Exception {
        fixture.close();
    }

    private static StackServiceDef def(String template, String serviceName) {
        StackServiceDef def = new StackServiceDef();
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("key", "platform");
        entry.put("principalTemplate", template);
        if (serviceName != null) entry.put("serviceName", serviceName);
        def.kerberos = List.of(entry);
        def.platformGrants = Map.of("account", "platform", "actions", List.of());
        return def;
    }

    @Test
    void theAccountIsTheConstantServiceOfTheNamespace() {
        String[] account = fixture.service.platformGrantsAccount(def("{{service}}-{{namespace}}@{{realm}}", "aigov"),
                Map.of("account", "platform"), "assistant", "analytics", "EXAMPLE.COM");
        assertEquals("aigov-analytics", account[0]);
        assertNull(account[1]);
    }

    @Test
    void withoutServiceNameTheReleaseNameIsNeverTakenForTheService() {
        String[] account = fixture.service.platformGrantsAccount(def("{{service}}-{{namespace}}@{{realm}}", null),
                Map.of("account", "platform"), "hive", "analytics", "EXAMPLE.COM");
        assertNull(account[0], "never hive-analytics from the release name");
        assertTrue(account[1].contains("serviceName"), account[1]);

        String[] withRelease = fixture.service.platformGrantsAccount(
                def("{{releaseName}}-{{namespace}}@{{realm}}", "aigov"), Map.of(), "hive", "analytics", "EXAMPLE.COM");
        assertNull(withRelease[0]);
    }

    @Test
    void aContextThatNoLongerExistsFailsInsteadOfFallingBackToTheManagedCluster() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("_cluster", "c1");
        params.put("_baseUri", fixture.ambari.baseUri());
        params.put("_callerHeaders", DeployPlanningFixture.adminHeaders());

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> fixture.service.platformGrantsContext(params, "ctx-that-was-deleted"));
        assertTrue(refused.getMessage().contains("no longer exists"), refused.getMessage());
        assertNotNull(fixture.service.platformGrantsContext(params, null), "the managed default resolves");
    }

    @Test
    void anIntentThatCannotBeStoredFailsInsteadOfBeingDropped() {
        ReleaseMetadataService releases = new ReleaseMetadataService(fixture.view.context);
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 400; i++) huge.append("group-number-").append(i).append(',');
        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> releases.recordProvisioningOrFail(DeployPlanningFixture.NS, "assistant", ledger -> {
                    var r = new org.apache.ambari.view.k8s.service.grants.PlatformGrantsRecord();
                    r.groups().put("people", List.of(huge.toString().split(",")));
                    ledger.setPlatformGrants(r);
                }));
        assertTrue(refused.getMessage().contains("would not hold it"), refused.getMessage());
        assertNull(releases.provisioningOf(DeployPlanningFixture.NS, "assistant").platformGrants(),
                "nothing was recorded");

        releases.recordProvisioningOrFail(DeployPlanningFixture.NS, "assistant", ledger -> {
            var r = new org.apache.ambari.view.k8s.service.grants.PlatformGrantsRecord();
            r.groups().put("people", List.of("analysts"));
            ledger.setPlatformGrants(r);
        });
        assertEquals(List.of("analysts"), releases.provisioningOf(DeployPlanningFixture.NS, "assistant")
                .platformGrants().groups().get("people"));
    }

    @Test
    void aDeployWhoseRecordWouldNotFitIsRefusedBeforeAnything() {
        PlatformGrants.Plan plan = new PlatformGrants.Plan();
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 300; i++) many.append(i == 0 ? "" : ",").append("group-number-").append(i);
        plan.groups.put("people", List.of(many.toString().split(",")));

        String refusal = fixture.service.ledgerRefusal(DeployPlanningFixture.NS, "assistant", plan, Map.of());

        assertNotNull(refusal);
        assertTrue(refusal.contains("nothing was changed"), refusal);
        assertNull(fixture.service.ledgerRefusal(DeployPlanningFixture.NS, "assistant", new PlatformGrants.Plan(),
                Map.of()));
    }

    /** Ambari runs KDPS only (OpenShift, say): it manages no cluster. The deploy goes on without one, so must the preview. */
    @Test
    void thePreviewOfADeployOnAnAmbariThatManagesNoClusterIsNotARefusal() throws Exception {
        java.lang.reflect.Field f = CommandService.class.getDeclaredField("commandUtils");
        f.setAccessible(true);
        org.apache.ambari.view.k8s.utils.CommandUtils commandUtils = (org.apache.ambari.view.k8s.utils.CommandUtils) f.get(fixture.service);
        org.mockito.Mockito.doThrow(new org.apache.ambari.view.k8s.utils.CommandUtils.NoAmbariClusterException())
                .when(commandUtils).resolveClusterName(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any());

        for (String context : new String[] {"none", null}) {
            org.apache.ambari.view.k8s.requests.HelmDeployRequest request = new org.apache.ambari.view.k8s.requests.HelmDeployRequest();
            request.setServiceKey("TRINO");
            request.setReleaseName("sales");
            request.setNamespace(DeployPlanningFixture.NS);
            Map<String, Object> form = new LinkedHashMap<>();
            if (context != null) form.put("platformContextId", context);
            request.setFormValues(form);

            Map<String, Object> answer = fixture.service.previewPlatformGrants(request,
                    DeployPlanningFixture.adminHeaders(), java.net.URI.create(fixture.ambari.baseUri()));
            assertNull(answer.get("refusal"), "context " + context + ": " + answer.get("refusal"));
            assertEquals(List.of(), answer.get("services"));
        }
    }
}
