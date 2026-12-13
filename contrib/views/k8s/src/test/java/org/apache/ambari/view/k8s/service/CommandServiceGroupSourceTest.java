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
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.ambari.view.k8s.model.CommandState;
import org.apache.ambari.view.k8s.requests.HelmDeployRequest;
import org.apache.ambari.view.k8s.store.CommandEntity;
import org.apache.ambari.view.k8s.store.CommandStatusEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.apache.ambari.view.k8s.service.DeployPlanningFixture.NS;
import static org.apache.ambari.view.k8s.service.DeployPlanningFixture.step;
import static org.junit.jupiter.api.Assertions.*;

/**
 * A Trino release's source of groups across every kind of deploy (review 16, R11-1 and R11-3, and the owner's decision
 * that internal HTTPS is needed when groups come from a directory): the "No source of groups" flag survives a redeploy
 * without the form while the release still has no source, is set and said by the redeploy that takes the directory
 * away, and a Ranger plugin configuration that cannot be written leaves neither a recorded release that never ran nor a
 * configuration written in part without the notice. Review 20, R13-1: Ranger's user store, which the previous build
 * set as Trino's source of groups, is taken out by whichever deploy touches the release first, and its pods restart.
 */
@EnableKubernetesMockClient(crud = true)
class CommandServiceGroupSourceTest {

    private static final String SECURITY_CONFIG_MAP = "trino-ranger-trino-security";

    @TempDir
    Path workDir;

    KubernetesMockServer server;
    KubernetesClient client;

    private DeployPlanningFixture fixture;
    private KubernetesService k8s;

    @BeforeEach
    void setUp() throws Exception {
        fixture = new DeployPlanningFixture(workDir, ctx -> {
            k8s = Mockito.spy(new KubernetesService(ctx, client, true));
            return k8s;
        });
        fixture.ranger();
        fixture.kerberos(true);
    }

    @AfterEach
    void tearDown() throws Exception {
        fixture.close();
    }

    private boolean flagged() {
        return new ReleaseMetadataService(fixture.view.context).provisioningOf(NS, "trino").noGroupSource();
    }

    private boolean recorded() {
        return new ReleaseMetadataService(fixture.view.context).find(NS, "trino") != null;
    }

    /** What Resync, Refresh security profile or an autoscaling change sends: the release's values, no form. */
    private HelmDeployRequest redeployWithoutTheForm(Map<String, Object> deployedValues) throws Exception {
        HelmDeployRequest request = fixture.trino(false);
        request.getValues().putAll(deployedValues);
        request.setFormValues(new LinkedHashMap<>());
        return request;
    }

    private static Map<String, Object> ranger() {
        return new LinkedHashMap<>(Map.of("accessControl", new LinkedHashMap<>(Map.of("type", "ranger"))));
    }

    /** KDPS's mount of the directory for groups, as a deploy with a directory left it in the values. */
    private static Map<String, Object> mountingTheDirectory(Map<String, Object> values) {
        values.put("coordinator", new LinkedHashMap<>(Map.of("secretMounts", List.of(new LinkedHashMap<>(Map.of(
                "name", "kdps-group-provider", "secretName", "trino-kdps-group-provider",
                "path", "/etc/trino/group-provider.properties", "subPath", "group-provider.properties"))))));
        return values;
    }

    /** Runs what the install step does before Helm for the group provider, on the step's own parameters. */
    private void installStep(String rootId, Map<String, Object> values) {
        Map<String, Object> params = fixture.params(step(fixture.steps(rootId), "HELM_DEPLOY"));
        Map<String, String> overrides = new LinkedHashMap<>();
        DeployPlanningFixture.overrides(params).forEach((k, v) -> overrides.put(k, String.valueOf(v)));
        fixture.service.applyGroupDirectory(params, NS, "trino", new LinkedHashMap<>(values), overrides, rootId, true);
    }

