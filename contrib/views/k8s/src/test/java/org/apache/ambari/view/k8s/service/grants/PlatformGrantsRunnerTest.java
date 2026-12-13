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

import static org.apache.ambari.view.k8s.service.grants.PlatformGrantsTest.assistantBlock;
import static org.apache.ambari.view.k8s.service.grants.PlatformGrantsTest.form;
import static org.apache.ambari.view.k8s.service.grants.PlatformGrantsTest.release;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;

import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonObject;

/**
 * Applying the grants: a second run with the same plan writes nothing and restarts nothing; values are merged into
 * the settings already there; only what KDPS adds is recorded, before it is written, and only that is ever taken
 * back; a type changed under KDPS's feet is not overwritten; an unticked service is written and not restarted; an
 * upgrade takes back what is no longer wanted; an uninstall takes back what KDPS added but the shared switches.
 */
public class PlatformGrantsRunnerTest {

    static final String MARKER = "(KDPS default/analytics/assistant)";

    /**
     * An in-memory cluster: config types with versions, which service owns them, the running components, the
     * components Ambari marks as waiting for a restart (as a real Ambari does: Ozone's HttpFS gateway and Ranger
     * Usersync when their type is written, never Ranger Admin for ranger-admin-site), trusted proxy.
     */
    static final class FakeAmbari implements PlatformGrantsRunner.Ambari {
        final Map<String, Map<String, String>> configs = new LinkedHashMap<>();
        final Map<String, Integer> versions = new LinkedHashMap<>();
        final Map<String, String> owner = Map.of("ranger-admin-site", "RANGER", "ranger-ugsync-site", "RANGER",
                "ozone-httpfs-site", "OZONE", "polaris-application-properties", "POLARIS", "core-site", "HDFS");
        Map<String, String> tproxy;
        /** The components marked as waiting for a restart, by service: hosts by component. */
        final Map<String, Map<String, Set<String>>> stale = new TreeMap<>();
        /** Which components Ambari marks when a type is written. */
        final Map<String, List<String>> marks = new LinkedHashMap<>(Map.of(
                "ranger-ugsync-site", List.of("RANGER_USERSYNC"),
                "ozone-httpfs-site", List.of("OZONE_HTTPFS_GATEWAY")));
        /** How many reads of the marks pass before a write's marks show (Ambari computes them a little later). */
        int marksLateBy;
        private final List<Object[]> pending = new ArrayList<>();
        private int markReads;
        int pauses;
        final Map<String, Map<String, Set<String>>> started = new TreeMap<>(Map.of(
                "RANGER", new TreeMap<>(Map.of("RANGER_ADMIN", Set.of("admin1"), "RANGER_USERSYNC", Set.of("admin1"))),
                "OZONE", new TreeMap<>(Map.of("OZONE_HTTPFS_GATEWAY", Set.of("gw1"), "OZONE_MANAGER", Set.of("om1"))),
                "POLARIS", new TreeMap<>(Map.of("POLARIS_SERVER", Set.of("pol1"))),
                "HIVE", new TreeMap<>(Map.of("HIVE_METASTORE", Set.of("hms1"), "HIVE_SERVER", Set.of("hs1"))),
                "HDFS", new TreeMap<>(Map.of("NAMENODE", Set.of("nn1")))));
        final List<String> writes = new ArrayList<>();
        final List<String> restarts = new ArrayList<>();
        /** SERVICE/COMPONENT@hosts of each restart. */
        final List<String> restartedComponents = new ArrayList<>();
        int tproxyWrites;
        int nextRequest = 100;
        /** Run right after the given read (1 = first) of a type: someone else changes it under KDPS's feet. */
        Map<String, Map<Integer, Runnable>> afterRead = new LinkedHashMap<>();
        final Map<String, Integer> reads = new LinkedHashMap<>();
        /** Run when the trusted proxy is read: someone else changes it. */
        Runnable onTproxyRead;
        /** Fails the next write, after its intent is recorded. */
        boolean failNextWrite;

        FakeAmbari() {
            put("ranger-admin-site", Map.of("ranger.service.https.port", "6182", "ranger.proxyuser.knox.hosts", "knox1"));
            put("ranger-ugsync-site", Map.of("ranger.usersync.group.based.role.assignment.rules", "ROLE_SYS_ADMIN:u:admin"));
            put("ozone-httpfs-site", Map.of("httpfs.http.port", "14000"));
        }

