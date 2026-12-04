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

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.apache.ambari.view.k8s.model.FormField;
import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the wizard is answered for a service definition. The wizard only knows a definition through the view's API,
 * and the Ambari server writes that answer with a Gson that sees declared fields only: a form key the server model
 * does not declare (autoEnableWhenContext, advisor, collapsed, rows...) used to be dropped on the way, so the
 * behaviour it asks for never happened in the wizard although the definition, and the tests reading its file, had it.
 */
class ServiceDefinitionJsonTest {

    /** The Gson of the Ambari server's JSON provider: default settings. */
    private static final Gson SERVER = new Gson();

    @TempDir
    Path noAddons;

    private StackDefinitionService definitions() {
        return new StackDefinitionService(noAddons, "1.0.0.10");
    }

    /** What the server writes for the definition as the API hands it over. */
    private static JsonObject answered(StackServiceDef definition) {
        return SERVER.toJsonTree(ServiceDefinitionJson.plain(definition)).getAsJsonObject();
    }

    private static JsonObject file(String service) throws Exception {
        try (InputStream in = ServiceDefinitionJsonTest.class
                .getResourceAsStream("/KDPS/services/" + service + "/service.json")) {
            return JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }
    }

    @Test
    void everyFormKeyOfEveryServiceDefinitionReachesTheWizard() throws Exception {
        StackDefinitionService definitions = definitions();
        List<String> lost = new ArrayList<>();
        int entries = 0;
        for (String service : definitions.listServiceDefinitions().keySet()) {
            JsonArray written = file(service).getAsJsonArray("form");
            JsonArray answered = answered(definitions.getServiceDefinition(service)).getAsJsonArray("form");
            entries += compareForm(service + ".form", written, answered, lost);
        }
        assertTrue(entries > 100, "the built-in definitions were compared: " + entries + " form entries");
        assertEquals(List.of(), lost, "form keys written in a service.json that the API does not answer");
    }

    /** Every key of every written form entry is answered with the same value; returns how many entries were seen. */
    private static int compareForm(String path, JsonArray written, JsonArray answered, List<String> lost) {
        assertEquals(written.size(), answered.size(), path + ": entries");
        int entries = 0;
        for (int i = 0; i < written.size(); i++) {
            JsonObject entry = written.get(i).getAsJsonObject();
            JsonObject answer = answered.get(i).getAsJsonObject();
            String at = path + "[" + (entry.has("name") ? entry.get("name").getAsString() : String.valueOf(i)) + "]";
            entries++;
            for (Map.Entry<String, JsonElement> key : entry.entrySet()) {
                if (key.getValue().isJsonNull()) {
                    continue;
                }
                if ("fields".equals(key.getKey())) {
                    entries += compareForm(at, key.getValue().getAsJsonArray(), answer.getAsJsonArray("fields"), lost);
                } else if (!answer.has(key.getKey())) {
                    lost.add(at + "." + key.getKey());
                } else if (!isDeclared(key.getKey())) {
                    assertEquals(key.getValue(), answer.get(key.getKey()), at + "." + key.getKey());
                }
            }
        }
        return entries;
    }

    private static boolean isDeclared(String key) {
        try {
            FormField.class.getField(key);
            return true;
        } catch (NoSuchFieldException e) {
            return false;
        }
    }

    @Test
    void whatTheServerAnsweredBeforeIsStillAnsweredUnchanged() {
        StackDefinitionService definitions = definitions();
        for (Map.Entry<String, StackServiceDef> service : definitions.listServiceDefinitions().entrySet()) {
            JsonElement before = SERVER.toJsonTree(service.getValue());
            assertHolds(service.getKey(), before, answered(service.getValue()));
        }
    }

