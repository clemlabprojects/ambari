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

import static org.apache.ambari.server.serveraction.ranger.FakeRangerAdmin.item;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.replay;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.apache.ambari.server.actionmanager.HostRoleCommand;
import org.apache.ambari.server.agent.CommandReport;
import org.apache.ambari.server.agent.ExecutionCommand;
import org.apache.ambari.server.controller.AmbariManagementController;
import org.apache.ambari.server.state.Cluster;
import org.apache.ambari.server.state.Clusters;
import org.apache.ambari.server.state.Config;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/** The {@code namedPolicies} mode: policies kept by their name, created, updated, left alone or deleted. */
public class EnsureRangerPolicyServerActionNamedPoliciesTest {

  private static final String SERVICE = "c1_ozone";
  private static final String MARKER = "(KDPS default/ns/rel)";
  private static final String VOLUME = "kdps:default/ns/rel: volume";

  private FakeRangerAdmin ranger;

  @Before
  public void startRanger() throws Exception {
    ranger = new FakeRangerAdmin();
    ranger.services.put(SERVICE, "ozone");
    ranger.services.put("c1_hadoop", "hdfs");
    ranger.services.put("trino-analytics", "trino");
  }

  @After
  public void stopRanger() {
    ranger.close();
  }

  @Test
  public void missingPoliciesAreCreatedThenASecondRunWritesNothing() throws Exception {
    CommandReport first = run(named(policy(VOLUME, "assistant", "read", "list")));
    assertEquals("COMPLETED", first.getStatus());
    assertEquals(List.of(VOLUME), names(first, "created"));
    assertEquals(1, ranger.policies.size());
    long writes = ranger.writes();

    CommandReport second = run(named(policy(VOLUME, "assistant", "list", "read")));

    assertEquals("COMPLETED", second.getStatus());
    assertEquals("the same policy, accesses in another order, is not written again", writes, ranger.writes());
    assertEquals(List.of(VOLUME), names(second, "unchanged"));
  }

  @Test
  public void aDifferentPolicyIsUpdatedInPlaceAndKeepsWhatRangerOwns() throws Exception {
    run(named(policy(VOLUME, "assistant", "read")));
    long id = ranger.policies.keySet().iterator().next();
    ranger.policies.get(id).addProperty("guid", "kept-guid");

    CommandReport report = run(named(policy(VOLUME, "assistant", "read", "list")));

    assertEquals(List.of(VOLUME), names(report, "updated"));
    JsonObject stored = ranger.policies.get(id);
    assertEquals("kept-guid", stored.get("guid").getAsString());
    assertEquals(2, stored.getAsJsonArray("policyItems").get(0).getAsJsonObject().getAsJsonArray("accesses").size());
  }

  @Test
  public void aDenyItemAddedByHandIsAChange() throws Exception {
    run(named(policy(VOLUME, "assistant", "read")));
    long id = ranger.policies.keySet().iterator().next();
    ranger.policies.get(id).getAsJsonArray("denyPolicyItems")
        .add(JsonParser.parseString(item(List.of("someone"), "read")));

    CommandReport report = run(named(policy(VOLUME, "assistant", "read")));

    assertEquals(List.of(VOLUME), names(report, "updated"));
    assertEquals(0, ranger.policies.get(id).getAsJsonArray("denyPolicyItems").size());
  }

  @Test
  public void otherPoliciesAreNeverTouchedAndNamedOnesAreDeleted() throws Exception {
    long other = ranger.add(SERVICE, "all - volume", Map.of("volume", List.of("*")), item(List.of("om"), "all"));
    run(named(policy(VOLUME, "assistant", "read")));

    Map<String, String> params = base();
    params.put("removeNamedPolicies", "[\"" + VOLUME + "\",\"kdps:default/ns/rel: gone\"]");
    CommandReport report = run(params);

    assertEquals("COMPLETED", report.getStatus());
    assertEquals(List.of(VOLUME), names(report, "deleted"));
    assertEquals(1, ranger.policies.size());
    assertTrue(ranger.policies.containsKey(other));
  }