        void put(String type, Map<String, String> props) {
            configs.put(type, new LinkedHashMap<>(props));
            versions.merge(type, 1, Integer::sum);
        }

        void change(String type, String key, String value) {
            if (value == null) configs.get(type).remove(key); else configs.get(type).put(key, value);
            versions.merge(type, 1, Integer::sum);
        }

        @Override public PlatformGrantsRunner.Config config(String type) {
            Map<String, String> c = configs.get(type);
            if (c == null) return null;
            PlatformGrantsRunner.Config read = new PlatformGrantsRunner.Config("v" + versions.get(type),
                    new LinkedHashMap<>(c));
            int n = reads.merge(type, 1, Integer::sum);
            Runnable r = afterRead.getOrDefault(type, Map.of()).get(n);
            if (r != null) r.run();
            return read;
        }

        @Override public boolean writeConfig(String type, String baseTag, Map<String, String> changes) {
            if (failNextWrite) {
                failNextWrite = false;
                throw new IllegalStateException("Ambari answered 500");
            }
            if (!baseTag.equals("v" + versions.get(type))) return false;
            Map<String, String> c = configs.get(type);
            changes.forEach((k, v) -> { if (v.isEmpty()) c.remove(k); else c.put(k, v); });
            versions.merge(type, 1, Integer::sum);
            writes.add(type);
            for (String component : marks.getOrDefault(type, List.of())) {
                // "SERVICE/COMPONENT" for a component of another service (core-site marks them across the cluster).
                String[] at = component.contains("/") ? component.split("/", 2) : new String[]{owner.get(type), component};
                pending.add(new Object[]{markReads + marksLateBy, at[0], at[1]});
            }
            return true;
        }

        @Override public Map<String, String> tproxy() {
            Map<String, String> read = tproxy == null ? null : new LinkedHashMap<>(tproxy);
            if (onTproxyRead != null) { Runnable r = onTproxyRead; onTproxyRead = null; r.run(); }
            return read;
        }

        @Override public void putTproxy(Map<String, String> changed, boolean exists) {
            if (tproxy == null) tproxy = new LinkedHashMap<>();
            tproxy.putAll(changed);
            tproxyWrites++;
        }

        @Override public void replaceTproxy(Map<String, String> properties) {
            tproxy = new LinkedHashMap<>(properties);
            tproxyWrites++;
        }

        @Override public String serviceOf(String type) { return owner.get(type); }

        @Override public String label(String service) {
            return Map.of("RANGER", "Ranger", "OZONE", "Ozone", "POLARIS", "Polaris", "HIVE", "Hive", "HDFS", "HDFS")
                    .getOrDefault(service, service);
        }

        @Override public Map<String, Set<String>> staleComponents(String service) {
            markReads++;
            pending.removeIf(p -> {
                if ((int) p[0] >= markReads) return false;
                String s = (String) p[1];
                String c = (String) p[2];
                stale.computeIfAbsent(s, x -> new TreeMap<>()).computeIfAbsent(c, x -> new TreeSet<>())
                        .addAll(started.getOrDefault(s, Map.of()).getOrDefault(c, Set.of("stopped1")));
                return true;
            });
            return new TreeMap<>(stale.getOrDefault(service, Map.of()));
        }

        @Override public Map<String, Set<String>> startedComponents(String service) {
            return started.getOrDefault(service, Map.of());
        }

        @Override public int restart(String service, Map<String, Set<String>> hostsByComponent, String context) {
            restarts.add(service);
            hostsByComponent.forEach((c, hosts) -> {
                restartedComponents.add(service + "/" + c + "@" + String.join(",", hosts));
                Map<String, Set<String>> marked = stale.get(service);
                if (marked != null) marked.remove(c);
            });
            if (stale.containsKey(service) && stale.get(service).isEmpty()) stale.remove(service);
            return nextRequest++;
        }

        @Override public void pause(long millis) { pauses++; }

        @Override public void await(int requestId, String what, Consumer<String> log) { }
    }

