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

import org.apache.ambari.view.k8s.utils.AmbariActionClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The Polaris keys of {@link ManagedContextResolver} when Ambari cannot be asked for the Polaris hosts (review 16,
 * R11-8): unread, which the wizard says, rather than "no Polaris", which makes it untick the Polaris option. A cluster
 * without the POLARIS service (Ambari answers 404) still has no Polaris.
 */
class ManagedContextResolverPolarisTest {

    private static final String CLUSTER = "c1";

    @Test
    void aFailedCallLeavesThePolarisKeysUnread() throws Exception {
        AmbariActionClient ambari = mock(AmbariActionClient.class);
        when(ambari.getComponentHosts(CLUSTER, "POLARIS", "POLARIS_SERVER"))
                .thenThrow(new IOException("HTTP 503 from https://ambari:8443/api/v1/clusters/c1/services/POLARIS"));
        ManagedContextResolver resolver = new ManagedContextResolver(ambari, CLUSTER);

        assertNull(resolver.resolve("polaris.restUri"));
        assertTrue(resolver.unread("polaris.restUri"));
        assertNull(resolver.resolve("polaris.realms"));
        assertTrue(resolver.unread("polaris.realms"), "also once the failed lookup is cached");
    }

    @Test
    void aClusterWithoutPolarisHasNoPolaris() throws Exception {
        AmbariActionClient ambari = mock(AmbariActionClient.class);
        when(ambari.getComponentHosts(CLUSTER, "POLARIS", "POLARIS_SERVER"))
                .thenThrow(new IOException("HTTP 404 from https://ambari:8443/api/v1/clusters/c1/services/POLARIS"));
        ManagedContextResolver resolver = new ManagedContextResolver(ambari, CLUSTER);

        assertNull(resolver.resolve("polaris.restUri"));
        assertFalse(resolver.unread("polaris.restUri"));
    }

    @Test
    void aPolarisThatAnswersIsRead() throws Exception {
        AmbariActionClient ambari = mock(AmbariActionClient.class);
        when(ambari.getComponentHosts(CLUSTER, "POLARIS", "POLARIS_SERVER")).thenReturn(List.of("polaris01"));
        ManagedContextResolver resolver = new ManagedContextResolver(ambari, CLUSTER);

        assertEquals("http://polaris01:8181/api/catalog", resolver.resolve("polaris.restUri"));
        assertFalse(resolver.unread("polaris.restUri"));
    }
}