  @Test
  public void aServiceOfAnotherTypeIsRefusedBeforeAnyWrite() throws Exception {
    Map<String, String> params = named(policy(VOLUME, "assistant", "read"));
    params.put("rangerServiceName", "c1_hadoop");

    CommandReport report = run(params);

    assertEquals("FAILED", report.getStatus());
    assertEquals(0, ranger.writes());
  }

  @Test
  public void resourcesAnotherPolicyOwnsAreReportedWithItsName() throws Exception {
    ranger.add(SERVICE, "made by hand", Map.of("volume", List.of("assistant")), item(List.of("x"), "read"));

    CommandReport report = run(named(policy(VOLUME, "assistant", "read")));

    assertEquals("FAILED", report.getStatus());
    assertTrue(report.getStdErr().contains("made by hand"));
  }

  @Test
  public void aPolicyWithoutPrincipalsIsRefused() throws Exception {
    JsonObject p = policy(VOLUME, "assistant", "read");
    p.getAsJsonArray("policyItems").get(0).getAsJsonObject().add("users", new JsonArray());

    CommandReport report = run(named(p));

    assertEquals("FAILED", report.getStatus());
    assertFalse(ranger.requests.stream().anyMatch(r -> r.startsWith("POST")));
  }

  @Test
  public void aPolicyNotWrittenForTheReleaseIsNeitherUpdatedNorDeleted() throws Exception {
    long foreign = ranger.add(SERVICE, VOLUME, Map.of("volume", List.of("other")), item(List.of("x"), "read"));
    ranger.policies.get(foreign).addProperty("description", "made by hand");

    CommandReport update = run(named(policy(VOLUME, "assistant", "read")));
    Map<String, String> params = base();
    params.put("removeNamedPolicies", "[\"" + VOLUME + "\"]");
    CommandReport delete = run(params);

    assertEquals("FAILED", update.getStatus());
    assertEquals("FAILED", delete.getStatus());
    assertTrue(delete.getStdErr().contains("was not written for"));
    assertEquals("made by hand", ranger.policies.get(foreign).get("description").getAsString());
    assertEquals(0, ranger.writes());
  }

  @Test
  public void aPolicyOfAnotherReleaseOfTheSameNameStaysUntouched() throws Exception {
    long other = ranger.add(SERVICE, VOLUME, Map.of("volume", List.of("x")), item(List.of("x"), "read"));
    ranger.policies.get(other).addProperty("description", "(KDPS default/ns/rel2)");

    CommandReport report = run(named(policy(VOLUME, "assistant", "read")));

    assertEquals("FAILED", report.getStatus());
    assertEquals(0, ranger.writes());
  }

  @Test
  public void namesOutsideKdpsAndPoliciesWithoutTheMarkerAreRefused() throws Exception {
    assertEquals("FAILED", run(named(policy("all - volume", "assistant", "read"))).getStatus());
    JsonObject unmarked = policy(VOLUME, "assistant", "read");
    unmarked.addProperty("description", "no marker");
    assertEquals("FAILED", run(named(unmarked)).getStatus());
    Map<String, String> noMarker = named(policy(VOLUME, "assistant", "read"));
    noMarker.remove("ownerMarker");
    assertEquals("FAILED", run(noMarker).getStatus());
    Map<String, String> removeOther = base();
    removeOther.put("removeNamedPolicies", "[\"all - volume\"]");
    assertEquals("FAILED", run(removeOther).getStatus());
    assertEquals(0, ranger.writes());
  }

  @Test
  public void theMarkerMustEndTheDescriptionAndMatchTheName() throws Exception {
    JsonObject inside = policy(VOLUME, "assistant", "read");
    inside.addProperty("description", MARKER + " then something else");
    assertEquals("FAILED", run(named(inside)).getStatus());

    assertEquals("a name of another release under our marker", "FAILED",
        run(named(policy("kdps:default/ns/rel2: volume", "assistant", "read"))).getStatus());

    long stored = ranger.add(SERVICE, VOLUME, Map.of("volume", List.of("assistant")), item(List.of("x"), "read"));
    ranger.policies.get(stored).addProperty("description", "copied " + MARKER + " by hand, not at the end");
    assertEquals("a marker that does not end the description does not own the policy", "FAILED",
        run(named(policy(VOLUME, "assistant", "read"))).getStatus());
    assertEquals(0, ranger.writes());
  }

