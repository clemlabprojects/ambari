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

package org.apache.ambari.view.k8s.service.grants;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.Before;
import org.junit.Test;

/**
 * The cluster settings a Trino release needs: Polaris stops requiring the realm header Trino's Iceberg catalog cannot
 * send (AMBARI-1274).
 */
public class TrinoPlatformSettingsTest {

    private static final String POLARIS = "polaris-application-properties";
    private static final String REQUIRE = "polaris.realm-context.require-header";
    private PlatformGrantsRunnerTest.FakeAmbari ambari;
    private final List<String> log = new ArrayList<>();

    @Before
    public void cluster() {
        ambari = new PlatformGrantsRunnerTest.FakeAmbari();
        ambari.put(POLARIS, Map.of("polaris.realm-context.realms", "POLARIS", REQUIRE, "true"));
        ambari.marks.clear();
        ambari.marks.put(POLARIS, List.of("POLARIS_SERVER"));
    }

    private static PlatformGrants.Release trino(Map<String, Object> form) {
        PlatformGrants.Release r = StorageAccessTest.trino(false, null, null);
        r.kubernetesCluster = "east";
        Map<String, Object> f = new LinkedHashMap<>(r.formValues);
        f.putAll(form);
        r.formValues = f;
        Map<String, String> context = new LinkedHashMap<>(r.contextFields);
        context.put("polaris.restUri", "https://polaris.example.com:8181/api/catalog");
        r.contextFields = context;
        r.clusterAddresses = List.of("10.0.0.1", "10.0.0.2");
        return r;
    }

    private static PlatformGrants.Plan plan(Map<String, Object> form) throws Exception {
        PlatformGrants.Plan plan = PlatformGrants.plan(StorageAccessTest.trinoBlock(), trino(form));
        assertNull(plan.refusal(), plan.refusal());
        return plan;
    }

    private PlatformGrantsRunner.Result apply(PlatformGrants.Plan plan, PlatformGrantsRecord record) throws Exception {
        return PlatformGrantsRunner.applySettings(plan, record.copy(), ambari, Set.of(), "t", true,
                PlatformGrantsRunner.Journal.of(record), log::add);
    }

    // ---------------------------------------------------------------------------------------- Polaris (1274)

