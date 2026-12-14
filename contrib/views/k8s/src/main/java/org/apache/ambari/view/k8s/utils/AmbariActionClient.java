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

package org.apache.ambari.view.k8s.utils;

import com.google.gson.*;
import org.apache.ambari.view.URLStreamProvider;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.security.EncryptedEnvelope;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.TimeUnit;

import org.apache.ambari.view.k8s.service.CommandService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.ws.rs.core.MultivaluedMap;

/**
 * Tiny client around Ambari Server REST needed for:
 *  - POST /api/v1/clusters/{cluster}/requests  (submit action)
 *  - GET  /api/v1/clusters/{cluster}/requests/{id} (poll status)
 *  - GET  /api/v1/clusters/{cluster}/requests/{id}/tasks?fields=structured_out (fetch keytab payload metadata)
 *  - POST /api/v1/clusters/{cluster}/adhoc_keytab/payloads/{payloadRef}/read (read keytab payload)
 *  - POST /api/v1/clusters/{cluster}/adhoc_keytab/payloads/{payloadRef}/ack (acknowledge/delete keytab payload)
 *
 * Authentication/headers:
 *  - Uses the View's URLStreamProvider so we don't hand-roll cookies/auth.
 */
public class AmbariActionClient {

    private final ViewContext ctx;
    private final URLStreamProvider stream;
    private final String ambariApiBase; // e.g. "http://localhost:8080/api/v1"
    private final String clusterName;
    private final Map<String,String> defaultHeaders;
    private static final String AMBARI_ADMINISTRATOR = "AMBARI.ADMINISTRATOR";
    /** The view permission that lets an account open a view instance, and nothing else. */
    private static final String VIEW_USER = "VIEW.USER";

    /**
     * Query, appended to {@code /users/<name>}, that lists every privilege of a user: those granted to the user's
     * groups and the implicit ones included. The {@code Users/admin} flag of the user resource only reflects
     * privileges granted to the user by name, so a member of an administrators group reads as a non-administrator.
     */
    public static final String PRIVILEGES_QUERY = "/privileges?fields=PrivilegeInfo/permission_name,PrivilegeInfo/type";
    private Map<String,AmbariConfigPropertiesTypes> defaultConfigTypes;

    /**
     * When false, the read-path methods used against a REMOTE context's Ambari
     * (listClusters / getDesiredConfigPropert* / getComponentHosts / getServerAndStackInfo)
     * bypass the View's truststore-backed URLStreamProvider and use a trust-all HTTPS client
     * instead — the "ignore self-signed cert" toggle for a remote Ambari. Defaults to true
     * (verify), so the local-Ambari paths and every write path are unaffected.
     */
    private boolean verifySsl = true;

    /** Trust manager that accepts any server certificate — used ONLY when {@link #verifySsl} is false. */
    private static final javax.net.ssl.TrustManager[] TRUST_ALL = new javax.net.ssl.TrustManager[] {
        new javax.net.ssl.X509TrustManager() {
            public void checkClientTrusted(java.security.cert.X509Certificate[] chain, String authType) {}
            public void checkServerTrusted(java.security.cert.X509Certificate[] chain, String authType) {}
            public java.security.cert.X509Certificate[] getAcceptedIssuers() { return new java.security.cert.X509Certificate[0]; }
        }
    };

    /** Fluent toggle for TLS verification on the remote read-path (see {@link #verifySsl}). */
    public AmbariActionClient verifySsl(boolean verify) {
        this.verifySsl = verify;
        return this;
    }


    private static final Logger LOG = LoggerFactory.getLogger(AmbariActionClient.class);
    private static final Gson GSON = new Gson();
    public record AdhocKeytabPayloadMetadata(String payloadRef, String payloadSha256, Integer kvno, Boolean created) {}

    public AmbariActionClient(ViewContext ctx, String ambariApiBase, String clusterName, Map<String,String> defaultHeaders) {
        this.ctx = ctx;
        this.stream = ctx.getURLStreamProvider();
        this.ambariApiBase = ambariApiBase.endsWith("/") ? ambariApiBase.substring(0, ambariApiBase.length()-1) : ambariApiBase;
        this.clusterName = clusterName;
        this.defaultHeaders = defaultHeaders == null ? new LinkedHashMap<>() : new LinkedHashMap<>(defaultHeaders);
        LOG.debug("AmbariActionClient initialized with header keys: {}", this.defaultHeaders.keySet());
        this.initializeMainConfigurations();
    }

    public AmbariActionClient(ViewContext ctx, String ambariApiBase, Map<String,String> defaultHeaders) {
        this.ctx = ctx;
        this.stream = ctx.getURLStreamProvider();
        this.ambariApiBase = ambariApiBase.endsWith("/")
                ? ambariApiBase.substring(0, ambariApiBase.length() - 1)
                : ambariApiBase;
        this.clusterName = null; // will be resolved later by the caller
        this.defaultHeaders = defaultHeaders == null ? new LinkedHashMap<>() : new LinkedHashMap<>(defaultHeaders);
        LOG.debug("AmbariActionClient initialized with header keys: {}", this.defaultHeaders.keySet());
        this.initializeMainConfigurations();
    }
    public AmbariActionClient(ViewContext ctx, String ambariApiBase, String clusterName) {
        this(ctx, ambariApiBase, clusterName, null);
        this.initializeMainConfigurations();
    }

    /**
     * Asks Ambari to issue a keytab for a principal and returns the Ambari request id.
     * {@code namespace} is the Kubernetes namespace whose Secret receives the keytab: Ambari only
     * issues keytabs for principals named after that namespace.
     */
    public int submitGenerateAdhocKeytab(
            String principal,
            String namespace,         // namespace of the Secret receiving the keytab
            String kdcType,           // e.g. "IPA" or null
            String defaultRealm,      // e.g. "DEV21.HADOOP.CLEMLAB.COM" or null
            Integer timeoutSeconds,   // e.g. 600 or null
            String context            // e.g. "Generate ad-hoc keytab ..." or null
    ) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/adhoc_keytab";
        String payload = adhocKeytabRequestBody(clusterName, principal, namespace, kdcType, defaultRealm,
                timeoutSeconds, context).toString();

