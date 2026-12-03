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
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

/**
 * An in-memory Apache Polaris: the token endpoint and the part of the management API the catalog access uses, with the
 * rules of the real one that matter here: a secret is 32 hexadecimal characters, a catalog that holds tables cannot be
 * dropped, and with {@link #rangerAuthorizes} role management is refused.
 */
class FakePolaris implements AutoCloseable {

  static final String ADMIN = "root";
  static final String ADMIN_SECRET = "admin-pw";
  static final String REALM = "POLARIS";
  private static final String TOKEN = "token-of-root";

  /** Principal name to its client id. */
  final Map<String, String> principals = new LinkedHashMap<>();
  /** Principal name to its current secret. */
  final Map<String, String> secrets = new LinkedHashMap<>();
  /** Catalog name to the body that created it. */
  final Map<String, JsonObject> catalogs = new LinkedHashMap<>();
  final Set<String> principalRoles = new LinkedHashSet<>();
  /** {@code <catalog>/<role>} to the privileges granted to it. */
  final Map<String, Set<String>> catalogRoles = new LinkedHashMap<>();
  /** {@code <principal>-><principal role>} and {@code <principal role>-><catalog>/<catalog role>}. */
  final Set<String> assignments = new LinkedHashSet<>();
  /** Catalogs that still hold tables. */
  final Set<String> nonEmptyCatalogs = new LinkedHashSet<>();
  /** {@code <METHOD> <path>} of every request, in order. */
  final List<String> requests = new ArrayList<>();
  /** The realm header of every management request; null where it was not sent. */
  final List<String> realmHeaders = new ArrayList<>();
  boolean rangerAuthorizes;
  boolean resetDisabled;

  private final HttpServer server;
  private int nextClientId = 1;

  FakePolaris() throws IOException {
    server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
    server.createContext("/", this::handle);
    server.start();
  }

  int port() {
    return server.getAddress().getPort();
  }

  long writes() {
    return requests.stream().filter(r -> !r.startsWith("GET ") && !r.endsWith("/oauth/tokens")).count();
  }

  @Override
  public void close() {
    server.stop(0);
  }

  private synchronized void handle(HttpExchange exchange) throws IOException {
    String method = exchange.getRequestMethod();
    String path = exchange.getRequestURI().getPath();
    String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
    requests.add(method + " " + path);
    try {
      if (path.equals("/api/catalog/v1/oauth/tokens")) {
        boolean ok = body.contains("client_id=" + ADMIN + "&") && body.contains("client_secret=" + ADMIN_SECRET + "&");
        answer(exchange, ok ? 200 : 401, ok ? "{\"access_token\":\"" + TOKEN + "\"}" : "{}");
        return;
      }
      String prefix = "/api/management/v1";
      if (!path.startsWith(prefix)) {
        answer(exchange, 404, "{}");
        return;
      }
      realmHeaders.add(exchange.getRequestHeaders().getFirst("Polaris-Realm"));
      if (!("Bearer " + TOKEN).equals(exchange.getRequestHeaders().getFirst("Authorization"))) {
        answer(exchange, 401, "{}");
        return;
      }
      management(exchange, method, path.substring(prefix.length()).split("/"), body);
    } catch (RuntimeException e) {
      answer(exchange, 500, "{\"error\":\"" + e + "\"}");
    }
  }