    @Test
    public void polarisStopsRequiringTheRealmHeaderAndIsOfferedARestart() throws Exception {
        PlatformGrants.Plan plan = plan(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true)));
        PlatformGrants.Want want = plan.settings.get(POLARIS).get(REQUIRE);
        assertEquals("false", want.value());
        assertTrue("a shared switch: never taken back", want.shared());

        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(plan, null, ambari);
        assertEquals(List.of("Polaris"), preview.services().stream().map(PlatformGrantsRunner.ServiceChanges::label).toList());

        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan, record);
        assertEquals("false", ambari.configs.get(POLARIS).get(REQUIRE));
        assertEquals(List.of("POLARIS/POLARIS_SERVER@pol1"), ambari.restartedComponents);
        assertEquals("recorded with the value found, to be put back", Map.of(REQUIRE, "true"),
                record.restore().get(POLARIS));

        ambari.restartedComponents.clear();
        apply(plan(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true))), record);
        assertEquals("a second deploy changes nothing", List.of(), ambari.restartedComponents);
    }

    @Test
    public void withSeveralRealmsTheHeaderStaysRequiredAndTheWizardSaysWhy() throws Exception {
        ambari.put(POLARIS, Map.of("polaris.realm-context.realms", "POLARIS, FINANCE", REQUIRE, "true"));
        PlatformGrants.Plan plan = plan(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true)));

        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(plan, null, ambari);
        apply(plan, new PlatformGrantsRecord());

        assertTrue(preview.services().isEmpty());
        assertTrue(preview.notices().toString(), preview.notices().get(0).contains("several realms (POLARIS, FINANCE)"));
        assertEquals("true", ambari.configs.get(POLARIS).get(REQUIRE));
        assertFalse(ambari.writes.contains(POLARIS));
    }

    @Test
    public void anotherPolarisThanTheContextsIsNotTouchedButNamedInANotice() throws Exception {
        PlatformGrants.Plan plan = plan(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true,
                "restUri", "https://polaris.other.example.com/api/catalog")));

        assertFalse(plan.settings.containsKey(POLARIS));
        assertTrue(plan.notices.toString(), plan.notices.stream().anyMatch(n -> n.contains(
                "polaris-application-properties/polaris.realm-context.require-header=false")));
        assertFalse("the context's own, typed again: still the context's",
                plan(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true,
                        "restUri", "https://polaris.example.com:8181/api/catalog/"))).settings.isEmpty());
    }

    @Test
    public void theOptionIsSaidToDoNothingWhereItsSwitchCannotBeMade() throws Exception {
        // Review 11, R9-5: the plan tells which options changed nothing, so that they are not recorded as ticked.
        String option = "icebergCatalog.polarisRealmHeaderOff";
        PlatformGrants.Plan elsewhere = plan(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff",
                true, "restUri", "https://polaris.other.example.com/api/catalog")));
        assertTrue(elsewhere.withoutEffect.toString(), elsewhere.withoutEffect.contains(option));
        PlatformGrants.Release external = trino(Map.of("icebergCatalog", Map.of("enabled", true,
                "polarisRealmHeaderOff", true)));
        external.managedCluster = false;
        assertTrue(PlatformGrants.plan(StorageAccessTest.trinoBlock(), external).withoutEffect.contains(option));

        PlatformGrants.Plan own = plan(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true)));
        assertTrue(own.withoutEffect.toString(), own.withoutEffect.isEmpty());
        assertTrue("the switch's gates, for the several-realms check", own.switchGates.get(POLARIS + "/" + REQUIRE)
                .contains(option));
    }

    @Test
    public void anExternalContextGetsTheSettingToMakeByHand() throws Exception {
        PlatformGrants.Release r = trino(Map.of("icebergCatalog", Map.of("enabled", true, "polarisRealmHeaderOff", true)));
        r.managedCluster = false;
        r.contextName = "cdp-prod";

        PlatformGrants.Plan plan = PlatformGrants.plan(StorageAccessTest.trinoBlock(), r);

        assertTrue(plan.settings.isEmpty());
        assertTrue(plan.notices.toString(), plan.notices.stream().anyMatch(n -> n.contains("cdp-prod")
                && n.contains(REQUIRE)));
    }

    @Test
    public void untickedNothingChangesAsBeforeTheOptionExisted() throws Exception {
        Map<String, Object> catalogOn = Map.of("icebergCatalog", Map.of("enabled", true));
        PlatformGrants.Plan unticked = plan(catalogOn);
        // The same release planned with a definition that has no polaris-realm action at all (master).
        Map<String, Object> block = new LinkedHashMap<>(StorageAccessTest.trinoBlock());
        List<Object> actions = new ArrayList<>((List<?>) block.get("actions"));
        actions.removeIf(a -> "polaris-realm".equals(((Map<?, ?>) a).get("key")));
        block.put("actions", actions);
        PlatformGrants.Plan master = PlatformGrants.plan(block, trino(catalogOn));

        assertTrue(unticked.settings.isEmpty());
        assertEquals(master.settings, unticked.settings);
        assertEquals(master.policySets, unticked.policySets);
        assertEquals(master.notices, unticked.notices);
        apply(unticked, new PlatformGrantsRecord());
        assertEquals("true", ambari.configs.get(POLARIS).get(REQUIRE));
        assertFalse(ambari.writes.contains(POLARIS));
    }

    private static PlatformGrants.Plan plan(Map<String, Object> form, Map<String, String> otherSwitches)
            throws Exception {
        PlatformGrants.Release r = trino(form);
        r.otherReleasesSwitches = otherSwitches;
        PlatformGrants.Plan plan = PlatformGrants.plan(StorageAccessTest.trinoBlock(), r);
        assertNull(plan.refusal(), plan.refusal());
        return plan;
    }

    private static final Map<String, Object> TICKED = Map.of("icebergCatalog",
            Map.of("enabled", true, "polarisRealmHeaderOff", true));
    private static final Map<String, Object> UNTICKED = Map.of("icebergCatalog",
            Map.of("enabled", true, "polarisRealmHeaderOff", false));

    @Test
    public void untickingPutsBackTheValueFoundAndProposesThePolarisRestart() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);
        ambari.writes.clear();
        ambari.restartedComponents.clear();

        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(plan(UNTICKED), record, ambari);
        assertEquals(List.of("Polaris"), preview.services().stream().map(PlatformGrantsRunner.ServiceChanges::label).toList());
        apply(plan(UNTICKED), record);

        assertEquals("true", ambari.configs.get(POLARIS).get(REQUIRE));
        assertEquals(List.of("POLARIS/POLARIS_SERVER@pol1"), ambari.restartedComponents);
        assertTrue("forgotten once put back", record.restore().isEmpty());
    }

    @Test
    public void theUninstallPutsItBackToo() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);

        PlatformGrantsRecord toRemove = record.removable(false);
        PlatformGrants.Plan none = new PlatformGrants.Plan();
        PlatformGrantsRunner.applySettings(none, toRemove.copy(), ambari, Set.of(), "uninstall", false,
                PlatformGrantsRunner.Journal.of(toRemove), log::add);

        assertEquals("true", ambari.configs.get(POLARIS).get(REQUIRE));
    }

    @Test
    public void whileAnotherReleaseNeedsTheSwitchItStaysAndTheLastOnePutsItBack() throws Exception {
        PlatformGrantsRecord first = new PlatformGrantsRecord();
        apply(plan(TICKED), first);
        // A second release ticks it: already off, turned by the first, whose found value it takes over.
        PlatformGrantsRecord second = new PlatformGrantsRecord();
        apply(plan(TICKED, Map.of(POLARIS + "/" + REQUIRE, "true")), second);
        assertEquals(Map.of(REQUIRE, "true"), second.restore().get(POLARIS));

        // The first unticks while the second records it: left off, forgotten by the first.
        apply(plan(UNTICKED, Map.of(POLARIS + "/" + REQUIRE, "true")), first);
        assertEquals("false", ambari.configs.get(POLARIS).get(REQUIRE));
        assertTrue(first.restore().isEmpty());

        // The second unticks and nobody else records it: put back.
        apply(plan(UNTICKED, Map.of()), second);
        assertEquals("true", ambari.configs.get(POLARIS).get(REQUIRE));
    }

    @Test
    public void aValueChangedSinceOrSetByHandIsNeverPutBack() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);
        ambari.configs.get(POLARIS).put(REQUIRE, "False"); // someone wrote it again since
        ambari.writes.clear();
        apply(plan(UNTICKED), record);
        assertEquals("False", ambari.configs.get(POLARIS).get(REQUIRE));
        assertTrue(ambari.writes.isEmpty());
        assertTrue(record.restore().isEmpty());

        // Already off by hand before any release: not KDPS's, never recorded, never put back.
        ambari.put(POLARIS, Map.of("polaris.realm-context.realms", "POLARIS", REQUIRE, "false"));
        PlatformGrantsRecord byHand = new PlatformGrantsRecord();
        apply(plan(TICKED), byHand);
        assertTrue(byHand.restore().isEmpty());
        apply(plan(UNTICKED), byHand);
        assertEquals("false", ambari.configs.get(POLARIS).get(REQUIRE));
    }

    @Test
    public void whenTheOtherReleasesCannotBeReadTheSwitchIsSaidAndItsRecordKeptForTheNextDeploy() throws Exception {
        // Review 11, R9-7: the record used to be dropped without a word, so nobody ever put the value back.
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);
        log.clear();

        apply(plan(UNTICKED, null), record);

        assertEquals("false", ambari.configs.get(POLARIS).get(REQUIRE));
        assertEquals("kept, to be put back later", Map.of(REQUIRE, "true"), record.restore().get(POLARIS));
        assertTrue(log.toString(), log.stream().anyMatch(l -> l.startsWith(PlatformGrantsRunner.SWITCH_HELD)
                && l.contains("could not be read") && l.contains("puts back 'true'")));

        apply(plan(UNTICKED, Map.of()), record);
        assertEquals("the next deploy puts it back", "true", ambari.configs.get(POLARIS).get(REQUIRE));
        assertTrue(record.restore().isEmpty());
    }

    @Test
    public void atTheUninstallAHeldSwitchIsLeftToTheOperatorNotToANextDeploy() throws Exception {
        // Review 16, R11-7: an uninstall has no next deploy or uninstall of the release to put the value back.
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);
        log.clear();
        PlatformGrants.Plan removal = plan(UNTICKED, null);
        removal.finalRun = true;

        apply(removal, record);

        assertTrue(log.toString(), log.stream().anyMatch(l -> l.startsWith(PlatformGrantsRunner.SWITCH_HELD)
                && l.contains("KDPS will not put back 'true': put it back by hand") && !l.contains("next deploy")));
    }

    @Test
    public void theUninstallPreviewSaysAHeldSwitchAsTheUninstallDoes() throws Exception {
        // Review 20, R13-9: the preview of the uninstall plans with finalRun too (CommandService.uninstallPlan).
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);
        PlatformGrants.Plan removal = new PlatformGrants.Plan();
        removal.otherSwitches = null;
        removal.finalRun = true;

        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(removal, record.copy(), ambari);

        assertTrue(preview.notices().toString(), preview.notices().stream().anyMatch(n -> n.startsWith(
                PlatformGrantsRunner.SWITCH_HELD) && n.contains("KDPS will not put back 'true': put it back by hand")
                && !n.contains("next deploy")));
    }

    @Test
    public void aSwitchLeftOffForAnotherReleaseOrChangedSinceSaysWhy() throws Exception {
        PlatformGrantsRecord first = new PlatformGrantsRecord();
        apply(plan(TICKED), first);
        log.clear();
        apply(plan(UNTICKED, Map.of(POLARIS + "/" + REQUIRE, "true")), first);
        assertTrue(log.toString(), log.stream().anyMatch(l -> l.startsWith(PlatformGrantsRunner.SWITCH_KEPT)
                && l.contains("another release still needs it")));
        assertTrue("and in the Review step's preview", PlatformGrantsRunner.preview(
                plan(UNTICKED, Map.of(POLARIS + "/" + REQUIRE, "true")), recordTicked(), ambari).notices().stream()
                .anyMatch(n -> n.contains("another release still needs it")));

        ambari.put(POLARIS, Map.of("polaris.realm-context.realms", "POLARIS", REQUIRE, "true"));
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);
        ambari.configs.get(POLARIS).put(REQUIRE, "False");
        log.clear();
        apply(plan(UNTICKED), record);
        assertTrue(log.toString(), log.stream().anyMatch(l -> l.startsWith(PlatformGrantsRunner.SWITCH_KEPT)
                && l.contains("changed since KDPS set it (now 'False')")));
    }

    /** A record of a release that turned the switch off, the value found being true. */
    private static PlatformGrantsRecord recordTicked() {
        PlatformGrantsRecord r = new PlatformGrantsRecord();
        r.intend(new PlatformGrantsRecord.Op(POLARIS, REQUIRE, PlatformGrantsRecord.Op.Kind.SWITCH, "false", null,
                true, "true"));
        return r;
    }

    @Test
    public void theRecordSurvivesTheLedger() {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        record.intend(new PlatformGrantsRecord.Op(POLARIS, REQUIRE, PlatformGrantsRecord.Op.Kind.SWITCH, "false", null,
                true, "true"));
        com.fasterxml.jackson.databind.node.ObjectNode node =
                new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode();
        record.write(node);
        assertEquals(Map.of(REQUIRE, "true"), PlatformGrantsRecord.read(node).restore().get(POLARIS));
        assertFalse(PlatformGrantsRecord.read(node).isEmpty());
    }

    /** {@link #trino} as planned when Ambari could not be asked for the context's Polaris (review 20, R13-2). */
    private static PlatformGrants.Plan planUnread(Map<String, Object> form) throws Exception {
        PlatformGrants.Release r = trino(form);
        Map<String, String> context = new LinkedHashMap<>(r.contextFields);
        context.remove("polaris.restUri");
        r.contextFields = context;
        r.unreadContextFields = Set.of("polaris.restUri");
        PlatformGrants.Plan plan = PlatformGrants.plan(StorageAccessTest.trinoBlock(), r);
        assertNull(plan.refusal(), plan.refusal());
        return plan;
    }

    @Test
    public void aContextWhosePolarisCannotBeReadNeitherPutsTheHeaderBackNorRestartsPolaris() throws Exception {
        // Review 20, R13-2: ticked and applied; then a redeploy (with the form, or without it: both plan the release with
        // the option ticked, the second from its record) during which Ambari does not answer the Polaris host look-up.
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        apply(plan(TICKED), record);
        assertEquals("false", ambari.configs.get(POLARIS).get(REQUIRE));
        ambari.writes.clear();
        ambari.restartedComponents.clear();
        log.clear();

        PlatformGrants.Plan unread = planUnread(TICKED);

        assertTrue("the option is not counted as without effect: " + unread.withoutEffect,
                unread.withoutEffect.isEmpty());
        assertFalse(unread.settings.containsKey(POLARIS));
        String notice = String.join(" | ", unread.notices);
        assertTrue(notice, notice.contains("the platform context's Polaris could not be read, so KDPS changes nothing"
                + " there on this deploy and decides again at the next one"));
        assertFalse(notice, notice.contains("not the platform context's"));
        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(unread, record.copy(), ambari);
        assertTrue("no restart proposed", preview.services().isEmpty());

        apply(unread, record);

        assertEquals("the header requirement stays off", "false", ambari.configs.get(POLARIS).get(REQUIRE));
        assertFalse(ambari.writes.contains(POLARIS));
        assertEquals("Polaris is not restarted", List.of(), ambari.restartedComponents);
        assertEquals("the duty to put the value back is kept", Map.of(REQUIRE, "true"), record.restore().get(POLARIS));
        assertTrue(log.toString(), log.stream().anyMatch(l -> l.startsWith(PlatformGrantsRunner.SWITCH_HELD)
                && l.contains("the platform context's Polaris could not be read")
                && l.contains("decides again at the next deploy")));
        assertFalse(log.toString(), log.stream().anyMatch(l -> l.contains("other releases could not be read")));

        // The next deploy reads Polaris again: unticked, the value found is put back, as before.
        log.clear();
        apply(plan(UNTICKED), record);
        assertEquals("true", ambari.configs.get(POLARIS).get(REQUIRE));
        assertEquals(List.of("POLARIS/POLARIS_SERVER@pol1"), ambari.restartedComponents);
        assertTrue(record.restore().isEmpty());
    }

    @Test
    public void aFirstTickWhilePolarisCannotBeReadTurnsNothingAndIsNotCountedAsWithoutEffect() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        PlatformGrants.Plan unread = planUnread(TICKED);

        apply(unread, record);

        assertTrue(unread.withoutEffect.isEmpty());
        assertEquals("true", ambari.configs.get(POLARIS).get(REQUIRE));
        assertEquals(List.of(), ambari.restartedComponents);
        assertTrue(record.restore().isEmpty());
        assertFalse("a context that does not set the field is still 'not the context's'",
                PlatformGrants.plan(StorageAccessTest.trinoBlock(), withoutPolaris(TICKED)).withoutEffect.isEmpty());
    }

    private static PlatformGrants.Release withoutPolaris(Map<String, Object> form) {
        PlatformGrants.Release r = trino(form);
        Map<String, String> context = new LinkedHashMap<>(r.contextFields);
        context.remove("polaris.restUri");
        r.contextFields = context;
        return r;
    }

    @Test
    public void thePolarisComponentsThatWriteTheTypeAreItsReaders() {
        assertEquals(Set.of("POLARIS_SERVER", "POLARIS_MCP_SERVER", "POLARIS_CONSOLE"), PlatformGrants.READERS.get(POLARIS));
    }
}