    /** The operation log is written asynchronously; waits for a line to show up. */
    private String awaitLog(String operationId, String expected) throws InterruptedException {
        String content = "";
        for (int i = 0; i < 200; i++) {
            content = CommandLogService.get(fixture.view.context).read(operationId, 0, 1_000_000).content;
            if (content.contains(expected)) return content;
            Thread.sleep(25);
        }
        fail("'" + expected + "' never reached the log of " + operationId + ": " + content);
        return content;
    }

    private void oidcProfile(String name, boolean withDirectory) {
        oidcProfile(name, withDirectory, "(uid={0})");
    }

    private void oidcProfile(String name, boolean withDirectory, String userSearchFilter) {
        org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO cfg =
                new org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO();
        cfg.mode = "oidc";
        cfg.oidc = new org.apache.ambari.view.k8s.dto.security.OidcConfig();
        cfg.oidc.issuerUrl = "https://sso.example.com/realms/odp";
        cfg.oidc.clientId = "trino";
        if (withDirectory) {
            cfg.groupDirectory = new org.apache.ambari.view.k8s.dto.security.GroupDirectoryConfig();
            cfg.groupDirectory.url = "ldaps://ipa.example.com:636";
            cfg.groupDirectory.bindDn = "uid=trino-groups,cn=users,cn=accounts,dc=example,dc=com";
            cfg.groupDirectory.bindPassword = "Ldap-Bind-Pass-9";
            cfg.groupDirectory.userBaseDn = "cn=users,cn=accounts,dc=example,dc=com";
            cfg.groupDirectory.userSearchFilter = userSearchFilter;
        }
        new SecurityProfileService(fixture.view.context).writeProfile(name, cfg, false);
    }

    // ------------------------------------------------------------------ R11-1: redeploys without the form

    @Test
    void aRedeployWithoutTheFormKeepsTheFlagOfAReleaseThatStillHasNoSourceAndSaysItAgain() throws Exception {
        String first = fixture.plan(fixture.trino(true));
        assertTrue(flagged(), "the wizard deploy with Ranger and no directory flags it");
        installStep(first, ranger());
        assertTrue(flagged());

        String resync = fixture.plan(redeployWithoutTheForm(ranger()));
        assertTrue(flagged(), "after the plan of the Resync");
        String log = awaitLog(resync, CommandService.NO_GROUP_SOURCE);
        assertTrue(log.contains("the release has no security profile"), log);

        installStep(resync, ranger());
        assertTrue(flagged(), "after its install step");
    }

    @Test
    void aRedeployWithoutTheFormThatTakesTheDirectoryAwaySaysSoAndFlagsTheRelease() throws Exception {
        // The release read its groups from the directory of its profile; the part was emptied, then "Refresh security
        // profile" (a redeploy without the form) runs.
        oidcProfile("ipa", false);
        Map<String, Object> deployed = mountingTheDirectory(DeployPlanningFixture.withInternalHttps(ranger()));
        HelmDeployRequest refresh = redeployWithoutTheForm(deployed);
        refresh.setSecurityProfile("ipa");
        assertFalse(flagged());

        String id = fixture.plan(refresh);

        assertTrue(flagged(), "flagged at the plan");
        String log = awaitLog(id, CommandService.NO_GROUP_SOURCE);
        assertTrue(log.contains("This redeploy takes the directory for groups away from Trino"), log);
        assertTrue(log.contains("fill the directory for groups of its security profile 'ipa'"), log);

        installStep(id, deployed);
        assertTrue(flagged(), "and at the install step");
        log = awaitLog(id, "Trino no longer reads people's groups from a directory");
    }

    // ------------------------------------------------------------------ review 20, R13-1: Ranger's user store

    private static final String USE = "ranger.plugin.trino.use.rangerGroups";
    private static final String USE_ONLY = "ranger.plugin.trino.use.only.rangerGroups";

