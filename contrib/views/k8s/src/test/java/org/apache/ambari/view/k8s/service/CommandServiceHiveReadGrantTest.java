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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import java.util.Map;

import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.junit.jupiter.api.Test;

import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

/**
 * What the release account of a Trino with the Hive catalog may do in Hive's Ranger service: read, create, change and
 * drop schemas, tables and views (select, create, alter, drop) and read and write the warehouse locations, nothing more
 * (no grant, admin or all), as the Trino definition declares and KDPS allows.
 */
class CommandServiceHiveReadGrantTest {

    private static StackServiceDef trino() throws Exception {
        return new Gson().fromJson(new String(CommandServiceHiveReadGrantTest.class.getClassLoader()
                .getResourceAsStream("KDPS/services/TRINO/service.json").readAllBytes(),
                java.nio.charset.StandardCharsets.UTF_8), StackServiceDef.class);
    }

    @Test
    void trinoReadsAndWritesHiveWithItsOwnAccountAndNothingMore() throws Exception {
        assertEquals(List.of("select", "create", "alter", "drop"), CommandService.platformOpAccesses(trino(),
                "ranger.hiveGrant", "writeAccesses", CommandService.HIVE_DATA_ACCESSES, List.of("select")));
        assertEquals("hiveCatalog.allowWrites", trino().platformOps.stream()
                .filter(o -> "ranger.hiveGrant".equals(o.get("op"))).findFirst().orElseThrow().get("writeWhen"));
        assertEquals(List.of("read", "write"), CommandService.platformOpAccesses(trino(), "ranger.hiveGrant",
                "warehouseUrlAccesses", CommandService.HIVE_URL_ACCESSES, List.of()));
        Map<String, List<String>> resources = new Gson().fromJson(CommandService.HIVE_ALL_RESOURCES,
                new TypeToken<Map<String, List<String>>>() {}.getType());
        assertEquals(Map.of("database", List.of("*"), "table", List.of("*"), "column", List.of("*")), resources);
    }

    @Test
    void aDefinitionCannotAskForMore() {
        StackServiceDef def = new StackServiceDef();
        def.platformOps = List.of(Map.of("op", "ranger.hiveGrant", "accesses", List.of("select", "all")));
        assertThrows(IllegalArgumentException.class, () -> CommandService.platformOpAccesses(def, "ranger.hiveGrant",
                "accesses", CommandService.HIVE_DATA_ACCESSES, List.of("select")));
        def.platformOps = List.of(Map.of("op", "ranger.hiveGrant"));
        assertEquals(List.of("select"), CommandService.platformOpAccesses(def, "ranger.hiveGrant", "accesses",
                CommandService.HIVE_DATA_ACCESSES, List.of("select")), "a definition asking nothing reads only");
        for (String forbidden : List.of("all", "grant", "admin", "index", "lock", "repladmin", "serviceadmin")) {
            assertFalse(CommandService.HIVE_DATA_ACCESSES.contains(forbidden), forbidden);
        }
    }

    @Test
    void onlyAWarehouseLocationKdpsGivesStorageRightsOnBecomesAUrlResource() {
        assertNull(CommandService.hiveUrlProblem("hdfs://ns1/warehouse/tablespace/managed/hive"));
        assertNull(CommandService.hiveUrlProblem("ofs://ozone1/hive/warehouse"));
        for (String refused : List.of("hdfs://ns1/", "hdfs://ns1", "hdfs://ns1/warehouse", "/warehouse/tablespace/hive",
                "hdfs://ns1/warehouse/*", "hdfs://ns1/a/../b/c", "hdfs://ns1/my warehouse/hive", "s3a://bucket/a/b", "")) {
            assertNotNull(CommandService.hiveUrlProblem(refused), refused);
        }
    }

    @Test
    void theHivePoliciesOfAReleaseAreNamedAfterItsClusterNamespaceAndName() {
        assertEquals("kdps:east:analytics:trino: hive-url", CommandService.hivePolicyName("east", "analytics", "trino", "url"));
        assertNotEquals(CommandService.hivePolicyName("east", "analytics", "trino", "url"),
                CommandService.hivePolicyName("east", "finance", "trino", "url"));
    }
}
