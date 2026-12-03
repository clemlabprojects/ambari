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
 * The security profile decides how users sign in to a release. On a platform context that provides single sign-on, a
 * deploy registers a Keycloak client for the release and sets its mode to oidc: a profile for LDAP or Active
 * Directory must stop that wiring, or the release comes up on SSO with the directory unused.
 */
class CommandServiceLdapModeTest {

    private static final String MODE = "global.security.auth.mode";

    @Test
    void anLdapOrActiveDirectoryProfileWritesLdapToTheOverrides() {
        assertTrue(CommandService.securityProfileSetsLdap(Map.of(MODE, "ldap")));
        assertTrue(CommandService.securityProfileSetsLdap(Map.of(MODE, " LDAP ", "ingress.enabled", "true")));
    }

    @Test
    void anSsoProfileOrNoProfileLeavesTheReleaseToTheContext() {
        assertFalse(CommandService.securityProfileSetsLdap(Map.of(MODE, "oidc")));
        assertFalse(CommandService.securityProfileSetsLdap(Map.of(MODE, "basic")));
        assertFalse(CommandService.securityProfileSetsLdap(Map.of("ingress.enabled", "true")));
        assertFalse(CommandService.securityProfileSetsLdap(Map.of()));
        assertFalse(CommandService.securityProfileSetsLdap(null));
    }
}