  /** {@code p} is the path split on '/', so {@code p[0]} is empty. */
  private void management(HttpExchange exchange, String method, String[] p, String body) throws IOException {
    JsonObject json = body.isEmpty() ? new JsonObject() : JsonParser.parseString(body).getAsJsonObject();
    if (p[1].equals("principals")) {
      if (p.length == 2 && method.equals("POST")) {
        String name = json.getAsJsonObject("principal").get("name").getAsString();
        if (principals.containsKey(name)) {
          answer(exchange, 409, "{}");
          return;
        }
        principals.put(name, String.format("%016x", nextClientId++));
        secrets.put(name, "made-up-by-polaris");
        answer(exchange, 201, credentials(name));
      } else if (p.length == 4 && p[3].equals("reset") && method.equals("POST")) {
        String secret = json.has("clientSecret") ? json.get("clientSecret").getAsString() : null;
        if (resetDisabled) {
          answer(exchange, 403, "{\"error\":\"ENABLE_CREDENTIAL_RESET is off\"}");
        } else if (!principals.containsKey(p[2])) {
          answer(exchange, 404, "{}");
        } else if (secret == null || !secret.matches("^[0-9a-f]{32}$")) {
          answer(exchange, 400, "{\"error\":\"Invalid clientSecret format\"}");
        } else {
          secrets.put(p[2], secret);
          answer(exchange, 200, credentials(p[2]));
        }
      } else if (p.length == 4 && p[3].equals("principal-roles") && method.equals("PUT")) {
        if (refusedByRanger(exchange)) {
          return;
        }
        assignments.add(p[2] + "->" + json.getAsJsonObject("principalRole").get("name").getAsString());
        answer(exchange, 201, "{}");
      } else if (p.length == 3 && method.equals("DELETE")) {
        secrets.remove(p[2]);
        answer(exchange, principals.remove(p[2]) != null ? 204 : 404, "");
      } else {
        answer(exchange, 405, "{}");
      }
    } else if (p[1].equals("principal-roles")) {
      if (refusedByRanger(exchange)) {
        return;
      }
      if (p.length == 2 && method.equals("POST")) {
        answer(exchange, principalRoles.add(json.getAsJsonObject("principalRole").get("name").getAsString()) ? 201 : 409,
            "{}");
      } else if (p.length == 5 && p[3].equals("catalog-roles") && method.equals("PUT")) {
        assignments.add(p[2] + "->" + p[4] + "/" + json.getAsJsonObject("catalogRole").get("name").getAsString());
        answer(exchange, 201, "{}");
      } else if (p.length == 3 && method.equals("DELETE")) {
        answer(exchange, principalRoles.remove(p[2]) ? 204 : 404, "");
      } else {
        answer(exchange, 405, "{}");
      }
    } else if (p[1].equals("catalogs")) {
      if (p.length == 2 && method.equals("POST")) {
        JsonObject catalog = json.getAsJsonObject("catalog");
        String name = catalog.get("name").getAsString();
        if (catalogs.containsKey(name)) {
          answer(exchange, 409, "{}");
          return;
        }
        catalogs.put(name, catalog);
        answer(exchange, 201, catalog.toString());
      } else if (p.length == 3 && method.equals("GET")) {
        JsonObject catalog = catalogs.get(p[2]);
        answer(exchange, catalog == null ? 404 : 200, catalog == null ? "{}" : catalog.toString());
      } else if (p.length == 3 && method.equals("DELETE")) {
        if (nonEmptyCatalogs.contains(p[2])) {
          answer(exchange, 400, "{\"error\":\"Catalog is not empty\"}");
        } else {
          answer(exchange, catalogs.remove(p[2]) != null ? 204 : 404, "");
        }
      } else if (p.length >= 4 && p[3].equals("catalog-roles")) {
        if (refusedByRanger(exchange)) {
          return;
        }
        if (p.length == 4 && method.equals("POST")) {
          String role = p[2] + "/" + json.getAsJsonObject("catalogRole").get("name").getAsString();
          answer(exchange, catalogRoles.putIfAbsent(role, new LinkedHashSet<>()) == null ? 201 : 409, "{}");
        } else if (p.length == 6 && p[5].equals("grants") && method.equals("PUT")) {
          catalogRoles.get(p[2] + "/" + p[4]).add(json.getAsJsonObject("grant").get("privilege").getAsString());
          answer(exchange, 201, "{}");
        } else if (p.length == 5 && method.equals("DELETE")) {
          answer(exchange, catalogRoles.remove(p[2] + "/" + p[4]) != null ? 204 : 404, "");
        } else {
          answer(exchange, 405, "{}");
        }
      } else {
        answer(exchange, 405, "{}");
      }
    } else {
      answer(exchange, 404, "{}");
    }
  }

  private boolean refusedByRanger(HttpExchange exchange) throws IOException {
    if (rangerAuthorizes) {
      answer(exchange, 403, "{\"error\":\"role management is delegated to Ranger\"}");
    }
    return rangerAuthorizes;
  }

  private String credentials(String principal) {
    JsonObject credentials = new JsonObject();
    credentials.addProperty("clientId", principals.get(principal));
    credentials.addProperty("clientSecret", secrets.get(principal));
    JsonObject out = new JsonObject();
    out.add("credentials", credentials);
    return out.toString();
  }

  private static void answer(HttpExchange exchange, int status, String body) throws IOException {
    byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
    if (bytes.length == 0) {
      exchange.sendResponseHeaders(status, -1);
    } else {
      exchange.sendResponseHeaders(status, bytes.length);
      exchange.getResponseBody().write(bytes);
    }
    exchange.close();
  }
}
