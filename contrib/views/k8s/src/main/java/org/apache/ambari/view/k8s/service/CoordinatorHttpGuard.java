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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicy;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyBuilder;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPort;
import io.fabric8.kubernetes.api.model.networking.v1.NetworkPolicyPortBuilder;

/**
 * The NetworkPolicy that keeps the plain HTTP port of a Trino coordinator to the release's own pods while Trino
 * processes forwarded headers behind an ingress and terminates TLS itself.
 * <p>Trino then believes {@code X-Forwarded-Proto/For/Host} from whoever sends them: a pod reaching the HTTP port could
 * have credentials accepted in clear and fake the client address in audits. That port cannot be closed (the workers and
 * the coordinator talk over it), so the policy lets only pods of the release ({@code app.kubernetes.io/instance}) reach
 * it, and leaves every other port of the coordinator open to all as it is today: the HTTPS port (clients in other
 * namespaces, the ingress controller, Ranger's lookups) and the ports the values expose (the metrics exporter, JMX).
 * Workers are not selected: nothing changes for them.
 * <p>Written only with the ingress on and HTTPS on the coordinator. With TLS at the edge the HTTP port is the one the
 * ingress reaches, so it cannot be restricted, and no policy is written. A definition opts in with
 * {@code "coordinatorHttpGuard": true}.
 */
public final class CoordinatorHttpGuard {

    /** The name of the release's policy: {@code <release>-kdps-coordinator-http}. */
    public static String name(String release) {
        return release + "-kdps-coordinator-http";
    }

    private CoordinatorHttpGuard() {
    }

    /**
     * The policy of the release, or null when none is wanted (no ingress, or no HTTPS on the coordinator). Ports are
     * read from the chart values as Helm gets them: {@code overrides} (dotted paths) over {@code values}.
     */
    public static NetworkPolicy policy(String namespace, String release, Map<String, Object> values,
                                       Map<String, String> overrides) {
        if (!wanted(values, overrides) || noPolicyReason(values, overrides) != null) return null;
        int http = httpPort(values, overrides);
        TreeSet<Integer> open = new TreeSet<>();
        open.add(httpsPort(values, overrides));
        if (value(values, overrides, "coordinator.additionalExposedPorts") instanceof Map<?, ?> exposed) {
            for (Object entry : exposed.values()) {
                if (entry instanceof Map<?, ?> e && port(e.get("port"), -1) > 0) open.add(port(e.get("port"), -1));
            }
        }
        // Dotted overrides of exposed ports (coordinator.additionalExposedPorts.<name>.port).
        if (overrides != null) {
            overrides.forEach((k, v) -> {
                if (k.startsWith("coordinator.additionalExposedPorts.") && k.endsWith(".port") && port(v, -1) > 0) {
                    open.add(port(v, -1));
                }
            });
        }
        if (truthy(value(values, overrides, "jmx.enabled"))) {
            for (String p : List.of("jmx.registryPort", "jmx.serverPort")) {
                int jmx = port(value(values, overrides, p), -1);
                if (jmx > 0) open.add(jmx);
            }
        }
        open.remove(http);
        List<NetworkPolicyPort> openPorts = new ArrayList<>();
        for (int p : open) {
            openPorts.add(new NetworkPolicyPortBuilder().withProtocol("TCP").withPort(new IntOrString(p)).build());
        }
        return new NetworkPolicyBuilder()
                .withNewMetadata()
                    .withName(name(release))
                    .withNamespace(namespace)
                    .withLabels(KdpsReleaseObjects.labels(release))
                    .withAnnotations(KdpsReleaseObjects.annotations(namespace))
                .endMetadata()
                .withNewSpec()
                    .withNewPodSelector().withMatchLabels(coordinatorLabels(release)).endPodSelector()
                    .withPolicyTypes("Ingress")
                    // Every port, the HTTP one included, from the release's own pods (coordinator and workers).
                    .addNewIngress()
                        .addNewFrom()
                            .withNewPodSelector().addToMatchLabels("app.kubernetes.io/instance", release).endPodSelector()
                        .endFrom()
                    .endIngress()
                    // The other ports from anywhere, as without the policy.
                    .addNewIngress().withPorts(openPorts).endIngress()
                .endSpec()
                .build();
    }

    /** Whether the values ask for the guard: the ingress on and HTTPS on the coordinator. */
    static boolean wanted(Map<String, Object> values, Map<String, String> overrides) {
        return truthy(value(values, overrides, "ingress.enabled"))
                && truthy(value(values, overrides, "server.config.https.enabled"));
    }

    /**
     * Why no policy is written although the values ask for one, or null: the HTTPS port is the HTTP one, so the port
     * left open to all would be the one to restrict (and a rule with no port would let everything through).
     */
    public static String noPolicyReason(Map<String, Object> values, Map<String, String> overrides) {
        if (!wanted(values, overrides)) return null;
        int http = httpPort(values, overrides);
        if (httpsPort(values, overrides) == http) {
            return "No NetworkPolicy for the coordinator: its HTTPS port is its HTTP port (" + http + "), so KDPS cannot"
                    + " keep one to the release's pods and leave the other open. Give HTTPS a port of its own.";
        }
        return null;
    }

    /** The labels of the pods the policy selects: the release's coordinator. */
    public static Map<String, String> coordinatorLabels(String release) {
        return Map.of("app.kubernetes.io/instance", release, "app.kubernetes.io/component", "coordinator");
    }

    private static int httpPort(Map<String, Object> values, Map<String, String> overrides) {
        return port(value(values, overrides, "service.port"), 8080);
    }

    private static int httpsPort(Map<String, Object> values, Map<String, String> overrides) {
        return port(value(values, overrides, "server.config.https.port"), 8443);
    }

    @SuppressWarnings("unchecked")
    static Object value(Map<String, Object> values, Map<String, String> overrides, String path) {
        if (overrides != null && overrides.containsKey(path)) return overrides.get(path);
        Object cur = values;
        for (String part : path.split("\\.")) {
            if (!(cur instanceof Map<?, ?> m)) return null;
            cur = ((Map<String, Object>) m).get(part);
        }
        return cur;
    }

    private static boolean truthy(Object v) {
        return v != null && "true".equalsIgnoreCase(String.valueOf(v).trim());
    }

    private static int port(Object v, int otherwise) {
        if (v == null) return otherwise;
        try {
            double d = Double.parseDouble(String.valueOf(v).trim());
            int p = (int) d;
            return p > 0 && p < 65536 ? p : otherwise;
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }
}
