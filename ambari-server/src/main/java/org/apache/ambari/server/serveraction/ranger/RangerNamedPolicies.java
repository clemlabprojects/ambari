/*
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

package org.apache.ambari.server.serveraction.ranger;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Policies kept by their name in one Ranger service, for the {@code namedPolicies} mode of
 * {@link EnsureRangerPolicyServerAction}: what a policy is made of when the caller asks for it, and whether one Ranger
 * stores is that policy. The KDPS view keeps a copy of these rules for a Ranger it reaches with credentials of its
 * own ({@code org.apache.ambari.view.k8s.service.grants.NamedRangerPolicy}); both must stay alike.
 *
 * <p>A policy is asked for as {@code {"name", "description", "resources": {kind: {"values": [...],
 * "isRecursive": bool, "isExcludes": bool}}, "policyItems": [{"users": [...], "groups": [...], "accesses":
 * [{"type": "read", "isAllowed": true}], "delegateAdmin": bool}]}}: an allow-only access policy. Its name, its
 * description, its resources, its allow items (their users, groups, allowed accesses and delegated administration)
 * and its being enabled decide whether a stored policy is the same; anything else Ranger keeps (id, guid, version,
 * audit flag set by an administrator) is left as stored. Deny items and exceptions are not wanted, so a stored policy
 * that carries some is not the same and is rewritten without them; so are the policy-level fields that change what it
 * grants (conditions, validity schedules, priority, deny-all-else, security zone, labels), reset to their defaults.
 *
 * <p>Every policy is owned, and its owner is bound to its name: the marker {@code (KDPS <cluster>/<namespace>/<release>)}
 * owns the names starting with {@code kdps:<cluster>/<namespace>/<release>: }, and a policy is the owner's only when its
 * name starts with that prefix and its description ENDS with that exact marker. A stored policy that is not is never
 * updated or deleted.
 */
final class RangerNamedPolicies {

  /** The start of the name of every policy kept by name. */
  static final String NAME_PREFIX = "kdps:";

  /** An owner marker: {@code (KDPS <cluster>/<namespace>/<release>)}. */
  private static final java.util.regex.Pattern MARKER =
      java.util.regex.Pattern.compile("\\(KDPS ([a-z0-9-]+)/([a-z0-9-]+)/([a-z0-9.-]+)\\)");

  /** The name prefix an owner marker owns, {@code kdps:<cluster>/<namespace>/<release>: }, or null when malformed. */
  static String prefixOf(String ownerMarker) {
    java.util.regex.Matcher m = MARKER.matcher(ownerMarker == null ? "" : ownerMarker);
    return m.matches() ? NAME_PREFIX + m.group(1) + "/" + m.group(2) + "/" + m.group(3) + ": " : null;
  }

  /** Why the names given for removal are not the owner's, or null when they all are. */
  static String removeProblem(List<String> names, String ownerMarker) {
    String prefix = prefixOf(ownerMarker);
    if (prefix == null) {
      return "the owner marker is missing or malformed";
    }
    for (String name : names) {
      if (!name.startsWith(prefix)) {
        return "the policy '" + name + "' is not one of " + ownerMarker;
      }
    }
    return null;
  }

  /** Lists of items a stored policy may carry besides its allow items; a wanted policy has none of them. */
  private static final String[] OTHER_ITEM_KEYS = {"denyPolicyItems", "allowExceptions", "denyExceptions",
      "dataMaskPolicyItems", "rowFilterPolicyItems"};

  private RangerNamedPolicies() {
  }

  /**
   * What is wrong with the policies asked for, or null when nothing is: every policy has a name (unique), at least
   * one resource with values, at least one item naming a user or a group with at least one access, and no roles.
   */
  /**
   * The Ranger service types whose policies name groups of people that Ranger must already know (from Usersync): a
   * group name typed wrong is refused, never created as an internal group. Other types keep creating them.
   */
  static final java.util.Set<String> GROUPS_MUST_EXIST = java.util.Set.of("trino", "atlas");

  /** Why a policy naming a group Ranger does not know is refused, in plain words. */
  static String unknownGroup(String group, String policy) {
    return "Ranger knows no group '" + group + "' (policy '" + policy + "'): KDPS does not create it. Check the name,"
        + " or let Ranger Usersync bring the group from the directory, then deploy again.";
  }

  static String problem(JsonArray asked, String ownerMarker) {
    String prefix = prefixOf(ownerMarker);
    if (prefix == null) {
      return "the owner marker is missing or malformed";
    }
    String problem = problem(asked);
    if (problem != null) {
      return problem;
    }
    for (JsonElement element : asked) {
      JsonObject policy = element.getAsJsonObject();
      String name = string(policy, "name");
      if (!name.startsWith(prefix)) {
        return "the policy '" + name + "' does not start with " + prefix;
      }
      String description = string(policy, "description");
      if (description == null || !description.endsWith(ownerMarker)) {
        return "the description of the policy '" + name + "' does not end with the owner marker " + ownerMarker;
      }
    }
    return null;
  }

