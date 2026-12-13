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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ambari.view.k8s.service.grants.PlatformGrantsRecord;
import org.apache.ambari.view.k8s.store.ProvisioningLedger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/** The uninstall of what a release's platformGrants applied: proposed, data policies kept unless asked, shared kept. */
class ExternalCleanupPlatformGrantsTest {

    private final ExternalCleanup.Platform platform = mock(ExternalCleanup.Platform.class);

    private static PlatformGrantsRecord record() {
        PlatformGrantsRecord r = new PlatformGrantsRecord();
        r.settings().put("ranger-admin-site", new java.util.LinkedHashMap<>(Map.of(
                "ranger.proxyuser.aigov-ns.hosts", PlatformGrantsRecord.hash("10.0.0.1"),
                "ranger.proxyuser.aigov-ns.groups", PlatformGrantsRecord.hash("analysts"))));
        r.tproxy().put("ambari.tproxy.proxyuser.aigov-ns.groups", PlatformGrantsRecord.hash("analysts"));
        r.policies().add(new PlatformGrantsRecord.Policies(null, "c1_ozone", "ozone",
                List.of("kdps:default/ns/assistant: volume"), true, List.of("aigov-ns")));
        r.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs",
                List.of("kdps:default/ns/assistant: scratch"), false, List.of()));
        return r;
    }

    private static ProvisioningLedger ledger(PlatformGrantsRecord r) {
        ProvisioningLedger l = new ProvisioningLedger();
        l.setPlatformGrants(r);
        return l;
    }

    @Test
    void byDefaultSettingsAndPoliciesGoButThoseKeepingDataReachableStay() throws Exception {
        when(platform.removePlatformGrants(any())).thenReturn(List.of());

        ExternalCleanup.Report report = ExternalCleanup.run("ns", "assistant", ledger(record()),
                ExternalCleanup.Mode.CREDENTIALS, true, Map.of(), platform);

        ArgumentCaptor<PlatformGrantsRecord> removed = ArgumentCaptor.forClass(PlatformGrantsRecord.class);
        verify(platform).removePlatformGrants(removed.capture());
        assertEquals(1, removed.getValue().policies().size());
        assertEquals("c1_hadoop", removed.getValue().policies().get(0).service());
        assertEquals(2, removed.getValue().settings().get("ranger-admin-site").size());
        assertTrue(report.kept().stream().anyMatch(k -> k.object().contains("kdps:default/ns/assistant: volume")
                && k.reason().contains("aigov-ns")));
    }

    @Test
    void aSwitchTheUninstallDoesNotPutBackIsListedKeptOrLeft() throws Exception {
        // Review 11, R9-7: the release's record goes with it; a switch not put back is never left without a word.
        String what = "polaris-application-properties/polaris.realm-context.require-header";
        when(platform.removePlatformGrants(any())).thenReturn(List.of(
                "  " + org.apache.ambari.view.k8s.service.grants.PlatformGrantsRunner.SWITCH_KEPT + what
                        + ": another release still needs it; the last one that does puts back 'true'.",
                org.apache.ambari.view.k8s.service.grants.PlatformGrantsRunner.SWITCH_HELD + what
                        + ": the other releases could not be read, so KDPS cannot tell whether one still needs it."));

        ExternalCleanup.Report report = ExternalCleanup.run("ns", "assistant", ledger(record()),
                ExternalCleanup.Mode.ALL, true, Map.of(), platform);

        assertTrue(report.kept().stream().anyMatch(k -> k.object().equals(what)
                && k.reason().contains("another release still needs it")), report.kept()::toString);
        assertTrue(report.left().stream().anyMatch(l -> l.object().equals(what)
                && l.reason().contains("could not be read") && l.command().contains("by hand")), report.left()::toString);
    }

    @Test
    void removingEverythingTakesTheDataPoliciesToo() throws Exception {
        when(platform.removePlatformGrants(any())).thenReturn(List.of());

        ExternalCleanup.run("ns", "assistant", ledger(record()), ExternalCleanup.Mode.ALL, true, Map.of(), platform);

        ArgumentCaptor<PlatformGrantsRecord> removed = ArgumentCaptor.forClass(PlatformGrantsRecord.class);
        verify(platform).removePlatformGrants(removed.capture());
        assertEquals(2, removed.getValue().policies().size());
    }

    @Test
    void settingsAnotherReleaseOfTheSameAccountRecordsStay() throws Exception {
        when(platform.removePlatformGrants(any())).thenReturn(List.of());
        PlatformGrantsRecord other = new PlatformGrantsRecord();
        other.settings().put("ranger-admin-site", new java.util.LinkedHashMap<>(Map.of("ranger.proxyuser.aigov-ns.hosts",
                PlatformGrantsRecord.hash("10.0.0.1"))));

        ExternalCleanup.Report report = ExternalCleanup.run("ns", "assistant", ledger(record()),
                ExternalCleanup.Mode.CREDENTIALS, true, Map.of("ns/second", ledger(other)), platform);

        ArgumentCaptor<PlatformGrantsRecord> removed = ArgumentCaptor.forClass(PlatformGrantsRecord.class);
        verify(platform).removePlatformGrants(removed.capture());
        assertEquals(Set.of("ranger.proxyuser.aigov-ns.groups"),
                removed.getValue().settings().get("ranger-admin-site").keySet());
        assertTrue(report.kept().stream().anyMatch(k -> k.object().endsWith("ranger.proxyuser.aigov-ns.hosts")
                && k.reason().contains("ns/second")));
    }

    @Test
    void aPolicyNameAnotherReleaseRecordsIsNeverDeleted() throws Exception {
        when(platform.removePlatformGrants(any())).thenReturn(List.of());
        PlatformGrantsRecord other = new PlatformGrantsRecord();
        other.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs",
                List.of("kdps:default/ns/assistant: scratch"), false, List.of()));

        ExternalCleanup.Report report = ExternalCleanup.run("ns", "assistant", ledger(record()),
                ExternalCleanup.Mode.ALL, true, Map.of("ns/assistant@east", ledger(other)), platform);

        ArgumentCaptor<PlatformGrantsRecord> removed = ArgumentCaptor.forClass(PlatformGrantsRecord.class);
        verify(platform).removePlatformGrants(removed.capture());
        assertTrue(removed.getValue().policies().stream().noneMatch(p -> p.names().contains(
                "kdps:default/ns/assistant: scratch")));
        assertTrue(report.kept().stream().anyMatch(k -> k.object().contains("scratch")));
    }

    private static PlatformGrantsRecord sharedStorage(String account) {
        PlatformGrantsRecord r = new PlatformGrantsRecord();
        r.policies().add(new PlatformGrantsRecord.Policies(null, "c1_hadoop", "hdfs",
                List.of("kdps:storage/hdfs rw: /warehouse/managed/hive"), false, List.of(), account));
        return r;
    }

    @Test
    void theAccountGoesFromASharedStoragePolicyOtherReleasesUseWithTheirOwn() throws Exception {
        when(platform.removePlatformGrants(any())).thenReturn(List.of());

        ExternalCleanup.Report report = ExternalCleanup.run("analytics", "trino",
                ledger(sharedStorage("trino-analytics")), ExternalCleanup.Mode.CREDENTIALS, true,
                Map.of("finance/trino", ledger(sharedStorage("trino-finance"))), platform);

        ArgumentCaptor<PlatformGrantsRecord> removed = ArgumentCaptor.forClass(PlatformGrantsRecord.class);
        verify(platform).removePlatformGrants(removed.capture());
        PlatformGrantsRecord.Policies p = removed.getValue().policies().get(0);
        assertEquals("trino-analytics", p.storageUser());
        assertEquals(List.of("kdps:storage/hdfs rw: /warehouse/managed/hive"), p.names());
        assertTrue(report.removed().stream().anyMatch(r -> r.contains("The account trino-analytics")));
    }

    @Test
    void theAccountStaysInASharedStoragePolicyWhileAnotherReleaseRecordsItThere() throws Exception {
        ExternalCleanup.Report report = ExternalCleanup.run("analytics", "trino",
                ledger(sharedStorage("trino-analytics")), ExternalCleanup.Mode.ALL, true,
                Map.of("analytics/trino@east", ledger(sharedStorage("trino-analytics"))), platform);

        verify(platform, never()).removePlatformGrants(any());
        assertTrue(report.kept().stream().anyMatch(k -> k.object().contains("kdps:storage/hdfs rw")
                && k.reason().contains("analytics/trino@east")));

        ExternalCleanup.Report unknown = ExternalCleanup.run("analytics", "trino",
                ledger(sharedStorage("trino-analytics")), ExternalCleanup.Mode.ALL, true, null, platform);
        verify(platform, never()).removePlatformGrants(any());
        assertTrue(unknown.kept().stream().anyMatch(k -> k.object().contains("kdps:storage/hdfs rw")));
    }

    @Test
    void thePoliciesGoBeforeTheReleasesOwnRangerServiceDoes() throws Exception {
        when(platform.removePlatformGrants(any())).thenReturn(List.of());
        when(platform.deleteRangerRepository(any())).thenReturn(true);
        PlatformGrantsRecord r = new PlatformGrantsRecord();
        r.policies().add(new PlatformGrantsRecord.Policies(null, "trino-ns", "trino",
                List.of("kdps:default/ns/trino: people run queries"), false, List.of()));
        ProvisioningLedger ledger = ledger(r);
        ledger.addRangerRepository(new ProvisioningLedger.RangerRepository(null, "trino-ns"));

        ExternalCleanup.run("ns", "trino", ledger, ExternalCleanup.Mode.ALL, true, Map.of(), platform);

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(platform);
        order.verify(platform).removePlatformGrants(any());
        order.verify(platform).deleteRangerRepository(any());
    }

    @Test
    void keepingEverythingTouchesNothingAndListsIt() throws Exception {
        ExternalCleanup.Report report = ExternalCleanup.run("ns", "assistant", ledger(record()),
                ExternalCleanup.Mode.NONE, true, Map.of(), platform);

        verify(platform, never()).removePlatformGrants(any());
        assertFalse(report.kept().isEmpty());
    }

    @Test
    void theUninstallConfirmationListsWhatGoesAndWhatStays() {
        ExternalCleanup.Report preview = ExternalCleanup.preview("ns", ledger(record()), ExternalCleanup.Mode.CREDENTIALS,
                Map.of());

        assertTrue(preview.removed().stream().anyMatch(r -> r.contains("ranger.proxyuser.aigov-ns.hosts")));
        assertTrue(preview.removed().stream().anyMatch(r -> r.contains("trusted proxy")));
        assertTrue(preview.kept().stream().anyMatch(k -> k.object().contains("volume")));
    }

    @Test
    void aFailureIsReportedWithWhatIsLeft() throws Exception {
        when(platform.removePlatformGrants(any())).thenThrow(new IllegalStateException("Ranger is down"));

        ExternalCleanup.Report report = ExternalCleanup.run("ns", "assistant", ledger(record()),
                ExternalCleanup.Mode.CREDENTIALS, true, Map.of(), platform);

        assertTrue(report.left().stream().anyMatch(l -> l.reason().contains("Ranger is down")));
    }

    @Test
    void theUninstallAndItsPreviewPlanAsALastRun() {
        // Review 20, R13-9: one plan for both, so the preview words a held switch as the uninstall does.
        var plan = CommandService.uninstallPlan(null);
        org.junit.jupiter.api.Assertions.assertTrue(plan.finalRun);
        org.junit.jupiter.api.Assertions.assertNull(plan.otherSwitches);
        org.junit.jupiter.api.Assertions.assertTrue(plan.isEmpty());
        org.junit.jupiter.api.Assertions.assertEquals(Map.of("a/b", "c"),
                CommandService.uninstallPlan(Map.of("a/b", "c")).otherSwitches);
    }
}
