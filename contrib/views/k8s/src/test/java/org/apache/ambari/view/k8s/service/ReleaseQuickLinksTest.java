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

import org.apache.ambari.view.k8s.model.ReleaseEndpointDTO;
import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The addresses of a release take the names its service definition gives them. */
class ReleaseQuickLinksTest {

    private static ReleaseEndpointDTO endpoint(String label, String url) {
        ReleaseEndpointDTO dto = new ReleaseEndpointDTO();
        dto.setId(url);
        dto.setLabel(label);
        dto.setUrl(url);
        return dto;
    }

    @Test
    void thePathsOfAPolarisReleaseAreNamedInsteadOfRepeatingTheHost() {
        StackServiceDef polaris = new StackDefinitionService().getServiceDefinition("POLARIS");
        List<ReleaseEndpointDTO> endpoints = new ArrayList<>(List.of(
                endpoint("Ingress polaris.example.com/api", "https://polaris.example.com/api"),
                endpoint("Ingress polaris.example.com/mcp", "https://polaris.example.com/mcp"),
                endpoint("Ingress polaris.example.com", "https://polaris.example.com/")));

        ReleaseQuickLinks.apply(polaris, endpoints);

        assertEquals("Iceberg REST catalog", endpoints.get(0).getLabel());
        // The address Iceberg clients are given, not the bare path the ingress routes.
        assertEquals("https://polaris.example.com/api/catalog", endpoints.get(0).getUrl());
        assertEquals("Polaris MCP server", endpoints.get(1).getLabel());
        assertEquals("https://polaris.example.com/mcp", endpoints.get(1).getUrl());
        assertEquals("Polaris Console", endpoints.get(2).getLabel());
    }

    @Test
    void anAddressNoEntryNamesAndADefinitionWithoutQuickLinksAreLeftAlone() {
        StackServiceDef def = new StackServiceDef();
        def.quickLinks = List.of(Map.of("path", "/ui/", "label", "Web UI"));
        List<ReleaseEndpointDTO> endpoints = new ArrayList<>(List.of(
                endpoint("Ingress a.example.com/ui", "https://a.example.com:8443/ui"),
                endpoint("Ingress a.example.com/other", "https://a.example.com/other"),
                endpoint("LoadBalancer", "not a url")));

        ReleaseQuickLinks.apply(def, endpoints);
        assertEquals("Web UI", endpoints.get(0).getLabel());
        assertEquals("https://a.example.com:8443/ui", endpoints.get(0).getUrl());
        assertEquals("Ingress a.example.com/other", endpoints.get(1).getLabel());
        assertEquals("LoadBalancer", endpoints.get(2).getLabel());

        ReleaseQuickLinks.apply(new StackServiceDef(), endpoints);
        assertEquals("Ingress a.example.com/other", endpoints.get(1).getLabel());
    }
}