    /**
     * A Trino release as the previous build (AMBARI-1271) left it: recorded, its plugin security XML giving Ranger's
     * user store as the only source of groups, no flag, no restart pending.
     */
    private void releaseFromThePreviousBuild() throws Exception {
        fixture.plan(fixture.trino(true));
        io.fabric8.kubernetes.api.model.ConfigMap cm = client.configMaps().inNamespace(NS)
                .withName(SECURITY_CONFIG_MAP).get();
        String xml = cm.getData().get("ranger-trino-security.xml");
        assertFalse(xml.contains(USE), "this build never writes them: " + xml);
        Map<String, String> data = new LinkedHashMap<>(cm.getData());
        // As HadoopSiteXml writes a property, which is how the previous build wrote these two.
        data.put("ranger-trino-security.xml", xml.replace("</configuration>", "  <property>\n    <name>" + USE
                + "</name>\n    <value>true</value>\n  </property>\n  <property>\n    <name>" + USE_ONLY
                + "</name>\n    <value>true</value>\n  </property>\n</configuration>"));
        cm.setData(data);
        client.configMaps().inNamespace(NS).resource(cm).update();
        ReleaseMetadataService releases = new ReleaseMetadataService(fixture.view.context);
        releases.recordProvisioning(NS, "trino", l -> l.setNoGroupSource(false));
        releases.clearRestartRequired(NS, "trino", "fingerprint");
        assertTrue(rangerStore(), "Ranger's store is on");
        assertFalse(restartMarked());
    }

    /** Whether the release's plugin security XML gives Ranger's user store (either property). */
    private boolean rangerStore() {
        String xml = client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get().getData()
                .get("ranger-trino-security.xml");
        return xml.contains(USE) || xml.contains(USE_ONLY);
    }

    private boolean restartMarked() {
        return ReleaseMetadataService.restartMarked(new ReleaseMetadataService(fixture.view.context).find(NS, "trino"));
    }

    private HelmDeployRequest resyncWithProfile(Map<String, Object> deployed) throws Exception {
        HelmDeployRequest request = redeployWithoutTheForm(deployed);
        request.setSecurityProfile("ipa");
        return request;
    }

    /** {@link #installStep} returning the values the install leaves (the mount added or taken out). */
    private Map<String, Object> installed(String rootId, Map<String, Object> values) {
        Map<String, Object> params = fixture.params(step(fixture.steps(rootId), "HELM_DEPLOY"));
        Map<String, String> overrides = new LinkedHashMap<>();
        DeployPlanningFixture.overrides(params).forEach((k, v) -> overrides.put(k, String.valueOf(v)));
        Map<String, Object> after = new LinkedHashMap<>(values);
        fixture.service.applyGroupDirectory(params, NS, "trino", after, overrides, rootId, true);
        return after;
    }

    @Test
    void aReleaseFromThePreviousBuildGainsThenLosesADirectoryByTwoResyncs() throws Exception {
        // The review's scenario: the directory announced at the first Resync is the one Ranger's rules see, and the
        // tag after the second one is true.
        releaseFromThePreviousBuild();
        oidcProfile("ipa", true);
        Map<String, Object> deployed = DeployPlanningFixture.withInternalHttps(ranger());

        String first = fixture.plan(resyncWithProfile(deployed));

        assertFalse(rangerStore(), "taken out by the Resync's plan");
        assertTrue(restartMarked(), "the pods restart once the deploy is applied");
        assertFalse(flagged());
        String log = awaitLog(first, CommandService.RANGER_STORE_GROUPS_DROPPED);
        assertTrue(log.contains("its pods restart once the deploy is applied"), log);
        Map<String, Object> afterFirst = installed(first, deployed);
        assertTrue(GroupDirectoryProvider.mountsOwnProvider(null, afterFirst));
        assertFalse(flagged());
        awaitLog(first, "Trino reads people's groups from the security profile's directory for groups");

        oidcProfile("ipa", false);
        new ReleaseMetadataService(fixture.view.context).clearRestartRequired(NS, "trino", "fingerprint");
        String second = fixture.plan(resyncWithProfile(afterFirst));

        assertTrue(flagged(), "no directory, no static groups, and no store: no source of groups");
        assertFalse(rangerStore());
        assertFalse(restartMarked(), "nothing more to take out: no restart for it");
        log = awaitLog(second, CommandService.NO_GROUP_SOURCE);
        assertTrue(log.contains("This redeploy takes the directory for groups away from Trino"), log);
        assertFalse(log.contains(CommandService.RANGER_STORE_GROUPS_DROPPED), log);
        installed(second, afterFirst);
        assertTrue(flagged());
    }

