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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Nothing restarts the pods of a redeployed release whose manifests did not change, so a replay of the Polaris step
 * must leave the credential they hold valid: it is kept while Polaris accepts it and rotated only otherwise.
 */
class PolarisProvisioningCredentialReplayTest {

    private static final String HELD_ID = "00000000000000a1";
    private static final String HELD_SECRET = "0123456789abcdef0123456789abcdef";

    private HttpServer polaris;
    private final List<String> calls = new ArrayList<>();
    /** The secret the fake Polaris accepts for the principal. */
    private String acceptedSecret = HELD_SECRET;
    private boolean principalExists = true;

    @BeforeEach
    void startPolaris() throws Exception {
        polaris = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        polaris.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            int status = 201;
            String answer = "{}";
            if (path.endsWith("/v1/oauth/tokens")) {
                boolean admin = body.contains("client_id=root&");
                boolean principal = body.contains("client_id=" + HELD_ID + "&")
                        && body.contains("client_secret=" + acceptedSecret + "&");
                calls.add("TOKEN " + (admin ? "admin" : "principal"));
                status = admin || principal ? 200 : 401;
                answer = "{\"access_token\":\"t\"}";
            } else {
                calls.add(exchange.getRequestMethod() + " " + path.replace("/api/management/v1", ""));
                if (path.endsWith("/principals")) {
                    status = principalExists ? 409 : 201;
                    answer = "{\"credentials\":{\"clientId\":\"new-id\",\"clientSecret\":\"new-secret\"}}";
                } else if (path.endsWith("/rotate")) {
                    status = 200;
                    answer = "{\"credentials\":{\"clientId\":\"" + HELD_ID + "\",\"clientSecret\":\"rotated\"}}";
                }
            }
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        polaris.start();
    }

    @AfterEach
    void stopPolaris() {
        polaris.stop(0);
    }

    private PolarisProvisioningService.Result ensure(String heldId, String heldSecret) throws Exception {
        String base = "http://127.0.0.1:" + polaris.getAddress().getPort();
        PolarisProvisioningService.Request req = new PolarisProvisioningService.Request();
        req.restUri = base + "/api/catalog";
        req.managementUri = base + "/api/management/v1";
        req.adminClientId = "root";
        req.adminClientSecret = "admin-pw";
        req.principalName = "lake-analytics";
        req.principalRoleName = "lake-analytics-role";
        req.catalogName = "lake";
        req.catalogRoleName = "content-admin";
        req.createCatalog = false;
        req.currentClientId = heldId;
        req.currentClientSecret = heldSecret;
        return new PolarisProvisioningService(HttpClient.newHttpClient()).ensure(req);
    }

    @Test
    void aCredentialPolarisStillAcceptsIsKept() throws Exception {
        PolarisProvisioningService.Result res = ensure(HELD_ID, HELD_SECRET);

        assertEquals(HELD_ID, res.clientId);
        assertEquals(HELD_SECRET, res.clientSecret);
        assertFalse(res.principalCreated);
        assertFalse(calls.stream().anyMatch(c -> c.endsWith("/rotate")), calls.toString());
        assertTrue(res.grantsApplied, "the grants are still made sure of");
    }

    @Test
    void aCredentialPolarisNoLongerAcceptsIsRotated() throws Exception {
        acceptedSecret = "ffffffffffffffffffffffffffffffff";

        PolarisProvisioningService.Result res = ensure(HELD_ID, HELD_SECRET);

        assertEquals("rotated", res.clientSecret);
        assertTrue(calls.contains("POST /principals/lake-analytics/rotate"), calls.toString());
    }

    @Test
    void aReleaseHoldingNoCredentialGetsARotatedOne() throws Exception {
        PolarisProvisioningService.Result res = ensure(null, null);

        assertEquals("rotated", res.clientSecret);
        assertFalse(calls.contains("TOKEN principal"), "there is nothing to check: " + calls);
    }

    @Test
    void aNewPrincipalGetsTheCredentialPolarisMadeForIt() throws Exception {
        principalExists = false;

        PolarisProvisioningService.Result res = ensure(HELD_ID, HELD_SECRET);

        assertTrue(res.principalCreated);
        assertEquals("new-secret", res.clientSecret);
        assertFalse(calls.contains("TOKEN principal"), calls.toString());
    }
}
