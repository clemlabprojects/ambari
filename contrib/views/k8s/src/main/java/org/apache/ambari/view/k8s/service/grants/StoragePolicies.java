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

package org.apache.ambari.view.k8s.service.grants;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

/**
 * Storage policies KDPS shares between releases (a copy of the Ambari server's {@code RangerStoragePolicies}, the
 * {@code storageUser} mode of its {@code ranger_policy} action, used with a context's own Ranger administrator): one policy per storage location and resource level, owned by KDPS rather
 * than by a release, named {@code kdps:storage/...}, its description ending with {@code (KDPS storage)}. A release
 * adds its own account to the users of the policy (creating it with the fixed read or read/write accesses when it is
 * missing) and takes only its own account away again; the policy is deleted once nobody is left. Other users are
 * never removed. A policy whose name does not start with that prefix or whose description does not end with that
 * marker is never touched. Both copies must stay alike.
 */
public final class StoragePolicies {

  public static final String NAME_PREFIX = "kdps:storage/";
  public static final String MARKER = "(KDPS storage)";

  /** What a storage policy may allow, by Ranger service type: reading and writing files, nothing more. */
  public static final Map<String, Set<String>> ACCESSES = Map.of(
      "hdfs", Set.of("read", "write", "execute"),
      "ozone", Set.of("read", "write", "create", "list", "delete"));

  /**
   * The short name of a release account as the Ambari server's keytab policy issues it: {@code <service>-<namespace>}
   * (or the shortened form with a hash), lower-case letters, digits and dashes, at most 32 characters.
   */
  private static final Pattern ACCOUNT = Pattern.compile("[a-z0-9]([a-z0-9-]{0,30}[a-z0-9])?");

  private StoragePolicies() {
  }

  /** Why {@code user} is not the account of a release, or null when it is. */
  public static String accountProblem(String user) {
    if (user == null || !ACCOUNT.matcher(user).matches() || !user.contains("-") || user.contains("--")) {
      return "'" + user + "' is not the account of a release (<service>-<namespace>)";
    }
    return null;
  }

  /**
   * Why the storage policies asked for are not ones KDPS shares, or null when they are: each named
   * {@code kdps:storage/...}, carrying the marker, with resources, and exactly one allow item for {@code user} alone,
   * no group, no role, no delegated administration, and accesses within {@link #ACCESSES} of {@code type}.
   */
  public static String problem(JsonArray asked, String type, String user) {
    String account = accountProblem(user);
    if (account != null) {
      return account;
    }
    Set<String> allowed = ACCESSES.get(type);
    if (allowed == null) {
      return "storage policies are for HDFS and Ozone only, not '" + type + "'";
    }
    String basic = NamedRangerPolicy.problem(asked);
    if (basic != null) {
      return basic;
    }
    for (JsonElement e : asked) {
      JsonObject p = e.getAsJsonObject();
      String name = p.get("name").getAsString();
      if (!name.startsWith(NAME_PREFIX)) {
        return "the policy '" + name + "' does not start with " + NAME_PREFIX;
      }
      if (!p.has("description") || !p.get("description").getAsString().endsWith(MARKER)) {
        return "the description of the policy '" + name + "' does not end with " + MARKER;
      }
      JsonArray items = p.getAsJsonArray("policyItems");
      if (items.size() != 1) {
        return "the storage policy '" + name + "' must have exactly one item";
      }
      JsonObject item = items.get(0).getAsJsonObject();
      if (!NamedRangerPolicy.strings(item.get("users")).equals(List.of(user))
          || !NamedRangerPolicy.strings(item.get("groups")).isEmpty()
          || !NamedRangerPolicy.strings(item.get("roles")).isEmpty()
          || (item.has("delegateAdmin") && item.get("delegateAdmin").getAsBoolean())) {
        return "the storage policy '" + name + "' may name the account " + user + " only, without delegation";
      }
      for (String access : accesses(item)) {
        if (!allowed.contains(access)) {
          return "the storage policy '" + name + "' asks for '" + access + "', not one of " + new TreeSet<>(allowed);
        }
      }
    }
    return null;
  }

  /**
   * Whether a stored policy is one KDPS shares, so that it may be changed: its name starts with {@link #NAME_PREFIX}
   * and its description ends with {@link #MARKER}.
   */
  public static boolean marked(JsonObject stored) {
    return stored.has("name") && !stored.get("name").isJsonNull()
        && stored.get("name").getAsString().startsWith(NAME_PREFIX)
        && stored.has("description") && !stored.get("description").isJsonNull()
        && stored.get("description").getAsString().endsWith(MARKER);
  }

  /** Why names given for removal are not storage policies, or null when they all are. */
  public static String removeProblem(List<String> names, String type, String user) {
    String account = accountProblem(user);
    if (account != null) {
      return account;
    }
    if (!ACCESSES.containsKey(type)) {
      return "storage policies are for HDFS and Ozone only, not '" + type + "'";
    }
    for (String name : names) {
      if (!name.startsWith(NAME_PREFIX)) {
        return "the policy '" + name + "' is not a KDPS storage policy";
      }
    }
    return null;
  }

  /** The users of every allow item of a stored policy. */
  public static Set<String> users(JsonObject stored) {
    Set<String> users = new TreeSet<>();
    if (stored.has("policyItems") && stored.get("policyItems").isJsonArray()) {
      for (JsonElement e : stored.getAsJsonArray("policyItems")) {
        users.addAll(NamedRangerPolicy.strings(e.getAsJsonObject().get("users")));
      }
    }
    return users;
  }

