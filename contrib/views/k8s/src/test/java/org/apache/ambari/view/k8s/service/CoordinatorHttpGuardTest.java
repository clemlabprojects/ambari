/*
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

import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyIngressRule;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.service.helm.HelmClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * The coordinator's plain HTTP port, where Trino believes forwarded headers behind an ingress, kept to the release's
 * own pods; every other port of the coordinator open as before; nothing written without the ingress or without HTTPS.
 */
@EnableKubernetesMockClient(crud = true)
class CoordinatorHttpGuardTest {

    private static final String NS = "analytics";
    KubernetesClient client;
    KubernetesService svc;

    @BeforeEach
    void setUp() {
        ViewContext ctx = mock(ViewContext.class, RETURNS_DEEP_STUBS);
        when(ctx.getInstanceName()).thenReturn("guard-test");
        when(ctx.getProperties()).thenReturn(Map.of("k8s.view.working.dir", System.getProperty("java.io.tmpdir") + "/k8s-ut"));
        svc = new KubernetesService(ctx, client, mock(HelmClient.class), true);
    }

    /** The values of a Trino behind an ingress with HTTPS on, metrics exported on 5556. */
    private static Map<String, Object> values(boolean ingress, boolean https) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("ingress", Map.of("enabled", ingress));
        v.put("server", Map.of("config", Map.of("https", Map.of("enabled", https, "port", 8443))));
        v.put("service", Map.of("port", 8080));
        v.put("coordinator", Map.of("additionalExposedPorts", Map.of("jmx", Map.of("name", "jmx-exporter", "port", 5556))));
        v.put("jmx", Map.of("enabled", true, "registryPort", 9080, "serverPort", 9081));
        return v;
    }

    private static List<Integer> ports(NetworkPolicyIngressRule rule) {
        return rule.getPorts().stream().map(p -> p.getPort().getIntVal()).collect(Collectors.toList());
    }

    @Test
    void behindTheIngressWithHttpsOnlyTheReleasesPodsReachTheHttpPort() {
        NetworkPolicy p = CoordinatorHttpGuard.policy(NS, "trino", values(true, true), Map.of());

        assertEquals("trino-kdps-coordinator-http", p.getMetadata().getName());
        assertEquals(KdpsReleaseObjects.labels("trino"), p.getMetadata().getLabels(), "removed with the release");
        assertEquals(Map.of("app.kubernetes.io/instance", "trino", "app.kubernetes.io/component", "coordinator"),
                p.getSpec().getPodSelector().getMatchLabels(), "the coordinator only: workers are not touched");
        assertEquals(List.of("Ingress"), p.getSpec().getPolicyTypes());
        NetworkPolicyIngressRule own = p.getSpec().getIngress().get(0);
        assertEquals(Map.of("app.kubernetes.io/instance", "trino"),
                own.getFrom().get(0).getPodSelector().getMatchLabels());
        assertNull(own.getFrom().get(0).getNamespaceSelector(), "this namespace only");
        assertTrue(own.getPorts() == null || own.getPorts().isEmpty(), "every port from the release's pods");
        NetworkPolicyIngressRule anyone = p.getSpec().getIngress().get(1);
        assertTrue(anyone.getFrom() == null || anyone.getFrom().isEmpty(), "from anywhere");
        assertEquals(List.of(5556, 8443, 9080, 9081), ports(anyone), "HTTPS, metrics and JMX as before; not 8080");
    }

    @Test
    void withoutTheIngressOrWithTlsAtTheEdgeNoPolicy() {
        assertNull(CoordinatorHttpGuard.policy(NS, "trino", values(false, true), Map.of()));
        assertNull(CoordinatorHttpGuard.policy(NS, "trino", values(true, false), Map.of()),
                "TLS at the edge: the ingress reaches the HTTP port, which cannot be restricted");
    }

    @Test
    void theOverridesHelmGetsWin() {
        NetworkPolicy p = CoordinatorHttpGuard.policy(NS, "trino", values(true, true),
                Map.of("service.port", "8081", "server.config.https.port", "9443"));

        assertEquals(List.of(5556, 9080, 9081, 9443), ports(p.getSpec().getIngress().get(1)),
                "the HTTPS port Helm gets, not the values' one");
    }

    @Test
    void writtenThenRemovedWithTheIngressAndSweptWithTheRelease() {
        svc.applyCoordinatorHttpGuard(NS, "trino", CoordinatorHttpGuard.policy(NS, "trino", values(true, true), Map.of()));
        assertNotNull(client.network().v1().networkPolicies().inNamespace(NS).withName("trino-kdps-coordinator-http").get());
        assertEquals(List.of("NetworkPolicy/trino-kdps-coordinator-http"), svc.listKdpsObjectsForRelease(NS, "trino"),
                "the uninstall removes it with the other objects KDPS made for the release");

        svc.applyCoordinatorHttpGuard(NS, "trino", CoordinatorHttpGuard.policy(NS, "trino", values(false, true), Map.of()));
        assertNull(client.network().v1().networkPolicies().inNamespace(NS).withName("trino-kdps-coordinator-http").get());
    }

    @Test
    void anHttpsPortThatIsTheHttpPortGetsNoPolicyAndASaidReason() {
        Map<String, String> same = Map.of("server.config.https.port", "8080");

        assertNull(CoordinatorHttpGuard.policy(NS, "trino", values(true, true), same),
                "a rule left with no port would let everything through");
        assertTrue(CoordinatorHttpGuard.noPolicyReason(values(true, true), same).contains("its HTTPS port is its HTTP port"));
        assertNull(CoordinatorHttpGuard.noPolicyReason(values(true, true), Map.of()));
        assertNull(CoordinatorHttpGuard.noPolicyReason(values(false, true), same), "no ingress: nothing to say");
    }

    @Test
    void aSameNamedPolicyKdpsDidNotWriteIsNotReplaced() {
        client.network().v1().networkPolicies().inNamespace(NS).resource(new NetworkPolicyBuilder()
                .withNewMetadata().withName("trino-kdps-coordinator-http").withNamespace(NS)
                .withLabels(KdpsReleaseObjects.labels("trino")).endMetadata() // labels, but no release annotation
                .withNewSpec().withNewPodSelector().addToMatchLabels("team", "a").endPodSelector().endSpec().build())
                .create();

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> svc.applyCoordinatorHttpGuard(NS,
                "trino", CoordinatorHttpGuard.policy(NS, "trino", values(true, true), Map.of())));

        assertTrue(refused.getMessage().contains("KDPS did not write it"));
        assertEquals(Map.of("team", "a"), client.network().v1().networkPolicies().inNamespace(NS)
                .withName("trino-kdps-coordinator-http").get().getSpec().getPodSelector().getMatchLabels());
    }

    @Test
    void itIsCheckedThatThePolicySelectsTheCoordinatorPod() {
        assertNull(svc.podsSelectedByCoordinatorHttpGuard(NS, "trino"), "no policy: nothing to check");
        svc.applyCoordinatorHttpGuard(NS, "trino", CoordinatorHttpGuard.policy(NS, "trino", values(true, true), Map.of()));
        assertEquals(0, svc.podsSelectedByCoordinatorHttpGuard(NS, "trino"));

        client.pods().inNamespace(NS).resource(new io.fabric8.kubernetes.api.model.PodBuilder()
                .withNewMetadata().withName("trino-coordinator-0").withNamespace(NS)
                .withLabels(Map.of("app.kubernetes.io/instance", "trino", "app.kubernetes.io/component", "coordinator"))
                .endMetadata().withNewSpec().addNewContainer().withName("trino").withImage("trino").endContainer()
                .endSpec().build()).create();
        assertEquals(1, svc.podsSelectedByCoordinatorHttpGuard(NS, "trino"));
    }

    @Test
    void aPolicyKdpsDidNotWriteIsNeverRemoved() {
        client.network().v1().networkPolicies().inNamespace(NS).resource(new NetworkPolicyBuilder()
                .withNewMetadata().withName("trino-kdps-coordinator-http").withNamespace(NS).endMetadata()
                .withNewSpec().withNewPodSelector().endPodSelector().endSpec().build()).create();

        svc.applyCoordinatorHttpGuard(NS, "trino", null);

        assertNotNull(client.network().v1().networkPolicies().inNamespace(NS).withName("trino-kdps-coordinator-http").get());
    }

    @Test
    void trinoOptsIn() throws Exception {
        String def = new String(getClass().getClassLoader().getResourceAsStream("KDPS/services/TRINO/service.json")
                .readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(Boolean.TRUE, new com.google.gson.Gson().fromJson(def,
                org.apache.ambari.view.k8s.model.stack.StackServiceDef.class).coordinatorHttpGuard);
    }
}