    /** An in-memory Ranger keeping policies by service and name, with the rules of {@link NamedRangerPolicy}. */
    static final class FakeRanger implements PlatformGrantsRunner.Ranger {
        final Map<String, Map<String, JsonObject>> policies = new LinkedHashMap<>();
        int writes;

        @Override
        public Map<String, List<String>> apply(String service, String type, String marker, List<JsonObject> asked,
                                               List<String> remove) {
            Map<String, JsonObject> stored = policies.computeIfAbsent(service, s -> new LinkedHashMap<>());
            Map<String, List<String>> out = new LinkedHashMap<>();
            for (String k : List.of("created", "updated", "unchanged", "deleted")) out.put(k, new ArrayList<>());
            for (JsonObject p : asked) {
                String name = p.get("name").getAsString();
                JsonObject wanted = NamedRangerPolicy.wanted(service, p);
                JsonObject now = stored.get(name);
                if (now != null && !NamedRangerPolicy.ownedBy(now, marker)) {
                    throw new IllegalStateException("The Ranger policy '" + name + "' was not written for " + marker);
                }
                if (now != null && NamedRangerPolicy.same(now, wanted)) { out.get("unchanged").add(name); continue; }
                out.get(now == null ? "created" : "updated").add(name);
                stored.put(name, wanted);
                writes++;
            }
            for (String name : remove) {
                JsonObject now = stored.get(name);
                if (now == null) continue;
                if (!NamedRangerPolicy.ownedBy(now, marker)) {
                    throw new IllegalStateException("The Ranger policy '" + name + "' was not written for " + marker);
                }
                stored.remove(name);
                out.get("deleted").add(name);
                writes++;
            }
            return out;
        }

        /** Shared storage policies, with the rules of {@link StoragePolicies}: an account is added or taken back. */
        @Override
        public Map<String, List<String>> storageUsers(String service, String type, String account, List<JsonObject> add,
                                                      List<String> remove) {
            com.google.gson.JsonArray asked = new com.google.gson.JsonArray();
            add.forEach(asked::add);
            String problem = add.isEmpty() ? StoragePolicies.removeProblem(remove, type, account)
                    : StoragePolicies.problem(asked, type, account);
            if (problem != null) throw new IllegalArgumentException(problem);
            Map<String, JsonObject> stored = policies.computeIfAbsent(service, s -> new LinkedHashMap<>());
            Map<String, List<String>> out = new LinkedHashMap<>();
            for (String k : List.of("added", "unchanged", "removed", "deleted")) out.put(k, new ArrayList<>());
            for (JsonObject p : add) {
                String name = p.get("name").getAsString();
                JsonObject now = stored.get(name);
                if (now == null) {
                    stored.put(name, NamedRangerPolicy.wanted(service, p));
                } else {
                    if (!StoragePolicies.marked(now)) {
                        throw new IllegalStateException("The Ranger policy '" + name + "' is not a KDPS storage policy");
                    }
                    JsonObject next = StoragePolicies.withUser(service, now, p, account);
                    if (next == null) { out.get("unchanged").add(name); continue; }
                    stored.put(name, next);
                }
                out.get("added").add(name);
                writes++;
            }
            for (String name : remove) {
                JsonObject now = stored.get(name);
                if (now == null) continue;
                if (!StoragePolicies.marked(now)) {
                    throw new IllegalStateException("The Ranger policy '" + name + "' is not a KDPS storage policy");
                }
                JsonObject next = StoragePolicies.withoutUser(now, account);
                if (next == null) continue;
                if (StoragePolicies.unused(next)) {
                    stored.remove(name);
                    out.get("deleted").add(name);
                } else {
                    stored.put(name, next);
                    out.get("removed").add(name);
                }
                writes++;
            }
            return out;
        }
    }

    private FakeAmbari ambari;
    private FakeRanger ranger;
    private final List<String> log = new ArrayList<>();

    @Before
    public void cluster() {
        ambari = new FakeAmbari();
        ranger = new FakeRanger();
    }

    private PlatformGrants.Plan plan(Map<String, Object> form, PlatformGrantsRecord recorded) throws Exception {
        PlatformGrants.Release r = release(form);
        r.recorded = recorded;
        PlatformGrants.Plan plan = PlatformGrants.plan(assistantBlock(), r);
        assertNull(plan.refusal(), plan.refusal());
        return plan;
    }

