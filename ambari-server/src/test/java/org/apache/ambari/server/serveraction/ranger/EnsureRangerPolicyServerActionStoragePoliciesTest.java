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
import java.util.Set;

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

/**
 * The {@code storageUser} mode: several releases share one KDPS storage policy, each adding and taking away only its
 * own account; the policy goes with its last user; a policy that is not a KDPS storage policy is never touched.
 */
public class EnsureRangerPolicyServerActionStoragePoliciesTest {

  private static final String SERVICE = "c1_hadoop";
  private static final String NAME = "kdps:storage/hdfs rw: /warehouse/tablespace/managed/hive";

  private FakeRangerAdmin ranger;

  @Before
  public void startRanger() throws Exception {
    ranger = new FakeRangerAdmin();
    ranger.services.put(SERVICE, "hdfs");
  }

  @After
  public void stopRanger() {
    ranger.close();
  }

  static JsonObject policy(String name, String user, String... accesses) {
    JsonObject p = new JsonObject();
    p.addProperty("name", name);
    p.addProperty("description", "Read and write under hdfs /warehouse/tablespace/managed/hive (KDPS storage)");
    JsonObject resources = new JsonObject();
    JsonObject path = new JsonObject();
    JsonArray values = new JsonArray();
    values.add("/warehouse/tablespace/managed/hive");
    path.add("values", values);
    path.addProperty("isRecursive", true);
    resources.add("path", path);
    p.add("resources", resources);
    JsonObject it = new JsonObject();
    JsonArray users = new JsonArray();
    users.add(user);
    it.add("users", users);
    JsonArray a = new JsonArray();
    for (String access : accesses) {
      JsonObject o = new JsonObject();
      o.addProperty("type", access);
      o.addProperty("isAllowed", true);
      a.add(o);
    }
    it.add("accesses", a);
    JsonArray items = new JsonArray();
    items.add(it);
    p.add("policyItems", items);
    return p;
  }

  private static Map<String, String> add(String user) {
    return add(user, policy(NAME, user, "read", "write", "execute"));
  }

  private static Map<String, String> add(String user, JsonObject asked) {
    Map<String, String> params = base(user);
    JsonArray all = new JsonArray();
    all.add(asked);
    params.put("namedPolicies", all.toString());
    return params;
  }

  private static Map<String, String> remove(String user, String name) {
    Map<String, String> params = base(user);
    params.put("removeNamedPolicies", "[\"" + name + "\"]");
    return params;
  }

  private static Map<String, String> base(String user) {
    Map<String, String> params = new HashMap<>();
    params.put("clusterName", "c1");
    params.put("rangerServiceName", SERVICE);
    params.put("serviceType", "hdfs");
    params.put("storageUser", user);
    return params;
  }

  private JsonObject stored() {
    return ranger.policies.values().stream().filter(p -> NAME.equals(p.get("name").getAsString())).findFirst()
        .orElse(null);
  }

  @Test
  public void twoReleasesShareOnePolicyAndBothKeepAccess() throws Exception {
    assertEquals("COMPLETED", run(add("trino-analytics")).getStatus());
    assertEquals("COMPLETED", run(add("trino-finance")).getStatus());

    assertEquals(1, ranger.policies.size());
    assertEquals(Set.of("trino-analytics", "trino-finance"), RangerStoragePolicies.users(stored()));
  }

  @Test
  public void aSecondRunWritesNothing() throws Exception {
    run(add("trino-analytics"));
    long writes = ranger.writes();

    CommandReport again = run(add("trino-analytics"));

    assertEquals("COMPLETED", again.getStatus());
    assertEquals(writes, ranger.writes());
  }

  @Test
  public void removingTheFirstKeepsTheSecondAndTheLastDeletesThePolicy() throws Exception {
    run(add("trino-analytics"));
    run(add("trino-finance"));

    assertEquals("COMPLETED", run(remove("trino-analytics", NAME)).getStatus());
    assertEquals(Set.of("trino-finance"), RangerStoragePolicies.users(stored()));

    assertEquals("COMPLETED", run(remove("trino-finance", NAME)).getStatus());
    assertEquals(0, ranger.policies.size());
  }

  @Test
  public void aPolicyThatIsNotAKdpsStoragePolicyIsNeverTouched() throws Exception {
    long hand = ranger.add(SERVICE, NAME, Map.of("path", List.of("/warehouse/tablespace/managed/hive")),
        item(List.of("trino-analytics"), "read"));
    ranger.policies.get(hand).addProperty("description", "made by hand");

    assertEquals("FAILED", run(add("trino-finance")).getStatus());
    assertEquals("FAILED", run(remove("trino-analytics", NAME)).getStatus());
    assertEquals(0, ranger.writes());
  }

  @Test
  public void anAdministratorsPolicyOverTheSameFilesIsReportedPlainly() throws Exception {
    long admin = ranger.add(SERVICE, "hive warehouse", Map.of("path", List.of("/warehouse/tablespace/managed/hive")),
        item(List.of("hive"), "read"));
    ranger.policies.get(admin).getAsJsonObject("resources").getAsJsonObject("path").addProperty("isRecursive", true);

    CommandReport report = run(add("trino-analytics"));

    assertEquals("FAILED", report.getStatus());
    assertTrue(report.getStdErr(), report.getStdErr().contains("Ranger already has the policy 'hive warehouse'"));
  }

