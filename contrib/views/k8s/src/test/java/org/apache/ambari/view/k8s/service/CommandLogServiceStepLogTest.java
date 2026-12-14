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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** A step's log is cut from its operation's log, between the markers written when the step starts and ends. */
class CommandLogServiceStepLogTest {

    private static final String OPERATION = String.join("\n",
            "2026-12-13T16:40:00.100Z ##kdps-step op-a begin",
            "2026-12-13T16:40:00.200Z Starting step: keytab",
            "2026-12-13T16:40:01.000Z Step succeeded: keytab",
            "2026-12-13T16:40:01.100Z ##kdps-step op-a end",
            "2026-12-13T16:40:01.150Z Between two steps",
            "2026-12-13T16:40:01.200Z ##kdps-step op-b begin",
            "2026-12-13T16:40:01.300Z Starting step: helm",
            "2026-12-13T16:40:03.000Z Still running...",
            "2026-12-13T16:40:05.000Z Still running...",
            "2026-12-13T16:40:06.000Z Step failed: job failed",
            "2026-12-13T16:40:06.100Z ##kdps-step op-b end",
            "2026-12-13T16:45:00.000Z ##kdps-step op-b begin",
            "2026-12-13T16:45:00.100Z Resume: installing again",
            "") ;

    @Test
    void aStepGetsWhatWasLoggedBetweenItsMarkersWhateverWroteIt() {
        assertEquals("2026-12-13T16:40:00.200Z Starting step: keytab\n2026-12-13T16:40:01.000Z Step succeeded: keytab\n",
                CommandLogService.stepLog(OPERATION, "", "op-a"));
    }

    @Test
    void everyRunOfAResumedStepIsKeptAndAMissingEndMarkerDoesNotLeakTheNextStep() {
        String helm = CommandLogService.stepLog(OPERATION, "", "op-b");
        assertEquals(5, helm.split("\n").length);
        assertEquals("2026-12-13T16:45:00.100Z Resume: installing again", helm.split("\n")[4]);
        // op-a never got its end marker here: op-b's begin closes it.
        String withoutEnd = OPERATION.replace("2026-12-13T16:40:01.100Z ##kdps-step op-a end\n", "");
        assertEquals(3, CommandLogService.stepLog(withoutEnd, "", "op-a").split("\n").length);
    }

    @Test
    void whatWasWrittenToTheStepsOwnLogIsMergedInTimeOrderWithoutRepeats() {
        String own = "2026-12-13T16:40:00.500Z Registered the principal\n2026-12-13T16:40:01.000Z Step succeeded: keytab\n";
        assertEquals(String.join("\n",
                "2026-12-13T16:40:00.200Z Starting step: keytab",
                "2026-12-13T16:40:00.500Z Registered the principal",
                "2026-12-13T16:40:01.000Z Step succeeded: keytab", ""),
                CommandLogService.stepLog(OPERATION, own, "op-a"));
        // An operation logged before steps were marked: only the step's own log.
        assertEquals(own, CommandLogService.stepLog("2026-12-13T16:40:00.000Z old line\n", own, "op-a"));
    }

    @Test
    void markersAreNeverShownAndHeartbeatsCollapse() {
        String shown = CommandLogService.withoutMarkers(OPERATION);
        assertEquals(-1, shown.indexOf("##kdps-step"));
        assertEquals(8, shown.split("\n").length);
        assertNull(CommandLogService.markerOf("2026-12-13T16:40:00.200Z Starting step: keytab"));
        assertEquals("op-a begin", CommandLogService.markerOf("2026-12-13T16:40:00.100Z ##kdps-step op-a begin"));

        String collapsed = CommandLogService.collapseHeartbeats(CommandLogService.stepLog(OPERATION, "", "op-b"));
        assertEquals(String.join("\n",
                "2026-12-13T16:40:01.300Z Starting step: helm",
                "2026-12-13T16:40:03.000Z Still running... (2 checks, until 2026-12-13T16:40:05.000Z)",
                "2026-12-13T16:40:06.000Z Step failed: job failed",
                "2026-12-13T16:45:00.100Z Resume: installing again", ""), collapsed);
    }
}