  @Test
  public void aRemoveOnlyRequestIsCheckedLikeTheOthers() throws Exception {
    for (String marker : new String[]{"(", "(KDPS default/ns)", "KDPS default/ns/rel"}) {
      Map<String, String> params = base();
      params.put("ownerMarker", marker);
      params.put("removeNamedPolicies", "[\"" + VOLUME + "\"]");
      assertEquals(marker, "FAILED", run(params).getStatus());
    }
    Map<String, String> otherRelease = base();
    otherRelease.put("removeNamedPolicies", "[\"kdps:default/ns/rel2: volume\"]");
    assertEquals("FAILED", run(otherRelease).getStatus());
    assertEquals(0, ranger.writes());
  }

  @Test
  public void policyLevelFieldsChangedByHandArePutRight() throws Exception {
    run(named(policy(VOLUME, "assistant", "read")));
    long id = ranger.policies.keySet().iterator().next();
    JsonObject stored = ranger.policies.get(id);
    stored.addProperty("isDenyAllElse", true);
    stored.addProperty("policyPriority", 1);
    JsonArray schedules = new JsonArray();
    schedules.add(new JsonObject());
    stored.add("validitySchedules", schedules);

    CommandReport report = run(named(policy(VOLUME, "assistant", "read")));

    assertEquals(List.of(VOLUME), names(report, "updated"));
    assertFalse(ranger.policies.get(id).get("isDenyAllElse").getAsBoolean());
    assertEquals(0, ranger.policies.get(id).get("policyPriority").getAsInt());
    assertEquals(0, ranger.policies.get(id).getAsJsonArray("validitySchedules").size());
  }

  @Test
  public void theConflictMessageNamesTheExistingPolicyPlainly() {
    String message = EnsureRangerPolicyServerAction.conflictMessage("hive warehouse", VOLUME);
    assertTrue(message.contains("'hive warehouse'"));
    assertTrue(message.contains("does not change a policy it did not write"));
  }

  @Test
  public void aTrinoPolicyNamingAGroupRangerDoesNotKnowIsRefusedAndTheGroupNotCreated() throws Exception {
    JsonObject queries = new JsonObject();
    queries.addProperty("name", "kdps:default/analytics/trino: people run queries");
    queries.addProperty("description", "test (KDPS default/analytics/trino)");
    queries.add("resources", JsonParser.parseString("{\"queryid\":{\"values\":[\"?*\"]}}"));
    queries.add("policyItems", JsonParser.parseString(
        "[{\"groups\":[\"analysts\",\"anlysts\"],\"accesses\":[{\"type\":\"execute\",\"isAllowed\":true}]}]"));
    JsonObject analysts = new JsonObject();
    analysts.addProperty("name", "analysts");
    ranger.groups.put("analysts", analysts);
    Map<String, String> params = new HashMap<>();
    params.put("clusterName", "c1");
    params.put("rangerServiceName", "trino-analytics");
    params.put("serviceType", "trino");
    params.put("ownerMarker", "(KDPS default/analytics/trino)");
    JsonArray all = new JsonArray();
    all.add(queries);
    params.put("namedPolicies", all.toString());

    CommandReport report = run(params);

    assertEquals("FAILED", report.getStatus());
    assertTrue(report.getStdErr(), report.getStdErr().contains("Ranger knows no group 'anlysts'"));
    assertEquals("nothing written", 0, ranger.policies.size());
    assertEquals("no group created", java.util.Set.of("analysts"), ranger.groups.keySet());

    JsonObject typo = new JsonObject();
    typo.addProperty("name", "anlysts");
    ranger.groups.put("anlysts", typo);
    assertEquals("COMPLETED", run(params).getStatus());
  }