  @Test
  public void aPolicyCreatedMeanwhileByAnotherReleaseKeepsBothAccounts() throws Exception {
    ranger.beforeNextPost = () -> {
      long other = ranger.add(SERVICE, NAME, Map.of("path", List.of("/warehouse/tablespace/managed/hive")),
          item(List.of("trino-finance"), "read", "write", "execute"));
      JsonObject p = ranger.policies.get(other);
      p.addProperty("description", "Read and write under hdfs /warehouse/tablespace/managed/hive (KDPS storage)");
      p.getAsJsonObject("resources").getAsJsonObject("path").addProperty("isRecursive", true);
    };

    assertEquals("COMPLETED", run(add("trino-analytics")).getStatus());

    assertEquals(Set.of("trino-analytics", "trino-finance"), RangerStoragePolicies.users(stored()));
  }

  @Test
  public void anAccountLostToAConcurrentWriteIsAddedAgain() throws Exception {
    run(add("trino-finance"));
    ranger.afterNextPut = () -> {
      // Another release, writing from an older read, puts back the policy without trino-analytics.
      JsonObject p = stored();
      p.getAsJsonArray("policyItems").get(0).getAsJsonObject().add("users",
          JsonParser.parseString("[\"trino-finance\"]"));
    };

    assertEquals("COMPLETED", run(add("trino-analytics")).getStatus());

    assertTrue(RangerStoragePolicies.users(stored()).contains("trino-analytics"));
  }

  @Test
  public void aReleaseThatJoinsWhileTheLastLeavesKeepsThePolicy() throws Exception {
    run(add("trino-analytics"));
    ranger.afterNextPolicyRead = () -> {
      // Another release adds its account between the read and the deletion.
      stored().getAsJsonArray("policyItems").get(0).getAsJsonObject().add("users",
          JsonParser.parseString("[\"trino-analytics\",\"trino-finance\"]"));
    };

    assertEquals("COMPLETED", run(remove("trino-analytics", NAME)).getStatus());

    assertEquals(Set.of("trino-finance"), RangerStoragePolicies.users(stored()));
  }

  @Test
  public void aPolicyAnAdministratorChangedIsNeitherJoinedNorLeftButKeptAsItIs() throws Exception {
    run(add("trino-analytics"));
    JsonObject p = stored();
    p.add("denyPolicyItems", JsonParser.parseString(
        "[{\"groups\":[\"contractors\"],\"accesses\":[{\"type\":\"write\",\"isAllowed\":true}]}]"));
    p.getAsJsonArray("policyItems").add(JsonParser.parseString(
        "{\"users\":[\"alice\"],\"accesses\":[{\"type\":\"read\",\"isAllowed\":true}]}"));
    JsonObject before = p.deepCopy();
    long writes = ranger.writes();

    CommandReport join = run(add("trino-finance"));
    CommandReport leave = run(remove("trino-analytics", NAME));

    assertEquals("FAILED", join.getStatus());
    assertTrue(join.getStdErr(), join.getStdErr().contains("was changed outside KDPS"));
    assertEquals("FAILED", leave.getStatus());
    assertEquals(writes, ranger.writes());
    assertEquals(before, stored());
  }

  @Test
  public void aPolicyIsDeletedOnlyWhenItGivesNothingToAnyone() {
    JsonObject empty = policy(NAME, "trino-analytics", "read");
    empty.getAsJsonArray("policyItems").get(0).getAsJsonObject().add("users", new JsonArray());
    assertTrue(RangerStoragePolicies.unused(empty));

    JsonObject group = empty.deepCopy();
    group.getAsJsonArray("policyItems").get(0).getAsJsonObject().add("groups",
        JsonParser.parseString("[\"analysts\"]"));
    assertFalse(RangerStoragePolicies.unused(group));
    JsonObject deny = empty.deepCopy();
    deny.add("denyPolicyItems", JsonParser.parseString("[{\"roles\":[\"auditors\"]}]"));
    assertFalse(RangerStoragePolicies.unused(deny));
  }

  @Test
  public void accessesChangedByHandArePutRightAndNeverWidened() throws Exception {
    run(add("trino-analytics"));
    stored().getAsJsonArray("policyItems").get(0).getAsJsonObject().add("accesses",
        JsonParser.parseString("[{\"type\":\"read\",\"isAllowed\":true}]"));

    run(add("trino-analytics"));

    assertEquals(3, stored().getAsJsonArray("policyItems").get(0).getAsJsonObject().getAsJsonArray("accesses").size());
    assertEquals("FAILED", run(add("trino-analytics", policy(NAME, "trino-analytics", "read", "all"))).getStatus());
  }

  @Test
  public void theAccountShapeAndTheRequestAreCheckedServerSide() throws Exception {
    for (String user : new String[]{"hive", "Trino-ns", "trino_ns", "trino--ns", "a-very-long-account-name-beyond-32-chars"}) {
      assertEquals(user, "FAILED", run(add(user)).getStatus());
    }
    assertEquals("another user in the policy", "FAILED",
        run(add("trino-analytics", policy(NAME, "trino-finance", "read"))).getStatus());
    assertEquals("not a storage policy name", "FAILED",
        run(add("trino-analytics", policy("kdps:default/ns/rel: x", "trino-analytics", "read"))).getStatus());
    assertEquals("FAILED", run(remove("trino-analytics", "all - path")).getStatus());
    JsonObject unmarked = policy(NAME, "trino-analytics", "read");
    unmarked.addProperty("description", "(KDPS storage) not at the end");
    assertEquals("FAILED", run(add("trino-analytics", unmarked)).getStatus());
    assertEquals(0, ranger.writes());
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
