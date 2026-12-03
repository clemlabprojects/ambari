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

package org.apache.ambari.server.controller.internal;

import static org.apache.ambari.server.controller.internal.ServerActionProviderTestFixture.CLUSTER_NAME;
import static org.apache.ambari.server.controller.internal.ServerActionProviderTestFixture.CLUSTER_RESOURCE_ID;
import static org.apache.ambari.server.controller.internal.ServerActionProviderTestFixture.createRequest;
import static org.easymock.EasyMock.anyBoolean;
import static org.easymock.EasyMock.anyObject;
import static org.easymock.EasyMock.anyString;
import static org.easymock.EasyMock.capture;
import static org.easymock.EasyMock.eq;
import static org.easymock.EasyMock.expectLastCall;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

import java.util.HashMap;
import java.util.Map;

import org.apache.ambari.server.Role;
import org.apache.ambari.server.RoleCommand;
import org.apache.ambari.server.controller.spi.SystemException;
import org.apache.ambari.server.security.TestAuthenticationFactory;
import org.apache.ambari.server.security.authorization.AuthorizationException;
import org.apache.ambari.server.serveraction.polaris.EnsurePolarisCatalogAccessServerAction;
import org.apache.ambari.server.state.svccomphost.ServiceComponentHostServerActionEvent;
import org.easymock.Capture;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;

/**
 * {@code POST /clusters/{cluster}/polaris_catalog_access} acts with the Polaris administrator credentials Ambari
 * holds, so only cluster administrators of the named cluster may call it, and nothing is scheduled for anyone else.
 */
public class PolarisCatalogAccessResourceProviderTest {

  private static final String SECRET = "0123456789abcdef0123456789abcdef";

  private ServerActionProviderTestFixture fixture;

  @Before
  public void setUp() throws Exception {
    fixture = new ServerActionProviderTestFixture();
  }

  @After
  public void clearAuthentication() {
    SecurityContextHolder.getContext().setAuthentication(null);
  }

  @Test
  public void testClusterAdministratorGetsTheAccessScheduledWithWhatWasAsked() throws Exception {
    Map<String, String> params = schedule(TestAuthenticationFactory.createClusterAdministrator(), access());

    assertEquals(CLUSTER_NAME, params.get("clusterName"));
    assertEquals("trino-analytics", params.get("principalName"));
    assertEquals("trino_analytics", params.get("catalogName"));
    assertEquals(SECRET, params.get("principalClientSecret"));
    assertEquals("true", params.get("createCatalog"));
    assertEquals("s3://trino-analytics/warehouse/", params.get("baseLocation"));
    assertFalse(params.containsKey("revoke"));
  }

  @Test
  public void testTheRequestCannotNameAPolarisEndpoint() throws Exception {
    // The administrator credentials go to the cluster's own Polaris only: an endpoint in the request is not passed on.
    Map<String, Object> properties = access();
    properties.put("PolarisCatalogAccess/restUri", "https://elsewhere.example.com/api/catalog");
    properties.put("PolarisCatalogAccess/managementUri", "https://elsewhere.example.com/api/management/v1");

    Map<String, String> params = schedule(TestAuthenticationFactory.createAdministrator(), properties);

    assertFalse(params.containsKey("restUri"));
    assertFalse(params.containsKey("managementUri"));
  }

  @Test
  public void testARevokeNeedsNeitherSecretNorCatalog() throws Exception {
    Map<String, Object> properties = new HashMap<>();
    properties.put("Clusters/cluster_name", CLUSTER_NAME);
    properties.put("PolarisCatalogAccess/principalName", "trino-analytics");
    properties.put("PolarisCatalogAccess/revoke", "true");

    Map<String, String> params = schedule(TestAuthenticationFactory.createAdministrator(), properties);

    assertEquals("true", params.get("revoke"));
    assertFalse(params.containsKey("principalClientSecret"));
  }

  @Test
  public void testClusterUserIsRefused() throws Exception {
    assertRefused(TestAuthenticationFactory.createClusterUser());
  }

  @Test
  public void testClusterOperatorIsRefused() throws Exception {
    assertRefused(TestAuthenticationFactory.createClusterOperator());
  }

  @Test
  public void testServiceAdministratorIsRefused() throws Exception {
    assertRefused(TestAuthenticationFactory.createServiceAdministrator());
  }

