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
package org.apache.ambari.view.k8s.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The wizard sends a deploy's Kerberos entries from its form, which did not carry {@code principalValuePath}: the
 * principal was never pinned, and the Ranger chart refused to render ("global.security.kerberos.principal is required
 * for Kerberized audit"). The definition's entry of the same key now gives it.
 */
class CommandServicePrincipalValuePathTest {

    private static final List<Map<String, Object>> DEFINITION = List.of(
            Map.of("key", "admin", "principalValuePath", "global.security.kerberos.principal"),
            Map.of("key", "other"));

    @Test
    void anEntryWithoutItTakesTheDefinitionsOne() {
        assertEquals("global.security.kerberos.principal",
                CommandService.principalValuePathFrom(Map.of("key", "admin"), DEFINITION));
    }

    @Test
    void anEntryNamingItKeepsItsOwn() {
        assertEquals("server.kerberos.principal", CommandService.principalValuePathFrom(
                Map.of("key", "admin", "principalValuePath", "server.kerberos.principal"), DEFINITION));
    }

    @Test
    void nothingWhenTheDefinitionHasNoneOrNoSuchEntry() {
        assertEquals("", CommandService.principalValuePathFrom(Map.of("key", "other"), DEFINITION));
        assertEquals("", CommandService.principalValuePathFrom(Map.of("key", "missing"), DEFINITION));
        assertEquals("", CommandService.principalValuePathFrom(Map.of("key", "admin"), null));
    }
}