    /** {@code after} holds everything {@code before} does, with the same values; it may hold more keys. */
    private static void assertHolds(String path, JsonElement before, JsonElement after) {
        if (before.isJsonObject()) {
            assertTrue(after.isJsonObject(), path);
            for (Map.Entry<String, JsonElement> key : before.getAsJsonObject().entrySet()) {
                assertTrue(after.getAsJsonObject().has(key.getKey()), path + "." + key.getKey() + " is no longer answered");
                assertHolds(path + "." + key.getKey(), key.getValue(), after.getAsJsonObject().get(key.getKey()));
            }
        } else if (before.isJsonArray()) {
            assertTrue(after.isJsonArray(), path);
            assertEquals(before.getAsJsonArray().size(), after.getAsJsonArray().size(), path);
            for (int i = 0; i < before.getAsJsonArray().size(); i++) {
                assertHolds(path + "[" + i + "]", before.getAsJsonArray().get(i), after.getAsJsonArray().get(i));
            }
        } else {
            // As written: a whole number must not come back as 2.0.
            assertEquals(before.toString(), after.toString(), path);
        }
    }

    @Test
    void theListOfDefinitionsCarriesTheKeysToo() {
        JsonObject list = SERVER.toJsonTree(ServiceDefinitionJson.plain(definitions().listServiceDefinitions()))
                .getAsJsonObject();

        assertTrue(list.getAsJsonObject("TRINO").toString().contains("\"autoEnableWhenContext\""));
    }

    @Test
    void theSummaryLeavesOutWhatOnlyTheWizardReadsAndKeepsEverythingElse() {
        Map<String, StackServiceDef> definitions = definitions().listServiceDefinitions();
        JsonObject full = SERVER.toJsonTree(ServiceDefinitionJson.plain(definitions)).getAsJsonObject();
        JsonObject summary = SERVER.toJsonTree(ServiceDefinitionJson.summary(definitions)).getAsJsonObject();

        assertEquals(full.keySet(), summary.keySet());
        for (String service : full.keySet()) {
            JsonObject light = summary.getAsJsonObject(service);
            for (Map.Entry<String, JsonElement> entry : full.getAsJsonObject(service).entrySet()) {
                if (ServiceDefinitionJson.WIZARD_ONLY.contains(entry.getKey())) {
                    assertFalse(light.has(entry.getKey()), service + " summary still carries " + entry.getKey());
                } else {
                    assertEquals(entry.getValue(), light.get(entry.getKey()), service + "." + entry.getKey());
                }
            }
            assertTrue(light.get("formCapabilities").isJsonArray(), service);
        }
        assertTrue(summary.toString().length() * 3 < full.toString().length(),
                "the summary is meant to be well under a third of the full list");
    }

    @Test
    void theSummaryNamesTheCapabilitiesTheFormOptionsAskFor() {
        JsonObject summary = SERVER.toJsonTree(ServiceDefinitionJson.summary(definitions().listServiceDefinitions()))
                .getAsJsonObject();
        JsonObject full = SERVER.toJsonTree(ServiceDefinitionJson.plain(definitions().listServiceDefinitions()))
                .getAsJsonObject();

        for (String service : full.keySet()) {
            String form = String.valueOf(full.getAsJsonObject(service).get("form"));
            String capabilities = summary.getAsJsonObject(service).get("formCapabilities").toString();
            assertEquals(form.contains("\"capability\":\"certManager\""), capabilities.contains("certManager"), service);
            assertEquals(form.contains("\"capability\":\"externalSecrets\""), capabilities.contains("externalSecrets"),
                    service);
        }
        assertTrue(summary.toString().contains("certManager"), "at least one shipped service offers cert-manager TLS");
    }

    @Test
    void aDeclaredFieldWinsOverAnUndeclaredKeyAndNumbersKeepTheirForm() throws Exception {
        FormField field = new ObjectMapper().readValue("{\"name\":\"server.workers\",\"type\":\"number\",\"min\":1,"
                + "\"defaultValue\":2,\"rows\":10.5,\"collapsed\":true,\"requiredWhenContext\":{\"field\":\"a\"}}",
                FormField.class);
        field.putUndeclared("name", "another");

        JsonObject answered = SERVER.toJsonTree(ServiceDefinitionJson.plain(field)).getAsJsonObject();

        assertEquals("server.workers", answered.get("name").getAsString());
        assertEquals("1", answered.get("min").toString());
        assertEquals("2", answered.get("defaultValue").toString());
        assertEquals("10.5", answered.get("rows").toString());
        assertTrue(answered.get("collapsed").getAsBoolean());
        assertEquals("{\"field\":\"a\"}", answered.get("requiredWhenContext").toString());
        assertFalse(answered.has("undeclared"), "the holder of the keys is not itself answered");
    }
}
