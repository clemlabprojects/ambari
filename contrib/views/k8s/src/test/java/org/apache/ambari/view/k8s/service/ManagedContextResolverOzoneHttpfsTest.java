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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.lenient;

/**
 * The HttpFS branch of {@link ManagedContextResolver}: the address of Ozone's WebHDFS gateway, built the way the
 * OZONE service scripts start it, so a release that keeps people's files in Ozone finds it on a managed cluster.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ManagedContextResolverOzoneHttpfsTest {

    private static final String CLUSTER = "c1";

    @Mock AmbariActionClient ambari;

    private void gatewayOn(String... hosts) throws Exception {
        lenient().when(ambari.getComponentHosts(CLUSTER, "OZONE", "OZONE_HTTPFS_GATEWAY")).thenReturn(List.of(hosts));
    }

    private void config(String type, String key, String value) throws Exception {
        lenient().when(ambari.getDesiredConfigProperty(CLUSTER, type, key)).thenReturn(value);
    }

    private ManagedContextResolver resolver() {
        return new ManagedContextResolver(ambari, CLUSTER);
    }

    @Test
    void aGatewayWithSslIsReachedOverHttpsOnItsPort() throws Exception {
        gatewayOn("Worker52.example.com");
        config("ozone-httpfs-site", "httpfs.ssl.enabled", "true");
        config("ozone-httpfs-env", "httpfs_http_port", "14000");
        assertEquals("https://worker52.example.com:14000", resolver().resolve("ozone.httpfsUrl"));
    }

    @Test
    void withoutSslItIsPlainHttpAndThePortDefaultsLikeTheServiceScripts() throws Exception {
        gatewayOn("ozone01");
        config("ozone-httpfs-site", "httpfs.ssl.enabled", "False");
        assertEquals("http://ozone01:14000", resolver().resolve("ozone.httpfsUrl"));
    }

    @Test
    void severalGatewaysGiveTheFirstOne() throws Exception {
        gatewayOn("gw01", "gw02");
        config("ozone-httpfs-env", "httpfs_http_port", "14076");
        assertEquals("http://gw01:14076", resolver().resolve("ozone.httpfsUrl"));
    }

    @Test
    void aPortSetInTheGatewaySiteWinsOverTheEnvPort() throws Exception {
        gatewayOn("gw01");
        config("ozone-httpfs-site", "httpfs.ssl.enabled", "true");
        config("ozone-httpfs-site", "httpfs.http.port", "14000");
        config("ozone-httpfs-env", "httpfs_http_port", "14076");
        assertEquals("https://gw01:14000", resolver().resolve("ozone.httpfsUrl"));
    }

    @Test
    void noGatewayResolvesToNothingEvenWithAnS3Gateway() throws Exception {
        gatewayOn();
        lenient().when(ambari.getComponentHosts(CLUSTER, "OZONE", "OZONE_S3_GATEWAY")).thenReturn(List.of("s3g01"));
        assertNull(resolver().resolve("ozone.httpfsUrl"));
    }

    @Test
    void aClusterThatCannotBeAskedIsReportedAsUnread() throws Exception {
        lenient().when(ambari.getComponentHosts(CLUSTER, "OZONE", "OZONE_HTTPFS_GATEWAY"))
                .thenThrow(new RuntimeException("Ambari unreachable"));
        ManagedContextResolver r = resolver();
        assertNull(r.resolve("ozone.httpfsUrl"));
        assertTrue(r.unread("ozone.httpfsUrl"));
    }

    @Test
    void theContextSchemaOffersTheFieldWithThisResolver() throws Exception {
        int found = 0;
        for (ContextCapabilitySchema cap : new ContextSchemaService().loadSchema()) {
            if (!"ozone".equals(cap.capability)) {
                continue;
            }
            for (ContextCapabilitySchema.ContextFieldDef f : cap.fields) {
                if ("httpfsUrl".equals(f.name)) {
                    assertEquals("ozone.httpfsUrl", f.managedResolver);
                    found++;
                }
            }
        }
        assertEquals(1, found);
    }
}