    @Test
    void aReleaseFromThePreviousBuildResyncedWithoutADirectoryThenWithOne() throws Exception {
        // The reverse: the first Resync leaves it with no source (the store taken out, said and tagged), the second,
        // once the profile has a directory, gives it the directory.
        releaseFromThePreviousBuild();
        oidcProfile("ipa", false);

        String first = fixture.plan(resyncWithProfile(ranger()));

        assertFalse(rangerStore());
        assertTrue(restartMarked());
        assertTrue(flagged(), "the store was its only source");
        String log = awaitLog(first, CommandService.NO_GROUP_SOURCE);
        assertTrue(log.contains(CommandService.RANGER_STORE_GROUPS_DROPPED), log);
        installed(first, ranger());
        assertTrue(flagged());

        oidcProfile("ipa", true);
        Map<String, Object> deployed = DeployPlanningFixture.withInternalHttps(ranger());
        String second = fixture.plan(resyncWithProfile(deployed));
        assertFalse(flagged());
        Map<String, Object> afterSecond = installed(second, deployed);
        assertTrue(GroupDirectoryProvider.mountsOwnProvider(null, afterSecond));
        assertFalse(flagged());
        assertFalse(rangerStore());
    }

    @Test
    void aReleaseFromThePreviousBuildFirstTouchedByUpgradeConfigIsRestartedToo() throws Exception {
        releaseFromThePreviousBuild();

        String id = fixture.plan(fixture.trino(true));

        assertFalse(rangerStore(), "rewritten without them");
        assertTrue(restartMarked(), "the running pods still had the store");
        assertTrue(flagged());
        awaitLog(id, CommandService.RANGER_STORE_GROUPS_DROPPED);

        new ReleaseMetadataService(fixture.view.context).clearRestartRequired(NS, "trino", "fingerprint");
        fixture.plan(fixture.trino(true));
        assertFalse(restartMarked(), "a deploy replacing a configuration without the store restarts nothing for it");
    }

    @Test
    void aResyncThatCannotTakeTheStoreOutIsRefusedAndLeavesTheFlagAsItWas() throws Exception {
        releaseFromThePreviousBuild();
        Mockito.doThrow(new RuntimeException("the API refused the read")).when(k8s)
                .readConfigMap(NS, SECURITY_CONFIG_MAP);

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> fixture.plan(redeployWithoutTheForm(ranger())));

