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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.service.helm.HelmClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * KEDA autoscaling on OpenShift for an account limited to its own projects: triggers read the project's monitoring
 * through the Thanos tenancy port, and the monitoring token needs nothing outside the project.
 */
@EnableKubernetesMockClient
class KedaThanosScopeTest {

  KubernetesMockServer server;
  KubernetesClient client;

  private static Map<String, Object> trigger(String serverAddress) {
    Map<String, Object> metadata = new LinkedHashMap<>();
    metadata.put("serverAddress", serverAddress);
    metadata.put("authModes", "bearer");
    Map<String, Object> t = new LinkedHashMap<>();
    t.put("type", "prometheus");
    t.put("metadata", metadata);
    return t;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> metadata(Map<String, Object> values, int i) {
    var triggers = (List<Map<String, Object>>) ((Map<String, Object>) ((Map<String, Object>) values.get("server")).get("keda")).get("triggers");
    return (Map<String, Object>) triggers.get(i).get("metadata");
  }

  private static Map<String, Object> values(Map<String, Object>... triggers) {
    Map<String, Object> keda = new LinkedHashMap<>();
    keda.put("triggers", new ArrayList<>(List.of(triggers)));
    keda.put("triggerAuthentication", Map.of("enabled", true, "secretName", "trino-thanos-token"));
    Map<String, Object> server = new LinkedHashMap<>();
    server.put("keda", keda);
    Map<String, Object> v = new LinkedHashMap<>();
    v.put("server", server);
    v.put("serviceMonitor", Map.of("enabled", true));
    return v;
  }

  @Test
  void thanosTriggersMoveToTheTenancyPortOfTheProject() {
    Map<String, Object> v = values(
        trigger("https://thanos-querier.openshift-monitoring.svc:9091"),
        trigger("https://thanos-querier.openshift-monitoring.svc:9091"),
        trigger("http://prometheus.monitoring.svc:9090"));

    assertEquals(2, KedaThanosScope.scopeTriggersToNamespace(v, "team-a"));
    assertEquals("https://thanos-querier.openshift-monitoring.svc:9092", metadata(v, 0).get("serverAddress"));
    assertEquals("team-a", metadata(v, 0).get("namespace"));
    assertEquals("bearer", metadata(v, 0).get("authModes"));
    assertEquals("http://prometheus.monitoring.svc:9090", metadata(v, 2).get("serverAddress"), "other Prometheus left alone");
    assertNull(metadata(v, 2).get("namespace"));
    assertEquals(0, KedaThanosScope.scopeTriggersToNamespace(v, "team-a"), "running it again changes nothing");
  }

  @Test
  void valuesWithoutKedaAreUntouched() {
    assertEquals(0, KedaThanosScope.scopeTriggersToNamespace(new LinkedHashMap<>(), "team-a"));
    assertEquals(0, KedaThanosScope.scopeTriggersToNamespace(null, "team-a"));
    assertFalse(KedaThanosScope.triggerAuthenticationEnabled(Map.of()));
    assertFalse(KedaThanosScope.serviceMonitorsEnabled(Map.of("serviceMonitor", Map.of("enabled", false))));
    assertTrue(KedaThanosScope.triggerAuthenticationEnabled(values()));
    assertTrue(KedaThanosScope.serviceMonitorsEnabled(values()));
  }

  /** The posted SelfSubjectAccessReview with its answer added. */
  private static String answered(String review, boolean allowed) {
    return review.substring(0, review.lastIndexOf('}')) + ",\"status\":{\"allowed\":" + allowed + "}}";
  }

  /** Answers every SelfSubjectAccessReview: allowed unless it asks to create ClusterRoleBindings. */
  private void projectLimitedAccount() {
    server.expect().post().withPath("/apis/authorization.k8s.io/v1/selfsubjectaccessreviews")
        .andReply(201, req -> {
          String body = req.getBody().clone().readUtf8();
          boolean allowed = !body.contains("clusterrolebindings");
          return answered(body, allowed);
        }).always();
  }

  private void namespacedObjectsCanBeCreated() {
    for (String p : List.of("/api/v1/namespaces/team-a/serviceaccounts", "/apis/rbac.authorization.k8s.io/v1/namespaces/team-a/roles",
        "/apis/rbac.authorization.k8s.io/v1/namespaces/team-a/rolebindings", "/api/v1/namespaces/team-a/secrets",
        "/apis/rbac.authorization.k8s.io/v1/clusterrolebindings")) {
      server.expect().post().withPath(p).andReply(201, req -> req.getBody().clone().readUtf8()).always();
    }
  }

  private final Map<String, String> bodies = new LinkedHashMap<>();

  private List<String> requests() throws InterruptedException {
    List<String> out = new ArrayList<>();
    RecordedRequest r;
    while ((r = server.takeRequest(100, TimeUnit.MILLISECONDS)) != null) {
      out.add(r.getMethod() + " " + r.getPath());
      bodies.put(r.getMethod() + " " + r.getPath(), r.getBody().readUtf8());
    }
    return out;
  }

  private KubernetesService service() {
    ViewContext ctx = mock(ViewContext.class, RETURNS_DEEP_STUBS);
    when(ctx.getInstanceName()).thenReturn("keda-scope-test");
    when(ctx.getProperties()).thenReturn(Map.of("k8s.view.working.dir", System.getProperty("java.io.tmpdir") + "/k8s-ut"));
    return new KubernetesService(ctx, client, mock(HelmClient.class), true);
  }

  @Test
  void projectScopedTokenNeedsNothingOutsideTheProject() throws Exception {
    projectLimitedAccount();
    namespacedObjectsCanBeCreated();
    KubernetesService svc = service();

    assertFalse(svc.canBindClusterRoles());
    assertNull(svc.ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", true, "trino"));

    List<String> calls = requests();
    assertTrue(calls.contains("POST /api/v1/namespaces/team-a/serviceaccounts"), calls::toString);
    assertTrue(calls.contains("POST /apis/rbac.authorization.k8s.io/v1/namespaces/team-a/roles"), calls::toString);
    assertTrue(calls.contains("POST /apis/rbac.authorization.k8s.io/v1/namespaces/team-a/rolebindings"), calls::toString);
    assertTrue(calls.contains("POST /api/v1/namespaces/team-a/secrets"), calls::toString);
    assertTrue(calls.stream().noneMatch(c -> c.contains("clusterrolebindings") && !c.contains("selfsubjectaccessreviews")), calls::toString);
    assertTrue(calls.stream().noneMatch(c -> c.contains("/clusterroles/")), "no cluster-wide read either: " + calls);
    String role = bodies.get("POST /apis/rbac.authorization.k8s.io/v1/namespaces/team-a/roles");
    assertTrue(role.contains("metrics.k8s.io"), "the tenancy port also checks pod metrics read: " + role);
  }

  @Test
  void aTenancyRoleFromAnEarlierDeployGainsThePodMetricsRule() throws Exception {
    projectLimitedAccount();
    namespacedObjectsCanBeCreated();
    String rolePath = "/apis/rbac.authorization.k8s.io/v1/namespaces/team-a/roles/trino-thanos-token-thanos-tenancy";
    server.expect().get().withPath(rolePath).andReturn(200,
        "{\"kind\":\"Role\",\"apiVersion\":\"rbac.authorization.k8s.io/v1\",\"metadata\":{\"name\":\"trino-thanos-token-thanos-tenancy\",\"namespace\":\"team-a\",\"resourceVersion\":\"1\"},"
            + "\"rules\":[{\"apiGroups\":[\"\"],\"resources\":[\"pods\"],\"verbs\":[\"get\",\"list\"]}]}").always();
    String updated = "{\"kind\":\"Role\",\"apiVersion\":\"rbac.authorization.k8s.io/v1\",\"metadata\":{\"name\":\"trino-thanos-token-thanos-tenancy\",\"namespace\":\"team-a\",\"resourceVersion\":\"2\"}}";
    server.expect().patch().withPath(rolePath).andReturn(200, updated).always();
    server.expect().put().withPath(rolePath).andReturn(200, updated).always();

    assertNull(service().ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", true, "trino"));

    List<String> calls = requests();
    String update = bodies.entrySet().stream()
        .filter(e -> (e.getKey().startsWith("PATCH ") || e.getKey().startsWith("PUT ")) && e.getKey().contains("/roles/"))
        .map(Map.Entry::getValue).findFirst().orElse(null);
    assertNotNull(update, "the existing Role is updated: " + calls);
    assertTrue(update.contains("metrics.k8s.io"), update);
  }

  @Test
  void clusterScopedTokenStillRequiresTheClusterBinding() {
    projectLimitedAccount();
    KubernetesService svc = service();
    server.expect().get().withPath("/apis/rbac.authorization.k8s.io/v1/clusterroles/cluster-monitoring-view")
        .andReturn(200, "{\"kind\":\"ClusterRole\",\"apiVersion\":\"rbac.authorization.k8s.io/v1\",\"metadata\":{\"name\":\"cluster-monitoring-view\"}}").always();

    String problem = svc.ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", false, "trino");
    assertNotNull(problem);
    assertTrue(problem.contains("oc create clusterrolebinding"), problem);
  }

  @Test
  void projectScopedInstructionsNeverAskForAClusterBinding() {
    // Nothing allowed at all: the instructions must still only list namespaced objects.
    server.expect().post().withPath("/apis/authorization.k8s.io/v1/selfsubjectaccessreviews")
        .andReply(201, req -> answered(req.getBody().clone().readUtf8(), false)).always();
    String problem = service().ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", true, "trino");
    assertNotNull(problem);
    assertFalse(problem.contains("clusterrolebinding"), problem);
    assertTrue(problem.contains("create role"), problem);
  }

  @Test
  void anAlreadyDeployedReleaseGetsItsTenancyRoleUpdated() throws Exception {
    projectLimitedAccount();
    String rolePath = "/apis/rbac.authorization.k8s.io/v1/namespaces/team-a/roles/trino-thanos-token-thanos-tenancy";
    server.expect().get().withPath("/api/v1/namespaces/team-a/secrets/trino-thanos-token").andReturn(200,
        "{\"kind\":\"Secret\",\"apiVersion\":\"v1\",\"type\":\"kubernetes.io/service-account-token\","
            + "\"metadata\":{\"name\":\"trino-thanos-token\",\"namespace\":\"team-a\"},\"data\":{\"token\":\"dG9r\"}}").always();
    server.expect().get().withPath(rolePath).andReturn(200,
        "{\"kind\":\"Role\",\"apiVersion\":\"rbac.authorization.k8s.io/v1\",\"metadata\":{\"name\":\"trino-thanos-token-thanos-tenancy\",\"namespace\":\"team-a\",\"resourceVersion\":\"1\"},"
            + "\"rules\":[{\"apiGroups\":[\"\"],\"resources\":[\"pods\"],\"verbs\":[\"get\",\"list\"]}]}").always();
    String updated = "{\"kind\":\"Role\",\"apiVersion\":\"rbac.authorization.k8s.io/v1\",\"metadata\":{\"name\":\"trino-thanos-token-thanos-tenancy\",\"namespace\":\"team-a\",\"resourceVersion\":\"2\"}}";
    server.expect().patch().withPath(rolePath).andReturn(200, updated).always();
    server.expect().put().withPath(rolePath).andReturn(200, updated).always();

    assertNull(service().ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", true, "trino"));

    List<String> calls = requests();
    String update = bodies.entrySet().stream()
        .filter(e -> (e.getKey().startsWith("PATCH ") || e.getKey().startsWith("PUT ")) && e.getKey().contains("/roles/"))
        .map(Map.Entry::getValue).findFirst().orElse(null);
    assertNotNull(update, "the Role of an existing release is brought up to date: " + calls);
    assertTrue(update.contains("metrics.k8s.io"), update);
  }

  /** The metadata of the object a request created, by its "POST <path>". */
  private JsonNode created(String request) throws Exception {
    String body = bodies.get(request);
    assertNotNull(body, "no " + request + " in " + bodies.keySet());
    return new ObjectMapper().readTree(body).path("metadata");
  }

  private static void assertOfRelease(JsonNode metadata, String what) {
    assertEquals("ambari-k8s-view", metadata.path("labels").path("app.kubernetes.io/managed-by").asText(), what);
    assertEquals("trino", metadata.path("labels").path("ambari.clemlab.com/release").asText(), what);
    assertEquals("team-a", metadata.path("annotations").path("ambari.clemlab.com/release-namespace").asText(), what);
  }

  @Test
  void whatTheTokenNeedsIsLabelledAsTheReleasesSoItsUninstallRemovesIt() throws Exception {
    projectLimitedAccount();
    namespacedObjectsCanBeCreated();

    assertNull(service().ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", true, "trino"));

    requests();
    for (String path : List.of("/api/v1/namespaces/team-a/serviceaccounts",
        "/apis/rbac.authorization.k8s.io/v1/namespaces/team-a/roles",
        "/apis/rbac.authorization.k8s.io/v1/namespaces/team-a/rolebindings", "/api/v1/namespaces/team-a/secrets")) {
      assertOfRelease(created("POST " + path), path);
    }
    assertEquals("trino-thanos-token", created("POST /api/v1/namespaces/team-a/secrets")
        .path("annotations").path("kubernetes.io/service-account.name").asText(), "the token still names its account");
  }

  @Test
  void theClusterBindingKdpsCreatesNamesTheReleaseAndItsNamespace() throws Exception {
    server.expect().post().withPath("/apis/authorization.k8s.io/v1/selfsubjectaccessreviews")
        .andReply(201, req -> answered(req.getBody().clone().readUtf8(), true)).always();
    namespacedObjectsCanBeCreated();
    server.expect().get().withPath("/apis/rbac.authorization.k8s.io/v1/clusterroles/cluster-monitoring-view")
        .andReturn(200, "{\"kind\":\"ClusterRole\",\"apiVersion\":\"rbac.authorization.k8s.io/v1\",\"metadata\":{\"name\":\"cluster-monitoring-view\"}}").always();

    assertNull(service().ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", false, "trino"));

    requests();
    JsonNode binding = created("POST /apis/rbac.authorization.k8s.io/v1/clusterrolebindings");
    assertEquals("kdps-monview-team-a-trino-thanos-token", binding.path("name").asText());
    assertOfRelease(binding, "a cluster-scoped binding names the release's namespace in its annotation");
  }

  @Test
  void aServiceAccountAnAdministratorMadeIsUsedAsItIs() throws Exception {
    projectLimitedAccount();
    namespacedObjectsCanBeCreated();
    server.expect().get().withPath("/api/v1/namespaces/team-a/serviceaccounts/trino-thanos-token").andReturn(200,
        "{\"kind\":\"ServiceAccount\",\"apiVersion\":\"v1\",\"metadata\":{\"name\":\"trino-thanos-token\",\"namespace\":\"team-a\"}}").always();

    assertNull(service().ensureKedaThanosTokenSecret("team-a", "trino-thanos-token", "trino-thanos-token", true, "trino"));

    List<String> calls = requests();
    assertFalse(calls.contains("POST /api/v1/namespaces/team-a/serviceaccounts"), calls::toString);
    assertTrue(calls.stream().noneMatch(c -> c.startsWith("PATCH /api/v1/namespaces/team-a/serviceaccounts")
        || c.startsWith("PUT /api/v1/namespaces/team-a/serviceaccounts")), "never labelled as the release's: " + calls);
  }

  @Test
  @SuppressWarnings("unchecked")
  void theQueriedAddressIsTheFirstTriggersOne() {
    assertEquals("http://p.mon.svc:9090",
        KedaThanosScope.firstTriggerAddress(values(trigger("http://p.mon.svc:9090"), trigger("http://other:9090"))));
    assertNull(KedaThanosScope.firstTriggerAddress(values()));
    assertNull(KedaThanosScope.firstTriggerAddress(Map.of()));
    assertNull(KedaThanosScope.firstTriggerAddress(null));
  }

  @Test
  @SuppressWarnings("unchecked")
  void autoscalingIsRefusedWithoutMetrics() {
    Map<String, Object> v = values(trigger("http://p.mon.svc:9090"));
    ((Map<String, Object>) ((Map<String, Object>) v.get("server")).get("keda")).put("enabled", true);
    assertNull(KedaThanosScope.autoscalingWithoutMetrics(v), "metrics on");
    v.put("serviceMonitor", new LinkedHashMap<>(Map.of("enabled", false)));
    assertTrue(KedaThanosScope.autoscalingWithoutMetrics(v).contains("metrics collection"));
    ((Map<String, Object>) ((Map<String, Object>) v.get("server")).get("keda")).put("enabled", false);
    assertNull(KedaThanosScope.autoscalingWithoutMetrics(v), "fixed-size Trino without metrics is fine");
    v.remove("serviceMonitor");
    ((Map<String, Object>) ((Map<String, Object>) v.get("server")).get("keda")).put("enabled", true);
    assertNull(KedaThanosScope.autoscalingWithoutMetrics(v), "a chart without ServiceMonitor settings is not judged");
  }

  @Test
  void roleSettingsOverrideTheTopLevelServiceMonitorSwitch() {
    assertTrue(KedaThanosScope.serviceMonitorsEnabled(Map.of("serviceMonitor",
        Map.of("enabled", false, "coordinator", Map.of("enabled", true)))), "the chart renders the coordinator's");
    assertFalse(KedaThanosScope.serviceMonitorsEnabled(Map.of("serviceMonitor",
        Map.of("enabled", false, "coordinator", Map.of("enabled", false), "worker", Map.of("enabled", false)))));
    assertTrue(KedaThanosScope.serviceMonitorsEnabled(Map.of("serviceMonitor", Map.of("enabled", true, "worker", Map.of()))));
    assertFalse(KedaThanosScope.serviceMonitorsEnabled(Map.of("serviceMonitor",
        Map.of("enabled", true, "coordinator", Map.of("enabled", false), "worker", Map.of("enabled", false)))));
  }

  @Test
  void autoscalingNeedsTheCoordinatorMetricsInParticular() {
    Map<String, Object> keda = new LinkedHashMap<>(Map.of("enabled", true));
    Map<String, Object> v = new LinkedHashMap<>(Map.of("server", Map.of("keda", keda),
        "serviceMonitor", Map.of("enabled", true, "coordinator", Map.of("enabled", false), "worker", Map.of("enabled", true))));
    assertNotNull(KedaThanosScope.autoscalingWithoutMetrics(v), "worker metrics alone cannot drive the autoscaler");
  }

  @Test
  void aCoordinatorSettingAloneIsJudgedToo() {
    Map<String, Object> v = new LinkedHashMap<>(Map.of("server", Map.of("keda", Map.of("enabled", true)),
        "serviceMonitor", Map.of("coordinator", Map.of("enabled", false))));
    assertNotNull(KedaThanosScope.autoscalingWithoutMetrics(v));
  }

  @Test
  void autoscalingWithTheReleasesOwnPrometheusNeedsNoServiceMonitor() {
    // 'A Prometheus of this release': the chart's Prometheus scrapes the coordinator by itself.
    Map<String, Object> v = new java.util.LinkedHashMap<>();
    v.put("server", new java.util.LinkedHashMap<>(Map.of("keda", new java.util.LinkedHashMap<>(Map.of("enabled", true)))));
    v.put("serviceMonitor", new java.util.LinkedHashMap<>(Map.of(
        "coordinator", new java.util.LinkedHashMap<>(Map.of("enabled", false)),
        "worker", new java.util.LinkedHashMap<>(Map.of("enabled", false)))));
    assertNotNull(KedaThanosScope.autoscalingWithoutMetrics(v), "no ServiceMonitor and no Prometheus of its own");

    v.put("prometheus", new java.util.LinkedHashMap<>(Map.of("enabled", true)));
    assertNull(KedaThanosScope.autoscalingWithoutMetrics(v));
    assertTrue(KedaThanosScope.ownPrometheus(v));

    v.put("prometheus", new java.util.LinkedHashMap<>(Map.of("enabled", false)));
    assertNotNull(KedaThanosScope.autoscalingWithoutMetrics(v));
    assertFalse(KedaThanosScope.ownPrometheus(null));
  }
}
