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
import java.util.Map;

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