  /**
   * What a stored storage policy carries besides what KDPS writes (one allow item naming users only), or null when
   * nothing: deny items, exceptions, masking or row filter items, another item, groups, roles, conditions, delegated
   * administration, validity schedules, labels, a priority, deny-all-else or a zone. KDPS changes no such policy:
   * an administrator changed it, and rewriting it would drop or widen what they set.
   */
  public static String changedOutsideKdps(JsonObject stored) {
    for (String list : new String[] {"denyPolicyItems", "allowExceptions", "denyExceptions", "dataMaskPolicyItems",
        "rowFilterPolicyItems"}) {
      if (stored.has(list) && stored.get(list).isJsonArray() && stored.getAsJsonArray(list).size() > 0) {
        return "it has " + list;
      }
    }
    if (!stored.has("policyItems") || !stored.get("policyItems").isJsonArray()
        || stored.getAsJsonArray("policyItems").size() != 1) {
      return "it does not have exactly one allow item";
    }
    JsonObject item = stored.getAsJsonArray("policyItems").get(0).getAsJsonObject();
    for (String field : new String[] {"groups", "roles", "conditions"}) {
      if (item.has(field) && item.get(field).isJsonArray() && item.getAsJsonArray(field).size() > 0) {
        return "its allow item has " + field;
      }
    }
    if (item.has("delegateAdmin") && item.get("delegateAdmin").getAsBoolean()) {
      return "its allow item delegates administration";
    }
    for (String field : new String[] {"conditions", "validitySchedules", "policyLabels"}) {
      if (stored.has(field) && stored.get(field).isJsonArray() && stored.getAsJsonArray(field).size() > 0) {
        return "it has " + field;
      }
    }
    if (stored.has("isDenyAllElse") && stored.get("isDenyAllElse").getAsBoolean()) {
      return "it denies all else";
    }
    if (stored.has("policyPriority") && !stored.get("policyPriority").isJsonNull()
        && stored.get("policyPriority").getAsInt() != 0) {
      return "its priority was changed";
    }
    if (stored.has("zoneName") && !stored.get("zoneName").isJsonNull()
        && !stored.get("zoneName").getAsString().isEmpty()) {
      return "it is in a security zone";
    }
    return null;
  }

  /** Refuses a stored policy changed outside KDPS, in plain words, before anything is written to it. */
  private static void refuseChangedOutsideKdps(JsonObject stored) {
    String changed = changedOutsideKdps(stored);
    if (changed != null) {
      throw new IllegalStateException("The Ranger policy '" + stored.get("name").getAsString() + "' was changed"
          + " outside KDPS (" + changed + "): KDPS shares it between releases and changed nothing in it. Put it back"
          + " to one allow item naming the release accounts, or delete it, then try again.");
    }
  }

  /**
   * Whether a policy gives nothing to anyone: no user, group or role in any of its items. Only then is it deleted.
   */
  public static boolean unused(JsonObject policy) {
    for (String list : new String[] {"policyItems", "denyPolicyItems", "allowExceptions", "denyExceptions",
        "dataMaskPolicyItems", "rowFilterPolicyItems"}) {
      if (!policy.has(list) || !policy.get(list).isJsonArray()) {
        continue;
      }
      for (JsonElement e : policy.getAsJsonArray(list)) {
        JsonObject item = e.getAsJsonObject();
        if (!NamedRangerPolicy.strings(item.get("users")).isEmpty() || !NamedRangerPolicy.strings(item.get("groups")).isEmpty()
            || !NamedRangerPolicy.strings(item.get("roles")).isEmpty()) {
          return false;
        }
      }
    }
    return true;
  }

  /**
   * The stored policy with {@code user} among its users and everything else as KDPS wants it (resources, the fixed
   * accesses, the policy-level fields reset), or null when it already is. Every user already there stays. A policy
   * changed outside KDPS (see {@link #changedOutsideKdps}) is refused: nothing an administrator added is dropped or
   * widened.
   */
  public static JsonObject withUser(String service, JsonObject stored, JsonObject asked, String user) {
    refuseChangedOutsideKdps(stored);
    Set<String> users = users(stored);
    users.add(user);
    JsonObject target = NamedRangerPolicy.wanted(service, withUsers(asked, users));
    return NamedRangerPolicy.same(stored, target) ? null : NamedRangerPolicy.merged(stored, target);
  }

  /**
   * The stored policy without {@code user} (the others stay, the rest as stored), or null when it does not name it.
   * The caller deletes it when it is then {@link #unused}. A policy changed outside KDPS is refused, as when joining.
   */
  public static JsonObject withoutUser(JsonObject stored, String user) {
    if (!users(stored).contains(user)) {
      return null;
    }
    refuseChangedOutsideKdps(stored);
    JsonObject target = stored.deepCopy();
    for (JsonElement e : target.getAsJsonArray("policyItems")) {
      JsonArray kept = new JsonArray();
      for (String u : NamedRangerPolicy.strings(e.getAsJsonObject().get("users"))) {
        if (!u.equals(user)) {
          kept.add(u);
        }
      }
      e.getAsJsonObject().add("users", kept);
    }
    return target;
  }

  private static JsonObject withUsers(JsonObject asked, Set<String> users) {
    JsonObject copy = asked.deepCopy();
    JsonArray all = new JsonArray();
    users.forEach(all::add);
    copy.getAsJsonArray("policyItems").get(0).getAsJsonObject().add("users", all);
    return copy;
  }

  private static List<String> accesses(JsonObject item) {
    List<String> out = new java.util.ArrayList<>();
    if (item.has("accesses") && item.get("accesses").isJsonArray()) {
      for (JsonElement e : item.getAsJsonArray("accesses")) {
        out.add(e.isJsonPrimitive() ? e.getAsString() : e.getAsJsonObject().get("type").getAsString());
      }
    }
    return out;
  }
}
