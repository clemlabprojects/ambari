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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.http.HttpClient;
import io.fabric8.kubernetes.client.http.HttpRequest;
import io.fabric8.kubernetes.client.http.HttpResponse;

/**
 * The Helm releases of a cluster as the Releases page lists them, read without Helm.
 * <p>
 * Helm keeps each revision of a release in a Secret ({@code sh.helm.release.v1.<name>.v<revision>}) whose labels give
 * the release name, its status and its revision, and whose payload is the whole release: the chart with its
 * templates, the values and the rendered manifests. {@code helm list} downloads and unpacks the payload of every
 * revision of every release to print five columns. This index asks the API server for the Secrets' metadata only
 * (no payload travels), keeps the newest revision of each release, and takes the two columns the labels lack, the
 * chart and the application version, from the payload of that one revision, read once: a revision's chart never
 * changes, so it is remembered by the Secret's uid.
 * <p>
 * Installing, upgrading, rolling back and inspecting a release still go through Helm.
 */
public class HelmReleaseIndex {

    private static final Logger LOG = LoggerFactory.getLogger(HelmReleaseIndex.class);

    /** One release as {@code helm list --all} prints it. */
    public static final class Listed {
        public final String name;
        public final String namespace;
        /** Helm's status of the newest revision: deployed, failed, pending-install, uninstalling, ... */
        public final String status;
        public final int revision;
        /** {@code <chart name>-<chart version>}, or null when the revision's payload could not be read. */
        public final String chart;
        public final String appVersion;
        /** Whether one of the release's revisions carries the label KDPS puts on what it deploys. */
        public final boolean kdpsManaged;

        Listed(String name, String namespace, String status, int revision, String chart, String appVersion,
               boolean kdpsManaged) {
            this.name = name;
            this.namespace = namespace;
            this.status = status;
            this.revision = revision;
            this.chart = chart;
            this.appVersion = appVersion;
            this.kdpsManaged = kdpsManaged;
        }
    }

    /** The metadata of one release Secret. */
    static final class Revision {
        final String namespace;
        final String secretName;
        final String uid;
        final Map<String, String> labels;

        Revision(String namespace, String secretName, String uid, Map<String, String> labels) {
            this.namespace = namespace;
            this.secretName = secretName;
            this.uid = uid;
            this.labels = labels == null ? Map.of() : labels;
        }
    }

    /** The chart columns of one revision. */
    static final class ChartInfo {
        static final ChartInfo UNKNOWN = new ChartInfo(null, null);
        final String chart;
        final String appVersion;

        ChartInfo(String chart, String appVersion) {
            this.chart = chart;
            this.appVersion = appVersion;
        }
    }

    /** Lists the metadata of the release Secrets of a namespace, or of every namespace for {@code null}. */
    interface MetadataLister {
        List<Revision> list(String namespace);
    }

    /** Reads the payload ({@code data.release}, as Kubernetes stores it) of one release Secret; null when gone. */
    interface PayloadReader {
        String read(String namespace, String secretName);
    }

    /** How long a cluster is given to answer the metadata listing, which takes milliseconds on a cluster that is up. */
    static final int ANSWER_WITHIN_SECONDS = 10;
    /** How long a cluster that did not answer is left alone before it is asked again. */
    static final int NOT_ASKED_AGAIN_SECONDS = 30;
    /** API server address to the time ({@link System#nanoTime()}) before which it is not asked again. */
    private static final Map<String, Long> UNREACHABLE_UNTIL = new java.util.concurrent.ConcurrentHashMap<>();

