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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import org.apache.ambari.view.k8s.service.grants.PlatformGrantsRecord.Op;

import com.google.gson.JsonObject;

/**
 * Applies a {@link PlatformGrants.Plan}, and the removal of what an earlier deploy recorded and is no longer wanted,
 * idempotently: a property is written only when its value differs (merged into the other properties of its type, an
 * entry added to a list property keeping the others), from a read made right before the write, and only if that
 * version of the type is still the current one (one retry); a cluster service is restarted only when one of its
 * settings changed in this run and the operator left it ticked, and then its components waiting for a restart; a
 * Ranger policy is created when missing, updated when different and left alone when equal. What KDPS adds is recorded
 * before it is written ({@link Journal}); what was already there is neither recorded nor ever removed. The same plan
 * applied twice writes and restarts nothing the second time.
 */
public final class PlatformGrantsRunner {

    /** Property names whose values are never shown, in a difference or a log. */
    private static final Pattern SECRET_NAME = Pattern.compile("(?i).*(password|secret|token|credential|keytab).*");

    /** A config type's current version: its tag, and its properties. */
    public record Config(String tag, Map<String, String> properties) {}

    /** The cluster this Ambari manages, as the runner needs it. Every call may throw. */
    public interface Ambari {
        /** The current version of a config type; null when the cluster has no such type. */
        Config config(String type) throws Exception;

        /**
         * Writes changed properties of a config type into a new version, keeping the others ("" removes a key), only
         * if its current version is still {@code baseTag}.
         *
         * @return false, writing nothing, when the type changed since that version was read
         */
        boolean writeConfig(String type, String baseTag, Map<String, String> changes) throws Exception;

        /** Ambari's trusted-proxy properties; null when the category does not exist. */
        Map<String, String> tproxy() throws Exception;

        /** Adds or changes trusted-proxy properties, keeping the others. */
        void putTproxy(Map<String, String> changed, boolean exists) throws Exception;

        /** Makes the trusted-proxy category exactly {@code properties} (to remove some): from a read made just before. */
        void replaceTproxy(Map<String, String> properties) throws Exception;

        /** The cluster service a config type belongs to (e.g. RANGER), or null when no installed service has it. */
        String serviceOf(String type) throws Exception;

        /** The name Ambari shows for a service (e.g. Ranger). */
        String label(String service);

        /** The hosts of each component of a service that Ambari marks as waiting for a restart (stale settings). */
        Map<String, Set<String>> staleComponents(String service) throws Exception;

        /** The hosts where each component of a service runs (started). */
        Map<String, Set<String>> startedComponents(String service) throws Exception;

        /** Restarts these components of a service on these hosts, in one Ambari request. */
        int restart(String service, Map<String, Set<String>> hostsByComponent, String context) throws Exception;

        /** Waits before reading Ambari again: it marks components as waiting for a restart a little after a write. */
        void pause(long millis) throws InterruptedException;

        /** Waits for an Ambari request, reporting its progress; fails when it does not complete. */
        void await(int requestId, String what, Consumer<String> log) throws Exception;
    }

    /** A Ranger KDPS writes policies on (through the Ambari server, or with the context's administrator). */
    public interface Ranger {
        /**
         * Keeps the policies by name, all carrying {@code ownerMarker}; a stored one without it is never changed.
         *
         * @return created, updated, unchanged and deleted policy names
         */
        Map<String, List<String>> apply(String service, String type, String ownerMarker, List<JsonObject> policies,
                                        List<String> remove) throws Exception;

        /**
         * Adds {@code account} to the users of the shared KDPS storage policies {@code add} (creating those missing),
         * and takes it out of those named in {@code remove}, deleting a policy no user is left in. Never touches a
         * policy without the KDPS storage marker, nor the other users of one (see {@link StoragePolicies}).
         *
         * @return added, unchanged, removed and deleted policy names
         */
        Map<String, List<String>> storageUsers(String service, String type, String account, List<JsonObject> add,
                                               List<String> remove) throws Exception;
    }

    /** Where what KDPS adds is recorded, before it is written, and settled after. */
    public interface Journal {
        void intend(List<Op> ops);

        void done(List<Op> ops);

        void intendPolicies(PlatformGrantsRecord.Policies policies);

        /** Settles a set once applied: only the names it still holds stay recorded (none: the set is forgotten). */
        void settlePolicies(PlatformGrantsRecord.Policies policies);

