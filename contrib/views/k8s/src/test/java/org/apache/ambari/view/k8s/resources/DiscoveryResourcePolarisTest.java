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

package org.apache.ambari.view.k8s.resources;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The install wizard names a Polaris release KDPS installed as its picker gives it; the check has to find its Service. */
class DiscoveryResourcePolarisTest {

    @Test
    void thePickersServiceHostNamesTheNamespaceAndTheService() {
        assertArrayEquals(new String[] {"polaris-ns", "polaris-ns"},
                DiscoveryResource.polarisServiceOf("polaris-ns.polaris-ns.svc.cluster.local"));
        assertArrayEquals(new String[] {"lake", "polaris"}, DiscoveryResource.polarisServiceOf("polaris.lake.svc"));
        assertArrayEquals(new String[] {"lake", "polaris"},
                DiscoveryResource.polarisServiceOf("polaris.lake.svc.cluster.local:8181"));
    }

    @Test
    void aNamespaceAndReleaseAreAcceptedToo() {
        assertArrayEquals(new String[] {"lake", "polaris"}, DiscoveryResource.polarisServiceOf("lake/polaris"));
    }

    @Test
    void anythingElseIsNotAPolarisReference() {
        assertNull(DiscoveryResource.polarisServiceOf(null));
        assertNull(DiscoveryResource.polarisServiceOf(""));
        assertNull(DiscoveryResource.polarisServiceOf("http://polaris.example.com"));
        assertNull(DiscoveryResource.polarisServiceOf("Lake/Polaris"));
    }
}
