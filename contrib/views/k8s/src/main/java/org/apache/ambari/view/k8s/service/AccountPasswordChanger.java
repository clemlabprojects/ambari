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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.ambari.view.k8s.model.stack.GeneratedSecret;
import org.apache.ambari.view.k8s.utils.TlsPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Changes the password of an account of a release already installed, when the operator gives a new one in the
 * wizard's Configuration step ({@link GeneratedSecret.GeneratedKey#configProperty}): through the service's own API,
 * signed in as the account with the password the release's Secret holds. Run before the Secret takes the new value
 * ({@link GeneratedSecretService.PasswordChanger}), so a failure leaves the Secret and the service agreeing.
 *
 * <p>No password is logged or put in an error message.
 */
public class AccountPasswordChanger implements GeneratedSecretService.PasswordChanger {

    private static final Logger LOG = LoggerFactory.getLogger(AccountPasswordChanger.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    /** {@link GeneratedSecret#changeWith}: Ranger Admin's own password change. */
    static final String RANGER_USER = "ranger-user";

    /** {@link GeneratedSecret#changeWith}: Polaris' credential reset, by the principal itself. */
    static final String POLARIS_PRINCIPAL = "polaris-principal";

    private final KubernetesService kubernetes;
    private final Supplier<Collection<X509Certificate>> trusted;
    private final HttpClient testClient;

    /**
     * @param trusted the CAs every KDPS release trusts (the Ambari Internal CA that signs KDPS ingress certificates
     *                among them), for a call through the release's Route or Ingress
     */
    public AccountPasswordChanger(KubernetesService kubernetes, Supplier<Collection<X509Certificate>> trusted) {
        this(kubernetes, trusted, null);
    }

    AccountPasswordChanger(KubernetesService kubernetes, Supplier<Collection<X509Certificate>> trusted,
                           HttpClient testClient) {
        this.kubernetes = kubernetes;
        this.trusted = trusted;
        this.testClient = testClient;
    }

    @Override
    public String change(GeneratedSecret spec, String key, GeneratedSecret.GeneratedKey keySpec, String namespace,
                         String releaseName, String oldValue, String newValue) {
        String account = keySpec.account == null || keySpec.account.isBlank() ? key : keySpec.account.trim();
        String what = "the password of '" + account + "' on " + namespace + "/" + releaseName;
        if (kubernetes.workloadsOfRelease(namespace, releaseName).isEmpty()) {
            // Nothing runs yet (a first install that did not get through): the release starts with the new value.
            return null;
        }
        if (!RANGER_USER.equals(spec.changeWith) && !POLARIS_PRINCIPAL.equals(spec.changeWith)) {
            throw new IllegalStateException("KDPS cannot change " + what + ": change it in the service itself, and"
                    + " leave the field empty.");
        }
        String service = (spec.changeService == null ? "{{releaseName}}" : spec.changeService)
                .replace("{{releaseName}}", releaseName);
        String base = baseUrl(namespace, service, spec.changePort == null ? 80 : spec.changePort);
        try {
            HttpClient http = client(base, namespace + "/" + releaseName);
            if (POLARIS_PRINCIPAL.equals(spec.changeWith)) {
                changePolarisSecret(http, base, spec.changeRealm == null || spec.changeRealm.isBlank()
                        ? "POLARIS" : spec.changeRealm.trim(), account, oldValue, newValue, what);
            } else {
                changeRangerPassword(http, base, account, oldValue, newValue, what);
            }
            LOG.info("Changed {} through {}", what, base);
            return null;
        } catch (IllegalStateException e) {
            throw e;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("KDPS could not change " + what + ": interrupted. Nothing was changed.", e);
        } catch (java.net.ConnectException | java.net.UnknownHostException
                 | java.net.http.HttpTimeoutException e) {
            // Where the call went, which is what the operator can fix: the password itself was not looked at.
            throw new IllegalStateException("KDPS could not change " + what + ": the Ambari server cannot reach the"
                    + " release at " + base + " (" + e.getClass().getSimpleName() + "). Check that this address"
                    + " resolves and answers from the Ambari server. Nothing was changed: the release keeps its"
                    + " current password.", e);
        } catch (Exception e) {
            throw new IllegalStateException("KDPS could not change " + what + ": " + e.getClass().getSimpleName()
                    + (e.getMessage() == null ? "" : " (" + e.getMessage() + ")") + ". Nothing was changed: the"
                    + " release keeps its current password.", e);
        }
    }

    /** Where the Ambari server calls the release: its Service from inside the cluster, else what publishes it. */
    private String baseUrl(String namespace, String service, int port) {
        if (kubernetes.isAmbariInsideCluster()) {
            return "http://" + service + "." + namespace + ".svc:" + port;
        }
        String base = kubernetes.externalBaseUrlOfService(namespace, service);
        if (base == null) {
            throw new IllegalStateException("The Ambari server runs outside the cluster and no Route or Ingress"
                    + " publishes the Service " + namespace + "/" + service + ": KDPS cannot reach the release to"
                    + " change the password. Turn its ingress on, or change the password in the service itself and"
                    + " leave the field empty.");
        }
        return base;
    }

    private HttpClient client(String base, String release) throws Exception {
        if (testClient != null) return testClient;
        HttpClient.Builder http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15));
        if (base.regionMatches(true, 0, "https:", 0, 6)) {
            http.sslContext(TlsPolicy.verifying(trusted.get(), "release " + release)
                    .sslContext(URI.create(base).getHost()));
        }
        return http.build();
    }

    /**
     * Ranger Admin: the account reads its profile (which gives its id) and changes its own password. A password the
     * directory does not know still signs an internal account in: Ranger falls back to its own users.
     */
    static void changeRangerPassword(HttpClient http, String base, String account, String oldValue, String newValue,
                                     String what) throws Exception {
        HttpResponse<String> profile = send(http, HttpRequest.newBuilder(URI.create(base + "/service/users/profile"))
                .GET(), account, oldValue);
        if (profile.statusCode() == 401 || profile.statusCode() == 403) {
            // A retry after the change went through but its Secret could not be written: nothing more to do.
            if (send(http, HttpRequest.newBuilder(URI.create(base + "/service/users/profile")).GET(), account,
                    newValue).statusCode() == 200) {
                return;
            }
            throw new IllegalStateException("KDPS could not change " + what + ": Ranger refuses the password the"
                    + " release's Secret holds for it (HTTP " + profile.statusCode() + "), so it was changed in Ranger"
                    + " since. Nothing was changed. Leave the field empty and change the password in Ranger.");
        }
        if (profile.statusCode() != 200) {
            throw new IllegalStateException("KDPS could not change " + what + ": Ranger answered HTTP "
                    + profile.statusCode() + " to the account's sign-in. Nothing was changed.");
        }
        JsonNode id = JSON.readTree(profile.body()).path("id");
        if (!id.canConvertToLong()) {
            throw new IllegalStateException("KDPS could not change " + what + ": Ranger's answer names no user id."
                    + " Nothing was changed.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("loginId", account);
        body.put("oldPassword", oldValue);
        body.put("updPassword", newValue);
        HttpResponse<String> changed = send(http, HttpRequest.newBuilder(
                        URI.create(base + "/service/users/" + id.asLong() + "/passwordchange"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))), account, oldValue);
        if (changed.statusCode() / 100 != 2) {
            // Ranger's message says which rule the password breaks; it never repeats the password.
            String reason = JSON.readTree(changed.body() == null || changed.body().isBlank() ? "{}" : changed.body())
                    .path("msgDesc").asText("");
            throw new IllegalStateException("KDPS could not change " + what + ": Ranger answered HTTP "
                    + changed.statusCode() + (reason.isBlank() ? "" : " (" + reason + ")") + ". Nothing was changed.");
        }
    }

    /**
     * Polaris: the principal signs in with its current secret (client credentials, its client id being its name, as
     * for the bootstrap principal {@code root}) and resets its own credentials to the secret given. Polaris keeps the
     * client id.
     */
    static void changePolarisSecret(HttpClient http, String base, String realm, String principal, String oldValue,
                                    String newValue, String what) throws Exception {
        HttpResponse<String> signedIn = polarisToken(http, base, realm, principal, oldValue);
        if (signedIn.statusCode() == 401 || signedIn.statusCode() == 400 || signedIn.statusCode() == 403) {
            // A retry after the reset went through but its Secret could not be written: nothing more to do.
            if (polarisToken(http, base, realm, principal, newValue).statusCode() == 200) return;
            throw new IllegalStateException("KDPS could not change " + what + ": Polaris refuses the secret the"
                    + " release's Secret holds for it (HTTP " + signedIn.statusCode() + "), so it was rotated in"
                    + " Polaris since. Nothing was changed. Leave the field empty and reset the credentials in Polaris.");
        }
        if (signedIn.statusCode() != 200) {
            throw new IllegalStateException("KDPS could not change " + what + ": Polaris answered HTTP "
                    + signedIn.statusCode() + " to the principal's sign-in. Nothing was changed.");
        }
        String token = JSON.readTree(signedIn.body()).path("access_token").asText("");
        if (token.isBlank()) {
            throw new IllegalStateException("KDPS could not change " + what + ": Polaris gave no access token."
                    + " Nothing was changed.");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("clientSecret", newValue);
        HttpResponse<String> reset = http.send(HttpRequest.newBuilder(URI.create(base + "/api/management/v1/principals/"
                        + java.net.URLEncoder.encode(principal, StandardCharsets.UTF_8) + "/reset"))
                .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + token)
                .header("Polaris-Realm", realm).header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body))).build(),
                HttpResponse.BodyHandlers.ofString());
        if (reset.statusCode() / 100 != 2) {
            // Polaris' message says what it refuses (a secret too short, the reset turned off); never the secret.
            String reason = "";
            try {
                reason = JSON.readTree(reset.body() == null || reset.body().isBlank() ? "{}" : reset.body())
                        .path("error").path("message").asText("");
            } catch (Exception ignored) {
                // not JSON: the status says enough
            }
            if (reason.contains(newValue) || reason.contains(oldValue)) reason = "";
            throw new IllegalStateException("KDPS could not change " + what + ": Polaris answered HTTP "
                    + reset.statusCode() + (reason.isBlank() ? "" : " (" + reason + ")") + ". Nothing was changed.");
        }
    }

    private static HttpResponse<String> polarisToken(HttpClient http, String base, String realm, String clientId,
                                                     String secret) throws Exception {
        String form = "grant_type=client_credentials&client_id="
                + java.net.URLEncoder.encode(clientId, StandardCharsets.UTF_8) + "&client_secret="
                + java.net.URLEncoder.encode(secret, StandardCharsets.UTF_8) + "&scope=PRINCIPAL_ROLE:ALL";
        return http.send(HttpRequest.newBuilder(URI.create(base + "/api/catalog/v1/oauth/tokens"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/x-www-form-urlencoded")
                .header("Polaris-Realm", realm).header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
    }

    private static HttpResponse<String> send(HttpClient http, HttpRequest.Builder request, String user,
                                             String password) throws Exception {
        String basic = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return http.send(request.timeout(Duration.ofSeconds(30)).header("Authorization", "Basic " + basic)
                .header("Accept", "application/json").header("X-Requested-By", "ambari")
                .header("X-XSRF-HEADER", "\"\"").build(), HttpResponse.BodyHandlers.ofString());
    }
}
