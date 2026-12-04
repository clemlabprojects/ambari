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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.ToNumberPolicy;
import com.google.gson.TypeAdapter;
import com.google.gson.TypeAdapterFactory;
import com.google.gson.reflect.TypeToken;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonWriter;
import org.apache.ambari.view.k8s.model.FormField;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Service definitions as the view's API answers them. The Ambari server writes the answers with a Gson of its own,
 * which only sees the fields a class declares; a form entry also carries keys {@link FormField} does not declare
 * ({@link FormField#undeclared()}), which only the wizard reads. The definitions are therefore handed to the server as
 * plain maps and lists holding exactly what its Gson would have written, plus those keys.
 */
public final class ServiceDefinitionJson {

    private static final Gson GSON = new GsonBuilder()
            .registerTypeAdapterFactory(new FormFieldWithUndeclaredKeys())
            // Whole numbers stay whole: read back as doubles, a default of 2 would be answered as 2.0.
            .setObjectToNumberStrategy(ToNumberPolicy.LONG_OR_DOUBLE)
            .create();

    private ServiceDefinitionJson() {
    }

    /**
     * A definition, or a collection or map of definitions, as plain maps, lists, strings, numbers and booleans.
     *
     * @return null for null
     */
    public static Object plain(Object definitions) {
        return GSON.fromJson(GSON.toJsonTree(definitions), Object.class);
    }

    /** The parts of a definition only the install wizard and the deploy need; together most of its size. */
    static final Set<String> WIZARD_ONLY = Set.of("form", "bindings", "variables");

    /**
     * The definitions as {@link #plain(Object)} gives them, without what only the install wizard reads
     * ({@link #WIZARD_ONLY}), for pages that list services. What such a page needs from the form, which cluster
     * capabilities its options ask for, is kept as {@code formCapabilities}.
     *
     * @param definitions service definitions by name
     * @return null for null
     */
    public static Object summary(Object definitions) {
        Object plain = plain(definitions);
        if (!(plain instanceof Map)) {
            return plain;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> service : ((Map<?, ?>) plain).entrySet()) {
            if (!(service.getValue() instanceof Map)) {
                out.put(String.valueOf(service.getKey()), service.getValue());
                continue;
            }
            Map<String, Object> light = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) service.getValue()).entrySet()) {
                if (!WIZARD_ONLY.contains(String.valueOf(entry.getKey()))) {
                    light.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            Set<String> capabilities = new TreeSet<>();
            collectCapabilities(((Map<?, ?>) service.getValue()).get("form"), capabilities);
            light.put("formCapabilities", new ArrayList<>(capabilities));
            out.put(String.valueOf(service.getKey()), light);
        }
        return out;
    }

    /** Adds the {@code capability} of every option of these form fields, nested fields included. */
    private static void collectCapabilities(Object fields, Set<String> into) {
        if (!(fields instanceof List)) {
            return;
        }
        for (Object field : (List<?>) fields) {
            if (!(field instanceof Map)) {
                continue;
            }
            collectCapabilities(((Map<?, ?>) field).get("fields"), into);
            Object options = ((Map<?, ?>) field).get("options");
            if (options instanceof List) {
                for (Object option : (List<?>) options) {
                    Object capability = option instanceof Map ? ((Map<?, ?>) option).get("capability") : null;
                    if (capability instanceof String && !((String) capability).isEmpty()) {
                        into.add((String) capability);
                    }
                }
            }
        }
    }

    /** Writes a form entry with its declared fields, then the keys it does not declare; a declared field wins. */
    private static final class FormFieldWithUndeclaredKeys implements TypeAdapterFactory {

        @Override
        public <T> TypeAdapter<T> create(Gson gson, TypeToken<T> type) {
            if (!FormField.class.isAssignableFrom(type.getRawType())) {
                return null;
            }
            TypeAdapter<T> declared = gson.getDelegateAdapter(this, type);
            TypeAdapter<JsonElement> json = gson.getAdapter(JsonElement.class);
            return new TypeAdapter<T>() {
                @Override
                public void write(JsonWriter out, T value) throws IOException {
                    JsonElement tree = declared.toJsonTree(value);
                    if (value != null && tree.isJsonObject()) {
                        JsonObject entry = tree.getAsJsonObject();
                        for (Map.Entry<String, Object> key : ((FormField) value).undeclared().entrySet()) {
                            if (!entry.has(key.getKey()) && key.getValue() != null) {
                                entry.add(key.getKey(), gson.toJsonTree(key.getValue()));
                            }
                        }
                    }
                    json.write(out, tree);
                }

                @Override
                public T read(JsonReader in) throws IOException {
                    return declared.read(in);
                }
            };
        }
    }
}