        /** A journal kept in a record held in memory (tests, previews). */
        static Journal of(PlatformGrantsRecord record) {
            return new Journal() {
                @Override public void intend(List<Op> ops) { ops.forEach(record::intend); }
                @Override public void done(List<Op> ops) { ops.forEach(record::done); }
                @Override public void intendPolicies(PlatformGrantsRecord.Policies p) { record.intendPolicies(p); }
                @Override public void settlePolicies(PlatformGrantsRecord.Policies p) { record.settlePolicies(p); }
            };
        }
    }

    /** One setting that changes: its type, name, value before and after ({@code null} for absent). */
    public record Change(String type, String property, String before, String after) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("configType", type);
            m.put("property", property);
            boolean secret = SECRET_NAME.matcher(property).matches();
            m.put("before", secret && before != null ? "(hidden)" : before);
            m.put("after", secret && after != null ? "(hidden)" : after);
            return m;
        }
    }

    /** The changes of one cluster service, which would leave it with outdated configuration. */
    public record ServiceChanges(String service, String label, List<Change> changes) {
        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("service", service);
            m.put("label", label);
            List<Map<String, Object>> list = new ArrayList<>();
            changes.forEach(c -> list.add(c.toMap()));
            m.put("changes", list);
            return m;
        }
    }

    /** How often, and how long apart, Ambari's restart flags are read again after a write before restarting. */
    static final int STALE_READS = 8;
    static final long STALE_READ_PAUSE_MS = 2000;

    /** What would change: settings by service (each needs a restart), Ambari's own settings (no restart). */
    public record Preview(List<ServiceChanges> services, List<Change> ambari, List<String> notices) {
        public Preview(List<ServiceChanges> services, List<Change> ambari) {
            this(services, ambari, List.of());
        }

        public Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("settingNotices", notices);
            List<Map<String, Object>> s = new ArrayList<>();
            services.forEach(x -> s.add(x.toMap()));
            m.put("services", s);
            List<Map<String, Object>> a = new ArrayList<>();
            ambari.forEach(c -> a.add(c.toMap()));
            m.put("ambariChanges", a);
            return m;
        }
    }

    /** What a run did. */
    public record Result(List<ServiceChanges> written, List<String> restarted, List<String> leftOutdated,
                         List<Integer> requests, List<Change> ambari) {
    }

    private PlatformGrantsRunner() {
    }

    // ---------------------------------------------------------------------------------------- settings

    /**
     * What applying {@code plan} would change in the cluster's settings and Ambari's, removing what {@code recorded}
     * holds and {@code plan} no longer wants. Reads only.
     */
    public static Preview preview(PlatformGrants.Plan plan, PlatformGrantsRecord recorded, Ambari ambari)
            throws Exception {
        Map<String, List<Change>> byType = new LinkedHashMap<>();
        List<String> notices = new ArrayList<>();
        for (String type : types(plan, recorded)) {
            Config c = ambari.config(type);
            if (c == null) {
                if (!plan.settings.getOrDefault(type, Map.of()).isEmpty()) throw missingType(type);
                continue;
            }
            notices.addAll(switchProblems(type, c.properties(), plan.settings.getOrDefault(type, Map.of())));
            List<Op> ops = ops(type, c.properties(), plan.settings.getOrDefault(type, Map.of()), recorded,
                    plan.otherSwitches, plan.unreadSettings);
            for (Op op : ops) {
                String note = switchNote(op, plan.otherSwitches, plan.finalRun, plan.unreadSettings);
                if (note != null) notices.add(note);
            }
            List<Change> changes = changes(type, c.properties(), ops);
            if (!changes.isEmpty()) byType.put(type, changes);
        }
        Map<String, String> now = ambari.tproxy();
        List<Change> tproxy = changes(PlatformGrants.TPROXY_CATEGORY, now == null ? Map.of() : now,
                ops(PlatformGrants.TPROXY_CATEGORY, now == null ? Map.of() : now, plan.tproxy, recorded));
        List<ServiceChanges> outdated = new ArrayList<>();
        for (ServiceChanges s : byService(byType, ambari)) {
            if (!restartTargets(s, ambari, false).isEmpty()) outdated.add(s);
        }
        return new Preview(outdated, tproxy, notices);
    }

    /** Why shared switches of a type are left as they are (see {@link PlatformGrants#switchProblem}). */
    static List<String> switchProblems(String type, Map<String, String> current, Map<String, PlatformGrants.Want> wants) {
        List<String> out = new ArrayList<>();
        wants.forEach((key, w) -> {
            String problem = w.shared() ? PlatformGrants.switchProblem(type, key, current) : null;
            if (problem != null && !out.contains(problem)) out.add(problem);
        });
        return out;
    }

    /**
     * What a change of a service's settings restarts: its running components that read a changed type
     * ({@link PlatformGrants#READERS}), and every component Ambari marks as waiting for a restart. Ambari sets that
     * mark a little after a write, and for some components not at all (Ranger Admin and {@code ranger-admin-site}):
     * after a write ({@code afterWrite}) the marks are read again for a short while, until they cover the readers.
     */
    static Map<String, Set<String>> restartTargets(ServiceChanges s, Ambari ambari, boolean afterWrite)
            throws Exception {
        Set<String> readers = new java.util.TreeSet<>();
        for (Change c : s.changes()) readers.addAll(PlatformGrants.READERS.getOrDefault(c.type(), Set.of()));
        Map<String, Set<String>> targets = new TreeMap<>();
        Map<String, Set<String>> started = ambari.startedComponents(s.service());
        for (String component : readers) {
            Set<String> hosts = started.getOrDefault(component, Set.of());
            if (!hosts.isEmpty()) targets.put(component, new java.util.TreeSet<>(hosts));
        }
        Map<String, Set<String>> stale = ambari.staleComponents(s.service());
        for (int read = 1; afterWrite && read < STALE_READS && !covers(stale, targets); read++) {
            ambari.pause(STALE_READ_PAUSE_MS);
            stale = ambari.staleComponents(s.service());
        }
        stale.forEach((component, hosts) -> targets.computeIfAbsent(component, c -> new java.util.TreeSet<>())
                .addAll(hosts));
        targets.values().removeIf(Set::isEmpty);
        return targets;
    }

    /** Whether Ambari already marks every target (or, with no target, something) as waiting for a restart. */
    private static boolean covers(Map<String, Set<String>> stale, Map<String, Set<String>> targets) {
        if (targets.isEmpty()) return !stale.isEmpty();
        return targets.entrySet().stream().allMatch(t -> stale.getOrDefault(t.getKey(), Set.of())
                .containsAll(t.getValue()));
    }

    /**
     * Writes the settings that differ, recording each before it is written, then restarts the components waiting for
     * a restart of every changed service not in {@code noRestart}, waiting for each restart unless {@code await} is
     * false (an uninstall leaves the restarts to Ambari's background operations).
     */
    public static Result applySettings(PlatformGrants.Plan plan, PlatformGrantsRecord recorded, Ambari ambari,
                                       Set<String> noRestart, String context, boolean await, Journal journal,
                                       Consumer<String> log) throws Exception {
        // Every type is read first: a type the cluster lacks stops the run before anything is written.
        for (String type : plan.settings.keySet()) {
            if (!plan.settings.get(type).isEmpty() && ambari.config(type) == null) throw missingType(type);
        }
        Map<String, List<Change>> written = new LinkedHashMap<>();
        for (String type : types(plan, recorded)) {
            List<Change> changes = writeType(type, plan.settings.getOrDefault(type, Map.of()), recorded, ambari,
                    journal, log, plan.otherSwitches, plan.finalRun, plan.unreadSettings);
            if (!changes.isEmpty()) written.put(type, changes);
        }
        List<Change> tproxy = writeTproxy(plan, recorded, ambari, journal, log);
        List<ServiceChanges> services = byService(written, ambari);
        List<String> restarted = new ArrayList<>();
        List<String> outdated = new ArrayList<>();
        List<Integer> requests = new ArrayList<>();
        for (ServiceChanges s : services) {
            if (noRestart.contains(s.service())) {
                outdated.add(s.service());
                log.accept(s.label() + ": settings written, not restarted as asked; Ambari shows it as needing a"
                        + " restart until you restart it.");
                continue;
            }
            Map<String, Set<String>> targets = restartTargets(s, ambari, true);
            if (targets.isEmpty()) {
                log.accept(s.label() + ": no running component reads these settings or waits for a restart; they"
                        + " apply at its next start.");
                continue;
            }
            int request = ambari.restart(s.service(), targets, context);
            requests.add(request);
            List<String> what = new ArrayList<>();
            targets.forEach((component, hosts) -> what.add(component + " on " + String.join(", ", hosts)));
            log.accept(s.label() + ": restarting " + String.join("; ", what) + " (the components that read these"
                    + " settings, and those Ambari marks as waiting for a restart, also for changes made earlier)"
                    + " (Ambari request " + request + ").");
            if (await) ambari.await(request, "the restart of " + s.label(), log);
            restarted.add(s.service());
        }
        return new Result(services, restarted, outdated, requests, tproxy);
    }

    /** Writes one config type: read, record, write if unchanged since the read; once more on a change. */
    private static List<Change> writeType(String type, Map<String, PlatformGrants.Want> wants,
                                          PlatformGrantsRecord recorded, Ambari ambari, Journal journal,
                                          Consumer<String> log, Map<String, String> othersFound, boolean finalRun,
                                          Map<String, String> unread)
            throws Exception {
        for (int attempt = 0; attempt < 2; attempt++) {
            Config c = ambari.config(type);
            if (c == null) return List.of(); // a leftover of a service removed since: nothing to take back
            if (attempt == 0) switchProblems(type, c.properties(), wants).forEach(p -> log.accept("  " + p));
            List<Op> ops = ops(type, c.properties(), wants, recorded, othersFound, unread);
            if (attempt == 0) {
                for (Op op : ops) {
                    String note = switchNote(op, othersFound, finalRun, unread);
                    if (note != null) log.accept(note);
                }
            }
            List<Change> changes = changes(type, c.properties(), ops);
            journal.intend(ops);
            if (changes.isEmpty()) {
                journal.done(ops);
                return List.of();
            }
            Map<String, String> write = new LinkedHashMap<>();
            for (Change ch : changes) write.put(ch.property(), ch.after() == null ? "" : ch.after());
            if (ambari.writeConfig(type, c.tag(), write)) {
                journal.done(ops);
                for (Change ch : changes) log.accept("  " + describe(ch));
                return changes;
            }
            // Nothing was written: what this attempt recorded and was not KDPS's before is withdrawn, so that a value
            // someone else sets meanwhile is never taken for KDPS's (and removed at uninstall).
            journal.done(withdrawn(type, ops, recorded));
            log.accept("  " + type + " changed while KDPS was about to write it: read again.");
        }
        throw new IllegalStateException("The " + type + " settings kept changing while KDPS was writing them: nothing"
                + " was written there. Deploy again once they are stable.");
    }

    /** Starts the line of a switch this release no longer needs that KDPS leaves as it is, on purpose. */
    public static final String SWITCH_KEPT = "Left as it is: ";
    /** Starts the line of a switch this release no longer needs that KDPS could not put back yet. */
    public static final String SWITCH_HELD = "Not put back yet: ";

    /**
     * The line saying why a restored switch this release no longer needs is not put back, {@code null} for another
     * operation: never left off without a word.
     */
    static String switchNote(Op op, Map<String, String> othersFound) {
        return switchNote(op, othersFound, false);
    }

    /**
     * {@link #switchNote(Op, Map)}; {@code finalRun} for the uninstall of the release, after which no deploy of it puts
     * a held switch back.
     */
    static String switchNote(Op op, Map<String, String> othersFound, boolean finalRun) {
        return switchNote(op, othersFound, finalRun, Map.of());
    }

    /**
     * {@link #switchNote(Op, Map, boolean)}; {@code unread}: the settings of actions that could not be judged on this
     * deploy, to what could not be read ({@link PlatformGrants.Plan#unreadSettings}), held for that reason.
     */
    static String switchNote(Op op, Map<String, String> othersFound, boolean finalRun, Map<String, String> unread) {
        String what = op.type() + "/" + op.key();
        String now = op.value() == null || op.value().isEmpty() ? "no value" : "'" + op.value() + "'";
        String found = op.found() == null || op.found().isEmpty() ? "no value" : "'" + op.found() + "'";
        if (op.kind() == Op.Kind.HOLD && unread != null && unread.containsKey(what)) {
            return SWITCH_HELD + what + ": " + unread.get(what) + ", so KDPS cannot tell whether this release still"
                    + " needs it. It stays at " + now + "; KDPS decides again at the next deploy of this release.";
        }
        if (op.kind() == Op.Kind.HOLD) {
            return SWITCH_HELD + what + ": the other releases could not be read, so KDPS cannot tell whether one still"
                    + " needs it. It stays at " + now + (finalRun
                    ? "; with this release uninstalled, KDPS will not put back " + found + ": put it back by hand once"
                    + " no release needs it."
                    : "; KDPS puts back " + found + " at the next deploy or uninstall of this release once none does.");
        }
        if (op.kind() != Op.Kind.DROP) return null;
        if (othersFound != null && othersFound.containsKey(what)) {
            return SWITCH_KEPT + what + ": another release still needs it; the last one that does puts back " + found
                    + ".";
        }
        return SWITCH_KEPT + what + ": it was changed since KDPS set it (now " + now + "), so KDPS no longer puts back "
                + found + ".";
    }

    /** The operations that forget what {@code ops} recorded and {@code recorded} did not hold before. */
    static List<Op> withdrawn(String type, List<Op> ops, PlatformGrantsRecord recorded) {
        List<Op> out = new ArrayList<>();
        for (Op op : ops) {
            if (op.kind() == Op.Kind.SWITCH && (recorded == null
                    || !recorded.restore().getOrDefault(type, Map.of()).containsKey(op.key()))) {
                out.add(new Op(type, op.key(), Op.Kind.DROP, op.value(), null, true));
                continue;
            }
            if (op.shared()) continue;
            if (op.kind() == Op.Kind.SET && (recorded == null || !recorded.has(type, op.key()))) {
                out.add(new Op(type, op.key(), Op.Kind.FORGET, op.value(), null));
            } else if (op.kind() == Op.Kind.ENTRY
                    && (recorded == null || !recorded.added(type, op.key(), op.separator(), op.value()))) {
                out.add(new Op(type, op.key(), Op.Kind.FORGET, op.value(), op.separator()));
            }
        }
        return out;
    }

    private static List<Change> writeTproxy(PlatformGrants.Plan plan, PlatformGrantsRecord recorded, Ambari ambari,
                                            Journal journal, Consumer<String> log) throws Exception {
        String type = PlatformGrants.TPROXY_CATEGORY;
        Map<String, String> now = ambari.tproxy();
        Map<String, String> current = now == null ? Map.of() : now;
        List<Op> ops = ops(type, current, plan.tproxy, recorded);
        List<Change> changes = changes(type, current, ops);
        journal.intend(ops);
        if (changes.isEmpty()) {
            journal.done(ops);
            return List.of();
        }
        Map<String, String> sets = new TreeMap<>();
        Set<String> removes = new LinkedHashSet<>();
        for (Change ch : changes) {
            if (ch.after() == null) removes.add(ch.property()); else sets.put(ch.property(), ch.after());
        }
        if (removes.isEmpty()) {
            ambari.putTproxy(sets, now != null);
        } else {
            // Ambari removes a property only by replacing the category: from a read made right now, not the one above.
            Map<String, String> fresh = ambari.tproxy();
            Map<String, String> all = new TreeMap<>(fresh == null ? Map.of() : fresh);
            removes.forEach(all::remove);
            all.putAll(sets);
            ambari.replaceTproxy(all);
        }
        journal.done(ops);
        for (Change ch : changes) log.accept("  Ambari: " + describe(ch));
        log.accept("Ambari takes its trusted-proxy settings at once: no restart.");
        return changes;
    }

    private static Set<String> types(PlatformGrants.Plan plan, PlatformGrantsRecord recorded) {
        Set<String> types = new LinkedHashSet<>(plan.settings.keySet());
        if (recorded != null) {
            types.addAll(recorded.settings().keySet());
            types.addAll(recorded.entries().keySet());
            types.addAll(recorded.restore().keySet());
        }
        return types;
    }

    private static IllegalStateException missingType(String type) {
        return new IllegalStateException("The cluster has no " + type + " settings: is the service that owns them"
                + " installed?");
    }

    /**
     * What to do with one type: set what differs (recording it as KDPS's), keep recorded what KDPS wrote and still
     * holds, leave alone (unrecorded) what was already as wanted, and take back what KDPS recorded and no longer
     * wants, only while it still holds what KDPS wrote; a value changed since by someone else is forgotten, not
     * removed.
     */
    static List<Op> ops(String type, Map<String, String> current, Map<String, PlatformGrants.Want> wants,
                        PlatformGrantsRecord recorded) {
        return ops(type, current, wants, recorded, Map.of());
    }

    /**
     * {@link #ops(String, Map, Map, PlatformGrantsRecord)}, with the restored switches ({@link
     * PlatformGrants#RESTORED_SWITCHES}): turned when wanted and recorded with the value found; held with another
     * release that turned it (its found value adopted, so that the last release that needs it puts it back); put back
     * once no recorded release wants it, while it still holds what KDPS wrote. {@code othersFound} is what the other
     * releases record ({@code <type>/<key>} to value found); null when unknown, and then nothing is put back.
     */
    static List<Op> ops(String type, Map<String, String> current, Map<String, PlatformGrants.Want> wants,
                        PlatformGrantsRecord recorded, Map<String, String> othersFound) {
        return ops(type, current, wants, recorded, othersFound, Map.of());
    }

    /**
     * {@link #ops(String, Map, Map, PlatformGrantsRecord, Map)}; what an earlier deploy recorded among {@code unread}
     * ({@code <type>/<key>}, see {@link PlatformGrants.Plan#unreadSettings}) is left as it is and kept recorded: a
     * restored switch is held, a setting or an entry is neither removed nor forgotten.
     */
    static List<Op> ops(String type, Map<String, String> current, Map<String, PlatformGrants.Want> wants,
                        PlatformGrantsRecord recorded, Map<String, String> othersFound, Map<String, String> unread) {
        Map<String, String> held = unread == null ? Map.of() : unread;
        List<Op> ops = new ArrayList<>();
        Map<String, String> working = new LinkedHashMap<>(current);
        Map<String, String> mine = recorded == null ? Map.of() : recorded.restore().getOrDefault(type, Map.of());
        for (Map.Entry<String, PlatformGrants.Want> e : wants.entrySet()) {
            String key = e.getKey();
            PlatformGrants.Want w = e.getValue();
            String now = working.get(key);
            if (w.shared() && PlatformGrants.switchProblem(type, key, working) != null) continue;
            if (w.shared() && PlatformGrants.restored(type, key)) {
                if (!Objects.equals(blankToNull(now), w.value())) {
                    String found = mine.containsKey(key) ? mine.get(key) : now == null ? "" : now;
                    ops.add(new Op(type, key, Op.Kind.SWITCH, w.value(), null, true, found));
                    working.put(key, w.value());
                } else if (!mine.containsKey(key) && othersFound != null && othersFound.containsKey(type + "/" + key)) {
                    ops.add(new Op(type, key, Op.Kind.ADOPT, w.value(), null, true, othersFound.get(type + "/" + key)));
                }
                // Already as wanted and turned by nobody KDPS records: set by hand, never KDPS's to put back.
                continue;
            }
            if (w.isEntry()) {
                if (!split(now, w.separator()).contains(w.value())) {
                    ops.add(new Op(type, key, Op.Kind.ENTRY, w.value(), w.separator()));
                    working.put(key, withEntry(now, w.separator(), w.value()));
                }
            } else if (!Objects.equals(blankToNull(now), w.value())) {
                ops.add(new Op(type, key, Op.Kind.SET, w.value(), null, w.shared()));
                working.put(key, w.value());
            } else if (!w.shared() && recorded != null && recorded.has(type, key)) {
                ops.add(new Op(type, key, Op.Kind.KEEP, w.value(), null));
            }
        }
        if (recorded == null) return ops;
        Map<String, String> wroteKeys = PlatformGrants.TPROXY_CATEGORY.equals(type) ? recorded.tproxy()
                : recorded.settings().getOrDefault(type, Map.of());
        for (String key : wroteKeys.keySet()) {
            if (wants.containsKey(key) && !wants.get(key).isEntry()) continue;
            if (held.containsKey(type + "/" + key)) continue;
            String now = current.get(key);
            if (now != null && recorded.wrote(type, key, now)) {
                ops.add(new Op(type, key, Op.Kind.UNSET, now, null));
                working.remove(key);
            } else {
                ops.add(new Op(type, key, Op.Kind.FORGET, now, null));
            }
        }
        for (Map.Entry<String, String> e : mine.entrySet()) {
            String key = e.getKey();
            if (wants.containsKey(key)) continue; // still needed by this release
            String now = working.get(key);
            String wrote = PlatformGrants.SHARED_SWITCHES.get(type + "/" + key);
            if (othersFound == null || held.containsKey(type + "/" + key)) {
                // Whether another release (or, unread, this one) still needs it cannot be told now: kept recorded,
                // tried again next time.
                ops.add(new Op(type, key, Op.Kind.HOLD, now, null, true, e.getValue()));
            } else if (othersFound.containsKey(type + "/" + key) || !Objects.equals(blankToNull(now), wrote)) {
                // Another release still needs it, or it was changed since.
                ops.add(new Op(type, key, Op.Kind.DROP, now, null, true, e.getValue()));
            } else {
                ops.add(new Op(type, key, Op.Kind.RESTORE, e.getValue(), null, true, e.getValue()));
                if (e.getValue().isEmpty()) working.remove(key); else working.put(key, e.getValue());
            }
        }
        for (Map.Entry<String, Set<String>> e : recorded.entries().getOrDefault(type, Map.of()).entrySet()) {
            for (String sepEntry : e.getValue()) {
                String sep = sepEntry.substring(0, sepEntry.indexOf('\t'));
                String entry = sepEntry.substring(sepEntry.indexOf('\t') + 1);
                PlatformGrants.Want w = wants.get(e.getKey());
                if (w != null && w.isEntry() && w.value().equals(entry)) continue;
                if (held.containsKey(type + "/" + e.getKey())) continue;
                String now = working.get(e.getKey());
                if (split(now, sep).contains(entry)) {
                    ops.add(new Op(type, e.getKey(), Op.Kind.UNENTRY, entry, sep));
                    working.put(e.getKey(), withoutEntry(now, sep, entry));
                } else {
                    ops.add(new Op(type, e.getKey(), Op.Kind.FORGET, entry, sep));
                }
            }
        }
        return ops;
    }

    /** The changes the writing operations make to {@code current}, one per property, before and after. */
    static List<Change> changes(String type, Map<String, String> current, List<Op> ops) {
        Map<String, String> after = new LinkedHashMap<>();
        for (Op op : ops) {
            String now = after.containsKey(op.key()) ? after.get(op.key()) : current.get(op.key());
            switch (op.kind()) {
                case SET, SWITCH -> after.put(op.key(), op.value());
                case RESTORE -> after.put(op.key(), op.value() == null || op.value().isEmpty() ? null : op.value());
                case ENTRY -> after.put(op.key(), withEntry(now, op.separator(), op.value()));
                case UNSET -> after.put(op.key(), null);
                case UNENTRY -> after.put(op.key(), withoutEntry(now, op.separator(), op.value()));
                default -> { }
            }
        }
        List<Change> out = new ArrayList<>();
        for (Map.Entry<String, String> e : after.entrySet()) {
            String before = blankToNull(current.get(e.getKey()));
            String value = blankToNull(e.getValue());
            if (!Objects.equals(before, value)) out.add(new Change(type, e.getKey(), before, value));
        }
        return out;
    }

    private static String blankToNull(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    /** {@code list} with {@code entry} added at its end, unless it already holds it. */
    static String withEntry(String list, String sep, String entry) {
        List<String> entries = split(list, sep);
        if (!entries.contains(entry)) entries.add(entry);
        return String.join(sep, entries);
    }

    /** {@code list} without {@code entry}; the others stay in their order. */
    static String withoutEntry(String list, String sep, String entry) {
        List<String> entries = split(list, sep);
        entries.remove(entry);
        return String.join(sep, entries);
    }

    private static List<String> split(String list, String sep) {
        List<String> out = new ArrayList<>();
        if (list == null || list.isBlank()) return out;
        for (String s : list.split(Pattern.quote(sep))) if (!s.isBlank()) out.add(s.trim());
        return out;
    }

    private static List<ServiceChanges> byService(Map<String, List<Change>> byType, Ambari ambari) throws Exception {
        Map<String, List<Change>> byService = new LinkedHashMap<>();
        for (Map.Entry<String, List<Change>> e : byType.entrySet()) {
            String service = ambari.serviceOf(e.getKey());
            if (service == null) {
                throw new IllegalStateException("No installed service of the cluster uses the " + e.getKey()
                        + " settings.");
            }
            byService.computeIfAbsent(service, s -> new ArrayList<>()).addAll(e.getValue());
        }
        List<ServiceChanges> out = new ArrayList<>();
        byService.forEach((s, changes) -> out.add(new ServiceChanges(s, ambari.label(s), changes)));
        return out;
    }

    private static String describe(Change c) {
        Object after = c.toMap().get("after");
        return c.type() + "/" + c.property() + " " + (after == null ? "removed" : "= " + after);
    }

    // ---------------------------------------------------------------------------------------- policies

    /**
     * Makes every policy set of the plan what it asks, and deletes the policies {@code recorded} holds and the plan
     * no longer wants (all of them, those that protect data included, when the plan is a removal). A set of shared
     * storage policies is handled apart: the release adds its account to them, and takes back only that account from
     * those it no longer wants. Each set is recorded before Ranger is asked, and settled after.
     */
    public static Map<String, Map<String, List<String>>> applyPolicies(PlatformGrants.Plan plan,
                                                                       PlatformGrantsRecord recorded, String contextId,
                                                                       String ownerMarker, Ranger ranger,
                                                                       Journal journal, Consumer<String> log)
            throws Exception {
        Map<String, Map<String, List<String>>> out = new LinkedHashMap<>();
        // Every policy wanted in a service (and storage account), whichever action wants it: only the others are stale.
        Map<List<String>, List<PlatformGrants.PolicySet>> sets = new LinkedHashMap<>();
        for (PlatformGrants.PolicySet set : plan.policySets) {
            sets.computeIfAbsent(Arrays.asList(set.serviceName(), set.storageUser()), k -> new ArrayList<>()).add(set);
        }
        for (Map.Entry<List<String>, List<PlatformGrants.PolicySet>> e : sets.entrySet()) {
            String service = e.getKey().get(0);
            String account = e.getKey().get(1);
            List<JsonObject> policies = new ArrayList<>();
            List<String> names = new ArrayList<>();
            Set<String> volumes = new LinkedHashSet<>();
            boolean keepWithData = false;
            for (PlatformGrants.PolicySet set : e.getValue()) {
                for (JsonObject p : set.policies()) {
                    String n = p.get("name").getAsString();
                    if (!names.contains(n)) { names.add(n); policies.add(p); }
                }
                volumes.addAll(set.volumes());
                keepWithData |= set.keepWithData();
            }
            String type = e.getValue().get(0).serviceType();
            List<String> stale = new ArrayList<>();
            if (recorded != null) {
                for (PlatformGrantsRecord.Policies p : recorded.policies()) {
                    if (PlatformGrantsRecord.sameService(p, contextId, service, account)) {
                        for (String n : p.names()) if (!names.contains(n) && !stale.contains(n)) stale.add(n);
                    }
                }
            }
            PlatformGrantsRecord.Policies wanted = new PlatformGrantsRecord.Policies(contextId, service, type, names,
                    keepWithData, new ArrayList<>(volumes), account);
            journal.intendPolicies(wanted);
            Map<String, List<String>> r = account == null ? ranger.apply(service, type, ownerMarker, policies, stale)
                    : ranger.storageUsers(service, type, account, policies, stale);
            journal.settlePolicies(wanted);
            out.put(account == null ? service : service + " (shared, " + account + ")", r);
            log.accept(account == null ? "Ranger service " + service + ": " + summary(r)
                    : "Ranger service " + service + ", shared storage policies of " + account + ": " + summary(r));
        }
        if (recorded != null) {
            for (PlatformGrantsRecord.Policies p : recorded.policies()) {
                if (sets.containsKey(Arrays.asList(p.service(), p.storageUser()))
                        || !Objects.equals(p.contextId(), contextId)) continue;
                PlatformGrantsRecord.Policies none = new PlatformGrantsRecord.Policies(contextId, p.service(), p.type(),
                        List.of(), false, List.of(), p.storageUser());
                Map<String, List<String>> r;
                if (p.storageUser() == null) {
                    r = ranger.apply(p.service(), p.type(), ownerMarker, List.of(), p.names());
                    out.put(p.service(), r);
                    log.accept("Ranger service " + p.service() + ": " + summary(r));
                } else {
                    r = ranger.storageUsers(p.service(), p.type(), p.storageUser(), List.of(), p.names());
                    out.put(p.service() + " (shared, " + p.storageUser() + ")", r);
                    log.accept("Ranger service " + p.service() + ", shared storage policies of " + p.storageUser()
                            + ": " + summary(r));
                }
                journal.settlePolicies(none);
            }
        }
        return out;
    }

    static String summary(Map<String, List<String>> r) {
        List<String> parts = new ArrayList<>();
        for (String k : Arrays.asList("created", "updated", "added", "unchanged", "removed", "deleted")) {
            List<String> names = r.getOrDefault(k, List.of());
            if (!names.isEmpty()) parts.add(names.size() + " " + k + " " + names);
        }
        return parts.isEmpty() ? "nothing to do" : String.join(", ", parts);
    }
}
