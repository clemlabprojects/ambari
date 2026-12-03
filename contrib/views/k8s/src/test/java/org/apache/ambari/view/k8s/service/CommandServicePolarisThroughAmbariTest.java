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

package org.apache.ambari.view.k8s.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.google.gson.JsonParser;
import org.apache.ambari.view.k8s.utils.AmbariActionClient;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * On an Ambari-managed cluster the Polaris administrator's password cannot be read through the Ambari REST API, which
 * answers a reference to it. The Polaris step therefore asks the Ambari server to act: it sends what to provision and
 * the secret it chose for the principal, never an endpoint or an administrator, and reads back the client id.
 */
class CommandServicePolarisThroughAmbariTest {

    private static PolarisProvisioningService.Request request() {
        PolarisProvisioningService.Request req = new PolarisProvisioningService.Request();
        req.restUri = "https://master01.example.com:8443/api/catalog";
        req.managementUri = "https://master01.example.com:8443/api/management/v1";
        req.adminClientId = "root";
        req.principalName = "trino-analytics";
        req.principalRoleName = "trino-analytics-role";
        req.catalogName = "trino-analytics";
        req.catalogRoleName = "content-admin";
        req.createCatalog = true;
        req.baseLocation = "s3://trino-analytics/warehouse/";
        req.allowedLocations = List.of("s3://trino-analytics/");
        req.s3Endpoint = "http://s3g.example.com:9878";
        req.s3Region = "us-east-1";
        req.s3PathStyleAccess = true;
        req.stsUnavailable = true;
        req.s3AccessKeyId = "trino-analytics@EXAMPLE.COM";
        req.s3SecretAccessKey = "s3-secret";
        return req;
    }

    private static AmbariActionClient ambariAnswering(String structuredOut) throws Exception {
        AmbariActionClient ambari = mock(AmbariActionClient.class);
        when(ambari.submitPolarisCatalogAccess(any(), any(), anyString())).thenReturn(11);
        when(ambari.waitUntilComplete(anyInt(), anyLong(), any())).thenReturn(true);
        when(ambari.taskStructuredOut(11)).thenReturn(
                Optional.of(JsonParser.parseString(structuredOut).getAsJsonObject()));
        return ambari;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> submitted(AmbariActionClient ambari) throws Exception {
        ArgumentCaptor<Map<String, String>> properties = ArgumentCaptor.forClass(Map.class);
        verify(ambari).submitPolarisCatalogAccess(properties.capture(), any(), anyString());
        return properties.getValue();
    }

    @Test
    void theSecretPolarisIsGivenIsTheOneWrittenToTheReleasesSecret() throws Exception {
        AmbariActionClient ambari = ambariAnswering("{\"clientId\":\"00000000000000a1\",\"principalCreated\":true,"
                + "\"catalogCreated\":true,\"grantsApplied\":true}");

        PolarisProvisioningService.Result res =
                CommandService.polarisAccessThroughAmbari(ambari, request(), "analytics", null);

        Map<String, String> sent = submitted(ambari);
        assertTrue(sent.get("principalClientSecret").matches("^[0-9a-f]{32}$"));
        assertEquals(sent.get("principalClientSecret"), res.clientSecret);
        assertEquals("00000000000000a1", res.clientId);
        assertTrue(res.principalCreated && res.catalogCreated && res.grantsApplied);
        assertEquals("trino-analytics", sent.get("principalName"));
        assertEquals("true", sent.get("createCatalog"));
        assertEquals("s3://trino-analytics/warehouse/", sent.get("baseLocation"));
        assertEquals("s3://trino-analytics/", sent.get("allowedLocations"));
        assertEquals("http://s3g.example.com:9878", sent.get("s3Endpoint"));
        assertEquals("s3-secret", sent.get("s3SecretAccessKey"));
    }

    @Test
    void neitherAnEndpointNorAnAdministratorIsSent() throws Exception {
        AmbariActionClient ambari = ambariAnswering("{\"clientId\":\"00000000000000a1\"}");

        CommandService.polarisAccessThroughAmbari(ambari, request(), "analytics", null);

        Map<String, String> sent = submitted(ambari);
        assertFalse(sent.values().stream().anyMatch(v -> v != null && v.contains("master01.example.com")));
        assertFalse(sent.containsValue("root"));
    }

    @Test
    void aReplayKeepsTheSecretTheReleaseAlreadyHolds() throws Exception {
        // Nothing restarts the pods of a redeployed release, so a new secret would lock them out of Polaris.
        String held = "0123456789abcdef0123456789abcdef";
        AmbariActionClient ambari = ambariAnswering("{\"clientId\":\"a\"}");

        PolarisProvisioningService.Result res =
                CommandService.polarisAccessThroughAmbari(ambari, request(), "analytics", held);

        assertEquals(held, submitted(ambari).get("principalClientSecret"));
        assertEquals(held, res.clientSecret);
    }

    @Test
    void aHeldSecretPolarisWouldRefuseIsReplacedAndFirstInstallsDiffer() throws Exception {
        AmbariActionClient ambari = ambariAnswering("{\"clientId\":\"a\"}");
        String replaced = CommandService.polarisAccessThroughAmbari(ambari, request(), "analytics",
                "Not-A-Polaris-Secret").clientSecret;
        String first = CommandService.polarisAccessThroughAmbari(
                ambariAnswering("{\"clientId\":\"a\"}"), request(), "analytics", null).clientSecret;

        assertTrue(replaced.matches("^[0-9a-f]{32}$"));
        assertTrue(first.matches("^[0-9a-f]{32}$"));
        assertFalse(first.equals(replaced));
    }

    @Test
    void attachingToAnExistingCatalogSendsNoStorage() throws Exception {
        AmbariActionClient ambari = ambariAnswering("{\"clientId\":\"00000000000000a1\"}");
        PolarisProvisioningService.Request req = request();
        req.createCatalog = false;

        CommandService.polarisAccessThroughAmbari(ambari, req, "analytics", null);

        Map<String, String> sent = submitted(ambari);
        assertFalse(sent.containsKey("createCatalog"));
        assertFalse(sent.containsKey("s3SecretAccessKey"));
    }

    @Test
    void grantsPolarisRefusedAreReportedSoTheRangerStepIsQueued() throws Exception {
        AmbariActionClient ambari = ambariAnswering("{\"clientId\":\"00000000000000a1\",\"grantsApplied\":false,"
                + "\"warning\":\"Polaris role grants were refused\"}");

        PolarisProvisioningService.Result res =
                CommandService.polarisAccessThroughAmbari(ambari, request(), "analytics", null);

        assertFalse(res.grantsApplied);
        assertEquals("Polaris role grants were refused", res.warning);
    }

    @Test
    void aFailedAmbariRequestFailsTheStepWithWhatTheTaskSaid() throws Exception {
        AmbariActionClient ambari = mock(AmbariActionClient.class);
        when(ambari.submitPolarisCatalogAccess(any(), any(), anyString())).thenReturn(12);
        when(ambari.waitUntilComplete(anyInt(), anyLong(), any())).thenReturn(false);
        when(ambari.getRequestStatus(12)).thenReturn("FAILED");
        when(ambari.failureDetail(12)).thenReturn("Polaris rejected the administrator credentials of polaris-env");

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> CommandService.polarisAccessThroughAmbari(ambari, request(), "analytics", null));

        assertTrue(failure.getMessage().contains("Ambari request 12 ended FAILED"));
        assertTrue(failure.getMessage().contains("Polaris rejected the administrator credentials"));
    }

