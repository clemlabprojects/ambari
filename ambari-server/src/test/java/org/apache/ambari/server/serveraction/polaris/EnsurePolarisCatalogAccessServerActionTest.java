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

package org.apache.ambari.server.serveraction.polaris;

import static org.easymock.EasyMock.createNiceMock;
import static org.easymock.EasyMock.expect;
import static org.easymock.EasyMock.replay;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.apache.ambari.server.actionmanager.HostRoleCommand;
import org.apache.ambari.server.agent.CommandReport;
import org.apache.ambari.server.agent.ExecutionCommand;
import org.apache.ambari.server.controller.AmbariManagementController;
import org.apache.ambari.server.state.Cluster;
import org.apache.ambari.server.state.Clusters;
import org.apache.ambari.server.state.Config;
import org.apache.ambari.server.state.Service;
import org.apache.ambari.server.state.ServiceComponent;
import org.apache.ambari.server.state.ServiceComponentHost;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * A release gets its own principal on a catalog of the cluster's Polaris, with the administrator of
 * {@code polaris-env} and at the endpoint the cluster's configuration gives; a second run converges on the same
 * objects, and a revoke takes the principal back.
 */
public class EnsurePolarisCatalogAccessServerActionTest {

  private static final String PRINCIPAL = "trino-analytics";
  private static final String CATALOG = "trino_analytics";
  private static final String SECRET = "0123456789abcdef0123456789abcdef";
  private static final String OTHER_SECRET = "fedcba9876543210fedcba9876543210";

  private FakePolaris polaris;
  private String adminPassword = FakePolaris.ADMIN_SECRET;
  private boolean realmHeaderRequired;

  @Before
  public void startPolaris() throws Exception {
    polaris = new FakePolaris();
  }

  @After
  public void stopPolaris() {
    polaris.close();
  }

  @Test
  public void theReleaseGetsItsCatalogItsPrincipalAndTheSecretItChose() throws Exception {
    CommandReport report = run(access(SECRET));

    assertEquals(report.getStdErr(), "COMPLETED", report.getStatus());
    JsonObject out = JsonParser.parseString(report.getStructuredOut()).getAsJsonObject();
    assertTrue(out.get("principalCreated").getAsBoolean());
    assertTrue(out.get("catalogCreated").getAsBoolean());
    assertTrue(out.get("grantsApplied").getAsBoolean());
    assertEquals(polaris.principals.get(PRINCIPAL), out.get("clientId").getAsString());
    assertEquals("the secret is the one the caller chose, not one Polaris made up", SECRET,
        polaris.secrets.get(PRINCIPAL));
    assertFalse("no secret travels back", report.getStructuredOut().contains(SECRET));
    assertFalse(report.getStdOut().contains(SECRET) || report.getStdOut().contains(FakePolaris.ADMIN_SECRET));

    JsonObject catalog = polaris.catalogs.get(CATALOG);
    assertEquals("s3://trino-analytics/warehouse/",
        catalog.getAsJsonObject("properties").get("default-base-location").getAsString());
    assertEquals("an engine drops a table with its files, which Polaris only does when the catalog allows it",
        "true", catalog.getAsJsonObject("properties").get("polaris.config.drop-with-purge.enabled").getAsString());
    JsonObject storage = catalog.getAsJsonObject("storageConfigInfo");
    assertEquals("http://s3g.example.com:9878", storage.get("endpoint").getAsString());
    assertTrue(storage.get("stsUnavailable").getAsBoolean());
    assertEquals("s3://trino-analytics/", storage.getAsJsonArray("allowedLocations").get(0).getAsString());
    assertEquals("AKIA1", catalog.getAsJsonObject("properties").get("s3.access-key-id").getAsString());

    assertTrue(polaris.assignments.contains(PRINCIPAL + "->" + PRINCIPAL + "-role"));
    assertTrue(polaris.assignments.contains(PRINCIPAL + "-role->" + CATALOG + "/content-admin"));
    assertEquals(Set.of("CATALOG_MANAGE_CONTENT"), polaris.catalogRoles.get(CATALOG + "/content-admin"));
  }

