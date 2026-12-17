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

import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.service.helm.HelmClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** KDPS reads the UID a new release's pods run with from the OpenShift project itself. */
@EnableKubernetesMockClient(crud = true)
class KubernetesServiceProjectUidTest {

    KubernetesMockServer server;
    KubernetesClient client;
    KubernetesService svc;

    @BeforeEach
    void setUp() {
        ViewContext ctx = mock(ViewContext.class, RETURNS_DEEP_STUBS);
        when(ctx.getInstanceName()).thenReturn("project-uid-test");
        when(ctx.getProperties()).thenReturn(Map.of("k8s.view.working.dir",
                System.getProperty("java.io.tmpdir") + "/k8s-ut"));
        svc = new KubernetesService(ctx, client, mock(HelmClient.class), /*isConfigured=*/true);
    }

    private void project(String name, Map<String, String> annotations) {
        client.namespaces().resource(new NamespaceBuilder().withNewMetadata().withName(name)
                .withAnnotations(annotations).endMetadata().build()).create();
    }

    @Test
    void theFirstUidOfTheProjectIsReturned() {
        project("openmetadata-ns", Map.of("openshift.io/sa.scc.uid-range", "1001050000/10000"));

        assertEquals(1001050000L, svc.projectFirstUid("openmetadata-ns", 0));
    }

    @Test
    void aNamespaceWithoutARangeGivesNoUid() {
        // Plain Kubernetes, or a project OpenShift has not annotated within the wait.
        project("plain", Map.of());

        assertNull(svc.projectFirstUid("plain", 0));
        assertNull(svc.projectFirstUid("plain", 1));
        assertNull(svc.projectFirstUid("missing", 0));
        assertNull(svc.projectFirstUid(" ", 0));
    }
}
