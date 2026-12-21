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

package org.apache.ambari.view.k8s.dto.security;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * OIDC configuration.
 */
public class OidcConfig {
    /** "internal" = Ambari auto-registers in Keycloak per service; "external" = admin-supplied credentials. */
    public String source = "internal";
    public String issuerUrl;
    public String clientId;
    public String clientSecret;
    /**
     * External source only: the audience the provider puts in the access tokens it issues for this client, which a
     * service checking the audience of the JWTs it accepts (Trino) then requires. Blank means the client id; set it
     * for a provider that issues another audience, such as an application ID URI ({@code api://...}).
     */
    public String audience;
    /**
     * External source only, for a provider that is not Keycloak (Oracle Access Manager, say): where it publishes its
     * signing keys ({@code jwks_uri} of its discovery document). Blank means Keycloak's address under the issuer.
     */
    public String jwksUri;
    /**
     * External source only: the provider's authorization and token endpoints, given with {@link #jwksUri} when its
     * discovery document is not served under its issuer or names another issuer (Oracle Access Manager serves it at
     * the host's root for an issuer ending in {@code /oauth2}); Trino then reads no discovery document. Both, or none.
     */
    public String authorizationUrl;
    public String tokenUrl;
    /**
     * External source only: the address of the provider's discovery document when it is not
     * {@code <issuerUrl>/.well-known/openid-configuration}, for the services that read one from an address they are
     * given (OpenMetadata).
     */
    public String discoveryUri;
    /**
     * External source only: where the sign-in of a web application that offers both runs (OpenMetadata).
     * {@code public} (blank means it): in the browser, which needs a provider that allows cross-origin calls and a client
     * without a secret. {@code confidential}: on the application's server, with the client ID and secret.
     */
    public String clientType;
    public String scopes;
    public String redirectUri;
    public String userClaim;
    public String groupsClaim;
    public Boolean skipTlsVerify;
    public String caSecret;
    /**
     * Email domain the IdP issues for human users (e.g. "example.com").
     * Bootstrapped from {@code oidc-env/oidc_principal_domain}. Consumed by services
     * (e.g. OpenMetadata) that need to bootstrap admin user records with matching
     * email addresses to avoid "Account already exists" on first OIDC login.
     */
    public String principalDomain;
    /**
     * On a read of the profiles, whether a client secret is stored: the secret itself is never sent back (see
     * {@code SecurityProfileService#loadMaskedProfiles}). Never stored with the profile.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean clientSecretSet;
}
