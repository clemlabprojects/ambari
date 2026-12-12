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

import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a Polaris release keeps on uninstall, as its deployed values say. */
class KeptOnUninstallTest {

    private static final StackServiceDef POLARIS = new StackDefinitionService().getServiceDefinition("POLARIS");

    private static Map<String, Object> values(boolean cnpg, boolean keep) {
        return Map.of("persistence", Map.of("cnpg", Map.of("enabled", cnpg, "keepOnUninstall", keep)));
    }

    @Test
    void theDatabaseOfTheReleaseIsOfferedWhenTheChartKeepsIt() {
        List<KeptOnUninstall.Entry> entries = KeptOnUninstall.of(POLARIS, "lake", values(true, true));
        assertEquals(1, entries.size());
        assertEquals("database", entries.get(0).key());
        assertEquals("Cluster/lake-db", entries.get(0).object());
    }

    @Test
    void nothingIsOfferedWithoutCloudNativePgOrWhenTheChartDoesNotKeepIt() {
        assertTrue(KeptOnUninstall.of(POLARIS, "lake", values(false, true)).isEmpty());
        assertTrue(KeptOnUninstall.of(POLARIS, "lake", values(true, false)).isEmpty());
        assertTrue(KeptOnUninstall.of(POLARIS, "lake", null).isEmpty());
    }

    @Test
    void whatTheOperatorDoesNotRemoveIsReportedKeptWithoutTouchingTheCluster() {
        List<KeptOnUninstall.Entry> entries = KeptOnUninstall.of(POLARIS, "lake", values(true, true));
        Map<String, Object> report = KeptOnUninstall.apply(null, "polaris-ns", entries, null);
        assertEquals(List.of("Cluster/lake-db"), report.get("kept"));
        assertEquals(List.of(), report.get("removed"));
        assertNull(KeptOnUninstall.apply(null, "polaris-ns", List.of(), List.of("database")));
    }
}
