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

import org.apache.ambari.view.k8s.model.RangerConfigDefaultsProvider;
import org.apache.ambari.view.k8s.model.RangerConfigDefaultsRegistry;
import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The default catalog of a Polaris release: what the step and the chart are told, from the same wizard answers. */
class PolarisCatalogStorageTest {

    private static Map<String, Object> form(String... pairs) {
        Map<String, Object> catalog = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            catalog.put(pairs[i], pairs[i + 1]);
        }
        Map<String, Object> form = new LinkedHashMap<>();
        form.put("defaultCatalog", catalog);
        return form;
    }

    @Test
    void anUntouchedFormPreparesNothing() {
        assertFalse(PolarisCatalogStorage.enabled(null, PolarisCatalogStorage.ENABLED_FIELD));
        assertFalse(PolarisCatalogStorage.enabled(new LinkedHashMap<>(), PolarisCatalogStorage.ENABLED_FIELD));
        assertFalse(PolarisCatalogStorage.enabled(form("enabled", "false"), PolarisCatalogStorage.ENABLED_FIELD));
        assertTrue(PolarisCatalogStorage.enabled(form("enabled", "true"), PolarisCatalogStorage.ENABLED_FIELD));
        Map<String, Object> asBoolean = new LinkedHashMap<>();
        asBoolean.put("defaultCatalog", Map.of("enabled", Boolean.TRUE));
        assertTrue(PolarisCatalogStorage.enabled(asBoolean, PolarisCatalogStorage.ENABLED_FIELD));
    }

    @Test
    void theChartReadsTheSecretAndBucketTheStepPrepares() {
        Map<String, Object> step = PolarisCatalogStorage.stepParams(form("enabled", "true"), "lake", "polaris-ns", "POLARIS");
        Map<String, String> overrides = PolarisCatalogStorage.chartOverrides(step,
                Map.of("ozone.s3Endpoint", "https://s3g.example.com:9879", "ozone.s3Region", "us-west-1"));

        String bucket = PolarisCatalogStorage.bucket(step);
        assertEquals(PolarisProvisioningService.deterministicBucketName("lake", "polaris-ns"), bucket);
        assertEquals("lake-default-catalog-s3", overrides.get("defaultCatalog.s3.existingSecret"));
        assertEquals("s3://" + bucket + "/warehouse/", overrides.get("defaultCatalog.baseLocation"));
        assertEquals("https://s3g.example.com:9879", overrides.get("defaultCatalog.s3.endpoint"));
        assertEquals("us-west-1", overrides.get("defaultCatalog.s3.region"));
        assertEquals("true", overrides.get("defaultCatalog.s3.pathStyleAccess"));
        assertEquals("access-key", overrides.get("defaultCatalog.s3.accessKeyKey"));
    }

    @Test
    void theOperatorsStoreBucketAndSecretWinOverTheContext() {
        Map<String, Object> step = PolarisCatalogStorage.stepParams(form("enabled", "true",
                "s3Endpoint", "https://minio.example.com", "s3Region", "eu-west-3", "bucket", "analytics",
                "credentialSecret", "my-s3"), "lake", "polaris-ns", "POLARIS");
        Map<String, String> overrides = PolarisCatalogStorage.chartOverrides(step,
                Map.of("ozone.s3Endpoint", "https://s3g.example.com:9879", "ozone.s3Region", "us-west-1"));

        assertEquals("my-s3", overrides.get("defaultCatalog.s3.existingSecret"));
        assertEquals("s3://analytics/warehouse/", overrides.get("defaultCatalog.baseLocation"));
        assertEquals("https://minio.example.com", overrides.get("defaultCatalog.s3.endpoint"));
        assertEquals("eu-west-3", overrides.get("defaultCatalog.s3.region"));
    }

    @Test
    void withoutAnEndpointTheStoreIsAwsAndNoEndpointIsWritten() {
        Map<String, Object> step = PolarisCatalogStorage.stepParams(form("enabled", "true"), "lake", "polaris-ns", "POLARIS");
        Map<String, String> overrides = PolarisCatalogStorage.chartOverrides(step, null);
        assertNull(overrides.get("defaultCatalog.s3.endpoint"));
        assertEquals("us-east-1", overrides.get("defaultCatalog.s3.region"));
    }

    @Test
    void theDefinitionAsksForTheStepAndWiresTheChartsRangerFiles() {
        StackServiceDef polaris = new StackDefinitionService().getServiceDefinition("POLARIS");
        assertNotNull(polaris);
        assertEquals("polaris", polaris.chart);
        assertTrue(polaris.platformOps.stream().anyMatch(op -> PolarisCatalogStorage.PLATFORM_OP.equals(op.get("op"))
                && PolarisCatalogStorage.ENABLED_FIELD.equals(op.get("when"))));
        // The chart mounts each file by the name KDPS gives its key: the object name without release and namespace.
        assertEquals("ranger-polaris-security", CommandService.rangerObjectName(
                String.valueOf(polaris.ranger.get("ranger-polaris-security").get("cm_name")), null, null));
        assertEquals("polaris", polaris.ranger.get("ranger-plugin-settings").get("service_type"));
    }

    @Test
    void everyPolarisResourceLevelGetsADefaultPolicyNamedAsRangerNamesThem() {
        assertEquals(6, CommandService.POLARIS_ADMIN_POLICY_LEVELS.size());
        assertEquals("all - root", CommandService.polarisAdminPolicyName("root"));
        assertEquals("all - root, catalog, namespace, table",
                CommandService.polarisAdminPolicyName("root,catalog,namespace,table"));
        for (String[] level : CommandService.POLARIS_ADMIN_POLICY_LEVELS) {
            assertTrue(level[0].startsWith("root"), level[0]);
            assertTrue(!level[1].isBlank(), level[0]);
        }
    }

    @Test
    void polarisHasItsOwnRangerPluginDefaults() {
        RangerConfigDefaultsProvider provider = RangerConfigDefaultsRegistry.resolve("polaris");
        assertNotNull(provider);
        Map<String, String> plugin = provider.pluginProperties("polaris");
        assertEquals("/var/lib/polaris/ranger/policycache", plugin.get("ranger.plugin.polaris.policy.cache.dir"));
        assertTrue(provider.audit().get("xasecure.audit.destination.solr.batch.filespool.dir")
                .startsWith("/var/lib/polaris/"));
        assertTrue(provider.policymgrSsl().get("xasecure.policymgr.clientssl.truststore").startsWith("/etc/polaris/"));
        // Polaris has no log4j audit writer: a log4j destination would fail every authorization.
        assertEquals("false", provider.audit().get("xasecure.audit.destination.log4j"));
    }
}
