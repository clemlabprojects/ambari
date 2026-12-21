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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;

import org.apache.ambari.view.k8s.dto.security.OidcConfig;
import org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO;
import org.junit.jupiter.api.Test;

/**
 * An OIDC security profile for a provider that is not Keycloak. Oracle Access Manager is the case it was written
 * for: its issuer ends in /oauth2 while its discovery document is served at the host's root, so Trino cannot read
 * it and takes the endpoints from the profile; its keys are not at Keycloak's address; and the audience of its
 * access tokens is a resource server, not the client.
 */
class CommandServiceExternalOidcProviderTest {

    private static final String HOST = "https://sso.example.com:443";

    private static SecurityConfigDTO profile(String source) {
        SecurityConfigDTO cfg = new SecurityConfigDTO();
        cfg.mode = "oidc";
        cfg.oidc = new OidcConfig();
        cfg.oidc.source = source;
        cfg.oidc.issuerUrl = HOST + "/oauth2";
        return cfg;
    }

    private static SecurityConfigDTO oracleAccessManager() {
        SecurityConfigDTO cfg = profile("external");
        cfg.oidc.jwksUri = HOST + "/oauth2/rest/security";
        cfg.oidc.authorizationUrl = " " + HOST + "/oauth2/rest/authorize ";
        cfg.oidc.tokenUrl = HOST + "/oauth2/rest/token";
        cfg.oidc.discoveryUri = HOST + "/.well-known/openid-configuration";
        cfg.oidc.audience = "RESSOURCEPORTAL";
        return cfg;
    }

    @Test
    void theProvidersEndpointsKeysDiscoveryAndAudienceReachTheChart() {
        Map<String, String> values = CommandService.externalOidcProviderValues(oracleAccessManager());

        assertEquals(HOST + "/oauth2/rest/security", values.get("global.security.auth.oidc.jwksUri"));
        assertEquals(HOST + "/oauth2/rest/authorize", values.get("global.security.auth.oidc.authorizationUrl"));
        assertEquals(HOST + "/oauth2/rest/token", values.get("global.security.auth.oidc.tokenUrl"));
        assertEquals(HOST + "/.well-known/openid-configuration", values.get("global.security.auth.oidc.discoveryUri"));
        assertEquals("RESSOURCEPORTAL", values.get("global.security.auth.oidc.audience"));
    }

    @Test
    void aKeycloakStyleProviderLeavesThemAllEmpty() {
        Map<String, String> values = CommandService.externalOidcProviderValues(profile("external"));

        assertEquals(6, values.size());
        assertEquals("public", values.remove("global.security.auth.oidc.clientType"));
        assertTrue(values.values().stream().allMatch(String::isEmpty), values.toString());
    }

    @Test
    void aProfileMovedBackToTheManagedKeycloakClearsWhatItHeld() {
        // The fields are hidden for the internal source but may still hold what was typed before.
        SecurityConfigDTO cfg = oracleAccessManager();
        cfg.oidc.source = "internal";

        Map<String, String> values = CommandService.externalOidcProviderValues(cfg);

        assertEquals(6, values.size());
        assertEquals("public", values.remove("global.security.auth.oidc.clientType"));
        assertTrue(values.values().stream().allMatch(String::isEmpty), values.toString());
    }

    @Test
    void aProfileThatDoesNotSignInWithOidcWritesNothing() {
        SecurityConfigDTO cfg = oracleAccessManager();
        cfg.mode = "ldap";

        assertTrue(CommandService.externalOidcProviderValues(cfg).isEmpty());
        assertTrue(CommandService.externalOidcProviderValues(null).isEmpty());
    }

    @Test
    void theSigningKeysAloneAreEnoughForAProviderWhoseDiscoveryTrinoCanRead() {
        SecurityConfigDTO cfg = profile("external");
        cfg.oidc.jwksUri = HOST + "/keys";

        Map<String, String> values = CommandService.externalOidcProviderValues(cfg);

        assertEquals(HOST + "/keys", values.get("global.security.auth.oidc.jwksUri"));
        assertEquals("", values.get("global.security.auth.oidc.authorizationUrl"));
    }

    @Test
    void endpointsGivenInPartAreRefusedBeforeTheDeploy() {
        SecurityConfigDTO onlyOne = oracleAccessManager();
        onlyOne.oidc.tokenUrl = "";
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> CommandService.externalOidcProviderValues(onlyOne));
        assertTrue(refused.getMessage().contains("go together"), refused.getMessage());

        SecurityConfigDTO withoutKeys = oracleAccessManager();
        withoutKeys.oidc.jwksUri = null;
        assertThrows(IllegalArgumentException.class, () -> CommandService.externalOidcProviderValues(withoutKeys));
    }

    @Test
    void theSignInOfAWebApplicationRunsInTheBrowserUnlessTheProfileSaysOnTheServer() {
        assertEquals("public", CommandService.externalOidcProviderValues(oracleAccessManager())
                .get("global.security.auth.oidc.clientType"));
        SecurityConfigDTO onTheServer = oracleAccessManager();
        onTheServer.oidc.clientType = " Confidential ";
        assertEquals("confidential", CommandService.externalOidcProviderValues(onTheServer)
                .get("global.security.auth.oidc.clientType"));
    }

    @Test
    void aKeycloakThatKdpsRegistersClientsInKeepsTheBrowserSignIn() {
        SecurityConfigDTO internal = profile("internal");
        internal.oidc.clientType = "confidential";   // left over from the profile's time as an external one
        assertEquals("public", CommandService.externalOidcProviderValues(internal)
                .get("global.security.auth.oidc.clientType"));
    }

    @Test
    void anUnknownSignInModeIsRefusedByName() {
        SecurityConfigDTO cfg = oracleAccessManager();
        cfg.oidc.clientType = "hybrid";
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> CommandService.externalOidcProviderValues(cfg));
        assertTrue(refused.getMessage().contains("Web Sign-in Runs"), refused.getMessage());
    }
}
