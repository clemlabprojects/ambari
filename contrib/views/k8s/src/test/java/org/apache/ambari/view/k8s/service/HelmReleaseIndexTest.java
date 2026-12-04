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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.zip.GZIPOutputStream;

import org.junit.jupiter.api.Test;

class HelmReleaseIndexTest {

    /** A release payload as Kubernetes stores it: base64 of Helm's base64 of the gzipped release document. */
    static String payload(String chart, String version, String appVersion) throws Exception {
        String json = "{\"name\":\"r\",\"info\":{\"status\":\"deployed\",\"notes\":\"chart metadata below\"},"
                + "\"chart\":{\"metadata\":{\"name\":\"" + chart + "\",\"version\":\"" + version + "\""
                + (appVersion == null ? "" : ",\"appVersion\":\"" + appVersion + "\"") + "},"
                + "\"templates\":[{\"name\":\"t.yaml\",\"data\":\"" + "A".repeat(20_000) + "\"}],\"values\":{\"a\":1}},"
                + "\"config\":{\"chart\":{\"metadata\":{\"name\":\"decoy\"}}},\"manifest\":\"---\",\"version\":3}";
        ByteArrayOutputStream gz = new ByteArrayOutputStream();
        try (GZIPOutputStream out = new GZIPOutputStream(gz)) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        String helm = Base64.getEncoder().encodeToString(gz.toByteArray());
        return Base64.getEncoder().encodeToString(helm.getBytes(StandardCharsets.UTF_8));
    }

    private final List<String> payloadsRead = new ArrayList<>();
    private final Map<String, String> payloads = new java.util.HashMap<>();
    private final List<HelmReleaseIndex.Revision> revisions = new ArrayList<>();

    private HelmReleaseIndex index() {
        return new HelmReleaseIndex(
                namespace -> revisions.stream().filter(r -> namespace == null || namespace.equals(r.namespace))
                        .collect(Collectors.toList()),
                (namespace, secret) -> {
                    payloadsRead.add(namespace + "/" + secret);
                    return payloads.get(namespace + "/" + secret);
                }, null);
    }

    private void revision(String namespace, String release, int revision, String status, String chart, String version,
                          String appVersion, boolean kdps) throws Exception {
        String secret = "sh.helm.release.v1." + release + ".v" + revision;
        Map<String, String> labels = new java.util.LinkedHashMap<>(Map.of("owner", "helm", "name", release,
                "status", status, "version", String.valueOf(revision)));
        if (kdps) {
            labels.put(KubernetesService.KDPS_MANAGED_LABEL_KEY, KubernetesService.KDPS_MANAGED_LABEL_VALUE);
        }
        revisions.add(new HelmReleaseIndex.Revision(namespace, secret, UUID.randomUUID().toString(), labels));
        payloads.put(namespace + "/" + secret, payload(chart, version, appVersion));
    }

    @Test
    void eachReleaseIsListedOnceWithItsNewestRevisionLikeHelmListAll() throws Exception {
        revision("analytics", "trino", 1, "superseded", "trino", "1.44.5", "483", true);
        revision("analytics", "trino", 10, "deployed", "trino", "1.44.6", "484.1.3.2.0-83", false);
        revision("analytics", "trino", 9, "superseded", "trino", "1.44.6", "484", false);
        revision("bi", "superset", 2, "failed", "superset", "0.12.58", "4.1.4", false);
        revision("bi", "superset", 1, "deployed", "superset", "0.12.57", "4.1.4", false);
        revision("zeta", "alpha", 1, "pending-install", "alpha", "0.1.0", null, false);

        List<HelmReleaseIndex.Listed> listed = index().list(null);

        // By release name, then namespace: Helm's order.
        assertEquals(List.of("alpha", "superset", "trino"), listed.stream().map(r -> r.name).collect(Collectors.toList()));
        HelmReleaseIndex.Listed trino = listed.get(2);
        assertEquals("analytics", trino.namespace);
        assertEquals("deployed", trino.status);
        assertEquals(10, trino.revision);
        assertEquals("trino-1.44.6", trino.chart);
        assertEquals("484.1.3.2.0-83", trino.appVersion);
        // The newest revision is the row, even when it failed and an older one is the deployed one.
        assertEquals("failed", listed.get(1).status);
        assertEquals("superset-0.12.58", listed.get(1).chart);
        assertEquals("pending-install", listed.get(0).status);
        assertNull(listed.get(0).appVersion);
    }

