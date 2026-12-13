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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * What KDPS added or changed on the platform for a release's {@code platformGrants}, kept in its ledger, and only
 * that: a property that already had the wanted value, or an entry already in its list, is not recorded and so never
 * taken back. Recorded: the groups chosen (an upgrade that leaves the fields blank keeps them); each property KDPS wrote,
 * with a short hash of the value it wrote (an uninstall removes it only while it still holds that value); each entry it
 * added to a list property; Ambari's trusted-proxy properties it wrote; the Ranger policies it keeps by name; the
 * restored switches it turned or holds with another release ({@link #restore}). The other shared switches are never
 * recorded. The derived addresses are not kept.
 *
 * <p>A change is recorded before it is written ({@link #intend}) and settled after ({@link #done}), so that a deploy
 * that fails half-way still has what it may have written taken back.
 */
public final class PlatformGrantsRecord {

    /**
     * The policies of one Ranger service: the release's own, or, with {@code storageUser}, shared KDPS storage policies
     * the release added that account to ("I added user X to policy P"): it takes back only that account.
     */
    public record Policies(String contextId, String service, String type, List<String> names, boolean keepWithData,
                           List<String> volumes, String storageUser) {
        public Policies {
            names = List.copyOf(names);
            volumes = volumes == null ? List.of() : List.copyOf(volumes);
        }

        public Policies(String contextId, String service, String type, List<String> names, boolean keepWithData,
                        List<String> volumes) {
            this(contextId, service, type, names, keepWithData, volumes, null);
        }
    }

    /** One change of a property of a config type (or of Ambari's trusted proxy, {@link PlatformGrants#TPROXY_CATEGORY}). */
    public record Op(String type, String key, Kind kind, String value, String separator, boolean shared, String found) {
        public Op(String type, String key, Kind kind, String value, String separator) {
            this(type, key, kind, value, separator, false, null);
        }

        public Op(String type, String key, Kind kind, String value, String separator, boolean shared) {
            this(type, key, kind, value, separator, shared, null);
        }

        public enum Kind {
            /** KDPS writes {@code value}. */ SET,
            /** KDPS adds the entry {@code value} to the list. */ ENTRY,
            /** KDPS removes the property it wrote. */ UNSET,
            /** KDPS removes the entry it added. */ UNENTRY,
            /** Already what KDPS wrote: kept recorded, nothing written. */ KEEP,
            /** No longer KDPS's (changed by someone else): forgotten, nothing written. */ FORGET,
            /** KDPS turns a restored switch to {@code value}, recording the value it {@code found} ("" for none). */ SWITCH,
            /** A restored switch another release turned: recorded with that release's {@code found}, nothing written. */
            ADOPT,
            /** No release needs the switch: KDPS puts back {@code found} (removes the property for "") and forgets it. */
            RESTORE,
            /** The switch is forgotten without writing: another release still needs it, or it was changed since. */
            DROP,
            /**
             * No longer needed by this release, but the other releases could not be read, so whether one still needs
             * it is unknown: nothing written, and kept recorded, so that it is put back at a later deploy or uninstall.
             */
            HOLD
        }

        public boolean writes() {
            return kind == Kind.SET || kind == Kind.ENTRY || kind == Kind.UNSET || kind == Kind.UNENTRY
                    || kind == Kind.SWITCH || kind == Kind.RESTORE;
        }
    }

    private final Map<String, List<String>> groups = new LinkedHashMap<>();
    /** Config type to property KDPS wrote to the short hash of the value it wrote. */
    private final Map<String, Map<String, String>> settings = new LinkedHashMap<>();
    /** Config type to property to separator-prefixed entries KDPS added ({@code "&\tROLE_ADMIN_AUDITOR:g:x"}). */
    private final Map<String, Map<String, Set<String>>> entries = new LinkedHashMap<>();
    /** Ambari trusted-proxy property KDPS wrote to the short hash of the value it wrote. */
    private final Map<String, String> tproxy = new LinkedHashMap<>();
    private final List<Policies> policies = new ArrayList<>();
    /**
     * The restored switches KDPS turned for the release, or holds with another release that turned them
     * ({@link PlatformGrants#RESTORED_SWITCHES}): config type to property to the value found before ("" for none),
     * put back once no recorded release needs the switch.
     */
    private final Map<String, Map<String, String>> restore = new LinkedHashMap<>();

    public Map<String, Map<String, String>> restore() { return restore; }

    public Map<String, List<String>> groups() { return groups; }
    public Map<String, Map<String, String>> settings() { return settings; }
    public Map<String, Map<String, Set<String>>> entries() { return entries; }
    public Map<String, String> tproxy() { return tproxy; }
    public List<Policies> policies() { return policies; }

    public boolean isEmpty() {
        return settings.isEmpty() && entries.isEmpty() && tproxy.isEmpty() && policies.isEmpty() && restore.isEmpty();
    }

    /** A short hash of a value KDPS wrote: enough to tell it still holds it, without keeping it. */
    public static String hash(String value) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(String.valueOf(value).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d).substring(0, 12);
        } catch (Exception e) {
            return Integer.toHexString(String.valueOf(value).hashCode());
        }
    }

    /** Whether {@code value} is what KDPS wrote for {@code key} of {@code type}. */
    public boolean wrote(String type, String key, String value) {
        Map<String, String> byKey = PlatformGrants.TPROXY_CATEGORY.equals(type) ? tproxy : settings.get(type);
        return byKey != null && value != null && byKey.containsKey(key) && byKey.get(key).equals(hash(value));
    }

    /** Whether KDPS recorded {@code key} of {@code type} as written by it. */
    public boolean has(String type, String key) {
        Map<String, String> byKey = PlatformGrants.TPROXY_CATEGORY.equals(type) ? tproxy : settings.get(type);
        return byKey != null && byKey.containsKey(key);
    }

    /** Whether KDPS recorded the entry as added by it. */
    public boolean added(String type, String key, String separator, String entry) {
        return entries.getOrDefault(type, Map.of()).getOrDefault(key, Set.of()).contains(separator + "\t" + entry);
    }

    /** Records a change before it is written: what may be written is taken back even if the write fails half-way. */
    public void intend(Op op) {
        if (op.kind() == Op.Kind.SWITCH || op.kind() == Op.Kind.ADOPT) {
            restore.computeIfAbsent(op.type(), t -> new LinkedHashMap<>()).put(op.key(),
                    op.found() == null ? "" : op.found());
            return;
        }
        if (op.shared()) return; // a shared switch is never KDPS's to take back
        switch (op.kind()) {
            case SET, KEEP -> {
                if (PlatformGrants.TPROXY_CATEGORY.equals(op.type())) {
                    tproxy.put(op.key(), hash(op.value()));
                } else {
                    settings.computeIfAbsent(op.type(), t -> new LinkedHashMap<>()).put(op.key(), hash(op.value()));
                }
            }
            case ENTRY -> entries.computeIfAbsent(op.type(), t -> new LinkedHashMap<>())
                    .computeIfAbsent(op.key(), k -> new LinkedHashSet<>()).add(op.separator() + "\t" + op.value());
            default -> { }
        }
    }

    /** Settles a change once written (or once decided, for one that writes nothing): what was removed is forgotten. */
    public void done(Op op) {
        if (op.kind() == Op.Kind.RESTORE || op.kind() == Op.Kind.DROP) {
            Map<String, String> byKey = restore.get(op.type());
            if (byKey != null) byKey.remove(op.key());
            restore.values().removeIf(Map::isEmpty);
            return;
        }
        switch (op.kind()) {
            case UNSET, FORGET -> {
                if (op.separator() != null) {
                    removeEntry(op);
                } else if (PlatformGrants.TPROXY_CATEGORY.equals(op.type())) {
                    tproxy.remove(op.key());
                } else if (settings.containsKey(op.type())) {
                    settings.get(op.type()).remove(op.key());
                }
            }
            case UNENTRY -> removeEntry(op);
            default -> { }
        }
        settings.values().removeIf(Map::isEmpty);
        entries.values().forEach(byKey -> byKey.values().removeIf(Set::isEmpty));
        entries.values().removeIf(Map::isEmpty);
    }

    private void removeEntry(Op op) {
        Map<String, Set<String>> byKey = entries.get(op.type());
        if (byKey != null && byKey.containsKey(op.key())) byKey.get(op.key()).remove(op.separator() + "\t" + op.value());
    }

    /** Records the policies of a service before they are written. */
    public void intendPolicies(Policies set) {
        Policies merged = set;
        for (Policies p : policies) {
            if (sameService(p, set.contextId(), set.service(), set.storageUser())) {
                Set<String> names = new LinkedHashSet<>(p.names());
                names.addAll(set.names());
                Set<String> volumes = new LinkedHashSet<>(p.volumes());
                volumes.addAll(set.volumes());
                merged = new Policies(set.contextId(), set.service(), set.type(), new ArrayList<>(names),
                        set.keepWithData() || p.keepWithData(), new ArrayList<>(volumes), set.storageUser());
            }
        }
        policies.removeIf(p -> sameService(p, set.contextId(), set.service(), set.storageUser()));
        policies.add(merged);
    }

    /** Settles the policies of a service once applied: only {@code kept} stay recorded (with {@code volumes}). */
    public void settlePolicies(String contextId, String service, String type, List<String> kept, boolean keepWithData,
                               List<String> volumes) {
        settlePolicies(new Policies(contextId, service, type, kept, keepWithData, volumes));
    }

    /** Settles a set of policies once applied: only its names stay recorded, none when it is empty. */
    public void settlePolicies(Policies set) {
        policies.removeIf(p -> sameService(p, set.contextId(), set.service(), set.storageUser()));
        if (!set.names().isEmpty()) policies.add(set);
    }

    /** Whether the policies of the recorded set are the release's own in that context and service. */
    static boolean sameService(Policies a, String contextId, String service) {
        return sameService(a, contextId, service, null);
    }

    /** Whether the recorded set is the one of that context, service and storage account (null: the release's own). */
    static boolean sameService(Policies a, String contextId, String service, String storageUser) {
        return Objects.equals(a.contextId(), contextId) && Objects.equals(a.service(), service)
                && Objects.equals(a.storageUser(), storageUser);
    }

    /**
     * The most a plan can add to this record, to check before anything is written that the release's ledger can still
     * hold it.
     */
    public PlatformGrantsRecord withFootprintOf(PlatformGrants.Plan plan, String contextId) {
        PlatformGrantsRecord r = copy();
        r.groups.putAll(plan.groups);
        plan.settings.forEach((type, props) -> props.forEach((key, want) -> {
            if (want.shared() && PlatformGrants.restored(type, key)) {
                r.intend(new Op(type, key, Op.Kind.SWITCH, want.value(), null, true, "true"));
                return;
            }
            if (want.shared()) return;
            r.intend(new Op(type, key, want.isEntry() ? Op.Kind.ENTRY : Op.Kind.SET, want.value(), want.separator()));
        }));
        plan.tproxy.forEach((key, want) -> {
            if (!want.shared()) r.intend(new Op(PlatformGrants.TPROXY_CATEGORY, key, Op.Kind.SET, want.value(), null));
        });
        for (PlatformGrants.PolicySet set : plan.policySets) {
            r.intendPolicies(new Policies(contextId, set.serviceName(), set.serviceType(), set.names(),
                    set.keepWithData(), set.volumes(), set.storageUser()));
        }
        return r;
    }

    /**
     * A copy without the shared storage policies that {@code others} also record for the same account (a release of
     * the same service in a namespace of the same name): the account they hold there is theirs too, so it stays. Only
     * the Ranger service and the account are compared, as the uninstall does: two releases may record different
     * context ids for the same Ranger. With
     * {@code others} unknown (null), none of the shared storage policies is taken. {@code kept} gets what stays.
     */
    public PlatformGrantsRecord withoutStorageGrantsHeldBy(java.util.Collection<PlatformGrantsRecord> others,
                                                           List<String> kept) {
        PlatformGrantsRecord r = copy();
        List<Policies> out = new ArrayList<>();
        for (Policies p : r.policies) {
            if (p.storageUser() == null) { out.add(p); continue; }
            List<String> names = new ArrayList<>(p.names());
            names.removeIf(n -> {
                boolean held = others == null || others.stream().filter(Objects::nonNull)
                        .flatMap(o -> o.policies.stream())
                        .anyMatch(o -> Objects.equals(o.service(), p.service())
                                && Objects.equals(o.storageUser(), p.storageUser()) && o.names().contains(n));
                if (held) kept.add(n);
                return held;
            });
            if (!names.isEmpty()) {
                out.add(new Policies(p.contextId(), p.service(), p.type(), names, p.keepWithData(), p.volumes(),
                        p.storageUser()));
            }
        }
        r.policies.clear();
        r.policies.addAll(out);
        return r;
    }

    /** What an uninstall removes: everything, or everything but the policies that keep data reachable. */
    public PlatformGrantsRecord removable(boolean dataPoliciesToo) {
        PlatformGrantsRecord r = copy();
        r.policies.removeIf(p -> !dataPoliciesToo && p.keepWithData());
        return r;
    }

    public PlatformGrantsRecord copy() {
        PlatformGrantsRecord r = new PlatformGrantsRecord();
        groups.forEach((k, v) -> r.groups.put(k, List.copyOf(v)));
        settings.forEach((k, v) -> r.settings.put(k, new LinkedHashMap<>(v)));
        entries.forEach((k, v) -> {
            Map<String, Set<String>> copy = new LinkedHashMap<>();
            v.forEach((p, e) -> copy.put(p, new LinkedHashSet<>(e)));
            r.entries.put(k, copy);
        });
        r.tproxy.putAll(tproxy);
        r.policies.addAll(policies);
        restore.forEach((k, v) -> r.restore.put(k, new LinkedHashMap<>(v)));
        return r;
    }

    // ---------- JSON (compact: the ledger column is small) ----------

    public void write(ObjectNode node) {
        if (!groups.isEmpty()) {
            ObjectNode g = node.putObject("g");
            groups.forEach((k, v) -> { ArrayNode a = g.putArray(k); v.forEach(a::add); });
        }
        if (!settings.isEmpty()) {
            ObjectNode s = node.putObject("s");
            settings.forEach((type, byKey) -> { ObjectNode t = s.putObject(type); byKey.forEach(t::put); });
        }
        if (!entries.isEmpty()) {
            ObjectNode e = node.putObject("e");
            entries.forEach((type, byKey) -> {
                ObjectNode t = e.putObject(type);
                byKey.forEach((k, v) -> { ArrayNode a = t.putArray(k); v.forEach(a::add); });
            });
        }
        if (!tproxy.isEmpty()) { ObjectNode t = node.putObject("t"); tproxy.forEach(t::put); }
        if (!restore.isEmpty()) {
            ObjectNode w = node.putObject("w");
            restore.forEach((type, byKey) -> { ObjectNode t = w.putObject(type); byKey.forEach(t::put); });
        }
        if (!policies.isEmpty()) {
            ArrayNode a = node.putArray("p");
            for (Policies p : policies) {
                ObjectNode o = a.addObject();
                if (p.contextId() != null) o.put("ctx", p.contextId());
                o.put("svc", p.service());
                o.put("type", p.type());
                if (p.keepWithData()) o.put("data", true);
                if (p.storageUser() != null) o.put("u", p.storageUser());
                if (!p.volumes().isEmpty()) { ArrayNode v = o.putArray("v"); p.volumes().forEach(v::add); }
                // The names share the release's prefix: written once.
                String prefix = p.names().isEmpty() ? "" : p.names().get(0);
                for (String name : p.names()) {
                    int i = 0;
                    while (i < prefix.length() && i < name.length() && prefix.charAt(i) == name.charAt(i)) i++;
                    prefix = prefix.substring(0, i);
                }
                if (p.names().size() < 2) prefix = "";
                if (!prefix.isEmpty()) o.put("pfx", prefix);
                ArrayNode n = o.putArray("n");
                for (String name : p.names()) n.add(name.substring(prefix.length()));
            }
        }
    }

    public static PlatformGrantsRecord read(JsonNode node) {
        PlatformGrantsRecord r = new PlatformGrantsRecord();
        if (node == null || !node.isObject()) return r;
        node.path("g").fields().forEachRemaining(e -> r.groups.put(e.getKey(), texts(e.getValue())));
        node.path("s").fields().forEachRemaining(type -> {
            Map<String, String> byKey = new LinkedHashMap<>();
            type.getValue().fields().forEachRemaining(k -> byKey.put(k.getKey(), k.getValue().asText()));
            r.settings.put(type.getKey(), byKey);
        });
        node.path("e").fields().forEachRemaining(type -> {
            Map<String, Set<String>> byKey = new LinkedHashMap<>();
            type.getValue().fields().forEachRemaining(k -> byKey.put(k.getKey(), new LinkedHashSet<>(texts(k.getValue()))));
            r.entries.put(type.getKey(), byKey);
        });
        node.path("t").fields().forEachRemaining(k -> r.tproxy.put(k.getKey(), k.getValue().asText()));
        node.path("w").fields().forEachRemaining(type -> {
            Map<String, String> byKey = new LinkedHashMap<>();
            type.getValue().fields().forEachRemaining(k -> byKey.put(k.getKey(), k.getValue().asText()));
            r.restore.put(type.getKey(), byKey);
        });
        for (JsonNode p : node.path("p")) {
            String prefix = p.path("pfx").asText("");
            List<String> names = new ArrayList<>();
            texts(p.path("n")).forEach(n -> names.add(prefix + n));
            r.policies.add(new Policies(p.hasNonNull("ctx") ? p.get("ctx").asText() : null, p.path("svc").asText(),
                    p.path("type").asText(), names, p.path("data").asBoolean(false), texts(p.path("v")),
                    p.hasNonNull("u") ? p.get("u").asText() : null));
        }
        return r;
    }

    private static List<String> texts(JsonNode array) {
        List<String> out = new ArrayList<>();
        if (array != null && array.isArray()) array.forEach(n -> out.add(n.asText()));
        return out;
    }
}