  /**
   * Whether a stored policy is the owner's, so that it may be changed: its name starts with the prefix the marker owns
   * and its description ends with that exact marker.
   */
  static boolean ownedBy(JsonObject stored, String ownerMarker) {
    String prefix = prefixOf(ownerMarker);
    String name = string(stored, "name");
    String description = string(stored, "description");
    return prefix != null && name != null && name.startsWith(prefix) && description != null
        && description.endsWith(ownerMarker);
  }

  static String problem(JsonArray asked) {
    if (asked == null || asked.size() == 0) {
      return "no policy is given";
    }
    Set<String> names = new HashSet<>();
    for (JsonElement element : asked) {
      if (!element.isJsonObject()) {
        return "a policy is not an object";
      }
      JsonObject policy = element.getAsJsonObject();
      String name = string(policy, "name");
      if (name == null || name.isBlank()) {
        return "a policy has no name";
      }
      if (!names.add(name)) {
        return "the policy '" + name + "' is given twice";
      }
      JsonObject resources = policy.has("resources") && policy.get("resources").isJsonObject()
          ? policy.getAsJsonObject("resources") : null;
      if (resources == null || resources.size() == 0) {
        return "the policy '" + name + "' has no resources";
      }
      for (Map.Entry<String, JsonElement> resource : resources.entrySet()) {
        if (!resource.getValue().isJsonObject() || strings(resource.getValue().getAsJsonObject().get("values")).isEmpty()) {
          return "the resource '" + resource.getKey() + "' of the policy '" + name + "' has no values";
        }
      }
      JsonArray items = policy.has("policyItems") && policy.get("policyItems").isJsonArray()
          ? policy.getAsJsonArray("policyItems") : new JsonArray();
      if (items.size() == 0) {
        return "the policy '" + name + "' grants nothing";
      }
      for (JsonElement itemElement : items) {
        JsonObject item = itemElement.getAsJsonObject();
        if (strings(item.get("users")).isEmpty() && strings(item.get("groups")).isEmpty()) {
          return "an item of the policy '" + name + "' names no user and no group";
        }
        if (!strings(item.get("roles")).isEmpty()) {
          return "an item of the policy '" + name + "' names roles, which are not supported";
        }
        if (allowedAccesses(item).isEmpty()) {
          return "an item of the policy '" + name + "' allows nothing";
        }
      }
    }
    return null;
  }

  /** The policy {@code asked} as Ranger stores it in {@code service}: an enabled, audited allow policy. */
  static JsonObject wanted(String service, JsonObject asked) {
    JsonObject policy = new JsonObject();
    policy.addProperty("service", service);
    policy.addProperty("name", string(asked, "name"));
    String description = string(asked, "description");
    policy.addProperty("description", description == null ? "" : description);
    policy.addProperty("policyType", 0);
    policy.addProperty("isEnabled", true);
    policy.addProperty("isAuditEnabled", true);
    policy.addProperty("policyPriority", 0);
    policy.addProperty("isDenyAllElse", false);
    policy.addProperty("zoneName", "");
    policy.add("policyLabels", new JsonArray());
    policy.add("conditions", new JsonArray());
    policy.add("validitySchedules", new JsonArray());
    JsonObject resources = new JsonObject();
    for (Map.Entry<String, JsonElement> e : asked.getAsJsonObject("resources").entrySet()) {
      JsonObject in = e.getValue().getAsJsonObject();
      JsonObject r = new JsonObject();
      JsonArray values = new JsonArray();
      strings(in.get("values")).forEach(values::add);
      r.add("values", values);
      r.addProperty("isExcludes", bool(in, "isExcludes"));
      r.addProperty("isRecursive", bool(in, "isRecursive"));
      resources.add(e.getKey(), r);
    }
    policy.add("resources", resources);
    JsonArray items = new JsonArray();
    for (JsonElement e : asked.getAsJsonArray("policyItems")) {
      JsonObject in = e.getAsJsonObject();
      JsonObject item = new JsonObject();
      item.add("users", array(strings(in.get("users"))));
      item.add("groups", array(strings(in.get("groups"))));
      item.add("roles", new JsonArray());
      JsonArray accesses = new JsonArray();
      for (String type : allowedAccesses(in)) {
        JsonObject access = new JsonObject();
        access.addProperty("type", type);
        access.addProperty("isAllowed", true);
        accesses.add(access);
      }
      item.add("accesses", accesses);
      item.add("conditions", new JsonArray());
      item.addProperty("delegateAdmin", bool(in, "delegateAdmin"));
      items.add(item);
    }
    policy.add("policyItems", items);
    for (String key : OTHER_ITEM_KEYS) {
      policy.add(key, new JsonArray());
    }
    return policy;
  }

