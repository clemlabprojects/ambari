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

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The password of a Ranger account is changed the way the account would do it itself: it signs in with its current
 * password, reads its id, and posts the change. Run against a stand-in for Ranger Admin's two endpoints.
 */
class AccountPasswordChangerTest {

    private HttpServer ranger;
    private String base;
    /** The password Ranger's 'admin' currently has. */
    private String current = "Old-Pass-1";
    /** What Ranger answers to a change it does not accept (its password rule), or null to accept. */
    private String refusal;
    private final List<String> requests = new ArrayList<>();

    @BeforeEach
    void startRanger() throws Exception {
        ranger = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ranger.createContext("/service/users/profile", exchange -> {
            requests.add("GET profile");
            if (!signedIn(exchange)) { answer(exchange, 401, ""); return; }
            answer(exchange, 200, "{\"id\":7,\"loginId\":\"admin\"}");
        });
        ranger.createContext("/service/users/7/passwordchange", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add("POST passwordchange");
            if (!signedIn(exchange)) { answer(exchange, 401, ""); return; }
            if (refusal != null) { answer(exchange, 400, "{\"msgDesc\":\"" + refusal + "\"}"); return; }
            assertTrue(body.contains("\"loginId\":\"admin\"") && body.contains("\"oldPassword\":\"" + current + "\""), "names the account and its current password");
            current = body.replaceAll(".*\"updPassword\":\"([^\"]*)\".*", "$1");
            answer(exchange, 200, "{\"statusCode\":0}");
        });
        ranger.start();
        base = "http://127.0.0.1:" + ranger.getAddress().getPort();
    }

    @AfterEach
    void stopRanger() {
        ranger.stop(0);
    }

    private boolean signedIn(HttpExchange exchange) {
        String expected = "Basic " + Base64.getEncoder().encodeToString(("admin:" + current).getBytes(StandardCharsets.UTF_8));
        return expected.equals(exchange.getRequestHeaders().getFirst("Authorization"));
    }

    private static void answer(HttpExchange exchange, int status, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length == 0 ? -1 : bytes.length);
        if (bytes.length > 0) exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private void change(String oldValue, String newValue) throws Exception {
        AccountPasswordChanger.changeRangerPassword(HttpClient.newHttpClient(), base, "admin", oldValue, newValue,
                "the password of 'admin' on ranger-ns/ranger");
    }

    @Test
    void theAccountChangesItsOwnPassword() throws Exception {
        change("Old-Pass-1", "New-Pass-2");

        assertEquals("New-Pass-2", current);
        assertEquals(List.of("GET profile", "POST passwordchange"), requests);
    }

    @Test
    void aChangeAlreadyMadeIsNotMadeAgain() throws Exception {
        current = "New-Pass-2";   // an earlier attempt changed Ranger, then could not write the Secret

        change("Old-Pass-1", "New-Pass-2");

        assertEquals("New-Pass-2", current);
        assertFalse(requests.contains("POST passwordchange"));
    }

    @Test
    void aPasswordChangedInRangerSinceIsReportedAndNothingIsChanged() {
        current = "Changed-In-The-UI-3";

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> change("Old-Pass-1", "New-Pass-2"));

        assertEquals("Changed-In-The-UI-3", current);
        assertTrue(refused.getMessage().contains("changed in Ranger since"), refused.getMessage());
        assertNoPassword(refused);
    }

    @Test
    void rangersOwnReasonIsReportedWhenItRefusesThePassword() {
        refusal = "Password should be minimum 8 characters";

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> change("Old-Pass-1", "New-Pass-2"));

        assertEquals("Old-Pass-1", current);
        assertTrue(refused.getMessage().contains("HTTP 400") && refused.getMessage().contains("minimum 8 characters"),
                refused.getMessage());
        assertNoPassword(refused);
    }

    private static void assertNoPassword(Exception e) {
        for (String secret : List.of("Old-Pass-1", "New-Pass-2", "Changed-In-The-UI-3")) {
            assertFalse(e.getMessage().contains(secret), "no password in the message");
        }
    }

    // ---- Polaris: the root principal resets its own credentials ----

    /** A stand-in for Polaris' token endpoint and credential reset, for the realm POLARIS. */
    private HttpServer polaris(String[] secret, String refusal, List<String> calls) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/catalog/v1/oauth/tokens", exchange -> {
            String form = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add("token");
            boolean ok = "POLARIS".equals(exchange.getRequestHeaders().getFirst("Polaris-Realm"))
                    && form.contains("client_id=root&") && form.contains("client_secret=" + secret[0] + "&");
            if (ok) answer(exchange, 200, "{\"access_token\":\"tok-" + secret[0].hashCode() + "\"}");
            else answer(exchange, 401, "{\"error\":\"unauthorized_client\"}");
        });
        server.createContext("/api/management/v1/principals/root/reset", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            calls.add("reset");
            if (!("Bearer tok-" + secret[0].hashCode()).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
                answer(exchange, 401, ""); return;
            }
            if (refusal != null) { answer(exchange, 400, "{\"error\":{\"message\":\"" + refusal + "\"}}"); return; }
            assertFalse(body.contains("clientId"), "the client id is left to Polaris, which keeps it");
            secret[0] = body.replaceAll(".*\"clientSecret\":\"([^\"]*)\".*", "$1");
            answer(exchange, 200, "{\"credentials\":{\"clientId\":\"root\"}}");
        });
        server.start();
        return server;
    }

    private static void resetPolaris(HttpServer server, String oldValue, String newValue) throws Exception {
        AccountPasswordChanger.changePolarisSecret(HttpClient.newHttpClient(),
                "http://127.0.0.1:" + server.getAddress().getPort(), "POLARIS", "root", oldValue, newValue,
                "the password of 'root' on polaris-ns/polaris");
    }

    @Test
    void polarisRootResetsItsOwnSecret() throws Exception {
        String[] secret = {"old-root-secret-0001"};
        List<String> calls = new ArrayList<>();
        HttpServer server = polaris(secret, null, calls);
        try {
            resetPolaris(server, "old-root-secret-0001", "new-root-secret-0002");
        } finally {
            server.stop(0);
        }
        assertEquals("new-root-secret-0002", secret[0]);
        assertEquals(List.of("token", "reset"), calls);
    }

    @Test
    void aPolarisResetAlreadyMadeIsNotMadeAgain() throws Exception {
        String[] secret = {"new-root-secret-0002"};
        List<String> calls = new ArrayList<>();
        HttpServer server = polaris(secret, null, calls);
        try {
            resetPolaris(server, "old-root-secret-0001", "new-root-secret-0002");
        } finally {
            server.stop(0);
        }
        assertEquals("new-root-secret-0002", secret[0]);
        assertFalse(calls.contains("reset"));
    }

    @Test
    void aSecretRotatedInPolarisSinceIsReportedAndNothingIsChanged() throws Exception {
        String[] secret = {"rotated-elsewhere-0003"};
        HttpServer server = polaris(secret, null, new ArrayList<>());
        try {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> resetPolaris(server, "old-root-secret-0001", "new-root-secret-0002"));
            assertTrue(refused.getMessage().contains("rotated in Polaris since"), refused.getMessage());
            assertFalse(refused.getMessage().contains("root-secret"), "no secret in the message");
        } finally {
            server.stop(0);
        }
        assertEquals("rotated-elsewhere-0003", secret[0]);
    }

    @Test
    void polarisOwnReasonIsReportedWhenItRefusesTheSecret() throws Exception {
        String[] secret = {"old-root-secret-0001"};
        HttpServer server = polaris(secret, "Credential reset is not enabled", new ArrayList<>());
        try {
            IllegalStateException refused = assertThrows(IllegalStateException.class,
                    () -> resetPolaris(server, "old-root-secret-0001", "new-root-secret-0002"));
            assertTrue(refused.getMessage().contains("HTTP 400")
                    && refused.getMessage().contains("Credential reset is not enabled"), refused.getMessage());
            assertFalse(refused.getMessage().contains("root-secret"), "no secret in the message");
        } finally {
            server.stop(0);
        }
        assertEquals("old-root-secret-0001", secret[0]);
    }
}