    @Test
    void anAnswerWithoutClientIdFailsTheStep() throws Exception {
        AmbariActionClient ambari = ambariAnswering("{}");

        assertThrows(IllegalStateException.class,
                () -> CommandService.polarisAccessThroughAmbari(ambari, request(), "analytics", null));
    }

    @Test
    void aRevokeAsksForThePrincipalAndForTheCatalogOnlyWhenTold() throws Exception {
        AmbariActionClient ambari = ambariAnswering("{\"principalRemoved\":true,\"catalogDropped\":false}");

        PolarisProvisioningService.Result res =
                CommandService.polarisRevokeThroughAmbari(ambari, request(), false, "analytics");

        Map<String, String> sent = submitted(ambari);
        assertEquals("true", sent.get("revoke"));
        assertEquals("trino-analytics", sent.get("principalName"));
        assertFalse(sent.containsKey("dropCatalog"));
        assertFalse(sent.containsKey("principalClientSecret"));
        assertTrue(res.principalCreated);
        assertFalse(res.catalogCreated);

        AmbariActionClient dropping = ambariAnswering("{\"principalRemoved\":false,\"catalogDropped\":true}");
        PolarisProvisioningService.Result dropped =
                CommandService.polarisRevokeThroughAmbari(dropping, request(), true, "analytics");

        assertEquals("true", submitted(dropping).get("dropCatalog"));
        assertTrue(dropped.catalogCreated);
    }

    @Test
    void ambarisReferenceToAPasswordIsNotACredential() {
        assertTrue(CommandService.isAmbariSecretReference("SECRET:polaris-env:12:polaris_admin_password"));
        assertTrue(CommandService.isAmbariSecretReference("  SECRET:polaris-env:12:polaris_admin_password"));
        assertFalse(CommandService.isAmbariSecretReference("s3cret"));
        assertFalse(CommandService.isAmbariSecretReference(null));
    }
}
