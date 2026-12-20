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

import org.apache.ambari.view.k8s.model.ContextCapabilitySchema;
import org.apache.ambari.view.k8s.utils.AmbariActionClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.lenient;

/**
 * The Ranger service of Atlas, as {@link ManagedContextResolver} gives it to the add-ons' Atlas policies: the one
 * Atlas's own Ranger plugin reads, and none while Atlas is not under Ranger (KDPS writes no policy a plugin does not read).
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ManagedContextResolverAtlasRangerTest {

    private static final String CLUSTER = "c1";

    @Mock AmbariActionClient ambari;

    private void installed(String service, String component) throws Exception {
        lenient().when(ambari.getComponentHosts(CLUSTER, service, component)).thenReturn(List.of("m1.example.com"));
    }

    private void config(String type, String key, String value) throws Exception {
        lenient().when(ambari.getDesiredConfigProperty(CLUSTER, type, key)).thenReturn(value);
    }

    private String service() throws Exception {
        return new ManagedContextResolver(ambari, CLUSTER).resolve("atlas.rangerServiceName");
    }

    @Test
    void thePluginOnGivesItsServiceOrTheClustersDefaultName() throws Exception {
        installed("ATLAS", "ATLAS_SERVER");
        installed("RANGER", "RANGER_ADMIN");
        config("ranger-atlas-plugin-properties", "ranger-atlas-plugin-enabled", "Yes");
        config("ranger-atlas-security", "ranger.plugin.atlas.service.name", "{{repo_name}}");
        assertEquals("c1_atlas", service());
        config("ranger-atlas-security", "ranger.plugin.atlas.service.name", "governance_atlas");
        assertEquals("governance_atlas", service());
    }

    @Test
    void atlasNotUnderRangerHasNoService() throws Exception {
        installed("ATLAS", "ATLAS_SERVER");
        installed("RANGER", "RANGER_ADMIN");
        config("ranger-atlas-plugin-properties", "ranger-atlas-plugin-enabled", "No");
        assertNull(service());
    }

    @Test
    void withoutRangerOrWithoutAtlasThereIsNone() throws Exception {
        installed("ATLAS", "ATLAS_SERVER");
        config("ranger-atlas-plugin-properties", "ranger-atlas-plugin-enabled", "Yes");
        assertNull(service());
    }
}