  /** What decides whether a stored policy is the one wanted, in an order that does not depend on how it is stored. */
  static JsonObject comparable(JsonObject policy) {
    JsonObject c = new JsonObject();
    String description = string(policy, "description");
    c.addProperty("description", description == null ? "" : description);
    c.addProperty("isEnabled", !policy.has("isEnabled") || policy.get("isEnabled").isJsonNull()
        || policy.get("isEnabled").getAsBoolean());
    Map<String, String> resources = new TreeMap<>();
    if (policy.has("resources") && policy.get("resources").isJsonObject()) {
      for (Map.Entry<String, JsonElement> e : policy.getAsJsonObject("resources").entrySet()) {
        JsonObject r = e.getValue().getAsJsonObject();
        resources.put(e.getKey(), new TreeSet<>(strings(r.get("values"))) + " recursive=" + bool(r, "isRecursive")
            + " excludes=" + bool(r, "isExcludes"));
      }
    }
    c.addProperty("resources", resources.toString());
    Set<String> items = new TreeSet<>();
    if (policy.has("policyItems") && policy.get("policyItems").isJsonArray()) {
      for (JsonElement e : policy.getAsJsonArray("policyItems")) {
        JsonObject item = e.getAsJsonObject();
        items.add("users=" + new TreeSet<>(strings(item.get("users"))) + " groups="
            + new TreeSet<>(strings(item.get("groups"))) + " roles=" + new TreeSet<>(strings(item.get("roles")))
            + " accesses=" + new TreeSet<>(allowedAccesses(item)) + " delegateAdmin=" + bool(item, "delegateAdmin")
            + " conditions=" + size(item, "conditions"));
      }
    }
    c.addProperty("items", items.toString());
    int others = 0;
    for (String key : OTHER_ITEM_KEYS) {
      if (policy.has(key) && policy.get(key).isJsonArray()) {
        others += policy.getAsJsonArray(key).size();
      }
    }
    c.addProperty("otherItems", others);
    c.addProperty("policyPriority", policy.has("policyPriority") && !policy.get("policyPriority").isJsonNull()
        ? policy.get("policyPriority").getAsInt() : 0);
    c.addProperty("isDenyAllElse", bool(policy, "isDenyAllElse"));
    String zone = string(policy, "zoneName");
    c.addProperty("zoneName", zone == null ? "" : zone);
    c.addProperty("policyLabels", new TreeSet<>(strings(policy.get("policyLabels"))).toString());
    c.addProperty("conditions", size(policy, "conditions"));
    c.addProperty("validitySchedules", size(policy, "validitySchedules"));
    return c;
  }

  /** Whether {@code stored} is already the policy {@code wanted}. */
  static boolean same(JsonObject stored, JsonObject wanted) {
    return comparable(stored).equals(comparable(wanted));
  }

  /** The update of {@code stored} to {@code wanted}: what Ranger keeps of its own (id, guid, version...) stays. */
  static JsonObject merged(JsonObject stored, JsonObject wanted) {
    JsonObject merged = stored.deepCopy();
    for (Map.Entry<String, JsonElement> e : wanted.entrySet()) {
      merged.add(e.getKey(), e.getValue().deepCopy());
    }
    merged.add("id", stored.get("id"));
    return merged;
  }

  /** Every user an asked policy names. */
  static Set<String> users(JsonObject asked) {
    return principals(asked, "users");
  }

  /** Every group an asked policy names. */
  static Set<String> groups(JsonObject asked) {
    return principals(asked, "groups");
  }

  private static Set<String> principals(JsonObject asked, String member) {
    Set<String> out = new TreeSet<>();
    if (asked.has("policyItems") && asked.get("policyItems").isJsonArray()) {
      for (JsonElement e : asked.getAsJsonArray("policyItems")) {
        out.addAll(strings(e.getAsJsonObject().get(member)));
      }
    }
    return out;
  }

  private static List<String> allowedAccesses(JsonObject item) {
    List<String> out = new ArrayList<>();
    if (item.has("accesses") && item.get("accesses").isJsonArray()) {
      for (JsonElement e : item.getAsJsonArray("accesses")) {
        if (e.isJsonPrimitive()) {
          out.add(e.getAsString());
          continue;
        }
        JsonObject access = e.getAsJsonObject();
        boolean allowed = !access.has("isAllowed") || access.get("isAllowed").isJsonNull()
            || access.get("isAllowed").getAsBoolean();
        String type = string(access, "type");
        if (allowed && type != null && !type.isBlank() && !out.contains(type)) {
          out.add(type);
        }
      }
    }
    return out;
  }

  static List<String> strings(JsonElement element) {
    List<String> out = new ArrayList<>();
    if (element != null && element.isJsonArray()) {
      for (JsonElement e : element.getAsJsonArray()) {
        if (e != null && !e.isJsonNull() && !e.getAsString().isBlank()) {
          out.add(e.getAsString());
        }
      }
    }
    return out;
  }

  private static int size(JsonObject o, String member) {
    return o.has(member) && o.get(member).isJsonArray() ? o.getAsJsonArray(member).size() : 0;
  }

  private static JsonArray array(List<String> values) {
    JsonArray a = new JsonArray();
    values.forEach(a::add);
    return a;
  }

  private static String string(JsonObject o, String member) {
    return o.has(member) && !o.get(member).isJsonNull() ? o.get(member).getAsString() : null;
  }

  private static boolean bool(JsonObject o, String member) {
    return o.has(member) && !o.get(member).isJsonNull() && o.get(member).getAsBoolean();
  }
}
