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

package org.apache.ambari.server.serveraction.polaris;

import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The calls to an Apache Polaris server that give one engine release its own access to a catalog, made as the Polaris
 * administrator: the catalog when asked for, a principal, its credential, and the roles that let the principal manage
 * the catalog's content. {@link #revoke} takes the principal back.
 *
 * <p>Every call either finds what it needs or creates it, so the same request can be sent again. The principal's
 * credential is the one the caller chose ({@link Request#principalClientSecret}), set with Polaris' credential reset:
 * the secret Polaris makes up at creation is never read, so no secret travels back to the caller.
 *
 * <p>The KDPS view has the same sequence in its {@code PolarisProvisioningService}, for a Polaris whose administrator
 * the operator entered on a platform context; the two must change together.
 */
class PolarisCatalogAccess {

    private static final int CONNECT_TIMEOUT_MS = 15000;
    private static final int READ_TIMEOUT_MS = 30000;

    /** What to provision. The names are inputs, so the same request always targets the same objects. */
    static class Request {
        /** {@code <base>/api/catalog}. */
        String restUri;
        /** {@code <base>/api/management/v1}. */
        String managementUri;
        String realm;
        String realmHeaderName;
        /** Whether the server demands the realm header; it is sent only then. */
        boolean realmHeaderRequired;
        String adminClientId;
        String adminClientSecret;

        String principalName;
        String principalRoleName;
        /** 32 lower-case hexadecimal characters, the only form Polaris accepts. */
        String principalClientSecret;
        String catalogName;
        String catalogRoleName;

        /** False to attach the principal to a catalog that already exists. */
        boolean createCatalog;
        String baseLocation;
        List<String> allowedLocations;
        String s3Endpoint;
        String s3Region;
        boolean s3PathStyleAccess;
        /** True for an object store with no token service, such as the Ozone S3 gateway. */
        boolean stsUnavailable;
        /** S3 key written into the catalog when the store cannot vend credentials. */
        String s3AccessKeyId;
        String s3SecretAccessKey;
    }

    /** What happened. */
    static class Result {
        String clientId;
        boolean principalCreated;
        boolean catalogCreated;
        boolean grantsApplied;
        boolean principalRemoved;
        boolean catalogDropped;
        String warning;
    }

    /** An answer of Polaris: its status and body. */
    private static final class Answer {
        final int status;
        final String body;

        Answer(int status, String body) {
            this.status = status;
            this.body = body;
        }

        boolean ok() {
            return status / 100 == 2;
        }
    }

    Result ensure(Request req) throws IOException {
        Result out = new Result();
        String token = adminToken(req);
        if (req.createCatalog) {
            out.catalogCreated = ensureCatalog(req, token);
        }
        ensurePrincipal(req, token, out);
        out.grantsApplied = ensureGrants(req, token, out);
        return out;
    }

    /**
     * Removes the principal and the principal role that carried its grants, and with {@code dropCatalog} the catalog
     * role and the catalog. What is already gone is not a failure. Polaris refuses to drop a catalog that still holds
     * namespaces or tables: the catalog is then kept and the result says so.
     */
    Result revoke(Request req, boolean dropCatalog) throws IOException {
        Result out = new Result();
        String token = adminToken(req);
        out.principalRemoved = delete(req, token, "/principals/" + enc(req.principalName));
        delete(req, token, "/principal-roles/" + enc(req.principalRoleName));
        if (dropCatalog) {
            delete(req, token, "/catalogs/" + enc(req.catalogName) + "/catalog-roles/" + enc(req.catalogRoleName));
            out.catalogDropped = delete(req, token, "/catalogs/" + enc(req.catalogName));
            if (!out.catalogDropped) {
                out.warning = "The Polaris catalog '" + req.catalogName + "' could not be dropped; it usually still "
                        + "holds namespaces or tables. The data is untouched: drop them first, or leave the catalog "
                        + "in place and reuse it.";
            }
        }
        return out;
    }

    /** Client-credentials token of the Polaris administrator. */
    private String adminToken(Request req) throws IOException {
        String form = "grant_type=client_credentials"
                + "&client_id=" + enc(req.adminClientId)
                + "&client_secret=" + enc(req.adminClientSecret)
                + "&scope=" + enc("PRINCIPAL_ROLE:ALL");
        Answer answer = call(req, null, "POST", req.restUri + "/v1/oauth/tokens",
                "application/x-www-form-urlencoded", form);
        if (!answer.ok()) {
            throw new IllegalStateException("Polaris rejected the administrator credentials of polaris-env (HTTP "
                    + answer.status + ") at " + req.restUri + ". Check polaris_admin_username and"
                    + " polaris_admin_password against the Polaris server.");
        }
        JsonObject token = JsonParser.parseString(answer.body).getAsJsonObject();
        return token.get("access_token").getAsString();
    }

    /** Creates the catalog when it is missing. An existing catalog is left exactly as it is. */
    private boolean ensureCatalog(Request req, String token) throws IOException {
        if (management(req, token, "GET", "/catalogs/" + enc(req.catalogName), null).ok()) {
            return false;
        }
        JsonObject storage = new JsonObject();
        storage.addProperty("storageType", "S3");
        storage.addProperty("endpoint", req.s3Endpoint);
        storage.addProperty("region", req.s3Region);
        storage.addProperty("pathStyleAccess", req.s3PathStyleAccess);
        storage.addProperty("stsUnavailable", req.stsUnavailable);
        JsonArray allowed = new JsonArray();
        if (req.allowedLocations != null) {
            for (String location : req.allowedLocations) {
                allowed.add(location);
            }
        }
        storage.add("allowedLocations", allowed);

        JsonObject properties = new JsonObject();
        properties.addProperty("default-base-location", req.baseLocation);
        // The engines drop a table with its files (Trino always asks for a purge), which Polaris refuses unless
        // the realm or the catalog allows it. The catalog is the release's own, so it does.
        properties.addProperty("polaris.config.drop-with-purge.enabled", "true");
        if (!isBlank(req.s3AccessKeyId)) {
            // A store with no token service cannot vend credentials, so the catalog carries the key itself.
            properties.addProperty("s3.access-key-id", req.s3AccessKeyId);
            properties.addProperty("s3.secret-access-key", req.s3SecretAccessKey);
        }

        JsonObject catalog = new JsonObject();
        catalog.addProperty("type", "INTERNAL");
        catalog.addProperty("name", req.catalogName);
        catalog.add("properties", properties);
        catalog.add("storageConfigInfo", storage);
        JsonObject body = new JsonObject();
        body.add("catalog", catalog);

        Answer answer = management(req, token, "POST", "/catalogs", body.toString());
        if (answer.ok()) {
            return true;
        }
        if (answer.status == 409) {
            return false;
        }
        throw new IllegalStateException("Could not create the Polaris catalog '" + req.catalogName + "' (HTTP "
                + answer.status + "): " + brief(answer.body));
    }

    /**
     * Creates the principal when it is missing, then sets its credential to the one the caller chose. An existing
     * principal keeps its client id and gets the new secret, which is how a replay gives the release a credential
     * again: Polaris never discloses the one it already holds.
     */
    private void ensurePrincipal(Request req, String token, Result out) throws IOException {
        JsonObject principal = new JsonObject();
        principal.addProperty("name", req.principalName);
        principal.addProperty("type", "SERVICE");
        JsonObject body = new JsonObject();
        body.add("principal", principal);

        Answer created = management(req, token, "POST", "/principals", body.toString());
        if (created.ok()) {
            out.principalCreated = true;
        } else if (created.status != 409) {
            throw new IllegalStateException("Could not create the Polaris principal '" + req.principalName
                    + "' (HTTP " + created.status + "): " + brief(created.body));
        }

        JsonObject reset = new JsonObject();
        reset.addProperty("clientSecret", req.principalClientSecret);
        Answer credential = management(req, token, "POST", "/principals/" + enc(req.principalName) + "/reset",
                reset.toString());
        if (!credential.ok()) {
            throw new IllegalStateException("Polaris did not set the credential of principal '" + req.principalName
                    + "' (HTTP " + credential.status + "): " + brief(credential.body) + ". The credential reset must"
                    + " be allowed (ENABLE_CREDENTIAL_RESET) and, when Ranger authorizes Polaris, granted to the"
                    + " Polaris administrator.");
        }
        JsonObject answer = JsonParser.parseString(credential.body).getAsJsonObject();
        JsonObject credentials = answer.has("credentials") && answer.get("credentials").isJsonObject()
                ? answer.getAsJsonObject("credentials") : answer;
        if (!credentials.has("clientId") || credentials.get("clientId").isJsonNull()) {
            throw new IllegalStateException("Polaris set the credential of principal '" + req.principalName
                    + "' but did not answer with its client id.");
        }
        out.clientId = credentials.get("clientId").getAsString();
    }

    /**
     * Lets the principal manage the catalog's content through Polaris roles. A Polaris that delegates authorization
     * to Ranger refuses role management even to its administrator; that is reported in the result, not thrown, so the
     * caller can grant the principal in Ranger instead.
     */
    private boolean ensureGrants(Request req, String token, Result out) throws IOException {
        String principalRole = named("principalRole", req.principalRoleName);
        String catalogRole = named("catalogRole", req.catalogRoleName);
        String catalog = "/catalogs/" + enc(req.catalogName);
        String[][] calls = {
            {"POST", "/principal-roles", principalRole},
            {"PUT", "/principals/" + enc(req.principalName) + "/principal-roles", principalRole},
            {"POST", catalog + "/catalog-roles", catalogRole},
            {"PUT", "/principal-roles/" + enc(req.principalRoleName) + "/catalog-roles/" + enc(req.catalogName),
                catalogRole},
            {"PUT", catalog + "/catalog-roles/" + enc(req.catalogRoleName) + "/grants",
                "{\"grant\":{\"type\":\"catalog\",\"privilege\":\"CATALOG_MANAGE_CONTENT\"}}"},
        };
        for (String[] call : calls) {
            Answer answer = management(req, token, call[0], call[1], call[2]);
            if (!answer.ok() && answer.status != 409) {
                out.warning = "Polaris role grants were refused (HTTP " + answer.status + " on " + call[1] + ": "
                        + brief(answer.body) + "). This is expected when Polaris delegates authorization to Ranger;"
                        + " grant the principal there instead.";
                return false;
            }
        }
        return true;
    }

    private static String named(String kind, String name) {
        JsonObject named = new JsonObject();
        named.addProperty("name", name);
        JsonObject body = new JsonObject();
        body.add(kind, named);
        return body.toString();
    }

    /** DELETE that reads a missing object as nothing to do. Returns whether something was removed. */
    private boolean delete(Request req, String token, String path) throws IOException {
        return management(req, token, "DELETE", path, null).ok();
    }

    private Answer management(Request req, String token, String method, String path, String json)
            throws IOException {
        return call(req, token, method, req.managementUri + path, "application/json", json);
    }

    private Answer call(Request req, String token, String method, String url, String contentType, String body)
            throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("Accept", "application/json");
            if (token != null) {
                connection.setRequestProperty("Authorization", "Bearer " + token);
            }
            if (req.realmHeaderRequired && !isBlank(req.realmHeaderName) && !isBlank(req.realm)) {
                connection.setRequestProperty(req.realmHeaderName, req.realm);
            }
            if (body != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", contentType);
                connection.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
            String answer = stream == null ? "" : new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            return new Answer(status, answer);
        } finally {
            connection.disconnect();
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value == null ? "" : value, StandardCharsets.UTF_8);
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String brief(String body) {
        if (body == null) {
            return "";
        }
        String text = body.trim().replaceAll("\\s+", " ");
        return text.length() > 300 ? text.substring(0, 300) + "..." : text;
    }
}
