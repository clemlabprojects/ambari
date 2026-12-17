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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/** The UID an OpenShift release runs with is read as its digits, whatever shape JSON gave the number. */
class OpenShiftRunAsUserUidTest {

    @Test
    void aUidReadBackAsAFloatingPointNumberIsStillThatUid() {
        // The wizard sends the field as a JSON number, and a release's values hold it as one.
        assertEquals("1001070000", CommandService.uidText(1.00107E9));
        assertEquals("1001070000", CommandService.uidText("1.00107E9"));
        assertEquals("1001070000", CommandService.uidText(1001070000L));
        assertEquals("1001070000", CommandService.uidText(" 1001070000 "));
        assertEquals("1001070000", CommandService.uidText(1001070000.0));
    }

    @Test
    void whatIsNotAWholePositiveNumberIsNoUid() {
        for (Object notAUid : new Object[]{null, "", "abc", 0, -5, 1000.5, "10 20"}) {
            assertEquals("", CommandService.uidText(notAUid), String.valueOf(notAUid));
        }
    }
}
