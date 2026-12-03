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
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/**
 * The Polaris step writes a static S3 key into the release's credential Secret when it has one, and the deploy tells
 * the chart to read it from there, which turns credential vending off in the Iceberg catalog. Both follow this one
 * decision: on the Ozone S3 gateway, which has no token service, a catalog left to vending cannot create a table.
 */
class CommandServicePolarisS3KeyOriginTest {

    private static final String OZONE = "http://s3g.example.com:9878";

    @Test
    void aKeyTypedInTheWizardIsUsedAsItIs() {
        assertEquals(CommandService.S3_KEY_FROM_OPERATOR,
                CommandService.polarisS3KeyOrigin("AKIA1", true, OZONE, true, "context-key"));
        assertEquals(CommandService.S3_KEY_FROM_OPERATOR,
                CommandService.polarisS3KeyOrigin("AKIA1", false, null, false, null));
    }

    @Test
    void theManagedClusterMakesAKeyForACatalogItCreatesOnItsObjectStore() {
        assertEquals(CommandService.S3_KEY_FROM_CLUSTER,
                CommandService.polarisS3KeyOrigin(null, true, OZONE, true, null));
        assertEquals(CommandService.S3_KEY_FROM_CLUSTER,
                CommandService.polarisS3KeyOrigin(" ", true, OZONE, true, "context-key"));
    }

    @Test
    void withoutTheClusterTheKeyOfThePlatformContextIsUsed() {
        // Another context than the managed one, an existing catalog, or no object store to make a bucket on.
        assertEquals(CommandService.S3_KEY_FROM_CONTEXT,
                CommandService.polarisS3KeyOrigin(null, true, OZONE, false, "context-key"));
        assertEquals(CommandService.S3_KEY_FROM_CONTEXT,
                CommandService.polarisS3KeyOrigin(null, false, OZONE, true, "context-key"));
        assertEquals(CommandService.S3_KEY_FROM_CONTEXT,
                CommandService.polarisS3KeyOrigin(null, true, "", true, "context-key"));
    }

    @Test
    void withNoKeyAnywhereTheCatalogVendsCredentials() {
        assertNull(CommandService.polarisS3KeyOrigin(null, true, OZONE, false, null));
        assertNull(CommandService.polarisS3KeyOrigin(null, false, OZONE, true, " "));
        assertNull(CommandService.polarisS3KeyOrigin("", true, null, true, ""));
    }
}