    /** One deploy: policies then settings, as the two steps do, recording into {@code record}. */
    private void deploy(Map<String, Object> form, PlatformGrantsRecord record, Set<String> noRestart) throws Exception {
        PlatformGrantsRecord before = record.copy();
        PlatformGrants.Plan plan = plan(form, before);
        PlatformGrantsRunner.Journal journal = PlatformGrantsRunner.Journal.of(record);
        PlatformGrantsRunner.applyPolicies(plan, before, null, MARKER, ranger, journal, log::add);
        PlatformGrantsRunner.applySettings(plan, before, ambari, noRestart, "test", true, journal, log::add);
    }

    private void uninstall(PlatformGrantsRecord record, boolean dataToo) throws Exception {
        PlatformGrants.Plan none = new PlatformGrants.Plan();
        PlatformGrantsRecord toRemove = record.removable(dataToo);
        PlatformGrantsRunner.Journal journal = PlatformGrantsRunner.Journal.of(toRemove.copy());
        PlatformGrantsRunner.applyPolicies(none, toRemove, null, MARKER, ranger, journal, log::add);
        PlatformGrantsRunner.applySettings(none, toRemove, ambari, Set.of(), "t", false, journal, log::add);
    }

    @Test
    public void aSecondRunWritesNothingAndRestartsNothing() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(form(), record, Set.of());
        assertEquals(List.of("OZONE", "RANGER"), new ArrayList<>(new TreeSet<>(ambari.restarts)));
        assertEquals(2, ambari.restarts.size());
        assertEquals(3, ambari.writes.size());
        assertEquals(1, ambari.tproxyWrites);
        assertEquals(7, ranger.writes);

        ambari.writes.clear();
        ambari.restarts.clear();
        int policyWrites = ranger.writes;
        PlatformGrantsRunner.Preview before = PlatformGrantsRunner.preview(plan(form(), record), record, ambari);
        deploy(form(), record, Set.of());