    @Test
    void aReleaseIsKdpsManagedWhenAnyOfItsRevisionsCarriesTheLabel() throws Exception {
        revision("analytics", "trino", 1, "superseded", "trino", "1.44.5", "483", true);
        revision("analytics", "trino", 2, "deployed", "trino", "1.44.6", "484", false);
        revision("bi", "superset", 1, "deployed", "superset", "0.12.58", "4.1.4", false);

        List<HelmReleaseIndex.Listed> listed = index().list(null);

        assertFalse(listed.get(0).kdpsManaged, "superset");
        assertTrue(listed.get(1).kdpsManaged, "trino");
    }

    @Test
    void onlyTheNewestRevisionsPayloadIsReadAndOnlyOnce() throws Exception {
        revision("analytics", "trino", 1, "superseded", "trino", "1.44.5", "483", false);
        revision("analytics", "trino", 2, "deployed", "trino", "1.44.6", "484", false);

        index().list(null);
        index().list("analytics");
        index().list(null);

        assertEquals(List.of("analytics/sh.helm.release.v1.trino.v2"), payloadsRead);
    }

    @Test
    void anUpgradeIsANewSecretWhoseChartIsReadThen() throws Exception {
        revision("analytics", "trino", 1, "deployed", "trino", "1.44.5", "483", false);
        assertEquals("trino-1.44.5", index().list(null).get(0).chart);

        revision("analytics", "trino", 2, "deployed", "trino", "1.44.6", "484", false);

        assertEquals("trino-1.44.6", index().list(null).get(0).chart);
        assertEquals(2, payloadsRead.size());
    }

    @Test
    void aNamespaceListsItsOwnReleasesOnly() throws Exception {
        revision("analytics", "trino", 1, "deployed", "trino", "1.44.6", "484", false);
        revision("bi", "trino", 1, "deployed", "trino", "1.44.6", "484", false);

        assertEquals(List.of("bi"), index().list("bi").stream().map(r -> r.namespace).collect(Collectors.toList()));
        assertEquals(2, index().list(null).size());
    }

    @Test
    void aPayloadThatCannotBeReadLeavesTheReleaseListedWithoutItsChart() throws Exception {
        revision("analytics", "trino", 1, "deployed", "trino", "1.44.6", "484", false);
        payloads.put("analytics/sh.helm.release.v1.trino.v1", "not a release");

        HelmReleaseIndex.Listed trino = index().list(null).get(0);

        assertEquals("trino", trino.name);
        assertEquals("deployed", trino.status);
        assertNull(trino.chart);
        // Not remembered as unknown: read again next time.
        payloads.put("analytics/sh.helm.release.v1.trino.v1", payload("trino", "1.44.6", "484"));
        assertEquals("trino-1.44.6", index().list(null).get(0).chart);
    }

    @Test
    void theChartIsTheReleasesOwnNotAnotherMetadataFurtherInThePayload() throws Exception {
        HelmReleaseIndex.ChartInfo info = HelmReleaseIndex.chartInfo(payload("openmetadata", "1.13.45", "1.12.6"));

        assertEquals("openmetadata-1.13.45", info.chart);
        assertEquals("1.12.6", info.appVersion);
        assertNull(HelmReleaseIndex.chartInfo(null).chart);
        assertNull(HelmReleaseIndex.chartInfo("").chart);
    }

    @Test
    void aClusterThatDoesNotAnswerIsToldFromAListingThatFailed() {
        assertTrue(HelmReleaseIndex.isUnreachable(new io.fabric8.kubernetes.client.KubernetesClientException(
                "Could not list the Helm release Secrets", new java.util.concurrent.ExecutionException(
                        new java.net.ConnectException("Failed to connect to k8s21/192.168.1.2:6443")))));
        assertTrue(HelmReleaseIndex.isUnreachable(new RuntimeException(new java.net.UnknownHostException("k8s21"))));
        assertTrue(HelmReleaseIndex.isUnreachable(new RuntimeException(new java.util.concurrent.TimeoutException())));
        // Refused for lack of rights, or an answer that cannot be read: the cluster is there, Helm may still list.
        assertFalse(HelmReleaseIndex.isUnreachable(
                new io.fabric8.kubernetes.client.KubernetesClientException("forbidden", 403, null)));
        assertFalse(HelmReleaseIndex.isUnreachable(new IllegalStateException("unreadable")));
    }
}
