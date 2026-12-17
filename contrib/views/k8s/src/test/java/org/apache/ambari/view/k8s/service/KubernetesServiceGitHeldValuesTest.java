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

import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.service.helm.HelmClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * A GitOps release nothing installed with Helm (its pull request is open, or Argo CD applies it without Helm) has no
 * Helm values: its Upgrade / Config, resync and security refresh start from the values KDPS committed to Git, which it
 * keeps in a Secret of the release namespace.
 */
@EnableKubernetesMockClient(crud = true)
class KubernetesServiceGitHeldValuesTest {

    private static final String NS = "analytics";
    private static final String RELEASE = "git-superset";

    KubernetesMockServer server;
    KubernetesClient client;
    KubernetesService svc;

    @BeforeEach
    void setUp() {
        ViewContext ctx = mock(ViewContext.class, RETURNS_DEEP_STUBS);
        when(ctx.getInstanceName()).thenReturn("git-held-values-test");
        when(ctx.getProperties()).thenReturn(Map.of("k8s.view.working.dir",
                System.getProperty("java.io.tmpdir") + "/k8s-ut"));
        svc = new KubernetesService(ctx, client, mock(HelmClient.class), /*isConfigured=*/true);
    }

    private static Map<String, Object> committed() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("replicaCount", 2);
        values.put("ingress", Map.of("enabled", true, "hosts", List.of(Map.of("host", "superset.example.com"))));
        values.put("global", Map.of("security", Map.of("auth", Map.of("existingSecret", "kdps-auth"))));
        return values;
    }

    @Test
    void aReleaseNothingInstalledIsReadFromTheValuesCommittedToGit() {
        svc.writeGitHeldValues(NS, RELEASE, committed());

        Map<String, Object> values = svc.getHelmReleaseValues(NS, RELEASE);

        assertEquals(2, values.get("replicaCount"));
        assertEquals(Map.of("enabled", true, "hosts", List.of(Map.of("host", "superset.example.com"))),
                values.get("ingress"));
        assertTrue(svc.hasGitHeldValues(NS, RELEASE));
    }

    @Test
    void aLaterCommitReplacesTheValuesKept() {
        svc.writeGitHeldValues(NS, RELEASE, committed());
        svc.writeGitHeldValues(NS, RELEASE, Map.of("replicaCount", 5));

        assertEquals(Map.of("replicaCount", 5), svc.getHelmReleaseValues(NS, RELEASE));
    }

    @Test
    void aReleaseKdpsKeptNothingForHasNoValues() {
        assertTrue(svc.getHelmReleaseValues(NS, RELEASE).isEmpty());
        assertFalse(svc.hasGitHeldValues(NS, RELEASE));
        // Another release's copy is not this one's.
        svc.writeGitHeldValues(NS, "other", committed());
        assertTrue(svc.getHelmReleaseValues(NS, RELEASE).isEmpty());
    }

    @Test
    void helmValuesWinOnceTheReleaseIsInstalled() {
        svc.writeGitHeldValues(NS, RELEASE, committed());
        // Helm's own release Secret: once it exists, KDPS reads it, never the copy (which the decode failing shows).
        client.secrets().inNamespace(NS).resource(new SecretBuilder().withNewMetadata()
                .withName("sh.helm.release.v1." + RELEASE + ".v1").withNamespace(NS)
                .withLabels(Map.of("owner", "helm", "name", RELEASE, "status", "deployed")).endMetadata()
                .addToData("release", "bm90LWEtcmVsZWFzZQ==").build()).create();

        assertThrows(RuntimeException.class, () -> svc.getHelmReleaseValues(NS, RELEASE));
    }

    @Test
    void theCopyIsASecretNamedAfterTheRelease() {
        svc.writeGitHeldValues(NS, RELEASE, committed());

        assertEquals("kdps-git-values-git-superset", KubernetesService.gitHeldValuesSecretName(RELEASE));
        assertNotNull(client.secrets().inNamespace(NS).withName("kdps-git-values-git-superset").get());
        assertNull(client.configMaps().inNamespace(NS).withName("kdps-git-values-git-superset").get());
    }
}
