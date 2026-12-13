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

import java.net.URI;
import java.util.List;
import java.util.Map;

/**
 * Names the addresses of a release from its service definition's {@code quickLinks}: the Ingress path or Route whose
 * path is an entry's takes the entry's label, and its {@code urlPath} when it has one.
 */
public final class ReleaseQuickLinks {

    private ReleaseQuickLinks() {}

    /**
     * Applies the definition's quick links to the endpoints, in place. Endpoints no entry names are left as they are,
     * as are all of them for a definition without quick links.
     */
    public static void apply(StackServiceDef def, List<ReleaseEndpointDTO> endpoints) {
        if (def == null || def.quickLinks == null || def.quickLinks.isEmpty() || endpoints == null) {
            return;
        }
        for (ReleaseEndpointDTO endpoint : endpoints) {
            URI uri = parse(endpoint.getUrl());
            if (uri == null || uri.getHost() == null) {
                continue;
            }
            String path = normalize(uri.getPath());
            for (Map<String, Object> link : def.quickLinks) {
                if (link == null || !path.equals(normalize(text(link.get("path")))) || text(link.get("label")).isEmpty()) {
                    continue;
                }
                endpoint.setLabel(text(link.get("label")));
                String urlPath = text(link.get("urlPath"));
                if (!urlPath.isEmpty()) {
                    endpoint.setUrl(uri.getScheme() + "://" + uri.getRawAuthority()
                            + (urlPath.startsWith("/") ? urlPath : "/" + urlPath));
                }
                break;
            }
        }
    }

    /** A path without its trailing slash; the root is {@code /}. */
    static String normalize(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String p = path.trim();
        while (p.length() > 1 && p.endsWith("/")) {
            p = p.substring(0, p.length() - 1);
        }
        return p.startsWith("/") ? p : "/" + p;
    }

    private static URI parse(String url) {
        try {
            return url == null || url.isBlank() ? null : URI.create(url.trim());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }
}
