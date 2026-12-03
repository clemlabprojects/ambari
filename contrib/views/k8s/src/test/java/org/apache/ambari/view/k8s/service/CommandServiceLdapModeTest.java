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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * On a platform context that provides single sign-on, a deploy registers a Keycloak client for the release and sets
 * its sign-in mode to oidc. An operator who picked "LDAP / Active Directory" in the wizard, and filled the directory
 * in, got an OpenMetadata on SSO all the same: the choice has to stop that wiring.
 */
class CommandServiceLdapModeTest {

    private static Map<String, Object> mode(String mode) {
        return Map.of("global", Map.of("security", Map.of("auth", Map.of("mode", mode))));
    }

    @Test
    void ldapChosenInTheWizardIsRecognised() {
        assertTrue(CommandService.operatorChoseLdap(mode("ldap"), null));
        assertTrue(CommandService.operatorChoseLdap(mode(" LDAP "), mode("oidc")));
    }

    @Test
    void theChartValuesAreReadWhenTheFormCarriesNoMode() {
        assertTrue(CommandService.operatorChoseLdap(Map.of("ingress", Map.of("enabled", true)), mode("ldap")));
        assertTrue(CommandService.operatorChoseLdap(null, mode("ldap")));
    }

    @Test
    void basicAndOidcStillFollowTheContext() {
        assertFalse(CommandService.operatorChoseLdap(mode("basic"), null));
        assertFalse(CommandService.operatorChoseLdap(mode("oidc"), mode("ldap")));
        assertFalse(CommandService.operatorChoseLdap(null, null));
        assertFalse(CommandService.operatorChoseLdap(Map.of(), Map.of()));
    }
}
