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
package org.apache.ambari.view.k8s.utils;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.junit.jupiter.api.Test;

import com.google.gson.JsonObject;

/**
 * The reads and the request behind a restart after KDPS changed a service's settings: the components that run, those
 * Ambari marks as waiting for a restart, and one RESTART request naming each component with its hosts.
 */
class AmbariActionClientComponentRestartTest {

    private static FakeAmbariConfigs ranger() {
        FakeAmbariConfigs ambari = new FakeAmbariConfigs();
        ambari.serviceHostComponents.put("RANGER", List.of(
                new String[]{"RANGER_ADMIN", "admin1", "STARTED", "false"},
                new String[]{"RANGER_ADMIN", "admin2", "INSTALLED", "false"},
                new String[]{"RANGER_USERSYNC", "admin1", "STARTED", "true"},
                new String[]{"RANGER_TAGSYNC", "admin2", "STARTED", "false"}));
        return ambari;
    }

    @Test
    void readsTheStartedComponentsAndThoseMarkedAsWaiting() throws Exception {
        AmbariActionClient client = ranger().client();

        assertEquals(Map.of("RANGER_ADMIN", Set.of("admin1"), "RANGER_USERSYNC", Set.of("admin1"),
                "RANGER_TAGSYNC", Set.of("admin2")), client.startedHostComponents("c1", "RANGER"));
        assertEquals(Map.of("RANGER_USERSYNC", Set.of("admin1")), client.staleHostComponents("c1", "RANGER"));
    }

    @Test
    void restartsEachComponentOnItsHostsInOneRequest() throws Exception {
        FakeAmbariConfigs ambari = ranger();
        Map<String, Set<String>> targets = new TreeMap<>(Map.of("RANGER_ADMIN", Set.of("admin1"),
                "RANGER_USERSYNC", Set.of("admin1")));

        int id = ambari.client().submitComponentRestart("c1", "RANGER", targets, "KDPS: restart");

        assertEquals(1, id);
        JsonObject body = ambari.restartBodies.get(0);
        assertEquals("RESTART", body.getAsJsonObject("RequestInfo").get("command").getAsString());
        assertEquals("[{\"service_name\":\"RANGER\",\"component_name\":\"RANGER_ADMIN\",\"hosts\":\"admin1\"},"
                + "{\"service_name\":\"RANGER\",\"component_name\":\"RANGER_USERSYNC\",\"hosts\":\"admin1\"}]",
                body.getAsJsonArray("Requests/resource_filters").toString());
    }
}