  @Test
  public void aSecondRunKeepsTheObjectsAndSetsTheNewSecret() throws Exception {
    run(access(SECRET));
    String clientId = polaris.principals.get(PRINCIPAL);
    JsonObject catalog = polaris.catalogs.get(CATALOG);

    CommandReport report = run(access(OTHER_SECRET));

    assertEquals(report.getStdErr(), "COMPLETED", report.getStatus());
    JsonObject out = JsonParser.parseString(report.getStructuredOut()).getAsJsonObject();
    assertFalse(out.get("principalCreated").getAsBoolean());
    assertFalse(out.get("catalogCreated").getAsBoolean());
    assertEquals("the principal keeps its client id", clientId, out.get("clientId").getAsString());
    assertEquals(OTHER_SECRET, polaris.secrets.get(PRINCIPAL));
    assertEquals(1, polaris.principals.size());
    assertEquals(1, polaris.catalogs.size());
    assertTrue("an existing catalog is left exactly as it is", catalog == polaris.catalogs.get(CATALOG));
  }

  @Test
  public void anExistingCatalogIsAttachedToWithoutBeingCreated() throws Exception {
    Map<String, String> params = access(SECRET);
    params.remove("createCatalog");
    params.remove("baseLocation");

    CommandReport report = run(params);

    assertEquals(report.getStdErr(), "COMPLETED", report.getStatus());
    assertTrue(polaris.catalogs.isEmpty());
    assertTrue(polaris.principals.containsKey(PRINCIPAL));
  }

  @Test
  public void grantsRefusedBecauseRangerAuthorizesAreReportedNotFailed() throws Exception {
    polaris.rangerAuthorizes = true;

    CommandReport report = run(access(SECRET));

    assertEquals(report.getStdErr(), "COMPLETED", report.getStatus());
    JsonObject out = JsonParser.parseString(report.getStructuredOut()).getAsJsonObject();
    assertFalse(out.get("grantsApplied").getAsBoolean());
    assertTrue(out.get("warning").getAsString().contains("Ranger"));
    assertEquals("the credential is set all the same", SECRET, polaris.secrets.get(PRINCIPAL));
  }

  @Test
  public void aWrongAdministratorPasswordFailsWithoutWritingAnything() throws Exception {
    adminPassword = "stale";

    CommandReport report = run(access(SECRET));

    assertEquals("FAILED", report.getStatus());
    assertTrue(report.getStdErr(), report.getStdErr().contains("polaris_admin_password"));
    assertEquals(0, polaris.writes());
  }

  @Test
  public void aPolarisThatRefusesTheCredentialResetFailsTheAction() throws Exception {
    polaris.resetDisabled = true;

    CommandReport report = run(access(SECRET));

    assertEquals("FAILED", report.getStatus());
    assertTrue(report.getStdErr(), report.getStdErr().contains("ENABLE_CREDENTIAL_RESET"));
  }

  @Test
  public void aSecretPolarisWouldRefuseIsRefusedBeforeAnyCall() throws Exception {
    CommandReport report = run(access("not-hex"));

    assertEquals("FAILED", report.getStatus());
    assertEquals(0, polaris.requests.size());
  }

  @Test
  public void theRealmHeaderIsSentOnlyWhenTheServerRequiresIt() throws Exception {
    run(access(SECRET));
    assertNull(polaris.realmHeaders.get(0));

    polaris.realmHeaders.clear();
    realmHeaderRequired = true;
    run(access(OTHER_SECRET));

    assertEquals(FakePolaris.REALM, polaris.realmHeaders.get(0));
  }

  @Test
  public void aRevokeRemovesThePrincipalAndKeepsTheCatalog() throws Exception {
    run(access(SECRET));

    CommandReport report = run(revoke(false));

    assertEquals(report.getStdErr(), "COMPLETED", report.getStatus());
    JsonObject out = JsonParser.parseString(report.getStructuredOut()).getAsJsonObject();
    assertTrue(out.get("principalRemoved").getAsBoolean());
    assertFalse(out.get("catalogDropped").getAsBoolean());
    assertTrue(polaris.principals.isEmpty());
    assertTrue(polaris.principalRoles.isEmpty());
    assertTrue(polaris.catalogs.containsKey(CATALOG));
  }

  @Test
  public void aRevokeOfWhatIsAlreadyGoneCompletes() throws Exception {
    CommandReport report = run(revoke(false));

    assertEquals(report.getStdErr(), "COMPLETED", report.getStatus());
    assertFalse(JsonParser.parseString(report.getStructuredOut()).getAsJsonObject()
        .get("principalRemoved").getAsBoolean());
  }

  @Test
  public void aRevokeDropsTheCatalogWhenAskedAndSaysWhenItCannot() throws Exception {
    run(access(SECRET));
    polaris.nonEmptyCatalogs.add(CATALOG);

    JsonObject kept = JsonParser.parseString(run(revoke(true)).getStructuredOut()).getAsJsonObject();

    assertFalse(kept.get("catalogDropped").getAsBoolean());
    assertTrue(kept.get("warning").getAsString().contains("namespaces or tables"));
    assertTrue(polaris.catalogs.containsKey(CATALOG));

    polaris.nonEmptyCatalogs.clear();
    JsonObject dropped = JsonParser.parseString(run(revoke(true)).getStructuredOut()).getAsJsonObject();

    assertTrue(dropped.get("catalogDropped").getAsBoolean());
    assertTrue(polaris.catalogs.isEmpty());
  }