  @Test
  public void anOzonePolicyStillCreatesTheGroupsItNames() throws Exception {
    JsonObject p = policy(VOLUME, "assistant", "read");
    p.getAsJsonArray("policyItems").get(0).getAsJsonObject().add("groups",
        JsonParser.parseString("[\"analysts\"]"));

    assertEquals("COMPLETED", run(named(p)).getStatus());
    assertTrue(ranger.groups.containsKey("analysts"));
  }

  private static JsonObject policy(String name, String volume, String... accesses) {
    JsonObject p = new JsonObject();
    p.addProperty("name", name);
    p.addProperty("description", "test " + MARKER);
    JsonObject resources = new JsonObject();
    JsonObject v = new JsonObject();
    JsonArray values = new JsonArray();
    values.add(volume);
    v.add("values", values);
    resources.add("volume", v);
    p.add("resources", resources);
    JsonArray items = new JsonArray();
    JsonObject it = new JsonObject();
    JsonArray users = new JsonArray();
    users.add("aigov-ns");
    it.add("users", users);
    JsonArray a = new JsonArray();
    for (String access : accesses) {
      JsonObject o = new JsonObject();
      o.addProperty("type", access);
      o.addProperty("isAllowed", true);
      a.add(o);
    }
    it.add("accesses", a);
    items.add(it);
    p.add("policyItems", items);
    return p;
  }

  private static Map<String, String> base() {
    Map<String, String> params = new HashMap<>();
    params.put("clusterName", "c1");
    params.put("rangerServiceName", SERVICE);
    params.put("serviceType", "ozone");
    params.put("ownerMarker", MARKER);
    return params;
  }

  private static Map<String, String> named(JsonObject... policies) {
    Map<String, String> params = base();
    JsonArray all = new JsonArray();
    for (JsonObject p : policies) {
      all.add(p);
    }
    params.put("namedPolicies", all.toString());
    return params;
  }

  private static List<String> names(CommandReport report, String member) {
    return RangerNamedPolicies.strings(JsonParser.parseString(report.getStructuredOut()).getAsJsonObject().get(member));
  }

  /** Runs the action for cluster c1, whose Ranger is the in-memory one. */
  private CommandReport run(Map<String, String> commandParams) throws Exception {
    Config adminProperties = createNiceMock(Config.class);
    expect(adminProperties.getProperties()).andReturn(Map.of("policymgr_external_url", ranger.url())).anyTimes();
    Config rangerEnv = createNiceMock(Config.class);
    Map<String, String> env = new HashMap<>();
    env.put("ranger_admin_username", "admin");
    env.put("ranger_admin_password", "admin-pw");
    expect(rangerEnv.getProperties()).andReturn(env).anyTimes();
    Cluster cluster = createNiceMock(Cluster.class);
    expect(cluster.getDesiredConfigByType("admin-properties")).andReturn(adminProperties).anyTimes();
    expect(cluster.getDesiredConfigByType("ranger-env")).andReturn(rangerEnv).anyTimes();
    Clusters clusters = createNiceMock(Clusters.class);
    expect(clusters.getCluster("c1")).andReturn(cluster).anyTimes();
    AmbariManagementController controller = createNiceMock(AmbariManagementController.class);
    expect(controller.getClusters()).andReturn(clusters).anyTimes();
    HostRoleCommand hostRoleCommand = createNiceMock(HostRoleCommand.class);
    replay(adminProperties, rangerEnv, cluster, clusters, controller, hostRoleCommand);

    EnsureRangerPolicyServerAction action = new EnsureRangerPolicyServerAction();
    Field field = EnsureRangerPolicyServerAction.class.getDeclaredField("managementController");
    field.setAccessible(true);
    field.set(action, controller);
    ExecutionCommand executionCommand = new ExecutionCommand();
    executionCommand.setClusterName("c1");
    executionCommand.setCommandParams(commandParams);
    action.setExecutionCommand(executionCommand);
    action.setHostRoleCommand(hostRoleCommand);
    return action.execute(null);
  }
}
