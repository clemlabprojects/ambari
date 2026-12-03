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

import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServicePortBuilder;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

/**
 * Service discovery tells the wizard every named port of a Service, so that Superset's Trino picker can fill the
 * HTTPS port of a Trino deployed with TLS instead of its first port, the HTTP one.
 */
class KubernetesServiceNamedPortsTest {

    private static ServicePort port(String name, Integer number) {
        return new ServicePortBuilder().withName(name).withPort(number).build();
    }

    @Test
    void listsTheNamedPortsInTheServicesOrder() {
        assertEquals("http:8080,https:8443,jmx-exporter:5556",
                KubernetesService.namedPorts(List.of(port("http", 8080), port("https", 8443), port("jmx-exporter", 5556))));
    }

    @Test
    void leavesOutPortsWithoutANameOrANumber() {
        assertEquals("https:8443",
                KubernetesService.namedPorts(Arrays.asList(port(null, 8080), port(" ", 9090), port("https", 8443),
                        port("broken", null), null)));
    }

    @Test
    void aServiceWithoutPortsHasNone() {
        assertEquals("", KubernetesService.namedPorts(null));
        assertEquals("", KubernetesService.namedPorts(List.of()));
    }
}