  @Test
  public void aClusterWithoutPolarisFailsWithoutCallingAnything() throws Exception {
    CommandReport report = run(access(SECRET), false);

    assertEquals("FAILED", report.getStatus());
    assertTrue(report.getStdErr(), report.getStdErr().contains("POLARIS service is not installed"));
    assertEquals(0, polaris.requests.size());
  }

  private static Map<String, String> access(String secret) {
    Map<String, String> params = new HashMap<>();
    params.put("clusterName", "c1");
    params.put("principalName", PRINCIPAL);
    params.put("catalogName", CATALOG);
    params.put("principalClientSecret", secret);
    params.put("createCatalog", "true");
    params.put("baseLocation", "s3://trino-analytics/warehouse/");
    params.put("allowedLocations", "s3://trino-analytics/");
    params.put("s3Endpoint", "http://s3g.example.com:9878");
    params.put("s3AccessKeyId", "AKIA1");
    params.put("s3SecretAccessKey", "s3-secret");
    return params;
  }

  private static Map<String, String> revoke(boolean dropCatalog) {
    Map<String, String> params = new HashMap<>();
    params.put("clusterName", "c1");
    params.put("principalName", PRINCIPAL);
    params.put("catalogName", CATALOG);
    params.put("revoke", "true");
    if (dropCatalog) {
      params.put("dropCatalog", "true");
    }
    return params;
  }

  private CommandReport run(Map<String, String> commandParams) throws Exception {
    return run(commandParams, true);
  }

  /** Runs the action for cluster c1, whose Polaris, when it has one, is the in-memory one. */
  private CommandReport run(Map<String, String> commandParams, boolean polarisInstalled) throws Exception {
    Cluster cluster = createNiceMock(Cluster.class);
    Config env = createNiceMock(Config.class);
    Config application = createNiceMock(Config.class);
    ServiceComponent component = createNiceMock(ServiceComponent.class);
    Service service = createNiceMock(Service.class);
    if (polarisInstalled) {
      Map<String, String> envProperties = new HashMap<>();
      envProperties.put("polaris_admin_username", FakePolaris.ADMIN);
      envProperties.put("polaris_admin_password", adminPassword);
      envProperties.put("polaris_ssl_enabled", "false");
      expect(env.getProperties()).andReturn(envProperties).anyTimes();
      Map<String, String> applicationProperties = new HashMap<>();
      applicationProperties.put("quarkus.http.port", String.valueOf(polaris.port()));
      applicationProperties.put("polaris.realm-context.realms", FakePolaris.REALM + ",OTHER");
      applicationProperties.put("polaris.realm-context.header-name", "Polaris-Realm");
      applicationProperties.put("polaris.realm-context.require-header", String.valueOf(realmHeaderRequired));
      expect(application.getProperties()).andReturn(applicationProperties).anyTimes();
      Map<String, ServiceComponentHost> hosts = new HashMap<>();
      for (String host : Arrays.asList("127.0.0.1", "zz-second-host.example.com")) {
        hosts.put(host, createNiceMock(ServiceComponentHost.class));
      }
      expect(component.getServiceComponentHosts()).andReturn(hosts).anyTimes();
      expect(service.getServiceComponent("POLARIS_SERVER")).andReturn(component).anyTimes();
      expect(cluster.getService("POLARIS")).andReturn(service).anyTimes();
      expect(cluster.getDesiredConfigByType("polaris-env")).andReturn(env).anyTimes();
      expect(cluster.getDesiredConfigByType("polaris-application-properties")).andReturn(application).anyTimes();
    }
    Clusters clusters = createNiceMock(Clusters.class);
    expect(clusters.getCluster("c1")).andReturn(cluster).anyTimes();
    AmbariManagementController controller = createNiceMock(AmbariManagementController.class);
    expect(controller.getClusters()).andReturn(clusters).anyTimes();
    HostRoleCommand hostRoleCommand = createNiceMock(HostRoleCommand.class);
    replay(env, application, component, service, cluster, clusters, controller, hostRoleCommand);

    EnsurePolarisCatalogAccessServerAction action = new EnsurePolarisCatalogAccessServerAction();
    Field field = EnsurePolarisCatalogAccessServerAction.class.getDeclaredField("managementController");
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