    private static final int MAX_REMEMBERED = 4000;
    /** Chart columns by Secret uid, shared by every index: a uid names one revision of one release for ever. */
    private static final Map<String, ChartInfo> CHART_BY_UID = Collections.synchronizedMap(
            new LinkedHashMap<String, ChartInfo>(256, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ChartInfo> eldest) {
                    return size() > MAX_REMEMBERED;
                }
            });

    private static final Comparator<Listed> ORDER = Comparator
            .comparing((Listed r) -> r.name, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(r -> r.namespace, Comparator.nullsLast(Comparator.naturalOrder()));

    private final MetadataLister lister;
    private final PayloadReader payloads;
    private final NamespaceScope namespaceScope;

    public HelmReleaseIndex(KubernetesClient client, NamespaceScope namespaceScope) {
        this(namespace -> listMetadata(client, namespace),
                (namespace, secretName) -> {
                    Secret secret = client.secrets().inNamespace(namespace).withName(secretName).get();
                    return secret == null || secret.getData() == null ? null : secret.getData().get("release");
                },
                namespaceScope);
    }

    HelmReleaseIndex(MetadataLister lister, PayloadReader payloads, NamespaceScope namespaceScope) {
        this.lister = Objects.requireNonNull(lister, "lister");
        this.payloads = Objects.requireNonNull(payloads, "payloads");
        this.namespaceScope = namespaceScope;
    }

    /**
     * The releases of a namespace, or of every namespace the account can read for {@code null}, by release name then
     * namespace: the order and the rows of {@code helm list --all}.
     *
     * @throws RuntimeException when the Secrets cannot be listed
     */
    public List<Listed> list(String namespace) {
        List<Revision> revisions;
        if (namespace != null || namespaceScope == null) {
            revisions = lister.list(namespace);
        } else {
            // An account limited to its own projects may not list Secrets across the cluster: walked by namespace.
            revisions = namespaceScope.listAcrossNamespaces(NamespaceScope.Resource.SECRETS,
                    () -> lister.list(null), lister::list);
        }
        return latest(revisions);
    }

    /** The newest revision of each release, with its chart columns. */
    List<Listed> latest(List<Revision> revisions) {
        Map<String, Revision> newest = new LinkedHashMap<>();
        Map<String, Boolean> managed = new LinkedHashMap<>();
        for (Revision revision : revisions) {
            String name = revision.labels.get("name");
            if (name == null || name.isEmpty() || revision.namespace == null) {
                continue;
            }
            String key = revision.namespace + "/" + name;
            Revision known = newest.get(key);
            if (known == null || revisionOf(revision) > revisionOf(known)) {
                newest.put(key, revision);
            }
            if (KubernetesService.KDPS_MANAGED_LABEL_VALUE.equals(
                    revision.labels.get(KubernetesService.KDPS_MANAGED_LABEL_KEY))) {
                managed.put(key, Boolean.TRUE);
            }
        }
        List<Listed> out = new ArrayList<>(newest.size());
        for (Map.Entry<String, Revision> entry : newest.entrySet()) {
            Revision revision = entry.getValue();
            ChartInfo chart = chartOf(revision);
            String status = revision.labels.get("status");
            out.add(new Listed(revision.labels.get("name"), revision.namespace,
                    status == null || status.isEmpty() ? "unknown" : status, revisionOf(revision),
                    chart.chart, chart.appVersion, managed.containsKey(entry.getKey())));
        }
        out.sort(ORDER);
        return out;
    }

    private static int revisionOf(Revision revision) {
        try {
            return Integer.parseInt(revision.labels.getOrDefault("version", "0"));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The chart columns of a revision: remembered, else read from its payload. Never fails the listing. */
    private ChartInfo chartOf(Revision revision) {
        ChartInfo known = revision.uid == null ? null : CHART_BY_UID.get(revision.uid);
        if (known != null) {
            return known;
        }
        try {
            ChartInfo read = chartInfo(payloads.read(revision.namespace, revision.secretName));
            if (read != ChartInfo.UNKNOWN && revision.uid != null) {
                CHART_BY_UID.put(revision.uid, read);
            }
            return read;
        } catch (RuntimeException e) {
            LOG.warn("Could not read the chart of release Secret {}/{}: {}", revision.namespace, revision.secretName,
                    e.toString());
            return ChartInfo.UNKNOWN;
        }
    }

    /**
     * The chart columns of a release payload as Kubernetes stores it: base64 (the Secret) of base64 (Helm) of a
     * gzipped JSON document. Only the start of the document is unpacked: {@code chart.metadata} comes before the
     * chart's templates, the values and the manifests.
     */
    static ChartInfo chartInfo(String payload) {
        if (payload == null || payload.isEmpty()) {
            return ChartInfo.UNKNOWN;
        }
        try {
            byte[] helm = Base64.getDecoder().decode(Base64.getMimeDecoder().decode(payload));
            InputStream in = new ByteArrayInputStream(helm);
            if (helm.length > 2 && (helm[0] & 0xff) == 0x1f && (helm[1] & 0xff) == 0x8b) {
                in = new GZIPInputStream(in);
            }
            try (JsonParser parser = new JsonFactory().createParser(in)) {
                if (parser.nextToken() != JsonToken.START_OBJECT) {
                    return ChartInfo.UNKNOWN;
                }
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    String field = parser.getCurrentName();
                    parser.nextToken();
                    if (!"chart".equals(field)) {
                        parser.skipChildren();
                        continue;
                    }
                    while (parser.nextToken() == JsonToken.FIELD_NAME) {
                        String chartField = parser.getCurrentName();
                        parser.nextToken();
                        if (!"metadata".equals(chartField)) {
                            parser.skipChildren();
                            continue;
                        }
                        JsonNode metadata = new ObjectMapper().readTree(parser);
                        String name = text(metadata, "name");
                        String version = text(metadata, "version");
                        String chart = name == null ? null : version == null ? name : name + "-" + version;
                        return new ChartInfo(chart, text(metadata, "appVersion"));
                    }
                    return ChartInfo.UNKNOWN;
                }
            }
        } catch (IOException | RuntimeException e) {
            LOG.debug("Unreadable release payload: {}", e.toString());
        }
        return ChartInfo.UNKNOWN;
    }

    /** Whether a listing failed because the cluster's API server could not be reached at all. */
    public static boolean isUnreachable(Throwable failure) {
        Throwable t = failure;
        for (int depth = 0; t != null && depth < 12; depth++, t = t.getCause()) {
            if (t instanceof java.net.ConnectException || t instanceof java.net.UnknownHostException
                    || t instanceof java.net.NoRouteToHostException || t instanceof java.net.SocketTimeoutException
                    || t instanceof java.util.concurrent.TimeoutException
                    || t instanceof java.nio.channels.UnresolvedAddressException) {
                return true;
            }
        }
        return false;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() || value.asText().isEmpty() ? null : value.asText();
    }

    /**
     * The metadata of the release Secrets, asked for as a {@code PartialObjectMetadataList} so that the API server
     * sends no payload.
     */
    static List<Revision> listMetadata(KubernetesClient client, String namespace) {
        String base = client.getMasterUrl().toString();
        if (!base.endsWith("/")) {
            base += "/";
        }
        String path = namespace == null ? "api/v1/secrets"
                : "api/v1/namespaces/" + URLEncoder.encode(namespace, StandardCharsets.UTF_8) + "/secrets";
        Long retryAt = UNREACHABLE_UNTIL.get(base);
        if (retryAt != null) {
            long left = retryAt - System.nanoTime();
            if (left > 0) {
                // Asked a moment ago without an answer: the page is refreshed often, each time waiting again.
                throw new KubernetesClientException("The cluster at " + base + " did not answer a moment ago; it is "
                        + "asked again in " + (TimeUnit.NANOSECONDS.toSeconds(left) + 1) + " s",
                        new java.net.ConnectException("not asked again yet"));
            }
            UNREACHABLE_UNTIL.remove(base);
        }
        HttpClient http = client.getHttpClient();
        ObjectMapper mapper = new ObjectMapper();
        List<Revision> out = new ArrayList<>();
        String next = null;
        do {
            String uri = base + path + "?labelSelector=" + URLEncoder.encode("owner=helm", StandardCharsets.UTF_8)
                    + "&limit=500" + (next == null ? "" : "&continue=" + URLEncoder.encode(next, StandardCharsets.UTF_8));
            HttpRequest request = http.newHttpRequestBuilder().uri(uri)
                    .header("Accept", "application/json;as=PartialObjectMetadataList;g=meta.k8s.io;v=v1,application/json")
                    .build();
            HttpResponse<String> response;
            try {
                response = http.sendAsync(request, String.class).get(ANSWER_WITHIN_SECONDS, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new KubernetesClientException("Interrupted while listing the Helm release Secrets", e);
            } catch (Exception e) {
                KubernetesClientException failure = new KubernetesClientException(
                        "Could not list the Helm release Secrets: " + e.getMessage(), e);
                if (isUnreachable(failure)) {
                    UNREACHABLE_UNTIL.put(base, System.nanoTime() + TimeUnit.SECONDS.toNanos(NOT_ASKED_AGAIN_SECONDS));
                }
                throw failure;
            }
            if (!response.isSuccessful()) {
                // Carries the HTTP code, which is how a refusal for lack of rights (403) is told from a failure.
                throw new KubernetesClientException("Listing the Helm release Secrets"
                        + (namespace == null ? "" : " of namespace " + namespace) + " failed", response.code(), null);
            }
            try {
                JsonNode list = mapper.readTree(response.body());
                for (JsonNode item : list.path("items")) {
                    JsonNode metadata = item.path("metadata");
                    Map<String, String> labels = new LinkedHashMap<>();
                    metadata.path("labels").fields().forEachRemaining(l -> labels.put(l.getKey(), l.getValue().asText()));
                    out.add(new Revision(text(metadata, "namespace"), text(metadata, "name"), text(metadata, "uid"),
                            labels));
                }
                next = text(list.path("metadata"), "continue");
            } catch (IOException e) {
                throw new KubernetesClientException("Unreadable list of Helm release Secrets: " + e.getMessage(), e);
            }
        } while (next != null);
        return out;
    }
}
