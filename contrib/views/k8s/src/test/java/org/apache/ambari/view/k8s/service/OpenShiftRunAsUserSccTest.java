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

import org.apache.ambari.view.k8s.model.stack.StackServiceDef;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * On OpenShift the UID the operator gives in the wizard runs every pod of an OpenMetadata release, the bundled Airflow
 * and OpenSearch included, so the release needs no anyuid grant: a KDPS account that may not grant SCCs can install it.
 */
class OpenShiftRunAsUserSccTest {

    private static final StackServiceDef OPENMETADATA =
            new StackDefinitionService().getServiceDefinition("OPENMETADATA");

    @Test
    void withoutAUidTheBundledChartsStillNeedAnyuid() {
        List<Map<String, Object>> needed = CommandService.sccGrantsNeeded(OPENMETADATA.openshiftScc, Map.of(), Map.of());

        assertEquals(1, needed.size());
        assertEquals("anyuid", needed.get(0).get("scc"));
        assertEquals(needed, CommandService.sccGrantsNeeded(OPENMETADATA.openshiftScc, null, null));
        Map<String, Object> blank = new LinkedHashMap<>();
        blank.put("runAsUser", "");
        assertEquals(needed, CommandService.sccGrantsNeeded(OPENMETADATA.openshiftScc, blank, null));
    }

    @Test
    void aUidGivenInTheWizardNeedsNoGrant() {
        assertTrue(CommandService.sccGrantsNeeded(OPENMETADATA.openshiftScc, Map.of("runAsUser", 1001060000), Map.of())
                .isEmpty());
        assertTrue(CommandService.sccGrantsNeeded(OPENMETADATA.openshiftScc, Map.of("runAsUser", "1001060000"), null)
                .isEmpty());
    }

    @Test
    void aRedeployWithoutTheWizardFindsTheUidInTheReleaseValues() {
        assertTrue(CommandService.sccGrantsNeeded(OPENMETADATA.openshiftScc, null, Map.of("runAsUser", 1001060000))
                .isEmpty());
    }

    @Test
    @SuppressWarnings("unchecked")
    void theUidReachesEveryBundledPod() {
        Map<String, Object> binding = OPENMETADATA.bindings.stream()
                .filter(b -> "openshift-run-as-user".equals(b.get("name"))).findFirst().orElseThrow();
        List<String> paths = ((List<Map<String, Object>>) binding.get("targets")).stream()
                .map(t -> String.valueOf(t.get("path"))).toList();

        assertTrue(paths.containsAll(List.of(
                "runAsUser",
                "dependencies.airflow.uid",
                "dependencies.airflow.securityContexts.pod.runAsUser",
                "dependencies.airflow.securityContexts.pod.fsGroup",
                "dependencies.airflow.statsd.securityContexts.pod.runAsUser",
                "dependencies.airflow.statsd.securityContexts.pod.fsGroup",
                "opensearch.podSecurityContext.runAsUser",
                "opensearch.podSecurityContext.fsGroup",
                "opensearch.securityContext.runAsUser",
                "opensearch.persistence.enableInitChown")), paths.toString());
        // Nothing is set when the field is left blank: the charts keep their own UIDs, and the anyuid grant.
        for (Map<String, Object> target : (List<Map<String, Object>>) binding.get("targets")) {
            assertEquals("runAsUserOverride", target.get("skipIfVarEmpty"), String.valueOf(target.get("path")));
        }
    }

    @Test
    void theFirstUidOfAProjectRangeIsRead() {
        assertEquals(1001050000L, KubernetesService.firstUidOfRange("1001050000/10000"));
        assertEquals(1000980000L, KubernetesService.firstUidOfRange(" 1000980000 / 10000 "));
        assertEquals(1000L, KubernetesService.firstUidOfRange("1000-1999"));
    }

    @Test
    void anythingThatIsNotARangeGivesNoUid() {
        // No UID is then set, and the release keeps its charts' UIDs with the SCC grants they need.
        for (String notARange : new String[]{null, "", "1001050000", "abc/10000", "0/10000", "-5/10", "1/2/3"}) {
            assertNull(KubernetesService.firstUidOfRange(notARange), String.valueOf(notARange));
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void theServerSetsTheSamePathsAsTheWizardShows() {
        Map<String, Object> binding = OPENMETADATA.bindings.stream()
                .filter(b -> "openshift-run-as-user".equals(b.get("name"))).findFirst().orElseThrow();
        List<Map<String, Object>> targets = (List<Map<String, Object>>) binding.get("targets");
        List<String> uidPaths = targets.stream().filter(t -> t.get("from") != null)
                .map(t -> String.valueOf(t.get("path"))).filter(p -> !"runAsUser".equals(p)).toList();
        List<String> falsePaths = targets.stream().filter(t -> Boolean.FALSE.equals(t.get("value")))
                .map(t -> String.valueOf(t.get("path"))).toList();

        assertEquals("runAsUser", OPENMETADATA.openshiftRunAsUser.get("field"));
        assertEquals(uidPaths, OPENMETADATA.openshiftRunAsUser.get("valuePaths"));
        assertEquals(falsePaths, OPENMETADATA.openshiftRunAsUser.get("falsePaths"));
        // The grant is lifted by the same field.
        assertEquals("runAsUser", OPENMETADATA.openshiftScc.get(0).get("unlessFormField"));
    }

    // ---- Without a UID (a release installed before): only the grants of what the deploy installs ----

    @SuppressWarnings("unchecked")
    private static List<String> accountsNeeded(Map<String, Object> form, Map<String, Object> values) {
        List<Map<String, Object>> needed = CommandService.sccGrantsNeeded(OPENMETADATA.openshiftScc, form, values);
        return needed.isEmpty() ? List.of() : (List<String>) needed.get(0).get("serviceAccounts");
    }

    @Test
    void withTheBundledAirflowAndOpenSearchEveryAccountIsAsked() {
        List<String> accounts = accountsNeeded(Map.of(), Map.of("dependencies", Map.of("enabled", true)));

        assertEquals(OPENMETADATA.openshiftScc.get(0).get("serviceAccounts"), accounts);
        assertTrue(accounts.contains("default") && accounts.contains("{{releaseName}}-airflow-scheduler"));
    }

    @Test
    void withoutTheBundledAirflowOnlyOpenSearchsAccountIsAsked() {
        assertEquals(List.of("default"), accountsNeeded(Map.of(), Map.of()));
        assertEquals(List.of("default"), accountsNeeded(Map.of(), Map.of("dependencies", Map.of("enabled", false))));
    }

    @Test
    void withAnExternalOpenSearchOnlyAirflowsAccountsAreAsked() {
        List<String> accounts = accountsNeeded(Map.of("externalOpensearch", Map.of("host", "search.example.com")),
                Map.of("dependencies", Map.of("enabled", true)));

        assertFalse(accounts.contains("default"));
        assertEquals(10, accounts.size());
        assertTrue(accounts.stream().allMatch(a -> a.contains("-airflow-")));
    }

    @Test
    void withNeitherNoGrantIsAsked() {
        assertTrue(accountsNeeded(Map.of("externalOpensearch", Map.of("host", "search.example.com")), Map.of())
                .isEmpty());
    }
}