        assertTrue("nothing to show in the restart dialog", before.services().isEmpty() && before.ambari().isEmpty());
        assertEquals(List.of(), ambari.writes);
        assertEquals(List.of(), ambari.restarts);
        assertEquals(1, ambari.tproxyWrites);
        assertEquals(policyWrites, ranger.writes);
    }

    @Test
    public void theComponentsThatReadAChangedTypeAreRestartedAndOnlyThose() throws Exception {
        deploy(form(), new PlatformGrantsRecord(), Set.of());

        assertEquals("Ranger Admin and Usersync read the changed types; Ozone's HttpFS gateway, as Ambari marks it",
                List.of("OZONE/OZONE_HTTPFS_GATEWAY@gw1", "RANGER/RANGER_ADMIN@admin1", "RANGER/RANGER_USERSYNC@admin1"),
                ambari.restartedComponents.stream().sorted().toList());
    }

    @Test
    public void rangerAdminIsRestartedThoughAmbariNeverMarksItAsWaiting() throws Exception {
        ambari.marks.clear(); // as on the cluster: no component flagged after the write
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(plan(form(), record), record, ambari);
        assertTrue("the dialog offers Ranger", preview.services().stream().anyMatch(s -> s.service().equals("RANGER")));

        deploy(form(), record, Set.of());

        assertTrue(ambari.restartedComponents.toString(), ambari.restartedComponents.contains("RANGER/RANGER_ADMIN@admin1"));
        assertTrue("the marks were read again a bounded number of times",
                ambari.pauses > 0 && ambari.pauses <= 2 * (PlatformGrantsRunner.STALE_READS - 1));

        ambari.restarts.clear();
        ambari.restartedComponents.clear();
        deploy(form(), record, Set.of());
        assertEquals("a second run changes nothing and restarts nothing", List.of(), ambari.restartedComponents);
    }

    @Test
    public void rangerUntickedIsWrittenAndNotRestarted() throws Exception {
        ambari.marks.clear();

        deploy(form(), new PlatformGrantsRecord(), Set.of("RANGER"));

        assertTrue(ambari.writes.contains("ranger-admin-site"));
        assertTrue(ambari.restartedComponents.stream().noneMatch(c -> c.startsWith("RANGER/")));
        assertEquals(List.of("OZONE"), ambari.restarts);
    }

    @Test
    public void aMarkAmbariSetsLateIsWaitedForAndItsComponentsRestartedToo() throws Exception {
        ambari.marks.put("ozone-httpfs-site", List.of("OZONE_HTTPFS_GATEWAY", "OZONE_MANAGER"));
        ambari.marksLateBy = 3;

        deploy(form(), new PlatformGrantsRecord(), Set.of());

        assertTrue(ambari.restartedComponents.toString(), ambari.restartedComponents.contains("OZONE/OZONE_MANAGER@om1"));
        assertTrue(ambari.restartedComponents.contains("OZONE/OZONE_HTTPFS_GATEWAY@gw1"));
        assertTrue("it waited for the marks", ambari.pauses >= 3);
    }

    @Test
    public void aServiceWithNothingRunningToRestartIsNeitherOfferedNorRestarted() throws Exception {
        ambari.marks.clear();
        ambari.started.get("OZONE").remove("OZONE_HTTPFS_GATEWAY");

        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(plan(form(), null), null, ambari);
        deploy(form(), new PlatformGrantsRecord(), Set.of());

        assertEquals(List.of("RANGER"), preview.services().stream().map(PlatformGrantsRunner.ServiceChanges::service).toList());
        assertTrue(ambari.writes.contains("ozone-httpfs-site"));
        assertEquals(List.of("RANGER"), ambari.restarts);
        assertTrue(log.stream().anyMatch(l -> l.startsWith("Ozone: no running component reads these settings")));
    }

    @Test
    public void settingsAreMergedIntoWhatIsThere() throws Exception {
        deploy(form(), new PlatformGrantsRecord(), Set.of());

        Map<String, String> ranger = ambari.configs.get("ranger-admin-site");
        assertEquals("6182", ranger.get("ranger.service.https.port"));
        assertEquals("knox1", ranger.get("ranger.proxyuser.knox.hosts"));
        assertEquals("analysts,admins", ranger.get("ranger.proxyuser.aigov-analytics.groups"));
        assertEquals("ROLE_SYS_ADMIN:u:admin&ROLE_ADMIN_AUDITOR:g:admins",
                ambari.configs.get("ranger-ugsync-site").get("ranger.usersync.group.based.role.assignment.rules"));
        assertEquals("14000", ambari.configs.get("ozone-httpfs-site").get("httpfs.http.port"));
    }

    @Test
    public void whatWasAlreadyThereIsNeitherRecordedNorTakenBack() throws Exception {
        ambari.change("ranger-ugsync-site", "ranger.usersync.group.based.role.assignment.rules",
                "ROLE_ADMIN_AUDITOR:g:admins&ROLE_SYS_ADMIN:u:admin");
        ambari.change("ranger-admin-site", "ranger.proxyuser.aigov-analytics.groups", "analysts,admins");
        PlatformGrantsRecord record = new PlatformGrantsRecord();

        deploy(form(), record, Set.of());

        assertFalse("an entry already there is not added", ambari.writes.contains("ranger-ugsync-site"));
        assertFalse(record.added("ranger-ugsync-site", "ranger.usersync.group.based.role.assignment.rules", "&",
                "ROLE_ADMIN_AUDITOR:g:admins"));
        assertFalse(record.has("ranger-admin-site", "ranger.proxyuser.aigov-analytics.groups"));
        assertTrue(record.has("ranger-admin-site", "ranger.proxyuser.aigov-analytics.hosts"));

        uninstall(record, true);

        assertEquals("ROLE_ADMIN_AUDITOR:g:admins&ROLE_SYS_ADMIN:u:admin",
                ambari.configs.get("ranger-ugsync-site").get("ranger.usersync.group.based.role.assignment.rules"));
        assertEquals("analysts,admins", ambari.configs.get("ranger-admin-site")
                .get("ranger.proxyuser.aigov-analytics.groups"));
        assertFalse(ambari.configs.get("ranger-admin-site").containsKey("ranger.proxyuser.aigov-analytics.hosts"));
    }

    @Test
    public void aValueChangedSinceKdpsWroteItIsNotTakenBack() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(form(), record, Set.of());
        ambari.change("ranger-admin-site", "ranger.proxyuser.aigov-analytics.hosts", "10.9.9.9");

        uninstall(record, true);

        assertEquals("10.9.9.9", ambari.configs.get("ranger-admin-site").get("ranger.proxyuser.aigov-analytics.hosts"));
        assertFalse(ambari.configs.get("ranger-admin-site").containsKey("ranger.proxyuser.aigov-analytics.groups"));
    }

    @Test
    public void aChangeIsRecordedBeforeItIsWrittenSoAFailureIsStillTakenBack() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        ambari.failNextWrite = true;
        try {
            deploy(form(), record, Set.of());
            throw new AssertionError("the write failed");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("500"));
        }
        assertTrue("recorded before the write", record.has("ranger-admin-site", "ranger.proxyuser.aigov-analytics.hosts"));
        assertEquals("the policies were recorded before Ranger was asked", 7, record.policies().get(0).names().size());
    }

    @Test
    public void aTypeChangedUnderKdpsIsReadAgainAndNotOverwritten() throws Exception {
        // Read 1 checks the type exists; read 2 is the one KDPS computes its write from.
        ambari.afterRead.put("ranger-ugsync-site", Map.of(2, () -> ambari.change("ranger-ugsync-site",
                "ranger.usersync.group.based.role.assignment.rules", "ROLE_SYS_ADMIN:u:admin&ROLE_KEY_ADMIN:u:keyadmin")));

        deploy(form(), new PlatformGrantsRecord(), Set.of());

        assertEquals("the change made meanwhile is kept",
                "ROLE_SYS_ADMIN:u:admin&ROLE_KEY_ADMIN:u:keyadmin&ROLE_ADMIN_AUDITOR:g:admins",
                ambari.configs.get("ranger-ugsync-site").get("ranger.usersync.group.based.role.assignment.rules"));
        assertTrue(log.stream().anyMatch(l -> l.contains("read again")));
    }

    @Test
    public void aRetryThatFindsTheValueSetMeanwhileDoesNotKeepTheFirstIntent() throws Exception {
        // Read 2 is the one KDPS computes its write from: someone else then sets the groups KDPS wanted.
        ambari.afterRead.put("ranger-admin-site", Map.of(2, () -> ambari.change("ranger-admin-site",
                "ranger.proxyuser.aigov-analytics.groups", "analysts,admins")));
        PlatformGrantsRecord record = new PlatformGrantsRecord();

        deploy(form(), record, Set.of());

        assertFalse("not KDPS's value", record.has("ranger-admin-site", "ranger.proxyuser.aigov-analytics.groups"));
        assertTrue(record.has("ranger-admin-site", "ranger.proxyuser.aigov-analytics.hosts"));
        uninstall(record, true);
        assertEquals("analysts,admins", ambari.configs.get("ranger-admin-site")
                .get("ranger.proxyuser.aigov-analytics.groups"));
    }

    @Test
    public void nothingIsWrittenWhoseIntentCouldNotBeRecorded() throws Exception {
        PlatformGrantsRunner.Journal failing = new PlatformGrantsRunner.Journal() {
            @Override public void intend(List<PlatformGrantsRecord.Op> ops) {
                if (ops.stream().anyMatch(o -> !o.shared())) throw new IllegalStateException("ledger full");
            }
            @Override public void done(List<PlatformGrantsRecord.Op> ops) { }
            @Override public void intendPolicies(PlatformGrantsRecord.Policies p) {
                throw new IllegalStateException("ledger full");
            }
            @Override public void settlePolicies(PlatformGrantsRecord.Policies p) { }
        };
        PlatformGrants.Plan plan = plan(form(), null);
        try {
            PlatformGrantsRunner.applyPolicies(plan, null, null, MARKER, ranger, failing, log::add);
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertEquals(0, ranger.writes);
        }
        try {
            PlatformGrantsRunner.applySettings(plan, null, ambari, Set.of(), "t", true, failing, log::add);
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertTrue(ambari.writes.isEmpty());
            assertEquals(0, ambari.tproxyWrites);
        }
    }

    @Test
    public void aTypeThatKeepsChangingIsNotWritten() throws Exception {
        Runnable again = () -> ambari.change("ozone-httpfs-site", "httpfs.http.port", "14001");
        ambari.afterRead.put("ozone-httpfs-site", Map.of(2, again, 3, again));
        try {
            deploy(form(), new PlatformGrantsRecord(), Set.of());
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("kept changing"));
        }
        assertFalse(ambari.configs.get("ozone-httpfs-site").containsKey("httpfs.proxyuser.aigov-analytics.hosts"));
    }

    @Test
    public void removingTrustedProxySettingsKeepsWhatOthersAddedMeanwhile() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(form(), record, Set.of());
        ambari.onTproxyRead = () -> ambari.tproxy.put("ambari.tproxy.proxyuser.other.groups", "ops");

        uninstall(record, true);

        assertEquals("ops", ambari.tproxy.get("ambari.tproxy.proxyuser.other.groups"));
        assertFalse(ambari.tproxy.containsKey("ambari.tproxy.proxyuser.aigov-analytics.groups"));
        assertEquals("true", ambari.tproxy.get("ambari.tproxy.authentication.enabled"));
    }

    @Test
    public void anUntickedServiceIsWrittenButNotRestarted() throws Exception {
        deploy(form(), new PlatformGrantsRecord(), Set.of("OZONE"));

        assertTrue(ambari.writes.contains("ozone-httpfs-site"));
        assertEquals(List.of("RANGER"), ambari.restarts);
        ambari.staleComponents("OZONE");
        assertTrue("Ambari still shows it as needing a restart", ambari.stale.containsKey("OZONE"));
        assertTrue(log.stream().anyMatch(l -> l.startsWith("Ozone: settings written, not restarted")));
    }

    @Test
    public void ambarisOwnTrustedProxyNeedsNoRestart() throws Exception {
        ambari.configs.clear();
        PlatformGrants.Plan plan = plan(form("spaces.enabled", false), null);
        plan.settings.clear();

        PlatformGrantsRunner.Result result = PlatformGrantsRunner.applySettings(plan, null, ambari, Set.of(), "t", true,
                PlatformGrantsRunner.Journal.of(new PlatformGrantsRecord()), log::add);

        assertEquals("true", ambari.tproxy.get("ambari.tproxy.authentication.enabled"));
        assertEquals("*", ambari.tproxy.get("ambari.tproxy.proxyuser.aigov-analytics.users"));
        assertEquals(List.of(), ambari.restarts);
        assertEquals(4, result.ambari().size());
    }

    @Test
    public void thePreviewListsEachServiceWithItsChangesBeforeAndAfter() throws Exception {
        PlatformGrantsRunner.Preview preview = PlatformGrantsRunner.preview(plan(form(), null), null, ambari);

        assertEquals(List.of("Ranger", "Ozone"), preview.services().stream().map(PlatformGrantsRunner.ServiceChanges::label).toList());
        PlatformGrantsRunner.Change rule = preview.services().get(0).changes().stream()
                .filter(c -> c.property().endsWith("assignment.rules")).findFirst().orElseThrow();
        assertEquals("ROLE_SYS_ADMIN:u:admin", rule.before());
        assertEquals("ROLE_SYS_ADMIN:u:admin&ROLE_ADMIN_AUDITOR:g:admins", rule.after());
        assertEquals(4, preview.ambari().size());
        assertTrue("a preview writes nothing", ambari.writes.isEmpty() && ambari.tproxyWrites == 0);
        assertEquals("(hidden)", new PlatformGrantsRunner.Change("t", "some.password", "a", "b").toMap().get("after"));
    }

    @Test
    public void anUpgradeTakesBackWhatIsNoLongerWanted() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(form(), record, Set.of());
        ambari.restarts.clear();

        deploy(form("spaces.enabled", false, "ui_auditor_group", "analysts"), record, Set.of());

        assertFalse(ambari.configs.get("ozone-httpfs-site").containsKey("httpfs.proxyuser.aigov-analytics.hosts"));
        assertEquals("14000", ambari.configs.get("ozone-httpfs-site").get("httpfs.http.port"));
        assertEquals("ROLE_SYS_ADMIN:u:admin&ROLE_ADMIN_AUDITOR:g:analysts",
                ambari.configs.get("ranger-ugsync-site").get("ranger.usersync.group.based.role.assignment.rules"));
        assertTrue("the policies of the volume are gone", ranger.policies.get("c1_ozone").isEmpty());
        assertEquals(List.of("OZONE", "RANGER"), new ArrayList<>(new TreeSet<>(ambari.restarts)));
        assertTrue(record.policies().isEmpty());
        assertTrue(record.settings().getOrDefault("ozone-httpfs-site", Map.of()).isEmpty());
    }

    @Test
    public void anUninstallTakesEverythingBackButTheSharedSwitches() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(form(), record, Set.of());

        uninstall(record, false);

        assertEquals("the volume's policies keep the data reachable unless asked", 7, ranger.policies.get("c1_ozone").size());
        Map<String, String> admin = ambari.configs.get("ranger-admin-site");
        assertEquals("true", admin.get("ranger.authentication.allow.trustedproxy"));
        assertFalse(admin.containsKey("ranger.proxyuser.aigov-analytics.hosts"));
        assertEquals("knox1", admin.get("ranger.proxyuser.knox.hosts"));
        assertEquals("ROLE_SYS_ADMIN:u:admin",
                ambari.configs.get("ranger-ugsync-site").get("ranger.usersync.group.based.role.assignment.rules"));
        assertEquals("true", ambari.tproxy.get("ambari.tproxy.authentication.enabled"));
        assertFalse(ambari.tproxy.containsKey("ambari.tproxy.proxyuser.aigov-analytics.groups"));

        uninstall(record, true);
        assertTrue(ranger.policies.get("c1_ozone").isEmpty());
    }

    @Test
    public void aPolicyWithoutTheReleasesMarkerIsNeverChanged() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(form(), record, Set.of());
        JsonObject handMade = ranger.policies.get("c1_ozone").values().iterator().next();
        handMade.addProperty("description", "changed by hand, no marker");

        try {
            uninstall(record, true);
            throw new AssertionError("refused");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("was not written for"));
        }
        assertTrue(ranger.policies.get("c1_ozone").containsValue(handMade));
    }

    @Test
    public void aMissingConfigTypeStopsTheRunBeforeAnyWrite() throws Exception {
        ambari.configs.remove("ozone-httpfs-site");
        try {
            PlatformGrantsRunner.applySettings(plan(form(), null), null, ambari, Set.of(), "t", true,
                    PlatformGrantsRunner.Journal.of(new PlatformGrantsRecord()), log::add);
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("ozone-httpfs-site"));
            assertTrue(ambari.writes.isEmpty());
            return;
        }
        throw new AssertionError("a missing config type must stop the run");
    }

    @Test
    public void theRecordSurvivesTheLedgerColumnWithoutAddresses() throws Exception {
        PlatformGrantsRecord record = new PlatformGrantsRecord();
        deploy(form(), record, Set.of());
        org.apache.ambari.view.k8s.store.ProvisioningLedger ledger = new org.apache.ambari.view.k8s.store.ProvisioningLedger();
        ledger.setPlatformGrants(record);
        String json = ledger.toJson();

        PlatformGrantsRecord back = org.apache.ambari.view.k8s.store.ProvisioningLedger.parse(json).platformGrants();

        assertTrue(json, json.length() < 1500);
        assertFalse("the derived addresses are not kept", json.contains("10.0.0.11"));
        assertEquals(record.policies(), back.policies());
        assertEquals(record.settings(), back.settings());
        assertEquals(record.entries(), back.entries());
        assertEquals(record.tproxy(), back.tproxy());
        assertEquals(record.groups(), back.groups());
    }

    @Test
    public void aPlanTooLargeForTheLedgerIsSeenBeforeAnything() throws Exception {
        StringBuilder many = new StringBuilder("admins");
        for (int i = 0; i < 300; i++) many.append(",group-number-").append(i);
        PlatformGrants.Plan plan = plan(form("ui_people_groups", many.toString()), null);
        org.apache.ambari.view.k8s.store.ProvisioningLedger ledger = new org.apache.ambari.view.k8s.store.ProvisioningLedger();
        ledger.setPlatformGrants(new PlatformGrantsRecord().withFootprintOf(plan, null));

        assertTrue(ledger.toJson().length() > org.apache.ambari.view.k8s.store.InstanceSettings.MAX_VALUE_LENGTH);
        assertTrue("a footprint writes nothing", ambari.writes.isEmpty());
    }
}
