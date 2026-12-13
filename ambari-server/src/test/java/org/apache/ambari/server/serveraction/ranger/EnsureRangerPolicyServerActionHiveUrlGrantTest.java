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

import static org.apache.ambari.server.serveraction.ranger.FakeRangerAdmin.grantees;
import static org.apache.ambari.server.serveraction.ranger.FakeRangerAdmin.values;
import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.replay;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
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

import com.google.gson.JsonObject;

/**
 * The KDPS view's Hive grant on the warehouse locations, as it reaches {@link EnsureRangerPolicyServerAction} on a
 * managed cluster: the action looks the policy up by name inside a URL path, where Ranger's Tomcat refuses an
 * encoded '/' (the in-memory Ranger refuses it the same way). The name is the one the view gives it
 * ({@code CommandService.hivePolicyName}, release "trino" of namespace "analytics" on the default cluster).
 */
public class EnsureRangerPolicyServerActionHiveUrlGrantTest {

  private static final String HIVE = "c1_hive";
  private static final String NAME = "kdps:default:analytics:trino: hive-url";
  private static final String WAREHOUSE = "{\"url\":[\"hdfs://ns1/warehouse/tablespace/managed/hive\","
      + "\"hdfs://ns1/warehouse/tablespace/managed/hive/*\"]}";

  private FakeRangerAdmin ranger;

  @Before
  public void startRanger() throws Exception {
    ranger = new FakeRangerAdmin();
  }

  @After
  public void stopRanger() {
    ranger.close();
  }

  @Test
  public void theWarehouseGrantIsCreatedThenFoundByItsName() throws Exception {
    CommandReport first = run(grant(NAME));
    CommandReport second = run(grant(NAME));

    assertEquals(first.getStdErr(), "COMPLETED", first.getStatus());
    assertEquals(second.getStdErr(), "COMPLETED", second.getStatus());
    JsonObject policy = ranger.byName(HIVE, NAME);
    assertNotNull(policy);
    assertEquals(1, ranger.policies.size());
    assertEquals(List.of("hdfs://ns1/warehouse/tablespace/managed/hive",
        "hdfs://ns1/warehouse/tablespace/managed/hive/*"), values(policy, "url"));
    assertEquals(List.of(List.of("trino-analytics")), grantees(policy, "write"));
    assertTrue(ranger.requests.toString(),
        ranger.requests.contains("GET /service/public/v2/api/service/" + HIVE + "/policy/" + NAME));
  }

  @Test
  public void aNameWithASlashIsWhatRangerRefuses() throws Exception {
    CommandReport report = run(grant("kdps:default/analytics/trino: hive-url"));

    assertEquals("FAILED", report.getStatus());
    assertTrue(report.getStdErr(), report.getStdErr().contains("HTTP 400"));
    assertEquals(0, ranger.writes());
  }

  private Map<String, String> grant(String name) {
    Map<String, String> params = new HashMap<>();
    params.put("clusterName", "c1");
    params.put("rangerServiceName", HIVE);
    params.put("userName", "trino-analytics");
    params.put("accessTypes", "read,write");
    params.put("resourcesJson", WAREHOUSE);
    params.put("policyNameHint", name);
    params.put("timeoutSeconds", "5");
    return params;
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
