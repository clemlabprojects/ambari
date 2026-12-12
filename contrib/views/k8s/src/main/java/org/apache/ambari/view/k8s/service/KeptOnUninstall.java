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

import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a release's chart leaves in place on uninstall (service.json {@code keptOnUninstall}): what the uninstall
 * confirmation offers to keep, and the deletion of what the operator chose not to keep.
 */
public final class KeptOnUninstall {

    private static final Logger LOG = LoggerFactory.getLogger(KeptOnUninstall.class);

    private KeptOnUninstall() {}

    /** One object a release keeps, named for this release. */
    public record Entry(String key, String label, String help, String group, String version, String plural,
                        String kind, String name) {
        /** As the operator reads it: {@code <Kind>/<name>}. */
        public String object() {
            return kind + "/" + name;
        }

        Map<String, Object> asMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("key", key);
            m.put("label", label);
            if (help != null) m.put("help", help);
            m.put("object", object());
            return m;
        }
    }

    /**
     * The objects the release keeps on uninstall: the definition's entries whose {@code whenValuesTrue} paths are all
     * true in the release's deployed values.
     */
    public static List<Entry> of(StackServiceDef def, String releaseName, Map<String, Object> deployedValues) {
        List<Entry> entries = new ArrayList<>();
        if (def == null || def.keptOnUninstall == null || deployedValues == null) {
            return entries;
        }
        for (Map<String, Object> spec : def.keptOnUninstall) {
            if (spec == null || !allTrue(spec.get("whenValuesTrue"), deployedValues)) continue;
            String key = text(spec.get("key"));
            String name = text(spec.get("nameTemplate")).replace("{{releaseName}}", releaseName);
            if (key.isEmpty() || name.isEmpty() || text(spec.get("plural")).isEmpty()) continue;
            entries.add(new Entry(key, text(spec.get("label")), spec.get("help") == null ? null : text(spec.get("help")),
                    text(spec.get("group")), text(spec.get("version")), text(spec.get("plural")),
                    text(spec.get("kind")), name));
        }
        return entries;
    }

    /** The entries as the uninstall confirmation lists them. */
    public static List<Map<String, Object>> describe(List<Entry> entries) {
        List<Map<String, Object>> out = new ArrayList<>();
        entries.forEach(e -> out.add(e.asMap()));
        return out;
    }

    /**
     * Deletes the kept objects the operator chose not to keep ({@code remove}, by key). Never throws: what could not be
     * deleted is reported with the command that deletes it.
     *
     * @return {@code kept} (objects left in place), {@code removed} and {@code left} ({@code object}, {@code reason},
     *         {@code command}); null when the release keeps nothing
     */
    public static Map<String, Object> apply(KubernetesClient client, String namespace, List<Entry> entries,
                                            Collection<String> remove) {
        if (entries == null || entries.isEmpty()) {
            return null;
        }
        List<String> kept = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        List<Map<String, String>> left = new ArrayList<>();
        for (Entry e : entries) {
            if (remove == null || !remove.contains(e.key())) {
                kept.add(e.object());
                continue;
            }
            String command = "kubectl -n " + namespace + " delete " + e.plural()
                    + (e.group().isEmpty() ? "" : "." + e.group()) + " " + e.name();
            try {
                ResourceDefinitionContext rdc = new ResourceDefinitionContext.Builder()
                        .withGroup(e.group()).withVersion(e.version()).withPlural(e.plural()).withKind(e.kind())
                        .withNamespaced(true).build();
                client.genericKubernetesResources(rdc).inNamespace(namespace).withName(e.name()).delete();
                removed.add(e.object());
            } catch (Exception ex) {
                LOG.warn("Could not delete {} in {}: {}", e.object(), namespace, ex.toString());
                Map<String, String> l = new LinkedHashMap<>();
                l.put("object", e.object());
                l.put("reason", ex.getMessage() == null ? ex.toString() : ex.getMessage());
                l.put("command", command);
                left.add(l);
            }
        }
        Map<String, Object> report = new LinkedHashMap<>();
        report.put("kept", kept);
        report.put("removed", removed);
        report.put("left", left);
        return report;
    }

    private static boolean allTrue(Object paths, Map<String, Object> values) {
        if (!(paths instanceof List<?> list)) return true;
        for (Object path : list) {
            Object v = ConfigResolutionService.getByDottedPath(values, String.valueOf(path));
            if (v == null || !"true".equalsIgnoreCase(String.valueOf(v).trim())) return false;
        }
        return true;
    }

    private static String text(Object v) {
        return v == null ? "" : String.valueOf(v).trim();
    }
}
