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
import static org.junit.jupiter.api.Assertions.assertNull;

import org.junit.jupiter.api.Test;

/**
 * A Superset that reaches Trino with an OIDC service token must be allowed, in Ranger, to run queries as the
 * logged-in user. KDPS registers the release's Keycloak client itself, so it knows the account Trino sees for that
 * token and grants it without the operator having to type it; left to the operator, a blank field meant every query
 * was refused ("User service-account-<client> cannot impersonate user ...").
 */
class CommandServiceTrinoOidcPrincipalTest {

    @Test
    void blankDefaultsToTheServiceAccountOfTheClientKdpsRegisters() {
        assertEquals("service-account-sdef-sdef", CommandService.trinoOidcPrincipal("", "sdef-sdef"));
        assertEquals("service-account-sdef-sdef", CommandService.trinoOidcPrincipal(null, " sdef-sdef "));
    }

    @Test
    void keycloakNamesTheServiceAccountInLowerCase() {
        assertEquals("service-account-bi-analytics", CommandService.trinoOidcPrincipal(" ", "BI-Analytics"));
    }

    @Test
    void whatTheOperatorTypedWins() {
        assertEquals("svc-superset", CommandService.trinoOidcPrincipal(" svc-superset ", "sdef-sdef"));
    }

    @Test
    void withoutARegisteredClientThereIsNoAccountToGuess() {
        // An external identity provider: KDPS registers nothing and cannot know how it names the account.
        assertNull(CommandService.trinoOidcPrincipal("", null));
        assertNull(CommandService.trinoOidcPrincipal(null, " "));
    }
}