  @Test
  public void testAdministratorOfAnotherClusterIsRefused() throws Exception {
    assertRefused(TestAuthenticationFactory.createClusterAdministrator("otherAdmin", CLUSTER_RESOURCE_ID + 1));
  }

  @Test
  public void testUnauthenticatedCallerIsRefused() throws Exception {
    assertRefused(null);
  }

  @Test
  public void testAnAccessWithoutSecretIsRefusedWithoutScheduling() throws Exception {
    Map<String, Object> properties = access();
    properties.remove("PolarisCatalogAccess/principalClientSecret");
    assertInvalid(properties, "principalClientSecret is required");
  }

  @Test
  public void testDropCatalogWithoutRevokeIsRefusedWithoutScheduling() throws Exception {
    Map<String, Object> properties = access();
    properties.put("PolarisCatalogAccess/dropCatalog", "true");
    assertInvalid(properties, "dropCatalog applies to a revoke only");
  }

  @Test
  public void testDropCatalogNeedsTheCatalog() throws Exception {
    Map<String, Object> properties = new HashMap<>();
    properties.put("Clusters/cluster_name", CLUSTER_NAME);
    properties.put("PolarisCatalogAccess/principalName", "trino-analytics");
    properties.put("PolarisCatalogAccess/revoke", "true");
    properties.put("PolarisCatalogAccess/dropCatalog", "true");
    assertInvalid(properties, "catalogName is required");
  }

  /** Runs the request as {@code authentication} and returns the parameters handed to the server action. */
  @SuppressWarnings("unchecked")
  private Map<String, String> schedule(Authentication authentication, Map<String, Object> properties)
      throws Exception {
    Capture<Map<String, String>> commandParams = Capture.newInstance();
    fixture.stage.addServerActionCommand(eq(EnsurePolarisCatalogAccessServerAction.class.getName()), anyString(),
        anyObject(Role.class), anyObject(RoleCommand.class), anyString(),
        anyObject(ServiceComponentHostServerActionEvent.class), capture(commandParams), anyString(),
        anyObject(Map.class), anyObject(Integer.class), anyBoolean(), anyBoolean());
    expectLastCall();
    fixture.expectOneRequestScheduled();
    fixture.replayAndInject(PolarisCatalogAccessResourceProvider.class, null);
    SecurityContextHolder.getContext().setAuthentication(authentication);

    new PolarisCatalogAccessResourceProvider(fixture.controller).createResources(createRequest(properties));

    fixture.verifyScheduling();
    return commandParams.getValue();
  }

  private void assertRefused(Authentication authentication) throws Exception {
    fixture.replayAndInject(PolarisCatalogAccessResourceProvider.class, null);
    SecurityContextHolder.getContext().setAuthentication(authentication);

    try {
      new PolarisCatalogAccessResourceProvider(fixture.controller).createResources(createRequest(access()));
      fail("Expected the Polaris catalog access to be refused");
    } catch (AuthorizationException expected) {
      // refused before anything is scheduled
    }
    fixture.verifyScheduling();
  }

  private void assertInvalid(Map<String, Object> properties, String message) throws Exception {
    fixture.replayAndInject(PolarisCatalogAccessResourceProvider.class, null);
    SecurityContextHolder.getContext().setAuthentication(TestAuthenticationFactory.createAdministrator());

    try {
      new PolarisCatalogAccessResourceProvider(fixture.controller).createResources(createRequest(properties));
      fail("Expected: " + message);
    } catch (SystemException expected) {
      assertEquals(message, expected.getMessage());
    }
    fixture.verifyScheduling();
  }

  private static Map<String, Object> access() {
    Map<String, Object> properties = new HashMap<>();
    properties.put("Clusters/cluster_name", CLUSTER_NAME);
    properties.put("PolarisCatalogAccess/principalName", "trino-analytics");
    properties.put("PolarisCatalogAccess/catalogName", "trino_analytics");
    properties.put("PolarisCatalogAccess/principalClientSecret", SECRET);
    properties.put("PolarisCatalogAccess/createCatalog", "true");
    properties.put("PolarisCatalogAccess/baseLocation", "s3://trino-analytics/warehouse/");
    return properties;
  }
}
