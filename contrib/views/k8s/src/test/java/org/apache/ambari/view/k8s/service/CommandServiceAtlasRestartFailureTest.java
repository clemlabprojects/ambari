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

import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * KDPS restarts Atlas so that it loads the OpenMetadata federation user. A restart stops Atlas first: when Ambari
 * cannot start it again (HBase down, for one), the cluster is left without Atlas, and the step must say so instead
 * of ending as a success the operator has no reason to look into.
 */
class CommandServiceAtlasRestartFailureTest {

    @Test
    void aFailedRestartIsReportedWithWhatAmbariSaid() {
        String message = CommandService.atlasRestartFailure(797, "FAILED",
                "KeeperErrorCode = NoNode for /hbase-secure/master");

        assertTrue(message.contains("Ambari request 797 ended FAILED"), message);
        assertTrue(message.contains("NoNode for /hbase-secure/master"), message);
        assertTrue(message.contains("start ATLAS_SERVER"), message);
    }

    @Test
    void anAbortedOrTimedOutRestartIsReportedToo() {
        assertTrue(CommandService.atlasRestartFailure(1, "aborted", null).contains("ended ABORTED"));
        assertTrue(CommandService.atlasRestartFailure(1, " TIMEDOUT ", "").contains("ended TIMEDOUT"));
    }

    @Test
    void aRestartThatMayStillCompleteIsNotAFailure() {
        assertNull(CommandService.atlasRestartFailure(1, "IN_PROGRESS", null));
        assertNull(CommandService.atlasRestartFailure(1, "PENDING", null));
        assertNull(CommandService.atlasRestartFailure(1, null, null));
    }
}