        try (InputStream is = stream.readFrom(
                url,
                "POST",
                payload,
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                throw new IllegalStateException("Unexpected response for adhoc keytab submission: " + json);
            }
            return ro.get("id").getAsInt();
        }
    }

    /**
     * The body of {@code POST /clusters/{cluster}/adhoc_keytab}, with the namespaced properties the
     * Ambari resource provider expects.
     */
    static JsonObject adhocKeytabRequestBody(String clusterName, String principal, String namespace, String kdcType,
                                             String defaultRealm, Integer timeoutSeconds, String context) {
        JsonObject root = new JsonObject();

        // RequestInfo block
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context",
                (context == null || context.isEmpty())
                        ? "Generate ad-hoc keytab for " + principal
                        : context);

        // operation_level helps Ambari set up the request context
        JsonObject opLevel = new JsonObject();
        opLevel.addProperty("level", "CLUSTER");
        opLevel.addProperty("cluster_name", clusterName);
        requestInfo.add("operation_level", opLevel);

        root.add("RequestInfo", requestInfo);

        // Body block (namespaced properties, as our provider expects)
        JsonObject body = new JsonObject();
        body.addProperty("Clusters/cluster_name", clusterName);
        body.addProperty("AdhocKeytab/principal", principal);
        body.addProperty("AdhocKeytab/namespace", namespace);
        if (kdcType != null)      body.addProperty("AdhocKeytab/kdc_type", kdcType);
        if (defaultRealm != null) body.addProperty("AdhocKeytab/default_realm", defaultRealm);
        if (timeoutSeconds != null) body.addProperty("AdhocKeytab/timeout", timeoutSeconds);
        root.add("Body", body);
        return root;
    }

    /**
     * Runs a stack custom command on one service component and returns the Ambari request id.
     * {@code parameters} reach the script as {@code config['commandParams']}, which is how KDPS hands
     * per-release facts (a bucket name, an S3 identity) to code that runs on the cluster with the
     * cluster's own credentials — the same division of labour as the ad-hoc keytab.
     */
    public int submitCustomCommand(String serviceName, String componentName, String command,
                                   Map<String, String> parameters, String context) throws Exception {
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("command", command);
        requestInfo.addProperty("context", (context == null || context.isEmpty()) ? command : context);
        JsonObject opLevel = new JsonObject();
        opLevel.addProperty("level", "SERVICE");
        opLevel.addProperty("cluster_name", clusterName);
        opLevel.addProperty("service_name", serviceName);
        requestInfo.add("operation_level", opLevel);
        if (parameters != null && !parameters.isEmpty()) {
            JsonObject params = new JsonObject();
            parameters.forEach(params::addProperty);
            requestInfo.add("parameters", params);
        }
        JsonObject filter = new JsonObject();
        filter.addProperty("service_name", serviceName);
        filter.addProperty("component_name", componentName);
        // Ambari's custom-command builder wants the hosts spelled out; left to its own eligibility
        // filter it can answer "no healthy eligible hosts" even for a STARTED component.
        java.util.List<String> hosts = getComponentHosts(clusterName, serviceName, componentName);
        if (hosts == null || hosts.isEmpty()) {
            throw new IllegalStateException(componentName + " of " + serviceName + " runs on no host of cluster " + clusterName);
        }
        filter.addProperty("hosts", String.join(",", hosts));
        com.google.gson.JsonArray filters = new com.google.gson.JsonArray();
        filters.add(filter);
        JsonObject root = new JsonObject();
        root.add("RequestInfo", requestInfo);
        root.add("Requests/resource_filters", filters);

        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/requests";
        try (InputStream is = stream.readFrom(url, "POST", root.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json")))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                throw new IllegalStateException("Unexpected response for custom command " + command + ": " + json);
            }
            return ro.get("id").getAsInt();
        }
    }

        /**
     * The stderr (else the stdout tail) of the failed task(s) of an Ambari request — what Ranger
     * actually answered — so callers can show it instead of "request did not complete".
     */
    public String failureDetail(int requestId) {
        try {
            String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/requests/" + requestId
                    + "/tasks?fields=Tasks/status,Tasks/stderr,Tasks/stdout";
            try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(Map.of()))) {
                JsonObject o = JsonParser.parseString(new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                StringBuilder sb = new StringBuilder();
                for (com.google.gson.JsonElement e : o.getAsJsonArray("items")) {
                    JsonObject t = e.getAsJsonObject().getAsJsonObject("Tasks");
                    String status = t.has("status") ? t.get("status").getAsString() : "";
                    if (!"FAILED".equals(status) && !"TIMEDOUT".equals(status) && !"ABORTED".equals(status)) continue;
                    String err = t.has("stderr") && !t.get("stderr").isJsonNull() ? t.get("stderr").getAsString().trim() : "";
                    if (err.isEmpty() && t.has("stdout") && !t.get("stdout").isJsonNull()) {
                        String out = t.get("stdout").getAsString().trim();
                        err = out.length() > 400 ? out.substring(out.length() - 400) : out;
                    }
                    // keep the last line(s): that is where the Ranger message sits
                    String[] lines = err.split("\\n");
                    String last = lines.length == 0 ? err : lines[lines.length - 1];
                    if (sb.length() > 0) sb.append(" | ");
                    sb.append(last.replaceFirst("^\\d{4}-\\d{2}-\\d{2} [\\d:,]+ - ", ""));
                }
                return sb.toString();
            }
        } catch (Exception e) {
            LOG.debug("failureDetail({}) unavailable: {}", requestId, e.toString());
            return "";
        }
    }

    /**
     * What the task of an Ambari request reported besides its status (its {@code structured_out}),
     * taken from the last task when there are several. Empty when no task reported anything.
     */
    public Optional<JsonObject> taskStructuredOut(int requestId) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/requests/" + requestId
                + "/tasks?fields=Tasks/id,Tasks/structured_out";
        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(Map.of()))) {
            JsonObject o = JsonParser.parseString(new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
            JsonObject latest = null;
            long latestId = Long.MIN_VALUE;
            if (o.has("items") && o.get("items").isJsonArray()) {
                for (JsonElement e : o.getAsJsonArray("items")) {
                    JsonObject t = e.getAsJsonObject().getAsJsonObject("Tasks");
                    if (t == null || !t.has("structured_out") || !t.get("structured_out").isJsonObject()) continue;
                    long taskId = t.has("id") ? t.get("id").getAsLong() : 0L;
                    if (latest == null || taskId >= latestId) {
                        latest = t.getAsJsonObject("structured_out");
                        latestId = taskId;
                    }
                }
            }
            return Optional.ofNullable(latest);
        }
    }

    /** What the failed tasks of the last Ambari request this thread waited for printed, see {@link #takeFailedRequestOutput}. */
    private static final ThreadLocal<String> FAILED_REQUEST_OUTPUT = new ThreadLocal<>();
    /** The most kept of one task's output: its end, where the error is. */
    private static final int TASK_OUTPUT_TAIL = 6000;

    /**
     * What the failed tasks of the last Ambari request this thread waited for printed (stderr and the end of stdout,
     * per host), and forgets it; null when none failed. An operation's log shows it, so that the operator does not
     * have to open the request in Ambari to learn why a step failed.
     */
    public static String takeFailedRequestOutput() {
        String output = FAILED_REQUEST_OUTPUT.get();
        FAILED_REQUEST_OUTPUT.remove();
        return output;
    }

    private String failedTaskOutput(int requestId, String requestStatus) {
        try {
            String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/requests/" + requestId
                    + "/tasks?fields=Tasks/status,Tasks/host_name,Tasks/command_detail,Tasks/stderr,Tasks/stdout";
            try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(Map.of()))) {
                JsonObject o = JsonParser.parseString(new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                StringBuilder sb = new StringBuilder("Ambari request " + requestId + " ended " + requestStatus + ".");
                for (JsonElement e : o.getAsJsonArray("items")) {
                    JsonObject t = e.getAsJsonObject().getAsJsonObject("Tasks");
                    String status = text(t, "status");
                    if (!"FAILED".equals(status) && !"TIMEDOUT".equals(status) && !"ABORTED".equals(status)) continue;
                    sb.append("\n--- task ").append(text(t, "command_detail")).append(" on ").append(text(t, "host_name"))
                            .append(": ").append(status).append(" ---");
                    String err = tail(text(t, "stderr"));
                    String out = tail(text(t, "stdout"));
                    if (!err.isEmpty()) sb.append("\nstderr:\n").append(err);
                    if (!out.isEmpty()) sb.append("\nstdout:\n").append(out);
                }
                return sb.toString();
            }
        } catch (Exception e) {
            LOG.debug("failedTaskOutput({}) unavailable: {}", requestId, e.toString());
            return null;
        }
    }

    private static String text(JsonObject task, String field) {
        return task.has(field) && !task.get(field).isJsonNull() ? task.get(field).getAsString().trim() : "";
    }

    private static String tail(String output) {
        return output.length() > TASK_OUTPUT_TAIL ? "[...]" + output.substring(output.length() - TASK_OUTPUT_TAIL) : output;
    }

    public boolean waitUntilComplete(int requestId, long timeout, TimeUnit unit) throws Exception {
        long deadline = System.nanoTime() + unit.toNanos(timeout);

        while (System.nanoTime() < deadline) {
            String status = getRequestStatus(requestId);
            if ("COMPLETED".equalsIgnoreCase(status)) return true;
            if ("FAILED".equalsIgnoreCase(status) || "ABORTED".equalsIgnoreCase(status) || "TIMEDOUT".equalsIgnoreCase(status)) {
                FAILED_REQUEST_OUTPUT.set(failedTaskOutput(requestId, status));
                return false;
            }
            Thread.sleep(1000L);
        }
        return false;
    }

    public String getRequestStatus(int requestId) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/requests/" + requestId;
        try (InputStream is = stream.readFrom(url, "GET", (InputStream) null, withStdHeaders(null))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject r = o.getAsJsonObject("Requests");
            return (r != null && r.has("request_status")) ? r.get("request_status").getAsString() : "UNKNOWN";
        }
    }

    /** Request status + progress for UI polling (request_status, progress_percent, task counts). */
    public java.util.Map<String, Object> getRequestProgress(int requestId) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/requests/" + requestId
                + "?fields=Requests/request_status,Requests/progress_percent,Requests/completed_task_count,Requests/task_count";
        try (InputStream is = stream.readFrom(url, "GET", (InputStream) null, withStdHeaders(null))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject r = o.getAsJsonObject("Requests");
            java.util.Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("requestId", requestId);
            m.put("status", (r != null && r.has("request_status")) ? r.get("request_status").getAsString() : "UNKNOWN");
            m.put("progressPercent", (r != null && r.has("progress_percent")) ? r.get("progress_percent").getAsDouble() : 0.0);
            if (r != null && r.has("completed_task_count")) m.put("completedTasks", r.get("completed_task_count").getAsInt());
            if (r != null && r.has("task_count")) m.put("totalTasks", r.get("task_count").getAsInt());
            return m;
        }
    }

    /**
     * Read issued keytab metadata from structured_out of the latest task for this request.
     * The keytab bytes themselves are kept in Ambari's temporary credential store and exposed
     * through a temporary read/ack endpoint pair.
     */
    public Optional<AdhocKeytabPayloadMetadata> fetchIssuedKeytabPayloadMetadataFromTasks(int requestId) throws Exception {
        // 1) List tasks of the request
        //    We only need the task ids to follow the links.
        String reqUrl = ambariApiBase
                + "/clusters/" + encode(clusterName)
                + "/requests/" + requestId
                + "?fields=Requests/request_status,tasks/Tasks/id";
        String reqJson;
        try (InputStream is = stream.readFrom(reqUrl, "GET", (String) null, withStdHeaders(null))) {
            reqJson = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }

        JsonObject root = com.google.gson.JsonParser.parseString(reqJson).getAsJsonObject();

        // Ensure request is completed (defensive; your wait() should guarantee this)
        String status = null;
        if (root.has("Requests") && root.getAsJsonObject("Requests").has("request_status")) {
            status = root.getAsJsonObject("Requests").get("request_status").getAsString();
        }
        if (status != null && !"COMPLETED".equalsIgnoreCase(status)) {
            return Optional.empty();
        }

        // Extract task ids
        List<Integer> taskIds = new java.util.ArrayList<>();
        if (root.has("tasks") && root.get("tasks").isJsonArray()) {
            for (var el : root.getAsJsonArray("tasks")) {
                var t = el.getAsJsonObject().getAsJsonObject("Tasks");
                if (t != null && t.has("id")) taskIds.add(t.get("id").getAsInt());
            }
        }
        if (taskIds.isEmpty()) {
            return Optional.empty();
        }

        // Pick a stable choice: highest task id (usually the only one for a server action)
        int taskId = taskIds.stream().max(Integer::compareTo).get();

        // 2) Read that task and pull structured_out.payload_ref
        String taskUrl = ambariApiBase
                + "/clusters/" + encode(clusterName)
                + "/requests/" + requestId
                + "/tasks/" + taskId
                + "?fields=Tasks/structured_out";
        String taskJson;
        try (InputStream is = stream.readFrom(taskUrl, "GET", (String) null, withStdHeaders(null))){
            taskJson = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }

        var taskRoot = com.google.gson.JsonParser.parseString(taskJson).getAsJsonObject();
        if (taskRoot.has("Tasks")) {
            var tasksObj = taskRoot.getAsJsonObject("Tasks");
            if (tasksObj.has("structured_out")) {
                var so = tasksObj.getAsJsonObject("structured_out");
                if (so.has("payload_ref") && !so.get("payload_ref").isJsonNull()) {
                    String payloadRef = so.get("payload_ref").getAsString();
                    if (payloadRef != null && !payloadRef.isBlank()) {
                        String payloadSha256 = (so.has("payload_sha256") && !so.get("payload_sha256").isJsonNull())
                                ? so.get("payload_sha256").getAsString()
                                : null;
                        Integer kvno = (so.has("kvno") && !so.get("kvno").isJsonNull()) ? so.get("kvno").getAsInt() : null;
                        Boolean created = (so.has("created") && !so.get("created").isJsonNull()) ? so.get("created").getAsBoolean() : null;
                        return Optional.of(new AdhocKeytabPayloadMetadata(payloadRef, payloadSha256, kvno, created));
                    }
                }
            }
        }
        return Optional.empty();
    }

    public String readAdhocKeytabPayload(String payloadRef) throws Exception {
        if (payloadRef == null || payloadRef.isBlank()) {
            throw new IllegalArgumentException("payloadRef cannot be null or blank");
        }

        String url = ambariApiBase
                + "/clusters/" + encode(clusterName)
                + "/adhoc_keytab/payloads/" + encode(payloadRef)
                + "/read";
        try (InputStream is = stream.readFrom(
                url,
                "POST",
                "",
                withStdHeaders(Map.of("Content-Type", "text/plain")))) {
            String body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            if (body == null || body.isBlank()) {
                throw new IllegalStateException("Ad-hoc keytab read endpoint returned an empty payload");
            }
            return body.trim();
        }
    }

    /** A keytab Ambari server issued from a platform context's KDC. */
    public record IssuedKeytab(byte[] keytab, String sha256, Integer kvno, boolean created) {}

    /**
     * Issues the keytab of a principal from a platform context's KDC: Ambari server creates the principal, or exports
     * the key of one it may, with the KDC account stored under {@code alias} ({@code POST /kerberos/adhoc_keytab}), and
     * answers with the keytab. Ambari server only resets the key of an account KDPS created for the namespace.
     *
     * @param namespace the Kubernetes namespace that receives the keytab, which the principal must be named after
     * @param newKey    whether an existing principal gets a new key, which Ambari only gives an account KDPS created
     *                  for the namespace
     * @throws IOException with Ambari server's reason when the principal is refused or the KDC fails
     */
    public IssuedKeytab issueContextKeytab(String alias, String principal, String namespace, boolean newKey)
            throws Exception {
        String url = ambariApiBase + "/kerberos/adhoc_keytab";
        JsonObject body = new JsonObject();
        body.addProperty("credential_alias", alias);
        body.addProperty("principal", principal);
        body.addProperty("namespace", namespace);
        if (newKey) {
            body.addProperty("new_key", true);
        }
        try (InputStream is = stream.readFrom(url, "POST", body.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json")))) {
            String answer = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
            if (answer.isBlank()) {
                throw new IOException("Empty answer from " + url);
            }
            JsonObject root = answer(answer, url);
            String keytab = jsonString(root, "keytab");
            if (keytab == null || keytab.isBlank()) {
                throw new IOException("Ambari server answered without a keytab for " + principal);
            }
            JsonElement kvno = root.get("kvno");
            JsonElement created = root.get("created");
            return new IssuedKeytab(java.util.Base64.getDecoder().decode(keytab), jsonString(root, "sha256"),
                    kvno == null || kvno.isJsonNull() ? null : kvno.getAsInt(),
                    created != null && !created.isJsonNull() && created.getAsBoolean());
        }
    }

    /**
     * Tests a platform context's KDC account, as stored in Ambari's credential store under {@code alias}: Ambari server
     * opens the KDC with it ({@code POST /kerberos/adhoc_keytab/test}) and issues nothing.
     *
     * @return what Ambari server says the KDC accepted
     * @throws IOException with Ambari server's reason when the KDC or the record is refused
     */
    public String testContextKdc(String alias) throws Exception {
        String url = ambariApiBase + "/kerberos/adhoc_keytab/test";
        JsonObject body = new JsonObject();
        body.addProperty("credential_alias", alias);
        try (InputStream is = stream.readFrom(url, "POST", body.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json")))) {
            String answer = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
            if (answer.isBlank()) {
                throw new IOException("Empty answer from " + url);
            }
            return jsonString(answer(answer, url), "message");
        }
    }

    public void ackAdhocKeytabPayload(String payloadRef) throws Exception {
        if (payloadRef == null || payloadRef.isBlank()) {
            throw new IllegalArgumentException("payloadRef cannot be null or blank");
        }

        String url = ambariApiBase
                + "/clusters/" + encode(clusterName)
                + "/adhoc_keytab/payloads/" + encode(payloadRef)
                + "/ack";
        try (InputStream is = stream.readFrom(
                url,
                "POST",
                "",
                withStdHeaders(Map.of("Content-Type", "text/plain")))) {
            is.readAllBytes();
        }
    }

    /** this method call the clusters api path on ambari server in order to help discover existing cluster
     * the view is not linked to a cluster
     * @return the cluster names; empty when Ambari manages no cluster
     * @throws Exception when Ambari cannot be read or refuses the request
     */
    public List<String> listClusters() throws Exception {
        String url = ambariApiBase + "/clusters?fields=Clusters/cluster_name";
        LOG.info("Listing clusters from {}", url);
        LOG.debug("Using header keys: {}", this.defaultHeaders.keySet());
        try (InputStream is = readVia(url, "GET", null, withStdHeaders(null))) {
            // A refusal is not "no cluster": an account that may not list the clusters would otherwise deploy as if
            // Ambari managed none, with nothing to inherit from it (Kerberos turned off).
            JsonObject root = answer(new String(is.readAllBytes(), StandardCharsets.UTF_8), url);

            List<String> names = new ArrayList<>();
            if (root.has("items")) {
                JsonArray items = root.getAsJsonArray("items");
                for (JsonElement el : items) {
                    JsonObject item = el.getAsJsonObject();
                    JsonObject clusters = item.getAsJsonObject("Clusters");
                    if (clusters != null && clusters.has("cluster_name")) {
                        String name = clusters.get("cluster_name").getAsString();
                        if (name != null && !name.isBlank()) {
                            names.add(name);
                        }
                    }
                }
            }
            return names;
        }
    }


    /**
     * Ensures that an Ambari local user exists with the given password. All calls rely on this client's headers, which
     * must be those of an Ambari administrator. The user gets no privilege here.
     *
     * @param username      Ambari local username
     * @param password      password to set
     */
    public void createWebhookAmbariUser(String username, String password) throws Exception {
        Objects.requireNonNull(username, "username");
        Objects.requireNonNull(password, "password");
        if (!userExists(username)) {
            LOG.info("User '{}' not found; creating.", username);
            createUser(username, password);
        } else {
            LOG.info("User '{}' exists; reconciling password.", username);
            if (credentialsWork(username, password)){
                LOG.info("Store password for user {} is ok. Skipping action", username);
            }else{
                deleteLocalAuthentication(username);
                createUser(username, password);
            }
        }
    }

    /**
     * Removes the Ambari Administrator role granted to the user by name. A role the user gets through a group is left:
     * it was not granted for this account.
     *
     * @param username Ambari user name
     * @return true when a privilege was removed
     * @throws Exception when Ambari cannot be read or refuses a change
     */
    public boolean revokeAmbariAdministrator(String username) throws Exception {
        String url = ambariApiBase + "/users/" + encodePathSegment(username) + "/privileges?fields=PrivilegeInfo/*";
        List<String> granted = new ArrayList<>();
        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
            JsonObject root = itemsAnswer(new String(is.readAllBytes(), StandardCharsets.UTF_8), url);
            for (JsonElement el : root.getAsJsonArray("items")) {
                JsonObject pi = el.isJsonObject() ? el.getAsJsonObject().getAsJsonObject("PrivilegeInfo") : null;
                if ("AMBARI".equalsIgnoreCase(jsonString(pi, "type"))
                        && AMBARI_ADMINISTRATOR.equalsIgnoreCase(jsonString(pi, "permission_name"))
                        && "USER".equalsIgnoreCase(jsonString(pi, "principal_type"))
                        && username.equals(jsonString(pi, "principal_name"))
                        && jsonString(pi, "privilege_id") != null) {
                    granted.add(jsonString(pi, "privilege_id"));
                }
            }
        }
        for (String privilegeId : granted) {
            send(ambariApiBase + "/privileges/" + encodePathSegment(privilegeId), "DELETE", null);
            LOG.info("Removed {} from Ambari user '{}' (privilege {})", AMBARI_ADMINISTRATOR, username, privilegeId);
        }
        return !granted.isEmpty();
    }

    /**
     * Grants the user {@code VIEW.USER} on one view instance, which lets the account open that instance and nothing
     * else. Nothing is changed when the user already has it.
     *
     * @param viewName     the view, e.g. {@code K8S-VIEW}
     * @param viewVersion  the view version
     * @param instanceName the view instance
     * @param username     Ambari user name
     * @throws Exception when Ambari cannot be read or refuses the change
     */
    public void grantViewInstanceUser(String viewName, String viewVersion, String instanceName, String username)
            throws Exception {
        String url = ambariApiBase + "/views/" + encodePathSegment(viewName) + "/versions/"
                + encodePathSegment(viewVersion) + "/instances/" + encodePathSegment(instanceName) + "/privileges";
        String query = url + "?fields=PrivilegeInfo/permission_name,PrivilegeInfo/principal_name,"
                + "PrivilegeInfo/principal_type";
        try (InputStream is = stream.readFrom(query, "GET", (String) null, withStdHeaders(null))) {
            JsonObject root = itemsAnswer(new String(is.readAllBytes(), StandardCharsets.UTF_8), query);
            for (JsonElement el : root.getAsJsonArray("items")) {
                JsonObject pi = el.isJsonObject() ? el.getAsJsonObject().getAsJsonObject("PrivilegeInfo") : null;
                if (VIEW_USER.equalsIgnoreCase(jsonString(pi, "permission_name"))
                        && "USER".equalsIgnoreCase(jsonString(pi, "principal_type"))
                        && username.equals(jsonString(pi, "principal_name"))) {
                    LOG.info("Ambari user '{}' already has {} on view instance {}", username, VIEW_USER, instanceName);
                    return;
                }
            }
        }
        JsonObject info = new JsonObject();
        info.addProperty("permission_name", VIEW_USER);
        info.addProperty("principal_name", username);
        info.addProperty("principal_type", "USER");
        JsonObject privilege = new JsonObject();
        privilege.add("PrivilegeInfo", info);
        JsonArray body = new JsonArray();
        body.add(privilege);
        send(url, "POST", body.toString());
        LOG.info("Granted {} on view instance {} to Ambari user '{}'", VIEW_USER, instanceName, username);
    }

    /**
     * Deletes an Ambari user. Nothing happens when the user does not exist.
     *
     * @param username Ambari user name
     * @return true when the user was deleted
     * @throws Exception when Ambari refuses the deletion
     */
    public boolean deleteUser(String username) throws Exception {
        if (!userExists(username)) {
            return false;
        }
        send(ambariApiBase + "/users/" + encodePathSegment(username), "DELETE", null);
        LOG.info("Deleted Ambari user '{}'", username);
        return true;
    }

    /**
     * Sends a change to Ambari and fails on an error answer: the view's stream provider may hand the body of an HTTP
     * error back instead of throwing.
     */
    private void send(String url, String method, String body) throws Exception {
        Map<String, String> headers = body == null ? withStdHeaders(null)
                : withStdHeaders(Map.of("Content-Type", "application/json"));
        try (InputStream is = stream.readFrom(url, method, body, headers)) {
            String answer = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
            if (!answer.isBlank() && answer.trim().startsWith("{")) {
                answer(answer, url);
            }
        }
    }

    /** helper methods for ambari client call **/
    /**
     * encode the name a cluster
     * @param s
     * @return
     */
    private String encode(String s) {
        return URLEncoder.encode(s,StandardCharsets.UTF_8);
    }

    /**
     * A name (such as a user name) as one segment of an API path. URLEncoder writes a space as '+', which Ambari reads
     * literally in a path, so a user called "John Smith" would be looked up as "John+Smith".
     */
    private static String encodePathSegment(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * Parses an Ambari answer, failing on an error. The view's stream provider hands back the body of an HTTP error
     * instead of throwing, for instance {@code {"status": 403, "message": "..."}}; read as data, a refusal would look
     * like an empty answer ("no cluster", "no permission").
     *
     * @param body the answer
     * @param url  where it came from, for the error message
     * @return the parsed answer
     * @throws IOException when the answer is an HTTP error or not a JSON object
     */
    private static JsonObject answer(String body, String url) throws IOException {
        JsonElement parsed = JsonParser.parseString(body);
        if (!parsed.isJsonObject()) {
            throw new IOException("Unexpected answer from " + url);
        }
        JsonObject root = parsed.getAsJsonObject();
        JsonElement status = root.get("status");
        if (status != null && status.isJsonPrimitive() && status.getAsJsonPrimitive().isNumber()
                && status.getAsInt() >= 400) {
            throw new IOException("HTTP " + status.getAsInt() + " from " + url
                    + (jsonString(root, "message") == null ? "" : ": " + jsonString(root, "message")));
        }
        return root;
    }

    /** {@link #answer} for a collection: an answer without its {@code items} list is not one Ambari gives. */
    private static JsonObject itemsAnswer(String body, String url) throws IOException {
        JsonObject root = answer(body, url);
        if (!root.has("items") || !root.get("items").isJsonArray()) {
            throw new IOException("Unexpected answer from " + url + ": no items");
        }
        return root;
    }

    private Map<String,String> withStdHeaders(Map<String,String> extra) {
        Map<String,String> h = new LinkedHashMap<>();
        if (this.defaultHeaders != null) h.putAll(this.defaultHeaders); // Cookie/Authorization
        if (extra != null) h.putAll(extra);                              // e.g., Content-Type
        h.putIfAbsent("X-Requested-By", "ambari");
        return h;
    }

    /**
     * Read-path dispatch that honours {@link #verifySsl}. When verification is on (default), reads
     * go through the View's {@link URLStreamProvider} exactly as before (server-wide truststore).
     * When off, reads go through a trust-all HTTPS client — used only for the remote-Ambari
     * discovery path of a REMOTE context that opted into "ignore self-signed". GET bodies are null.
     */
    private InputStream readVia(String url, String method, String body, Map<String,String> headers) throws Exception {
        if (verifySsl) {
            return stream.readFrom(url, method, body, headers);
        }
        return insecureReadFrom(url, method, body, headers);
    }

    /** Trust-all HTTPS read (no cert AND no hostname verification). Uses HttpsURLConnection with a
     * per-connection trust-all socket factory + allow-all hostname verifier — NOT java.net.http.HttpClient,
     * which ignores a null endpointIdentificationAlgorithm and always verifies the hostname, so a self-signed
     * cert reached by IP (whose CN won't match) would still fail. Throws with the HTTP status in the message
     * on non-2xx so callers' existing 401/403/404 string checks keep working. */
    private InputStream insecureReadFrom(String url, String method, String body, Map<String,String> headers) throws Exception {
        javax.net.ssl.SSLContext sc = javax.net.ssl.SSLContext.getInstance("TLS");
        sc.init(null, TRUST_ALL, new java.security.SecureRandom());
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
        if (conn instanceof javax.net.ssl.HttpsURLConnection https) {
            https.setSSLSocketFactory(sc.getSocketFactory());
            https.setHostnameVerifier((hostname, session) -> true); // allow-all: self-signed / IP-addressed hosts
        }
        conn.setRequestMethod(method == null ? "GET" : method);
        conn.setConnectTimeout(15_000);
        conn.setReadTimeout(30_000);
        if (headers != null) {
            for (Map.Entry<String,String> e : headers.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) conn.setRequestProperty(e.getKey(), e.getValue());
            }
        }
        if (body != null) {
            conn.setDoOutput(true);
            try (java.io.OutputStream os = conn.getOutputStream()) { os.write(body.getBytes(StandardCharsets.UTF_8)); }
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            try (InputStream es = conn.getErrorStream()) { if (es != null) es.readAllBytes(); } catch (Exception ignore) {}
            throw new IOException("HTTP " + code + " from " + url);
        }
        byte[] data;
        try (InputStream is = conn.getInputStream()) { data = is.readAllBytes(); }
        return new java.io.ByteArrayInputStream(data);
    }

    /**
     * Best-effort remote-cluster info for display: the Ambari server version (root service, no
     * cluster needed) plus the running stack name + current repository version for {@code cluster}
     * (when non-null). Never throws — missing pieces are simply omitted from the returned map.
     * Honours {@link #verifySsl}. Keys: {@code ambariVersion}, {@code stackName}, {@code stackVersion}.
     */
    public Map<String,String> getServerAndStackInfo(String cluster) {
        Map<String,String> info = new LinkedHashMap<>();
        // Ambari server version — RootServiceComponents, independent of any cluster.
        try {
            String url = ambariApiBase + "/services/AMBARI/components/AMBARI_SERVER"
                    + "?fields=RootServiceComponents/component_version";
            try (InputStream is = readVia(url, "GET", null, withStdHeaders(null))) {
                JsonObject root = JsonParser.parseString(new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                JsonObject rsc = root.getAsJsonObject("RootServiceComponents");
                if (rsc != null && rsc.has("component_version") && !rsc.get("component_version").isJsonNull()) {
                    info.put("ambariVersion", rsc.get("component_version").getAsString());
                }
            }
        } catch (Exception e) {
            LOG.debug("getServerAndStackInfo: Ambari version fetch failed: {}", e.toString());
        }
        if (cluster != null && !cluster.isBlank()) {
            // Stack name, e.g. "ODP-1.3"
            try {
                String url = ambariApiBase + "/clusters/" + encode(cluster) + "?fields=Clusters/version";
                try (InputStream is = readVia(url, "GET", null, withStdHeaders(null))) {
                    JsonObject root = JsonParser.parseString(new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                    JsonObject c = root.getAsJsonObject("Clusters");
                    if (c != null && c.has("version") && !c.get("version").isJsonNull()) {
                        info.put("stackName", c.get("version").getAsString());
                    }
                }
            } catch (Exception e) {
                LOG.debug("getServerAndStackInfo: stack name fetch failed: {}", e.toString());
            }
            // Current stack repository version, e.g. "1.3.2.0-25". NOTE: ClusterStackVersions/
            // repository_version is the internal repo-version ID (e.g. 151); the human-readable
            // version string lives on the nested repository_versions/RepositoryVersions resource.
            try {
                String url = ambariApiBase + "/clusters/" + encode(cluster)
                        + "/stack_versions?ClusterStackVersions/state=CURRENT"
                        + "&fields=repository_versions/RepositoryVersions/repository_version";
                try (InputStream is = readVia(url, "GET", null, withStdHeaders(null))) {
                    JsonObject root = JsonParser.parseString(new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                    JsonArray items = root.getAsJsonArray("items");
                    if (items != null && items.size() > 0) {
                        JsonArray rvs = items.get(0).getAsJsonObject().getAsJsonArray("repository_versions");
                        if (rvs != null && rvs.size() > 0) {
                            JsonObject rv = rvs.get(0).getAsJsonObject().getAsJsonObject("RepositoryVersions");
                            if (rv != null && rv.has("repository_version") && !rv.get("repository_version").isJsonNull()) {
                                info.put("stackVersion", rv.get("repository_version").getAsString());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                LOG.debug("getServerAndStackInfo: stack version fetch failed: {}", e.toString());
            }
        }
        return info;
    }

    /**
     * Deletes the user's LOCAL authentication source (admin-level operation).
     * Safe to call when LOCAL does not exist (404 → ignored).
     */
    public void deleteLocalAuthentication(String username) throws Exception {
        final String url = ambariApiBase + "/users/" + encode(username) + "/authentications/LOCAL";
        try (InputStream is = stream.readFrom(
                url, "DELETE", (String) null, withStdHeaders(Map.of("X-Requested-By", "ambari")))) {
            // consume response
            is.readAllBytes();
        } catch (Exception e) {
            final String msg = String.valueOf(e.getMessage());
            // Normalize "not found" to success → nothing to delete
            if (msg.contains("404")) return;
            throw e;
        }
    }
    /**
     * convert a persisteObj of headers to a Map<String,String> usable by other methods
     * @param persistedHeadersObj
     * @return
     */
    @SuppressWarnings("unchecked")
    public static Map<String,String> toAuthHeaders(Object persistedHeadersObj) {
        if (persistedHeadersObj == null) return Map.of();

        Map<String,Object> persisted =
                (persistedHeadersObj instanceof Map) ? (Map<String,Object>) persistedHeadersObj : Map.of();
        persisted = decodePersistedHeaders(persisted);

        // normalize keys to lowercase for lookup
        Map<String,Object> lc = new LinkedHashMap<>();
        for (Map.Entry<String,Object> e : persisted.entrySet()) {
            lc.put(e.getKey() == null ? "" : e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }

        String cookie = null, authorization = null;

        Object c = lc.get("cookie");
        if (c instanceof List<?> l && !l.isEmpty()) {
            cookie = l.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining("; "));
        } else if (c instanceof String s) {
            cookie = s;
        }

        Object a = lc.get("authorization");
        if (a instanceof List<?> l && !l.isEmpty()) {
            authorization = String.valueOf(l.get(0));
        } else if (a instanceof String s) {
            authorization = s;
        }

        Map<String,String> h = new LinkedHashMap<>();
        if (cookie != null && !cookie.isBlank())        h.put("Cookie", cookie);
        if (authorization != null && !authorization.isBlank()) h.put("Authorization", authorization);
        return h;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> decodePersistedHeaders(Map<String, Object> persisted) {
        if (!EncryptedEnvelope.isEnvelope(persisted) || ((String) persisted.get(EncryptedEnvelope.PAYLOAD_KEY)).isBlank()) {
            return persisted;
        }

        try {
            return GSON.fromJson(EncryptedEnvelope.open(persisted), Map.class);
        } catch (Exception e) {
            throw new IllegalStateException("Failed to decode persisted Ambari auth headers", e);
        }
    }

    public static String describePersistedHeaders(Object persistedHeadersObj) {
        try {
            return toAuthHeaders(persistedHeadersObj).keySet().toString();
        } catch (Exception e) {
            return "[unreadable]";
        }
    }

    /**
     * Whether a user exists in Ambari's internal database. Only an explicit "not found" means it does not: any other
     * error (a refusal, for one, which the view's stream provider hands back as a body) is thrown, so that a caller
     * deleting the user never takes "not allowed to look" for "already gone".
     *
     * @param username the username to check existence for
     * @return true when Ambari knows the user, false when it answers 404
     * @throws Exception when Ambari answers any other error, or something that is not a user
     */
    public boolean userExists(String username) throws Exception {
        final String url = ambariApiBase + "/users/" + encodePathSegment(username);
        final String body;
        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
            body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (Exception e) {
            // Some Ambari builds throw on 404; normalize that to "not exists".
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("HTTP 404") || msg.contains("404")) {
                return false;
            }
            throw e;
        }
        // Success shape:
        // { "href": ".../api/v1/users/<user>", "Users": { "user_name": "<user>", ... } }
        // Error shape: { "status":404, "message":"..." }
        JsonElement parsed = JsonParser.parseString(body);
        if (parsed.isJsonObject()) {
            JsonObject root = parsed.getAsJsonObject();
            JsonElement status = root.get("status");
            if (status != null && status.isJsonPrimitive() && status.getAsJsonPrimitive().isNumber()
                    && status.getAsInt() == 404) {
                return false;
            }
            root = answer(body, url);
            if (root.has("Users") && root.get("Users").isJsonObject()) {
                return username.equalsIgnoreCase(jsonString(root.getAsJsonObject("Users"), "user_name"));
            }
        }
        throw new IOException("Unexpected answer from " + url + ": no user");
    }

    /**
     * tries to authenticate using the given credentials
     * this method is used to check if the webhook user's stored password is correct
     * if administrator to change the password, the ambari view backend will override it
     * @param username
     * @param password
     * @return
     * @throws Exception
     */
    public boolean credentialsWork(String username, String password) throws Exception {
        final String url = ambariApiBase + "/users/" + encode(username);

        // Build a one-off Basic header; withStdHeaders will merge it for this call only.
        String basic = "Basic " + Base64.getEncoder()
                .encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));

        try (InputStream is = stream.readFrom(url, "GET", (String) null,
                withStdHeaders(Map.of("Authorization", basic)))) {
            // 200 → the credentials are valid
            is.readAllBytes();
            return true;
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            // Ambari tends to return 401/403 on wrong creds; treat both as "invalid"
            if (msg.contains("401") || msg.contains("403")) return false;
            // If Ambari returns 404 here it usually means the user exists check was wrong,
            // but keep it as "invalid" to be safe (we will reconcile below).
            if (msg.contains("404")) return false;
            throw e;
        }
    }

    /**
     * check is a user has do exist in the ambari internal databases
     * @param username
     * @return
     * @throws Exception
     */
    public boolean userHasLocalAuthentication(String username) throws Exception {
        final String url = ambariApiBase
                + "/users/" + encode(username)
                + "/authentications?fields=UserAuthenticationSource/authentication_type";

        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
            final String body = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(body).getAsJsonObject();

            // 404 style payload?
            if (root.has("status") && root.get("status").getAsInt() == 404) {
                return false;
            }

            if (root.has("items") && root.get("items").isJsonArray()) {
                for (JsonElement el : root.getAsJsonArray("items")) {
                    JsonObject item = el.getAsJsonObject();
                    if (!item.has("UserAuthenticationSource")) continue;
                    JsonObject uas = item.getAsJsonObject("UserAuthenticationSource");
                    String t = uas.has("authentication_type") ? uas.get("authentication_type").getAsString() : null;
                    if ("LOCAL".equalsIgnoreCase(t)) return true;
                }
            }
            return false;
        } catch (Exception e) {
            String msg = String.valueOf(e.getMessage());
            if (msg.contains("404")) return false;
            throw e;
        }
    }
    /**
     * Creates a local Ambari user via POST /api/v1/users.
     * @param username
     * @param password
     * @throws Exception
     */
    public void createUser(String username, String password) throws Exception {
        JsonObject root  = new JsonObject();
        JsonObject users = new JsonObject();
        users.addProperty("user_name", username);
        users.addProperty("password",  password);
        users.addProperty("active",    true);
        root.add("Users", users);

        String url = ambariApiBase + "/users";

        try (InputStream is = stream.readFrom(
                url,
                "POST",
                root.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String resp = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            LOG.debug("createUser('{}') response: {}", username, resp);
        }
    }

    /**
     * Sets (or resets) a user's password via PUT /api/v1/users/{user}.
     * @param username
     * @param newPassword
     * @throws Exception
     */
    public void setUserPassword(String username, String newPassword) throws Exception {
        // tries to check first is the given password does work
        JsonObject root  = new JsonObject();
        JsonObject users = new JsonObject();
        users.addProperty("password", newPassword);
        root.add("Users", users);
        String url = ambariApiBase + "/users/" + encode(username);
        try (InputStream is = stream.readFrom(
                url,
                "PUT",
                root.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String resp = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            LOG.debug("setUserPassword('{}') response: {}", username, resp);
        }
    }

    /**
     * The Ambari authorizations (for example {@code CLUSTER.TOGGLE_KERBEROS}) the user holds on a cluster, read with
     * this client's headers, i.e. normally the user's own session. Authorizations granted at the Ambari level, such
     * as those of an Ambari administrator, apply to every cluster.
     *
     * @param username Ambari user name
     * @param cluster  cluster the authorizations must apply to; {@code null} keeps those of every cluster
     * @return the authorization ids
     * @throws Exception when Ambari cannot be read or refuses the request
     */
    public Set<String> listUserAuthorizations(String username, String cluster) throws Exception {
        String url = ambariApiBase + "/users/" + encodePathSegment(username) + "/authorizations?fields="
                + "AuthorizationInfo/authorization_id,AuthorizationInfo/resource_type,AuthorizationInfo/cluster_name";
        try (InputStream is = readVia(url, "GET", null, withStdHeaders(null))) {
            JsonObject root = itemsAnswer(new String(is.readAllBytes(), StandardCharsets.UTF_8), url);
            Set<String> granted = new LinkedHashSet<>();
            for (JsonElement el : root.getAsJsonArray("items")) {
                JsonObject info = el.isJsonObject() ? el.getAsJsonObject().getAsJsonObject("AuthorizationInfo") : null;
                String id = jsonString(info, "authorization_id");
                if (id == null) {
                    continue;
                }
                String clusterName = jsonString(info, "cluster_name");
                if (cluster == null || clusterName == null || "AMBARI".equalsIgnoreCase(jsonString(info, "resource_type"))
                        || cluster.equals(clusterName)) {
                    granted.add(id);
                }
            }
            return granted;
        }
    }

    private static String jsonString(JsonObject o, String key) {
        if (o == null || !o.has(key) || o.get(key).isJsonNull()) {
            return null;
        }
        String value = o.get(key).getAsString();
        return value.isBlank() ? null : value;
    }

    /**
     * Whether the user holds the Ambari Administrator role, granted by name or through one of their groups, read
     * with this client's headers. A user may read their own privileges; reading another user's needs an administrator.
     *
     * @param username Ambari user name
     * @return true when the user is an Ambari administrator
     * @throws IOException when Ambari cannot be read or refuses the request
     */
    public boolean isAmbariAdministrator(String username) throws IOException {
        String url = ambariApiBase + "/users/" + encodePathSegment(username) + PRIVILEGES_QUERY;
        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
            return grantsAmbariAdministrator(itemsAnswer(new String(is.readAllBytes(), StandardCharsets.UTF_8), url));
        }
    }

    /**
     * Whether a {@link #PRIVILEGES_QUERY} answer holds the Ambari Administrator role.
     *
     * @param privilegesJson body returned by Ambari
     * @return true when one of the privileges is {@code AMBARI.ADMINISTRATOR} on the Ambari resource
     */
    public static boolean grantsAmbariAdministrator(String privilegesJson) {
        JsonElement parsed = JsonParser.parseString(privilegesJson);
        return parsed.isJsonObject() && grantsAmbariAdministrator(parsed.getAsJsonObject());
    }

    private static boolean grantsAmbariAdministrator(JsonObject root) {
        if (!root.has("items") || !root.get("items").isJsonArray()) return false;

        for (JsonElement el : root.getAsJsonArray("items")) {
            JsonObject pi = el.isJsonObject() ? el.getAsJsonObject().getAsJsonObject("PrivilegeInfo") : null;
            if ("AMBARI".equalsIgnoreCase(jsonString(pi, "type"))
                    && AMBARI_ADMINISTRATOR.equalsIgnoreCase(jsonString(pi, "permission_name"))) {
                return true;
            }
        }
        return false;
    }
    /**
     * static method to convert MultiValueMap from javax rs core to Classical MAP
     * @param h
     * @return
     */
    public static Map<String, Object> headersToPersistableMap(MultivaluedMap<String,String> h) {
        if (h == null) return Map.of();

        Map<String, Object> out = new LinkedHashMap<>();

        // only keep the stuff Ambari actually needs
        Set<String> allowed = Set.of(
                "cookie",
                "authorization",
                "x-requested-by"
        );

        h.forEach((k, v) -> {
            if (k == null) return;
            String key = k.toLowerCase(Locale.ROOT);
            if (!allowed.contains(key)) {
                return; // ignore everything else
            }
            List<String> vals = (v == null) ? List.of() : new ArrayList<>(v);
            out.put(key, vals);
        });

        if (out.isEmpty()) {
            return Map.of();
        }

        Map<String, Object> envelope = EncryptedEnvelope.seal(GSON.toJson(out));

        try {
            LoggerFactory.getLogger(CommandService.class)
                    .info("Persisted caller headers (filtered): {}", out.keySet());
        } catch (Exception ignore) {}

        return envelope;
    }

    /**
     * resolve non blank values
     * @param vals
     * @return
     */
    public static String firstNonBlank(String... vals) {
        for (String v : vals) if (v != null && !v.isBlank()) return v;
        return null;
    }

    /**
     * Returns the hostnames running a given Ambari service component.
     * Uses: GET /api/v1/clusters/{cluster}/services/{service}/components/{component}
     *             ?fields=host_components/HostRoles/host_name
     */
    public List<String> getComponentHosts(String cluster, String service, String component) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(cluster)
                + "/services/" + encode(service)
                + "/components/" + encode(component)
                + "?fields=host_components/HostRoles/host_name";
        try (InputStream is = readVia(url, "GET", null, withStdHeaders(null))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(json).getAsJsonObject();
            List<String> hosts = new ArrayList<>();
            JsonArray hostComponents = root.getAsJsonArray("host_components");
            if (hostComponents != null) {
                for (JsonElement el : hostComponents) {
                    JsonObject hostRoles = el.getAsJsonObject().getAsJsonObject("HostRoles");
                    if (hostRoles != null && hostRoles.has("host_name")) {
                        hosts.add(hostRoles.get("host_name").getAsString());
                    }
                }
            }
            return hosts;
        }
    }

    /**
     * Returns true if Ambari reports any host-component instance of {@code component} has STALE
     * configs — i.e. a config it depends on changed since the component last (re)started, so an
     * Ambari "Restart required" is pending. Lets callers restart only when genuinely needed (e.g. a
     * prior run wrote the config but never restarted) instead of unconditionally. Fails safe:
     * returns false on any query error so the caller can fall back to its own change signal.
     */
    public boolean componentRestartRequired(String cluster, String service, String component) {
        try {
            String url = ambariApiBase + "/clusters/" + encode(cluster)
                    + "/host_components?HostRoles/component_name=" + encode(component)
                    + "&HostRoles/stale_configs=true&fields=HostRoles/stale_configs";
            try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
                JsonObject root = JsonParser.parseString(
                        new String(is.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
                JsonArray items = root.getAsJsonArray("items");
                boolean stale = items != null && items.size() > 0;
                LOG.info("componentRestartRequired({} {}/{}): staleConfigs={}", cluster, service, component, stale);
                return stale;
            }
        } catch (Exception e) {
            LOG.warn("componentRestartRequired({}/{}) query failed: {} — assuming not stale", service, component, e.toString());
            return false;
        }
    }

    public String getDesiredConfigProperty(String cluster, String type, String key) throws Exception {
        Objects.requireNonNull(cluster, "cluster");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(key, "key");

        // 1) get desired tag for this config type
        //    /api/v1/clusters/{cluster}?fields=Clusters/desired_configs/{type}
        String url1 = ambariApiBase + "/clusters/" + encode(cluster)
                + "?fields=" + encode("Clusters/desired_configs/" + type);
        String json1;
        try (InputStream is = readVia(url1, "GET", null, withStdHeaders(null))) {
            json1 = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        JsonObject root1 = JsonParser.parseString(json1).getAsJsonObject();
        JsonObject desiredCfgs = root1.getAsJsonObject("Clusters").getAsJsonObject("desired_configs");
        if (desiredCfgs == null || !desiredCfgs.has(type)) return null;
        String tag = desiredCfgs.getAsJsonObject(type).get("tag").getAsString();

        // 2) read the configuration for that type+tag
        //    /api/v1/clusters/{cluster}/configurations?type={type}&tag={tag}
        String url2 = ambariApiBase + "/clusters/" + encode(cluster)
                + "/configurations?type=" + encode(type) + "&tag=" + encode(tag);
        String json2;
        try (InputStream is = readVia(url2, "GET", null, withStdHeaders(null))) {
            json2 = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }
        JsonObject root2 = JsonParser.parseString(json2).getAsJsonObject();
        JsonArray items = root2.getAsJsonArray("items");
        if (items == null || items.size() == 0) return null;

        JsonObject cfg = items.get(0).getAsJsonObject();
        JsonObject props = cfg.getAsJsonObject("properties");

        if (props == null || !props.has(key)) return null;

        return props.get(key).getAsString();
    }

    /**
     * Submit a Ranger plugin repository configuration request via:
     *
     *   POST /api/v1/clusters/{cluster}/ranger_plugin_repository
     *
     * Expected JSON:
     *
     * {
     *   "RequestInfo": {
     *     "context": "Configure Ranger plugin for Trino"
     *   },
     *   "RangerPlugin": {
     *     "rangerRepositoryName": "...",
     *     "serviceType": "trino",
     *     "pluginUserName": "trino_plugin",
     *     "pluginUserPassword": "SuperSecret123!",
     *     "timeoutSeconds": 600,
     *     "repositoryDescription": "optional"
     *   }
     * }
     */
    /**
     * Submit a Ranger policy grant to the Ambari server (POST {@code /clusters/{c}/ranger_policy}).
     * The server-side {@code EnsureRangerPolicyServerAction} grants {@code userName} the given
     * {@code accessTypes} on {@code rangerServiceName} for the given {@code resourcesJson},
     * using the Ranger admin credentials it holds — so the caller never needs the password.
     * Returns the Ambari request id (poll with {@link #waitUntilComplete}).
     *
     * @param rangerServiceName target Ranger service repo (e.g. {@code <cluster>_atlas})
     * @param userName          user to grant
     * @param accessTypes       comma-separated access types (e.g. {@code entity-read})
     * @param resourcesJson     JSON object of resourceKey → array of values
     * @param policyNameHint    policy name to use if a new policy must be created
     * @param policyDescription optional description
     * @param timeoutSeconds    propagation-poll budget passed to the server action
     * @param context           Ambari request context label
     */
        public int submitRangerPolicyGrant(
            String rangerServiceName,
            String userName,
            String accessTypes,
            String resourcesJson,
            String policyNameHint,
            String policyDescription,
            Integer timeoutSeconds,
            String context
    ) throws Exception {
        return submitRangerPolicyGrant(rangerServiceName, userName, accessTypes, resourcesJson, policyNameHint,
                policyDescription, timeoutSeconds, context, null);
    }

    /**
     * The shape of a Ranger policy beyond resources + access types, for the Ambari
     * {@code ranger_policy} action: {@code policyType} 0 = access (default), 1 = data masking
     * ({@code maskType} such as MASK, MASK_HASH, MASK_NULL, MASK_SHOW_LAST_4, MASK_DATE_SHOW_YEAR or
          * CUSTOM with {@code maskValueExpr}), 2 = row filtering ({@code rowFilterExpr}); {@code groups}
     * is an optional comma-separated list of Ranger groups granted alongside (or instead of) the user.
     * On a TAG service (tag-based policies) Ranger expects the component-prefixed forms, e.g.
     * {@code accessTypes = "trino:select"} and {@code maskType = "trino:MASK_HASH"}.
     */
    public static final class PolicyShape {
        public int policyType;
        public String maskType;
        public String maskConditionExpr;
        public String maskValueExpr;
        public String rowFilterExpr;
        public String groups;

        public static PolicyShape mask(String maskType, String maskValueExpr, String groups) {
            PolicyShape s = new PolicyShape();
            s.policyType = 1; s.maskType = maskType; s.maskValueExpr = maskValueExpr; s.groups = groups;
            return s;
        }

        public static PolicyShape rowFilter(String filterExpr, String groups) {
            PolicyShape s = new PolicyShape();
            s.policyType = 2; s.rowFilterExpr = filterExpr; s.groups = groups;
            return s;
        }
    }

    /** {@link #submitRangerPolicyGrant} with an explicit policy shape (mask / row filter / groups). */
    public int submitRangerPolicyGrant(
            String rangerServiceName,
            String userName,
            String accessTypes,
            String resourcesJson,
            String policyNameHint,
            String policyDescription,
            Integer timeoutSeconds,
            String context,
            PolicyShape shape
    ) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger policy grant");
        Objects.requireNonNull(rangerServiceName, "rangerServiceName");
        if ((userName == null || userName.isBlank()) && (shape == null || shape.groups == null || shape.groups.isBlank())) {
            throw new IllegalArgumentException("userName or groups is required for a Ranger policy grant");
        }
        JsonObject root = new JsonObject();

        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context",
                (context == null || context.isBlank()) ? "Ensure Ranger policy" : context);
        root.add("RequestInfo", requestInfo);

                JsonObject rangerPolicy = new JsonObject();
        rangerPolicy.addProperty("rangerServiceName", rangerServiceName);
        if (userName != null && !userName.isBlank()) {
            rangerPolicy.addProperty("userName", userName);
        }
        rangerPolicy.addProperty("accessTypes", accessTypes);
        if (shape != null) {
            rangerPolicy.addProperty("policyType", shape.policyType);
            if (shape.maskType != null && !shape.maskType.isBlank()) rangerPolicy.addProperty("maskType", shape.maskType);
            if (shape.maskConditionExpr != null && !shape.maskConditionExpr.isBlank()) rangerPolicy.addProperty("maskConditionExpr", shape.maskConditionExpr);
            if (shape.maskValueExpr != null && !shape.maskValueExpr.isBlank()) rangerPolicy.addProperty("maskValueExpr", shape.maskValueExpr);
            if (shape.rowFilterExpr != null && !shape.rowFilterExpr.isBlank()) rangerPolicy.addProperty("rowFilterExpr", shape.rowFilterExpr);
            if (shape.groups != null && !shape.groups.isBlank()) rangerPolicy.addProperty("groups", shape.groups);
        }
        rangerPolicy.addProperty("resourcesJson", resourcesJson);
        rangerPolicy.addProperty("policyNameHint", policyNameHint);
        if (policyDescription != null && !policyDescription.isBlank()) {
            rangerPolicy.addProperty("policyDescription", policyDescription);
        }
        if (timeoutSeconds != null) {
            rangerPolicy.addProperty("timeoutSeconds", timeoutSeconds);
        }
        root.add("RangerPolicy", rangerPolicy);

        LOG.info("Submitting Ranger policy grant for service='{}', user='{}', access='{}', policyNameHint='{}'",
                rangerServiceName, userName, accessTypes, policyNameHint);
        return postRangerPolicy(root, "grant");
    }

    /**
     * Takes Ranger access back through the Ambari server ({@code POST /clusters/{c}/ranger_policy}
     * with {@code revoke=true}). The server-side action removes {@code accessTypes} from
     * {@code userName} in every allow policy of {@code rangerServiceName} whose resources are exactly
     * {@code resourcesJson}, and deletes the policy named {@code ownedPolicyName} if that leaves it
     * granting nothing. An Ambari server that does not know {@code revoke} refuses the whole request,
     * so a revoke can never be mistaken for a grant.
     *
     * @return the Ambari request id to wait on with {@link #waitUntilComplete}; once it completes,
     *         {@link #taskStructuredOut} gives {@code changedPolicies}, how many policies it changed
     */
    public int submitRangerPolicyRevoke(
            String rangerServiceName,
            String userName,
            String accessTypes,
            String resourcesJson,
            String ownedPolicyName,
            Integer timeoutSeconds,
            String context
    ) throws Exception {
        return submitRangerPolicyRevoke(rangerServiceName, userName, accessTypes, resourcesJson, ownedPolicyName,
                false, timeoutSeconds, context);
    }

    /**
     * {@link #submitRangerPolicyRevoke(String, String, String, String, String, Integer, String)} that, with
     * {@code ownedPolicyOnly}, changes only the policy named {@code ownedPolicyName}: for an account that also holds
     * access of its own over the same resources, such as a service user listed in a repository's default policies.
     * An Ambari server that does not know {@code ownedPolicyOnly} refuses the whole request, so it never takes back
     * more than asked.
     */
    public int submitRangerPolicyRevoke(
            String rangerServiceName,
            String userName,
            String accessTypes,
            String resourcesJson,
            String ownedPolicyName,
            boolean ownedPolicyOnly,
            Integer timeoutSeconds,
            String context
    ) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger policy revoke");
        Objects.requireNonNull(rangerServiceName, "rangerServiceName");
        if (userName == null || userName.isBlank()) {
            throw new IllegalArgumentException("userName is required for a Ranger policy revoke");
        }
        JsonObject root = new JsonObject();
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context",
                (context == null || context.isBlank()) ? "Revoke Ranger access" : context);
        root.add("RequestInfo", requestInfo);

        JsonObject rangerPolicy = new JsonObject();
        rangerPolicy.addProperty("rangerServiceName", rangerServiceName);
        rangerPolicy.addProperty("userName", userName);
        rangerPolicy.addProperty("accessTypes", accessTypes);
        rangerPolicy.addProperty("resourcesJson", resourcesJson);
        rangerPolicy.addProperty("policyNameHint", ownedPolicyName);
        rangerPolicy.addProperty("revoke", true);
        if (ownedPolicyOnly) {
            rangerPolicy.addProperty("ownedPolicyOnly", true);
        }
        if (timeoutSeconds != null) {
            rangerPolicy.addProperty("timeoutSeconds", timeoutSeconds);
        }
        root.add("RangerPolicy", rangerPolicy);

        LOG.info("Submitting Ranger access revoke for service='{}', user='{}', access='{}', resources={}",
                rangerServiceName, userName, accessTypes, resourcesJson);
        return postRangerPolicy(root, "revoke");
    }

    /**
     * Makes users and groups the administrators of a Ranger service through the Ambari server
     * ({@code POST /clusters/{c}/ranger_policy} with {@code serviceAdmins=true}): with delegated administration, every
     * access of each of the service's service-wide policies ({@code all - catalog}, {@code all - queryid}...), and takes
     * that status back from the revoked ones. An Ambari server that does not know {@code serviceAdmins} refuses the
     * whole request.
     *
     * @return the Ambari request id to wait on with {@link #waitUntilComplete}; once it completes,
     *         {@link #taskStructuredOut} gives {@code addedUsers} and {@code addedGroups}, those it added
     */
    public int submitRangerServiceAdmins(String rangerServiceName, java.util.Collection<String> users,
                                         java.util.Collection<String> groups, java.util.Collection<String> revokedUsers,
                                         java.util.Collection<String> revokedGroups, Integer timeoutSeconds,
                                         String context) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger service administrators");
        Objects.requireNonNull(rangerServiceName, "rangerServiceName");
        JsonObject root = new JsonObject();
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context",
                (context == null || context.isBlank()) ? "Ensure Ranger service administrators" : context);
        root.add("RequestInfo", requestInfo);

        JsonObject rangerPolicy = new JsonObject();
        rangerPolicy.addProperty("rangerServiceName", rangerServiceName);
        rangerPolicy.addProperty("serviceAdmins", true);
        addCsv(rangerPolicy, "userNames", users);
        addCsv(rangerPolicy, "groups", groups);
        addCsv(rangerPolicy, "revokeUserNames", revokedUsers);
        addCsv(rangerPolicy, "revokeGroups", revokedGroups);
        if (timeoutSeconds != null) {
            rangerPolicy.addProperty("timeoutSeconds", timeoutSeconds);
        }
        root.add("RangerPolicy", rangerPolicy);

        LOG.info("Submitting Ranger service administrators for service='{}': users={}, groups={}, revoked users={}, groups={}",
                rangerServiceName, users, groups, revokedUsers, revokedGroups);
        return postRangerPolicy(root, "service administrators");
    }

    private static void addCsv(JsonObject target, String name, java.util.Collection<String> values) {
        if (values != null && !values.isEmpty()) {
            target.addProperty(name, String.join(",", values));
        }
    }

    /**
     * Gives a release its own principal on a catalog of the cluster's Apache Polaris through the Ambari server
     * ({@code POST /clusters/{c}/polaris_catalog_access}), or takes it back when {@code properties} says
     * {@code revoke=true}. The server reads the Polaris administrator from {@code polaris-env}, whose password the REST
     * API only answers as a secret reference, and finds the Polaris endpoint in the cluster's own configuration. An
     * Ambari server that does not know the resource answers with an error.
     *
     * @param properties what the server action reads: {@code principalName}, {@code catalogName},
     *                   {@code principalClientSecret}, {@code createCatalog} and the catalog's storage, or
     *                   {@code revoke} and {@code dropCatalog}; blank values are left out
     * @return the Ambari request id to wait on with {@link #waitUntilComplete}; once it completes,
     *         {@link #taskStructuredOut} gives {@code clientId} and what was created
     */
    public int submitPolarisCatalogAccess(Map<String, String> properties, Integer timeoutSeconds, String context)
            throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Polaris catalog access");
        Objects.requireNonNull(properties, "properties");
        JsonObject root = new JsonObject();
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context",
                (context == null || context.isBlank()) ? "Ensure Polaris catalog access" : context);
        root.add("RequestInfo", requestInfo);

        JsonObject access = new JsonObject();
        for (Map.Entry<String, String> property : properties.entrySet()) {
            if (property.getValue() != null && !property.getValue().isBlank()) {
                access.addProperty(property.getKey(), property.getValue());
            }
        }
        if (timeoutSeconds != null) {
            access.addProperty("timeoutSeconds", timeoutSeconds);
        }
        root.add("PolarisCatalogAccess", access);

        LOG.info("Submitting Polaris catalog access for principal='{}', catalog='{}', revoke={}",
                properties.get("principalName"), properties.get("catalogName"), properties.get("revoke"));
        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/polaris_catalog_access";
        try (InputStream is = stream.readFrom(
                url, "POST", root.toString(), withStdHeaders(Map.of("Content-Type", "application/json")))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                throw new IllegalStateException("Unexpected response for the Polaris catalog access submission: " + json);
            }
            int id = ro.get("id").getAsInt();
            LOG.info("Polaris catalog access request accepted by Ambari, request id={}", id);
            return id;
        }
    }

    /** POSTs a {@code ranger_policy} request and returns the id of the Ambari request it started. */
    private int postRangerPolicy(JsonObject root, String what) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/ranger_policy";
        try (InputStream is = stream.readFrom(
                url, "POST", root.toString(), withStdHeaders(Map.of("Content-Type", "application/json")))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                LOG.error("Unexpected response for Ranger policy {} submission: {}", what, json);
                throw new IllegalStateException("Unexpected response for Ranger policy " + what + " submission: " + json);
            }
            int id = ro.get("id").getAsInt();
            LOG.info("Ranger policy {} request accepted by Ambari, request id={}", what, id);
            return id;
        }
    }

        /**
     * Create (or, with {@code resetPassword}, reset the password and roles of) an INTERNAL Ranger
     * user through the Ambari server — {@code POST /clusters/{c}/ranger_plugin_repository} in
     * user-only mode, so no repository is touched and the Ranger admin password stays on the server.
     * KDPS uses it for the TagSync writer account: Ranger's {@code importServiceTags} is sys-admin
     * only, hence {@code userRoles = "ROLE_SYS_ADMIN"} for that caller.
     *
     * @param userDescription the description a created user gets, naming what it belongs to; an existing user is then
     *                        reset only when it has that description. Null for the server's default and no check
     * @return the Ambari request id to wait on with {@link #waitUntilComplete}
     */
    public int submitRangerUserUpsert(
            String userName,
            String password,
            String userRoles,
            boolean resetPassword,
            String userDescription,
            Integer timeoutSeconds,
            String context
    ) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger user upsert");
        Objects.requireNonNull(userName, "userName");
        Objects.requireNonNull(password, "password");
        JsonObject root = new JsonObject();
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context", (context == null || context.isBlank())
                ? ("Ensure Ranger user " + userName) : context);
        root.add("RequestInfo", requestInfo);
        JsonObject rangerPlugin = new JsonObject();
        rangerPlugin.addProperty("userOnly", "true");
        rangerPlugin.addProperty("pluginUserName", userName);
        rangerPlugin.addProperty("pluginUserPassword", password);
        if (userRoles != null && !userRoles.isBlank()) {
            rangerPlugin.addProperty("userRoles", userRoles);
        }
        if (resetPassword) {
            rangerPlugin.addProperty("resetPassword", "true");
        }
        if (userDescription != null && !userDescription.isBlank()) {
            rangerPlugin.addProperty("userDescription", userDescription);
        }
        if (timeoutSeconds != null) {
            rangerPlugin.addProperty("timeoutSeconds", timeoutSeconds);
        }
        root.add("RangerPlugin", rangerPlugin);
        LOG.info("Submitting Ranger user upsert for user='{}', roles='{}', reset={}", userName, userRoles, resetPassword);
        return postRangerPluginUser(root, "upsert");
    }

    /**
     * Disable an INTERNAL Ranger user through the Ambari server ({@code ranger_plugin_repository} in user-only mode
     * with {@code disableUser}): Ranger keeps the account, disabled, with only {@code ROLE_USER} and a password the
     * server makes up and tells nobody. KDPS uses it when a release is uninstalled, for the account its Atlas tag
     * projector wrote tags with. A user Ranger does not have is not a failure: the task then reports
     * {@code "found": false} in its structured output.
     *
     * @param userDescription the description the user must have to be disabled, naming what it belongs to; null to
     *                        disable it whatever its description
     * @return the Ambari request id to wait on with {@link #waitUntilComplete}
     */
    public int submitRangerUserDisable(String userName, String userDescription, Integer timeoutSeconds, String context)
            throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger user disable");
        Objects.requireNonNull(userName, "userName");
        JsonObject root = new JsonObject();
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context", (context == null || context.isBlank())
                ? ("Disable Ranger user " + userName) : context);
        root.add("RequestInfo", requestInfo);
        JsonObject rangerPlugin = new JsonObject();
        rangerPlugin.addProperty("userOnly", "true");
        rangerPlugin.addProperty("pluginUserName", userName);
        rangerPlugin.addProperty("disableUser", "true");
        if (userDescription != null && !userDescription.isBlank()) {
            rangerPlugin.addProperty("userDescription", userDescription);
        }
        if (timeoutSeconds != null) {
            rangerPlugin.addProperty("timeoutSeconds", timeoutSeconds);
        }
        root.add("RangerPlugin", rangerPlugin);
        LOG.info("Submitting Ranger user disable for user='{}'", userName);
        return postRangerPluginUser(root, "disable");
    }

    /** POSTs a user-only {@code ranger_plugin_repository} request and returns the id of the Ambari request it started. */
    private int postRangerPluginUser(JsonObject root, String what) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(clusterName) + "/ranger_plugin_repository";
        try (InputStream is = stream.readFrom(url, "POST", root.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json")))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                throw new IllegalStateException("Unexpected response for Ranger user " + what + " submission: " + json);
            }
            int id = ro.get("id").getAsInt();
            LOG.info("Ranger user {} request accepted by Ambari, request id={}", what, id);
            return id;
        }
    }

    public int submitRangerPluginRepository(
            String rangerRepositoryName,
            String serviceType,
            String pluginUserName,
            String pluginUserPassword,
            Integer timeoutSeconds,
            String context,
            String repositoryDescription
    ) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger repository creation");
        Objects.requireNonNull(rangerRepositoryName, "rangerRepositoryName");

        JsonObject root = new JsonObject();

        // ----- RequestInfo -----
        JsonObject requestInfo = new JsonObject();
        String ctxText = (context == null || context.isBlank())
                ? ("Configure Ranger plugin for repository " + rangerRepositoryName)
                : context;
        requestInfo.addProperty("context", ctxText);
        root.add("RequestInfo", requestInfo);

        // ----- RangerPlugin block -----
        JsonObject rangerPlugin = new JsonObject();
        rangerPlugin.addProperty("rangerRepositoryName", rangerRepositoryName);

        if (serviceType != null && !serviceType.isBlank()) {
            rangerPlugin.addProperty("serviceType", serviceType);
        }
        if (pluginUserName != null && !pluginUserName.isBlank()) {
            rangerPlugin.addProperty("pluginUserName", pluginUserName);
        }
        if (pluginUserPassword != null && !pluginUserPassword.isBlank()) {
            rangerPlugin.addProperty("pluginUserPassword", pluginUserPassword);
        }
        if (timeoutSeconds != null) {
            rangerPlugin.addProperty("timeoutSeconds", timeoutSeconds);
        }
        if (repositoryDescription != null && !repositoryDescription.isBlank()) {
            rangerPlugin.addProperty("repositoryDescription", repositoryDescription);
        }

        root.add("RangerPlugin", rangerPlugin);

        String url = ambariApiBase
                + "/clusters/" + encode(clusterName)
                + "/ranger_plugin_repository";

        String payload = root.toString();

        LOG.info("Submitting Ranger plugin repository config to {} for repo='{}', serviceType='{}', pluginUser='{}'",
                url, rangerRepositoryName, serviceType, pluginUserName);

        try (InputStream is = stream.readFrom(
                url,
                "POST",
                payload,
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                LOG.error("Unexpected response for Ranger plugin repository submission: {}", json);
                throw new IllegalStateException("Unexpected response for Ranger plugin repository submission: " + json);
            }
            int id = ro.get("id").getAsInt();
            LOG.info("Ranger plugin repository request accepted by Ambari, request id={}", id);
            return id;
        }
    }

    public int submitRangerPluginRepository(
            String rangerRepositoryName,
            String serviceType,
            String pluginUserName,
            String pluginUserPassword,
            Integer timeoutSeconds,
            String context,
            String repositoryDescription,
            Map<String, String> rangerServiceConfigs   // <--- NEW ARG
    ) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger repository creation");
        Objects.requireNonNull(rangerRepositoryName, "rangerRepositoryName");

        JsonObject root = new JsonObject();

        // ----- RequestInfo -----
        JsonObject requestInfo = new JsonObject();
        String ctxText = (context == null || context.isBlank())
                ? ("Configure Ranger plugin for repository " + rangerRepositoryName)
                : context;
        requestInfo.addProperty("context", ctxText);
        root.add("RequestInfo", requestInfo);

        // ----- RangerPlugin block -----
        JsonObject rangerPlugin = new JsonObject();
        rangerPlugin.addProperty("rangerRepositoryName", rangerRepositoryName);

        if (serviceType != null && !serviceType.isBlank()) {
            rangerPlugin.addProperty("serviceType", serviceType);
        }
        if (pluginUserName != null && !pluginUserName.isBlank()) {
            rangerPlugin.addProperty("pluginUserName", pluginUserName);
        }
        if (pluginUserPassword != null && !pluginUserPassword.isBlank()) {
            rangerPlugin.addProperty("pluginUserPassword", pluginUserPassword);
        }
        if (timeoutSeconds != null) {
            rangerPlugin.addProperty("timeoutSeconds", timeoutSeconds);
        }
        if (repositoryDescription != null && !repositoryDescription.isBlank()) {
            rangerPlugin.addProperty("repositoryDescription", repositoryDescription);
        }

        // ----- NEW: extra service configs from backend (jdbc.url, driver, etc.) -----
        if (rangerServiceConfigs != null && !rangerServiceConfigs.isEmpty()) {
            JsonObject cfg = new JsonObject();
            for (Map.Entry<String, String> e : rangerServiceConfigs.entrySet()) {
                String k = e.getKey();
                String v = e.getValue();
                if (k == null || k.isBlank() || v == null) {
                    continue;
                }
                cfg.addProperty(k, v);
            }
            rangerPlugin.addProperty("serviceConfigs", cfg.toString());
        }

        root.add("RangerPlugin", rangerPlugin);

        String url = ambariApiBase
                + "/clusters/" + encode(clusterName)
                + "/ranger_plugin_repository";

        String payload = root.toString();

        LOG.info("Submitting Ranger plugin repository config to {} for repo='{}', serviceType='{}', pluginUser='{}'",
                url, rangerRepositoryName, serviceType, pluginUserName);

        try (InputStream is = stream.readFrom(
                url,
                "POST",
                payload,
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                LOG.error("Unexpected response for Ranger plugin repository submission: {}", json);
                throw new IllegalStateException("Unexpected response for Ranger plugin repository submission: " + json);
            }
            int id = ro.get("id").getAsInt();
            LOG.info("Ranger plugin repository request accepted by Ambari, request id={}", id);
            return id;
        }
    }
    /**
     * The desired version of one Ambari config type: its tag, its properties and their attributes
     * ({@code final}, {@code password}, ...), keyed by attribute name then property name.
     *
     * <p>Ambari masks the value of every password property in a GET (stack password types and
     * custom properties marked {@code password}) as {@code SECRET:<type>:<version>:<key>}. Such a
     * value can only be sent back as is when the PUT also marks the key as a password, which is
     * why the attributes travel with the properties.
     */
    public record DesiredConfig(String tag,
                                Map<String, String> properties,
                                Map<String, Map<String, String>> attributes) {
        static final DesiredConfig EMPTY = new DesiredConfig(null, Collections.emptyMap(), Collections.emptyMap());
    }

    /**
     * Fetches the full properties map for the current desired configuration
     * of the given Ambari config {@code type} (e.g., "core-site", "hdfs-site").
     *
     * <p>Flow:
     * 1) GET /api/v1/clusters/{cluster}?fields=Clusters/desired_configs/{type} → resolve desired tag
     * 2) GET /api/v1/clusters/{cluster}/configurations?type={type}&tag={tag} → read properties
     *
     * @param cluster the Ambari cluster name
     * @param type the Ambari config type (e.g., "core-site")
     * @return an immutable Map of key→value properties (empty if none found)
     * @throws Exception on transport or parsing errors
     */
    public Map<String, String> getDesiredConfigProperties(String cluster, String type) throws Exception {
        return getDesiredConfig(cluster, type).properties();
    }

    /**
     * Same lookup as {@link #getDesiredConfigProperties}, but also returns the desired tag and the
     * properties' attributes, which a writer must send back to keep them.
     *
     * @param cluster the Ambari cluster name
     * @param type the Ambari config type (e.g., "ranger-tagsync-site")
     * @return the desired config; empty (never null) when the type has no desired version
     * @throws Exception on transport or parsing errors
     */
    public DesiredConfig getDesiredConfig(String cluster, String type) throws Exception {
        Objects.requireNonNull(cluster, "cluster");
        Objects.requireNonNull(type, "type");

        // 1) desired tag
        final String urlDesired = ambariApiBase + "/clusters/" + encode(cluster)
                + "?fields=" + encode("Clusters/desired_configs/" + type);
        String jsonDesired;
        try (InputStream is = readVia(urlDesired, "GET", null, withStdHeaders(null))) {
            jsonDesired = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }

        JsonObject rootDesired = JsonParser.parseString(jsonDesired).getAsJsonObject();
        JsonObject desiredCfgs = rootDesired.getAsJsonObject("Clusters") != null
                ? rootDesired.getAsJsonObject("Clusters").getAsJsonObject("desired_configs")
                : null;

        if (desiredCfgs == null || !desiredCfgs.has(type)) {
            LOG.info("No desired config found for type '{}' on cluster '{}'", type, cluster);
            return DesiredConfig.EMPTY;
        }

        String tag = desiredCfgs.getAsJsonObject(type).get("tag").getAsString();

        // 2) config with that tag
        final String urlCfg = ambariApiBase + "/clusters/" + encode(cluster)
                + "/configurations?type=" + encode(type) + "&tag=" + encode(tag);
        String jsonCfg;
        try (InputStream is = readVia(urlCfg, "GET", null, withStdHeaders(null))) {
            jsonCfg = new String(is.readAllBytes(), StandardCharsets.UTF_8);
        }

        JsonObject rootCfg = JsonParser.parseString(jsonCfg).getAsJsonObject();
        JsonArray items = rootCfg.getAsJsonArray("items");
        if (items == null || items.size() == 0) {
            LOG.info("Configuration items empty for type '{}' (tag='{}') on cluster '{}'", type, tag, cluster);
            return new DesiredConfig(tag, Collections.emptyMap(), Collections.emptyMap());
        }

        JsonObject cfg0 = items.get(0).getAsJsonObject();
        JsonObject props = cfg0.getAsJsonObject("properties");
        Map<String, String> result = new LinkedHashMap<>();
        if (props == null || props.entrySet().isEmpty()) {
            LOG.info("No properties present for type '{}' (tag='{}') on cluster '{}'", type, tag, cluster);
        } else {
            for (Map.Entry<String, com.google.gson.JsonElement> e : props.entrySet()) {
                result.put(e.getKey(), e.getValue() == null || e.getValue().isJsonNull() ? null : e.getValue().getAsString());
            }
        }

        Map<String, Map<String, String>> attributes = new LinkedHashMap<>();
        JsonObject attrs = cfg0.getAsJsonObject("properties_attributes");
        if (attrs != null) {
            for (Map.Entry<String, com.google.gson.JsonElement> byName : attrs.entrySet()) {
                if (byName.getValue() == null || !byName.getValue().isJsonObject()) continue;
                Map<String, String> perKey = new LinkedHashMap<>();
                for (Map.Entry<String, com.google.gson.JsonElement> e : byName.getValue().getAsJsonObject().entrySet()) {
                    if (e.getValue() != null && e.getValue().isJsonPrimitive()) perKey.put(e.getKey(), e.getValue().getAsString());
                }
                attributes.put(byName.getKey(), Collections.unmodifiableMap(perKey));
            }
        }

        LOG.debug("Loaded {} properties for type '{}' (tag='{}') on cluster '{}'", result.size(), type, tag, cluster);
        return new DesiredConfig(tag, Collections.unmodifiableMap(result), Collections.unmodifiableMap(attributes));
    }

    /** The suffix {@link #updateClusterConfig} ends a tag it writes with. */
    private static String configTagSuffix(String tagSuffix) {
        return (tagSuffix == null || tagSuffix.isBlank()) ? "kdps" : tagSuffix.replaceAll("[^A-Za-z0-9._-]", "-");
    }

    /**
     * Whether {@code tag} names a config version {@link #updateClusterConfig} wrote with
     * {@code tagSuffix}, i.e. whether the desired version is still the one a caller wrote.
     */
    public static boolean isConfigTagWrittenWith(String tag, String tagSuffix) {
        return tag != null && tag.endsWith("-" + configTagSuffix(tagSuffix));
    }

    /**
     * Merges {@code propsToSet} into the current properties of the Ambari config type
     * {@code type} and writes a new tag via {@code PUT /clusters/{cluster}}.
     *
     * <p>Idempotent: if every key/value in {@code propsToSet} is already present at the
     * current desired tag, no write happens and the method returns {@code false}.
     *
     * <p>Tag scheme: {@code "version-" + System.currentTimeMillis() + "-" + (suffix or "kdps")}.
     * Ambari treats each tag write as a new config version, so re-running KDPS deploys (which
     * fire this method) bumps the version only on real diffs.
     *
     * @param cluster     Ambari cluster name
     * @param type        config type, e.g. {@code ranger-tagsync-site}
     * @param propsToSet  keys to merge in (null/empty values cause the key to be REMOVED;
     *                    non-null values overwrite existing values). Never null; empty map
     *                    is a no-op.
     * @param tagSuffix   optional suffix for the new tag (e.g. {@code "om-tagsync"}); may be null
     * @return {@code true} when a new tag was written, {@code false} when no diff
     * @throws Exception on transport or parsing errors
     */
    public boolean updateClusterConfig(String cluster,
                                       String type,
                                       Map<String, String> propsToSet,
                                       String tagSuffix) throws Exception {
        return updateClusterConfig(cluster, type, propsToSet, Collections.emptySet(), tagSuffix);
    }

    /**
     * {@link #updateClusterConfig(String, String, Map, String)} that also stores the keys in
     * {@code passwordKeys} as password properties, so Ambari masks them in its API, its UI and the
     * config history instead of showing them in clear.
     *
     * <p>The attributes the config already has are sent back with it. Without them a PUT drops the
     * {@code final} flags and, worse, stores the masked {@code SECRET:...} reference of a custom
     * password property as its literal value.
     *
     * <p>A password key's current value is masked, so it can never be compared: passing one always
     * writes a new version. A caller that wants an unchanged secret to be a no-op leaves it out of
     * {@code propsToSet} when it knows the stored value is the same.
     *
     * @param passwordKeys keys of {@code propsToSet} to store as password properties; never null
     * @return {@code true} when a new tag was written, {@code false} when no diff
     */
    public boolean updateClusterConfig(String cluster,
                                       String type,
                                       Map<String, String> propsToSet,
                                       Set<String> passwordKeys,
                                       String tagSuffix) throws Exception {
        Objects.requireNonNull(cluster, "cluster");
        Objects.requireNonNull(type, "type");
        Objects.requireNonNull(propsToSet, "propsToSet");
        Objects.requireNonNull(passwordKeys, "passwordKeys");
        if (propsToSet.isEmpty()) {
            LOG.debug("updateClusterConfig: empty propsToSet for type '{}', no-op", type);
            return false;
        }

        DesiredConfig desired = getDesiredConfig(cluster, type);
        Map<String, String> current = new LinkedHashMap<>(desired.properties());
        Map<String, Map<String, String>> attributes = new LinkedHashMap<>();
        desired.attributes().forEach((name, perKey) -> attributes.put(name, new LinkedHashMap<>(perKey)));
        // Detect a real diff. An empty/null value is a delete request.
        boolean changed = false;
        for (Map.Entry<String, String> e : propsToSet.entrySet()) {
            String k = e.getKey();
            String v = e.getValue();
            if (k == null || k.isBlank()) continue;
            if (v == null || v.isEmpty()) {
                if (current.containsKey(k)) {
                    current.remove(k);
                    attributes.values().forEach(perKey -> perKey.remove(k));
                    changed = true;
                }
            } else if (!v.equals(current.get(k))) {
                current.put(k, v);
                changed = true;
            }
        }
        // A secret written before it was declared one (stored in clear) is re-marked even when its
        // value did not change.
        for (String k : passwordKeys) {
            if (!current.containsKey(k)) continue;
            Map<String, String> passwords = attributes.computeIfAbsent("password", n -> new LinkedHashMap<>());
            if (!"true".equals(passwords.get(k))) {
                passwords.put(k, "true");
                changed = true;
            }
        }
        if (!changed) {
            LOG.info("updateClusterConfig: no changes for type '{}' on cluster '{}' (idempotent skip)", type, cluster);
            return false;
        }

        String newTag = "version-" + System.currentTimeMillis() + "-" + configTagSuffix(tagSuffix);

        // Build the desired PUT body:
        // {"Clusters":{"desired_config":{"type":"...","tag":"...","properties":{...},"properties_attributes":{...}}}}
        JsonObject propsJson = new JsonObject();
        for (Map.Entry<String, String> e : current.entrySet()) {
            propsJson.addProperty(e.getKey(), e.getValue() == null ? "" : e.getValue());
        }
        JsonObject desiredJson = new JsonObject();
        desiredJson.addProperty("type", type);
        desiredJson.addProperty("tag", newTag);
        desiredJson.add("properties", propsJson);
        JsonObject attrsJson = new JsonObject();
        for (Map.Entry<String, Map<String, String>> byName : attributes.entrySet()) {
            if (byName.getValue().isEmpty()) continue;
            JsonObject perKey = new JsonObject();
            byName.getValue().forEach(perKey::addProperty);
            attrsJson.add(byName.getKey(), perKey);
        }
        if (attrsJson.size() > 0) {
            desiredJson.add("properties_attributes", attrsJson);
        }
        JsonObject clusters = new JsonObject();
        clusters.add("desired_config", desiredJson);
        JsonObject root = new JsonObject();
        root.add("Clusters", clusters);

        String url = ambariApiBase + "/clusters/" + encode(cluster);
        String payload = root.toString();
        LOG.info("updateClusterConfig: PUT {} type='{}' tag='{}' propCount={}", url, type, newTag, current.size());

        try (InputStream is = stream.readFrom(
                url,
                "PUT",
                payload,
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String resp = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            LOG.debug("updateClusterConfig response ({}/{}): {}", cluster, type, resp.length() > 200 ? resp.substring(0, 200) + "..." : resp);
        }
        return true;
    }

    /**
     * {@link #updateClusterConfig(String, String, Map, String)}, only while {@code expectedTag} is still the type's
     * current version: a change made since the caller read it is not overwritten with values computed from the older
     * one. Ambari has no compare-and-set, so the window left is the one between this check and the write, during which
     * the properties are still merged into the newest version.
     *
     * @return false, writing nothing, when the type's current version is no longer {@code expectedTag}
     */
    public boolean updateClusterConfigIfCurrent(String cluster, String type, Map<String, String> propsToSet,
                                                String expectedTag, String tagSuffix) throws Exception {
        DesiredConfig desired = getDesiredConfig(cluster, type);
        if (!Objects.equals(desired.tag(), expectedTag)) {
            LOG.info("updateClusterConfigIfCurrent: '{}' moved from version '{}' to '{}': not written", type,
                    expectedTag, desired.tag());
            return false;
        }
        updateClusterConfig(cluster, type, propsToSet, tagSuffix);
        return true;
    }

    /**
     * Submits a component-level RESTART command to Ambari via
     * {@code POST /clusters/{cluster}/requests}. Returns the Ambari request id which the
     * caller can pass to {@link #waitUntilComplete(int, long, java.util.concurrent.TimeUnit)}
     * for synchronous wait.
     *
     * <p>The restart is scoped to all hosts running the given component
     * (Ambari resolves the host list internally from {@code resource_filters}).
     *
     * @param cluster       Ambari cluster name
     * @param serviceName   service the component belongs to (e.g. {@code RANGER})
     * @param componentName component to restart (e.g. {@code RANGER_TAGSYNC})
     * @param context       human-readable context shown in Ambari's "Background Operations" panel
     * @return Ambari request id
     */
    public int submitComponentRestart(String cluster,
                                      String serviceName,
                                      String componentName,
                                      String context) throws Exception {
        Objects.requireNonNull(cluster, "cluster");
        Objects.requireNonNull(serviceName, "serviceName");
        Objects.requireNonNull(componentName, "componentName");

        // Resolve the host(s) running this component and pass them EXPLICITLY — exactly as the
        // Ambari UI does. Without an explicit host list, Ambari's RESTART custom-command builder
        // runs its own host-eligibility filter and rejects with "no healthy eligible hosts"
        // whenever the host has ANY unhealthy/stopped component (common after reboots). The UI
        // never hits this because it always names the target host.
        java.util.List<String> compHosts = getComponentHosts(cluster, serviceName, componentName);
        if (compHosts == null || compHosts.isEmpty()) {
            throw new IllegalStateException("No hosts found running " + serviceName + "/" + componentName
                    + " — cannot build a RESTART request.");
        }

        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context", (context == null || context.isBlank())
                ? ("Restart " + serviceName + "/" + componentName)
                : context);
        requestInfo.addProperty("command", "RESTART");
        JsonObject operationLevel = new JsonObject();
        operationLevel.addProperty("level", "HOST_COMPONENT");
        operationLevel.addProperty("cluster_name", cluster);
        operationLevel.addProperty("service_name", serviceName);
        if (compHosts.size() == 1) {
            operationLevel.addProperty("host_name", compHosts.get(0));
        }
        requestInfo.add("operation_level", operationLevel);

        JsonObject resourceFilter = new JsonObject();
        resourceFilter.addProperty("service_name", serviceName);
        resourceFilter.addProperty("component_name", componentName);
        resourceFilter.addProperty("hosts", String.join(",", compHosts));   // explicit target host(s) — UI-style
        JsonArray filters = new JsonArray();
        filters.add(resourceFilter);

        JsonObject root = new JsonObject();
        root.add("RequestInfo", requestInfo);
        root.add("Requests/resource_filters", filters);

        String url = ambariApiBase + "/clusters/" + encode(cluster) + "/requests";
        String payload = root.toString();
        LOG.info("submitComponentRestart: POST {} service='{}' component='{}'", url, serviceName, componentName);

        try (InputStream is = stream.readFrom(
                url,
                "POST",
                payload,
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            JsonObject ro = o.getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                throw new IllegalStateException("Unexpected response for component restart submission: " + json);
            }
            int id = ro.get("id").getAsInt();
            LOG.info("Component restart accepted by Ambari, request id={}", id);
            return id;
        }
    }

    // ---------- Platform grants (see service/grants) ----------

    /** The hosts of each component of {@code serviceName} that Ambari marks as having stale configuration. */
    public Map<String, java.util.Set<String>> staleHostComponents(String cluster, String serviceName) throws Exception {
        return hostComponents(cluster, serviceName, "&HostRoles/stale_configs=true", null);
    }

    /** The hosts where each component of {@code serviceName} is started. */
    public Map<String, java.util.Set<String>> startedHostComponents(String cluster, String serviceName)
            throws Exception {
        return hostComponents(cluster, serviceName, "", "STARTED");
    }

    private Map<String, java.util.Set<String>> hostComponents(String cluster, String serviceName, String filter,
                                                              String state) throws Exception {
        String url = ambariApiBase + "/clusters/" + encode(cluster) + "/host_components?HostRoles/service_name="
                + encode(serviceName) + filter + "&fields=HostRoles/component_name,HostRoles/host_name,HostRoles/state";
        Map<String, java.util.Set<String>> hostsByComponent = new java.util.TreeMap<>();
        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
            JsonObject root = itemsAnswer(new String(is.readAllBytes(), StandardCharsets.UTF_8), url);
            for (JsonElement item : root.getAsJsonArray("items")) {
                JsonObject roles = item.getAsJsonObject().getAsJsonObject("HostRoles");
                if (roles == null || !roles.has("component_name") || !roles.has("host_name")) continue;
                if (state != null && (!roles.has("state") || !state.equals(roles.get("state").getAsString()))) continue;
                hostsByComponent.computeIfAbsent(roles.get("component_name").getAsString(),
                        c -> new java.util.TreeSet<>()).add(roles.get("host_name").getAsString());
            }
        }
        return hostsByComponent;
    }

    /** Restarts these components of {@code serviceName} on these hosts, in one Ambari request; its id. */
    public int submitComponentRestart(String cluster, String serviceName,
                                      Map<String, java.util.Set<String>> hostsByComponent, String context)
            throws Exception {
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("command", "RESTART");
        requestInfo.addProperty("context", context == null || context.isBlank()
                ? "Restart all required components of " + serviceName : context);
        JsonObject level = new JsonObject();
        level.addProperty("level", "SERVICE");
        level.addProperty("cluster_name", cluster);
        level.addProperty("service_name", serviceName);
        requestInfo.add("operation_level", level);
        JsonArray filters = new JsonArray();
        hostsByComponent.forEach((component, hosts) -> {
            JsonObject f = new JsonObject();
            f.addProperty("service_name", serviceName);
            f.addProperty("component_name", component);
            f.addProperty("hosts", String.join(",", hosts));
            filters.add(f);
        });
        JsonObject root = new JsonObject();
        root.add("RequestInfo", requestInfo);
        root.add("Requests/resource_filters", filters);
        String post = ambariApiBase + "/clusters/" + encode(cluster) + "/requests";
        LOG.info("submitComponentRestart: POST {} service='{}' components={}", post, serviceName,
                hostsByComponent.keySet());
        try (InputStream is = stream.readFrom(post, "POST", root.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json")))) {
            String json = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            JsonObject ro = answer(json, post).getAsJsonObject("Requests");
            if (ro == null || !ro.has("id")) {
                throw new IllegalStateException("Ambari did not start the restart of " + serviceName + ": " + json);
            }
            return ro.get("id").getAsInt();
        }
    }

    /**
     * The installed services of the cluster, with the name Ambari shows for each and the configuration types each
     * owns, read from the cluster's stack: {@code service -> [displayName, type, type...]}.
     */
    public Map<String, List<String>> installedServiceConfigTypes(String cluster) throws Exception {
        String clusterUrl = ambariApiBase + "/clusters/" + encode(cluster) + "?fields=Clusters/version";
        String stack;
        try (InputStream is = readVia(clusterUrl, "GET", null, withStdHeaders(null))) {
            JsonObject c = answer(new String(is.readAllBytes(), StandardCharsets.UTF_8), clusterUrl).getAsJsonObject("Clusters");
            stack = c == null || !c.has("version") ? null : c.get("version").getAsString();
        }
        if (stack == null || !stack.contains("-")) {
            throw new IOException("Ambari does not say which stack cluster " + cluster + " runs");
        }
        Set<String> installed = new java.util.HashSet<>();
        String servicesUrl = ambariApiBase + "/clusters/" + encode(cluster) + "/services?fields=ServiceInfo/service_name";
        try (InputStream is = readVia(servicesUrl, "GET", null, withStdHeaders(null))) {
            for (JsonElement e : itemsAnswer(new String(is.readAllBytes(), StandardCharsets.UTF_8), servicesUrl)
                    .getAsJsonArray("items")) {
                installed.add(e.getAsJsonObject().getAsJsonObject("ServiceInfo").get("service_name").getAsString());
            }
        }
        int dash = stack.indexOf('-');
        String stackUrl = ambariApiBase + "/stacks/" + encodePathSegment(stack.substring(0, dash)) + "/versions/"
                + encodePathSegment(stack.substring(dash + 1))
                + "/services?fields=StackServices/service_name,StackServices/display_name,StackServices/config_types";
        Map<String, List<String>> out = new LinkedHashMap<>();
        try (InputStream is = readVia(stackUrl, "GET", null, withStdHeaders(null))) {
            for (JsonElement e : itemsAnswer(new String(is.readAllBytes(), StandardCharsets.UTF_8), stackUrl)
                    .getAsJsonArray("items")) {
                JsonObject s = e.getAsJsonObject().getAsJsonObject("StackServices");
                String name = s.get("service_name").getAsString();
                if (!installed.contains(name)) continue;
                List<String> row = new ArrayList<>();
                row.add(s.has("display_name") && !s.get("display_name").isJsonNull()
                        ? s.get("display_name").getAsString() : name);
                if (s.has("config_types") && s.get("config_types").isJsonObject()) {
                    row.addAll(s.getAsJsonObject("config_types").keySet());
                }
                out.put(name, row);
            }
        }
        return out;
    }

    /** The properties of a category of Ambari's own configuration (e.g. tproxy-configuration); null when absent. */
    public Map<String, String> getAmbariServerConfiguration(String category) throws Exception {
        String url = ambariApiBase + "/services/AMBARI/components/AMBARI_SERVER/configurations/"
                + encodePathSegment(category);
        String body;
        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
            body = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            if (String.valueOf(e.getMessage()).contains("404")) return null;
            throw e;
        }
        JsonElement parsed = body.isBlank() ? null : JsonParser.parseString(body);
        if (parsed != null && parsed.isJsonObject() && parsed.getAsJsonObject().has("status")
                && parsed.getAsJsonObject().get("status").getAsInt() == 404) {
            return null;
        }
        JsonObject conf = answer(body, url).getAsJsonObject("Configuration");
        if (conf == null) return null;
        Map<String, String> out = new LinkedHashMap<>();
        JsonObject props = conf.getAsJsonObject("properties");
        if (props != null) props.entrySet().forEach(e -> out.put(e.getKey(), e.getValue().isJsonNull() ? "" : e.getValue().getAsString()));
        return out;
    }

    /**
     * Makes a category of Ambari's own configuration hold exactly {@code properties}: created (POST, which replaces
     * the category) when it does not exist or when properties are taken out, else updated (PUT, which merges).
     */
    public void putAmbariServerConfiguration(String category, Map<String, String> properties, boolean exists,
                                             boolean removesProperties) throws Exception {
        JsonObject props = new JsonObject();
        properties.forEach(props::addProperty);
        JsonObject conf = new JsonObject();
        conf.addProperty("category", category);
        conf.add("properties", props);
        JsonObject root = new JsonObject();
        root.add("Configuration", conf);
        String base = ambariApiBase + "/services/AMBARI/components/AMBARI_SERVER/configurations";
        if (exists && !removesProperties) {
            send(base + "/" + encodePathSegment(category), "PUT", root.toString());
        } else {
            send(base, "POST", root.toString());
        }
        LOG.info("Ambari configuration '{}' written ({} properties)", category, properties.size());
    }

    /**
     * Keeps named policies of a Ranger service through the Ambari server ({@code namedPolicies} mode of
     * {@code ranger_policy}), which holds the Ranger administrator: the view never sees its password. An Ambari server
     * without that mode refuses the request.
     *
     * @return the Ambari request id; its structured output names the policies created, updated, unchanged, deleted
     */
    public int submitRangerNamedPolicies(String rangerServiceName, String serviceType, String ownerMarker,
                                         String policiesJson, String removeJson, Integer timeoutSeconds,
                                         String context) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger policies");
        JsonObject root = new JsonObject();
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context", context == null || context.isBlank() ? "Ensure named Ranger policies" : context);
        root.add("RequestInfo", requestInfo);
        JsonObject rangerPolicy = new JsonObject();
        rangerPolicy.addProperty("rangerServiceName", rangerServiceName);
        if (serviceType != null) rangerPolicy.addProperty("serviceType", serviceType);
        rangerPolicy.addProperty("ownerMarker", Objects.requireNonNull(ownerMarker, "ownerMarker"));
        if (policiesJson != null) rangerPolicy.addProperty("namedPolicies", policiesJson);
        if (removeJson != null) rangerPolicy.addProperty("removeNamedPolicies", removeJson);
        if (timeoutSeconds != null) rangerPolicy.addProperty("timeoutSeconds", timeoutSeconds);
        root.add("RangerPolicy", rangerPolicy);
        LOG.info("Submitting named Ranger policies for service='{}' (type {})", rangerServiceName, serviceType);
        return postRangerPolicy(root, "named policies");
    }

    /**
     * Adds {@code storageUser} to the shared KDPS storage policies of {@code policiesJson} and takes it away from those
     * of {@code removeJson}, through the Ambari server ({@code storageUser} mode of {@code ranger_policy}), which holds
     * the Ranger administrator. An Ambari server without that mode refuses the request.
     *
     * @return the Ambari request id; its structured output names the policies added, unchanged, removed, deleted
     */
    public int submitRangerStorageUsers(String rangerServiceName, String serviceType, String storageUser,
                                        String policiesJson, String removeJson, Integer timeoutSeconds,
                                        String context) throws Exception {
        Objects.requireNonNull(clusterName, "clusterName must not be null for Ranger policies");
        JsonObject root = new JsonObject();
        JsonObject requestInfo = new JsonObject();
        requestInfo.addProperty("context", context == null || context.isBlank() ? "Ensure KDPS storage policies" : context);
        root.add("RequestInfo", requestInfo);
        JsonObject rangerPolicy = new JsonObject();
        rangerPolicy.addProperty("rangerServiceName", rangerServiceName);
        rangerPolicy.addProperty("serviceType", Objects.requireNonNull(serviceType, "serviceType"));
        rangerPolicy.addProperty("storageUser", Objects.requireNonNull(storageUser, "storageUser"));
        if (policiesJson != null) rangerPolicy.addProperty("namedPolicies", policiesJson);
        if (removeJson != null) rangerPolicy.addProperty("removeNamedPolicies", removeJson);
        if (timeoutSeconds != null) rangerPolicy.addProperty("timeoutSeconds", timeoutSeconds);
        root.add("RangerPolicy", rangerPolicy);
        LOG.info("Submitting KDPS storage policies for service='{}' (type {}), account {}", rangerServiceName,
                serviceType, storageUser);
        return postRangerPolicy(root, "storage policies");
    }

    /**
     * Creates or updates an Ambari view instance via PUT (idempotent create-or-update).
     *
     * <p>After a successful SQL Assistant Helm deploy the K8s view calls this to wire
     * the deployed service URL into a new view instance automatically, removing the need
     * for manual post-deploy configuration.
     *
     * @param viewName     Ambari view name, e.g. "SQL-ASSISTANT-VIEW"
     * @param viewVersion  View version string, e.g. "1.0.0.0"
     * @param instanceName Instance identifier (use the Helm release name for 1:1 mapping)
     * @param label        Human-readable label shown in the Ambari top menu
     * @param description  Optional description (may be null)
     * @param properties   View instance parameter map (e.g. sql.assistant.semantic.service.url → value)
     */
    public void createOrUpdateViewInstance(
            String viewName,
            String viewVersion,
            String instanceName,
            String label,
            String description,
            Map<String, String> properties
    ) throws Exception {
        String url = ambariApiBase
                + "/views/" + encode(viewName)
                + "/versions/" + encode(viewVersion)
                + "/instances/" + encode(instanceName);

        JsonObject info = new JsonObject();
        if (label != null && !label.isBlank()) {
            info.addProperty("label", label);
        }
        if (description != null && !description.isBlank()) {
            info.addProperty("description", description);
        }
        if (properties != null && !properties.isEmpty()) {
            JsonObject props = new JsonObject();
            properties.forEach(props::addProperty);
            info.add("properties", props);
        }
        JsonObject body = new JsonObject();
        body.add("ViewInstanceInfo", info);

        LOG.info("Provisioning Ambari view instance: PUT {} label='{}' properties={}",
                url, label, properties == null ? "none" : properties.keySet());

        try (InputStream is = stream.readFrom(
                url,
                "PUT",
                body.toString(),
                withStdHeaders(Map.of("Content-Type", "application/json"))
        )) {
            String resp = new String(is.readAllBytes(), StandardCharsets.UTF_8);
            LOG.info("View instance provisioned ({}): status response length={}", instanceName, resp.length());
        }
    }

    /**
     * Whether Ambari has the view instance ({@code GET /views/{view}/versions/{version}/instances/{instance}}).
     *
     * @throws Exception when Ambari cannot be asked or refuses to say
     */
    public boolean viewInstanceExists(String viewName, String viewVersion, String instanceName) throws Exception {
        String url = ambariApiBase
                + "/views/" + encodePathSegment(viewName)
                + "/versions/" + encodePathSegment(viewVersion)
                + "/instances/" + encodePathSegment(instanceName);
        try (InputStream is = stream.readFrom(url, "GET", (String) null, withStdHeaders(null))) {
            String body = is == null ? "" : new String(is.readAllBytes(), StandardCharsets.UTF_8);
            if (body.isBlank()) {
                throw new IOException("Empty answer from " + url);
            }
            return answer(body, url).has("ViewInstanceInfo");
        } catch (Exception e) {
            // The stream provider may throw on an error status instead of handing back its body.
            if (e.getMessage() != null && (e.getMessage().startsWith("HTTP 404") || e.getMessage().contains(" 404"))) {
                return false;
            }
            throw e;
        }
    }

    /**
     * Deletes an Ambari view instance ({@code DELETE /views/{view}/versions/{version}/instances/{instance}}).
     *
     * @return false when Ambari has no such instance
     * @throws Exception when Ambari refuses the deletion
     */
    public boolean deleteViewInstance(String viewName, String viewVersion, String instanceName) throws Exception {
        String url = ambariApiBase
                + "/views/" + encodePathSegment(viewName)
                + "/versions/" + encodePathSegment(viewVersion)
                + "/instances/" + encodePathSegment(instanceName);
        try {
            send(url, "DELETE", null);
        } catch (IOException e) {
            if (e.getMessage() != null && e.getMessage().startsWith("HTTP 404")) {
                return false;
            }
            throw e;
        } catch (Exception e) {
            // The stream provider may throw on an error status instead of handing back its body.
            if (e.getMessage() != null && e.getMessage().contains("404")) {
                return false;
            }
            throw e;
        }
        LOG.info("Deleted Ambari view instance {}/{}/{}", viewName, viewVersion, instanceName);
        return true;
    }

    private void initializeMainConfigurations(){
        if (this.defaultConfigTypes == null){
            this.defaultConfigTypes = new HashMap<>();
        }
        this.defaultConfigTypes.put("core-site", new AmbariConfigPropertiesTypes(
                "core-site", "xml", "xml"
        ));
        this.defaultConfigTypes.put("hdfs-site", new AmbariConfigPropertiesTypes(
                "hdfs-site", "xml", "xml"
        ));
        this.defaultConfigTypes.put("hive-site", new AmbariConfigPropertiesTypes(
                "hive-site", "xml", "xml"
        ));
        this.defaultConfigTypes.put("hbase-site", new AmbariConfigPropertiesTypes(
                "hive-site", "xml", "xml"
        ));
        this.defaultConfigTypes.put("ranger-admin-site", new AmbariConfigPropertiesTypes(
                "ranger-admin-site", "xml", "xml"
        ));
        this.defaultConfigTypes.put("hadoop-env", new AmbariConfigPropertiesTypes(
                "hadoop-env", "env", "env"
        ));
        this.defaultConfigTypes.put("ranger-env", new AmbariConfigPropertiesTypes(
                "ranger-env", "env", "env"
        ));
    }
    public Map<String, AmbariConfigPropertiesTypes> getDefaultConfigTypes(){
        return defaultConfigTypes;
    }
    public record AmbariConfigPropertiesTypes(String name, String type, String parser) {
    }
}