        assertTrue(refused.getMessage().contains(SECURITY_CONFIG_MAP), refused.getMessage());
        assertFalse(flagged(), "Ranger's store still gives it groups");
        Mockito.doCallRealMethod().when(k8s).readConfigMap(NS, SECURITY_CONFIG_MAP);
        assertTrue(rangerStore());
        assertFalse(restartMarked());
    }

    @Test
    void aResyncOfAReleaseWithoutRangerLeavesItsPluginConfigurationAlone() throws Exception {
        releaseFromThePreviousBuild();

        fixture.plan(redeployWithoutTheForm(new LinkedHashMap<>(Map.of("accessControl",
                new LinkedHashMap<>(Map.of("type", "properties"))))));

        assertTrue(rangerStore());
        assertFalse(restartMarked());
        assertFalse(flagged());
    }

    @Test
    void aReleaseFromThePreviousBuildFirstTouchedByReapplyIsFlaggedForARestartThatTheResyncMakes() throws Exception {
        // Review 15, R15-1: "Reapply Ranger repository" writes the configuration without the store but restarts
        // nothing, so the running pods still take their groups from it: flagged for a restart, not tagged. The Resync
        // that follows tags the release from its values and restarts its pods once Helm has applied it.
        releaseFromThePreviousBuild();
        oidcProfile("ipa", false);
        Mockito.doReturn(ranger()).when(k8s).getHelmReleaseValues(NS, "trino");

        String reapply = fixture.service.planReleaseRangerRepositoryReapply(NS, "trino",
                DeployPlanningFixture.adminHeaders(), java.net.URI.create(fixture.ambari.baseUri()));

        assertFalse(rangerStore(), "the configuration written again has no store");
        assertTrue(restartMarked(), "the release shows 'Restart required'");
        assertFalse(flagged(), "the running pods still take their groups from Ranger's store");
        String log = awaitLog(reapply, "Ranger still takes this release's groups from its own user store until its"
                + " pods restart");
        assertTrue(log.contains("Run Resync / restart."), log);
        assertFalse(log.contains(CommandService.NO_GROUP_SOURCE), log);

        String resync = fixture.plan(resyncWithProfile(ranger()));

        assertTrue(flagged(), "no directory, no static groups, and the store is out");
        assertTrue(restartMarked(), "until the deploy is applied and the pods restarted");
        log = awaitLog(resync, CommandService.NO_GROUP_SOURCE);
        assertFalse(log.contains(CommandService.RANGER_STORE_GROUPS_DROPPED), log);

        // The Resync's Helm step, the steps before it done: Helm applies, then the flagged release is restarted.
        CommandEntity helmStep = step(fixture.steps(resync), "HELM_DEPLOY");
        for (CommandEntity s : fixture.steps(resync)) {
            if (s == helmStep || s.getId().equals(helmStep.getId())) break;
            setState(s.getCommandStatusId(), CommandState.SUCCEEDED);
        }
        setState(fixture.view.dataStore.find(CommandEntity.class, resync).getCommandStatusId(), CommandState.RUNNING);
        Mockito.doReturn(List.of("Deployment trino-coordinator", "Deployment trino-worker")).when(k8s)
                .restartReleaseWorkloads(NS, "trino");
        // The view's configuration as it is, with a kubeconfig (the step's values are read from its cache files).
        ViewConfigurationService configuration = Mockito.spy(k8s.getConfigurationService());
        Mockito.doReturn("KC").when(configuration).getKubeconfigContents();
        Mockito.doReturn(configuration).when(k8s).getConfigurationService();

        fixture.service.runNextStep(resync);

        CommandStatusEntity helmState = fixture.view.dataStore.find(CommandStatusEntity.class,
                helmStep.getCommandStatusId());
        assertEquals(CommandState.SUCCEEDED.name(), helmState.getState(), helmState.getMessage());
        Mockito.verify(k8s).restartReleaseWorkloads(NS, "trino");
        assertFalse(restartMarked(), "the pods restarted: they no longer take groups from the store");
        assertTrue(flagged(), "and the tag is true");
    }

    private void setState(String statusId, CommandState state) {
        CommandStatusEntity st = fixture.view.dataStore.find(CommandStatusEntity.class, statusId);
        st.setState(state.name());
        fixture.view.dataStore.store(st);
    }

    @Test
    void theStoreSettingsAreTakenOutOfTheXmlAndNothingElse() {
        String xml = org.apache.ambari.view.k8s.utils.HadoopSiteXml.render(new LinkedHashMap<>(Map.of(
                "ranger.plugin.trino.service.name", "trino-ns", USE, "true", USE_ONLY, "true",
                "ranger.plugin.trino.super.users", "trino")));

        String without = CommandService.withoutRangerStoreGroups(xml, "trino");

        assertFalse(without.contains(USE), without);
        assertFalse(without.contains(USE_ONLY), without);
        assertTrue(without.contains("<name>ranger.plugin.trino.service.name</name>"), without);
        assertTrue(without.contains("<name>ranger.plugin.trino.super.users</name>"), without);
        assertEquals(2, without.split("<property>", -1).length - 1, without);
        assertEquals(without, CommandService.withoutRangerStoreGroups(without, "trino"));
    }

    @Test
    void aRedeployWithoutTheFormThatGivesADirectoryClearsTheFlag() throws Exception {
        oidcProfile("ipa", true);
        new ReleaseMetadataService(fixture.view.context).recordProvisioning(NS, "trino", l -> l.setNoGroupSource(true));
        Map<String, Object> deployed = DeployPlanningFixture.withInternalHttps(ranger());
        HelmDeployRequest refresh = redeployWithoutTheForm(deployed);
        refresh.setSecurityProfile("ipa");

        String id = fixture.plan(refresh);
        assertFalse(flagged(), "the profile gives a directory now");
        installStep(id, deployed);
        assertFalse(flagged());
    }

    @Test
    void aRedeployWithoutTheFormGivesTrinoTheDefaultFilterOfAPartLeftWithoutOne() throws Exception {
        oidcProfile("ipa", true, null);
        Map<String, Object> deployed = DeployPlanningFixture.withInternalHttps(ranger());
        HelmDeployRequest refresh = redeployWithoutTheForm(deployed);
        refresh.setSecurityProfile("ipa");

        String id = fixture.plan(refresh);
        installStep(id, deployed);

        io.fabric8.kubernetes.api.model.Secret secret = client.secrets().inNamespace(NS)
                .withName("trino-kdps-group-provider").get();
        assertNotNull(secret);
        java.util.Properties file = new java.util.Properties();
        file.load(new java.io.StringReader(new String(java.util.Base64.getDecoder().decode(
                secret.getData().get(GroupDirectoryProvider.FILE)), java.nio.charset.StandardCharsets.UTF_8)));
        assertEquals("(uid={0})", file.getProperty("ldap.user-search-filter"));
    }

    @Test
    void theRuleOfARedeployWithoutTheForm() {
        // usesRanger, mountedAfter, staticGroups: Ranger's user store is never a source (review 20, R13-1)
        assertFalse(CommandService.noSourceWithoutForm(false, false, false), "no Ranger: never");
        assertFalse(CommandService.noSourceWithoutForm(true, true, false), "a directory now");
        assertFalse(CommandService.noSourceWithoutForm(true, false, true), "static groups");
        assertTrue(CommandService.noSourceWithoutForm(true, false, false), "neither");
    }

    // ------------------------------------------------------------------ R11-3: the plugin configuration write

    @Test
    void aFirstInstallWhosePluginConfigurationWriteFailsLeavesNoRecordedReleaseAndSaysWhatWasWritten()
            throws Exception {
        Mockito.doThrow(new RuntimeException("the API refused the write")).when(k8s).createOrUpdateConfigMap(
                Mockito.eq(NS), Mockito.eq("trino-ranger-trino-audit"), Mockito.anyMap(), Mockito.anyMap(),
                Mockito.anyMap());

        IllegalStateException refused = assertThrows(IllegalStateException.class,
                () -> fixture.plan(fixture.trino(true)));

        assertTrue(refused.getMessage().contains("trino-ranger-trino-audit"), refused.getMessage());
        assertFalse(recorded(), "no release that never ran on the Releases page");
        assertNotNull(client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get(), "written in part");
        String rootId = fixture.view.dataStore.findAll(org.apache.ambari.view.k8s.store.CommandEntity.class, null)
                .stream().filter(c -> c.getChildListJson() != null && !c.getChildListJson().isBlank()).findFirst()
                .orElseThrow().getId();
        String log = awaitLog(rootId, "written in part");
        assertTrue(log.contains(SECURITY_CONFIG_MAP + " written"), log);
        assertTrue(log.contains(CommandService.NO_GROUP_SOURCE), "the notice comes before the first write: " + log);
    }

    @Test
    void aPluginConfigurationThatCannotBeWrittenAtAllLeavesTheReleaseAndItsFlagAsTheyWere() throws Exception {
        // A running release with static groups of its own: not flagged.
        HelmDeployRequest first = fixture.trino(true);
        first.getValues().put("auth", new LinkedHashMap<>(Map.of("groups", "admins:alice")));
        fixture.plan(first);
        assertTrue(recorded());
        assertFalse(flagged());
        Mockito.doThrow(new RuntimeException("the API refused the write")).when(k8s).createOrUpdateConfigMap(
                Mockito.eq(NS), Mockito.eq(SECURITY_CONFIG_MAP), Mockito.anyMap(), Mockito.anyMap(), Mockito.anyMap());

        // Upgrade/Config without those groups: it would leave the release without a source, but writes nothing.
        assertThrows(IllegalStateException.class, () -> fixture.plan(fixture.trino(true)));

        assertFalse(flagged(), "its groups did not change: the flag said just before is put back");
    }

    @Test
    void aFirstInstallRefusedForItsOidcClientLeavesNoRecordedRelease() throws Exception {
        fixture.secureCluster();
        HelmDeployRequest request = fixture.trino(true);
        request.setIngressTlsSelfSign(null);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> fixture.plan(request));

        assertEquals(CommandService.OIDC_NEEDS_INGRESS_TLS, refused.getMessage());
        assertFalse(recorded());
        assertNull(client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get());
    }

    // ------------------------------------------------------------------ internal HTTPS with a directory for groups

    @Test
    void aDeployTakingGroupsFromADirectoryWithInternalHttpsOffIsRefusedBeforeAnyPlatformChange() throws Exception {
        oidcProfile("ipa", true);
        HelmDeployRequest request = fixture.trino(true);
        request.setSecurityProfile("ipa");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> fixture.plan(request));

        // Review 20, R13-3: two sentences, what is refused and what to change where; the reason goes to the log.
        assertEquals("'Enable internal HTTPS' (Chart Settings step) is off, and Trino needs it to read the directory"
                + " for groups of the security profile 'ipa'. Turn it on (Upgrade / Config for a running release), or"
                + " empty that profile's directory for groups (Global Security page).", refused.getMessage());
        assertNull(client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get());
        assertNull(client.secrets().inNamespace(NS).withName("trino-kdps-group-provider").get());
        assertFalse(recorded());
    }

    @Test
    void internalHttpsWithoutItsKeystoreSecretsIsNamedAsSuch() {
        Map<String, Object> values = new LinkedHashMap<>(Map.of("server.config.https.enabled", "true"));
        String problem = GroupDirectoryProvider.configDirProblem(values, null, Map.of(), "ipa");
        assertTrue(problem.contains("is on but its keystore Secrets are not named"), problem);
        assertTrue(problem.contains("server.config.https.keystore.secretName"), problem);
        assertTrue(problem.endsWith("Name them (Upgrade / Config for a running release), or empty that profile's"
                + " directory for groups (Global Security page)."), problem);
        String why = GroupDirectoryProvider.configDirExplanation("ipa");
        assertTrue(why.contains("the coordinator would not start"), why);
        assertTrue(why.contains("choose a security profile without a directory for groups"), why);
        assertNull(GroupDirectoryProvider.configDirProblem(
                DeployPlanningFixture.withInternalHttps(new LinkedHashMap<>()), null, Map.of(), "ipa"));
    }

    @Test
    void aRedeployWithoutTheFormOfAReleaseWithInternalHttpsOffIsRefusedWhenItsProfileGivesADirectory()
            throws Exception {
        // Deployed with internal HTTPS off; its profile was given a directory for groups since. Mounting the file would
        // leave a coordinator that does not start: the Resync is refused, saying what to change, and changes nothing.
        oidcProfile("ipa", true);
        HelmDeployRequest resync = redeployWithoutTheForm(ranger());
        resync.setSecurityProfile("ipa");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> fixture.plan(resync));

        assertTrue(refused.getMessage().contains("Upgrade / Config for a running release"), refused.getMessage());
        assertNull(client.secrets().inNamespace(NS).withName("trino-kdps-group-provider").get());
    }

    @Test
    void theInstallStepChecksInternalHttpsAgainBeforeWritingTheSecret() throws Exception {
        // Planned without a directory, the profile given one before the install step ran.
        oidcProfile("ipa", false);
        HelmDeployRequest request = fixture.trino(true);
        request.setSecurityProfile("ipa");
        String id = fixture.plan(request);
        oidcProfile("ipa", true);

        assertThrows(IllegalArgumentException.class, () -> installStep(id, ranger()));

        assertNull(client.secrets().inNamespace(NS).withName("trino-kdps-group-provider").get());
    }
}
