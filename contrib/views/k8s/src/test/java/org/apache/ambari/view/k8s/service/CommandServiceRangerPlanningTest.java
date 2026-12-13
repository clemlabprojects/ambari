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

import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.server.mock.EnableKubernetesMockClient;
import io.fabric8.kubernetes.client.server.mock.KubernetesMockServer;
import org.apache.ambari.view.k8s.requests.HelmDeployRequest;
import org.apache.ambari.view.k8s.store.CommandEntity;
import org.apache.ambari.view.k8s.store.CommandStatusEntity;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.apache.ambari.view.k8s.service.DeployPlanningFixture.NS;
import static org.apache.ambari.view.k8s.service.DeployPlanningFixture.step;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The Ranger part of a Trino deploy, planned against a fake Ambari and a mock Kubernetes API: the plugin's
 * configuration objects written before the install, and the step that creates its repository in Ranger. With Kerberos
 * the plugin logs in with the release's keytab and Ranger lets that principal download the policies; without it, the
 * plugin logs in as a Ranger user whose password is kept in a Secret of the namespace.
 */
@EnableKubernetesMockClient(crud = true)
class CommandServiceRangerPlanningTest {

    private static final String SECURITY_CONFIG_MAP = "trino-ranger-trino-security";
    private static final String PLUGIN_PASSWORD_SECRET = "ranger-plugin-rest-client-password";

    @TempDir
    Path workDir;

    KubernetesMockServer server;
    KubernetesClient client;

    private DeployPlanningFixture fixture;

    @BeforeEach
    void setUp() throws Exception {
        fixture = new DeployPlanningFixture(workDir, ctx -> new KubernetesService(ctx, client, true));
        fixture.ranger();
    }

    @AfterEach
    void tearDown() throws Exception {
        fixture.close();
    }

    @Test
    void withKerberosThePluginLogsInWithTheReleaseKeytab() throws Exception {
        fixture.kerberos(true);

        List<CommandEntity> steps = fixture.steps(fixture.plan(fixture.trino(true)));

        Map<String, String> security = pluginProperties(SECURITY_CONFIG_MAP);
        assertEquals("keytab", security.get("ranger.plugin.trino.ugi.login.type"), security::toString);
        assertEquals("trino-analytics@" + DeployPlanningFixture.REALM,
                security.get("ranger.plugin.trino.ugi.keytab.principal"), security::toString);
        assertEquals("/etc/security/keytabs/service.keytab", security.get("ranger.plugin.trino.ugi.keytab.file"));
        assertEquals("true", security.get("ranger.plugin.trino.ugi.initialize"));
        assertEquals("trino-analytics", security.get("ranger.plugin.trino.service.name"));
        assertEquals("https://ranger.example.com:6182", security.get("ranger.plugin.trino.policy.rest.url"));
        Map<String, Object> repository = fixture.params(step(steps, "RANGER_REPOSITORY_CREATION"));
        assertEquals("trino-analytics", repository.get("_rangerRepositoryName"));
        assertEquals("trino", repository.get("_rangerServiceType"));
        Map<?, ?> configs = (Map<?, ?>) repository.get("_rangerServiceConfigs");
        assertEquals("trino-analytics", configs.get("policy.download.auth.users"), configs::toString);
        assertEquals("trino-analytics", configs.get("tag.download.auth.users"), configs::toString);
        // Groups do not come from Ranger's user store unless asked: no use.rangerGroups, no store download right.
        assertNull(security.get("ranger.plugin.trino.use.rangerGroups"), security::toString);
        assertNull(security.get("ranger.plugin.trino.use.only.rangerGroups"), security::toString);
        assertFalse(configs.containsKey("userstore.download.auth.users"), configs::toString);
        assertNull(client.secrets().inNamespace(NS).withName(PLUGIN_PASSWORD_SECRET).get(),
                "a Kerberized plugin has no password");
        assertRepositoryBeforeTheInstall(steps);
    }

    @Test
    void withoutKerberosThePluginLogsInAsARangerUserWhosePasswordStaysInASecret() throws Exception {
        fixture.kerberos(false);

        List<CommandEntity> steps = fixture.steps(fixture.plan(fixture.trino(true)));

        Map<String, String> security = pluginProperties(SECURITY_CONFIG_MAP);
        assertEquals("", security.getOrDefault("ranger.plugin.trino.ugi.keytab.principal", ""), security::toString);
        assertEquals("false", security.get("ranger.plugin.trino.ugi.initialize"), "no Kerberos login");
        assertEquals("trino_ranger_plugin_user", security.get("ranger.plugin.trino.policy.rest.client.username"));
        Map<String, Object> repository = fixture.params(step(steps, "RANGER_REPOSITORY_CREATION"));
        assertEquals("trino_ranger_plugin_user", repository.get("_rangerPluginUserName"));
        Map<?, ?> configs = (Map<?, ?>) repository.get("_rangerServiceConfigs");
        assertFalse(configs.containsKey("policy.download.auth.users"), configs::toString);
        assertNull(security.get("ranger.plugin.trino.use.only.rangerGroups"), security::toString);
        assertFalse(configs.containsKey("userstore.download.auth.users"), configs::toString);
        String password = pluginPassword();
        assertTrue(password.length() >= 12, "a generated password");
        assertStoredNowhereInClear(password);
        assertRepositoryBeforeTheInstall(steps);
    }

    @Test
    void aRedeployKeepsThePluginPasswordRangerKnows() throws Exception {
        fixture.kerberos(false);
        fixture.plan(fixture.trino(true));
        String first = pluginPassword();

        fixture.plan(fixture.trino(true));

        assertEquals(first, pluginPassword(), "Ranger keeps the password its plugin user was created with");
    }

    @Test
    void withoutTheRangerBlockNothingOfRangerIsWritten() throws Exception {
        fixture.kerberos(true);

        List<CommandEntity> steps = fixture.steps(fixture.plan(fixture.trino(false)));

        assertTrue(steps.stream().noneMatch(s -> s.getType().startsWith("RANGER_")), DeployPlanningFixture.types(steps)::toString);
        assertNull(client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get());
        assertFalse(DeployPlanningFixture.overrides(fixture.params(step(steps, "HELM_DEPLOY"))).containsKey("ranger.serviceName"));
    }

    @Test
    void accessControlDisabledInTheFormTalksToNoRanger() throws Exception {
        // The wizard sends the Ranger block on every platform context: "Disabled (allow all)" must still mean no Ranger.
        fixture.kerberos(true);
        HelmDeployRequest request = fixture.trino(true);
        request.getFormValues().put("accessControl", new LinkedHashMap<>(Map.of("type", "properties")));

        List<CommandEntity> steps = fixture.steps(fixture.plan(request));

        assertTrue(steps.stream().noneMatch(s -> s.getType().startsWith("RANGER_")), DeployPlanningFixture.types(steps)::toString);
        assertNull(client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get());
        assertFalse(DeployPlanningFixture.overrides(fixture.params(step(steps, "HELM_DEPLOY"))).containsKey("ranger.serviceName"));
    }

    // ------------------------------------------------------------------------------------------------------------

    /** The repository is created in Ranger before the chart is installed, which starts the plugin. */
    private static void assertRepositoryBeforeTheInstall(List<CommandEntity> steps) {
        List<String> types = DeployPlanningFixture.types(steps);
        assertTrue(types.indexOf("RANGER_REPOSITORY_CREATION") < types.indexOf("HELM_DEPLOY_DRY_RUN"), types::toString);
    }

    /** The Hadoop-style properties of the XML file a Ranger ConfigMap holds, by name. */
    private Map<String, String> pluginProperties(String configMapName) {
        ConfigMap configMap = client.configMaps().inNamespace(NS).withName(configMapName).get();
        assertNotNull(configMap, "ConfigMap " + configMapName + " in " + NS);
        Map<String, String> properties = new LinkedHashMap<>();
        Matcher property = Pattern.compile("<name>([^<]*)</name>\\s*<value>([^<]*)</value>")
                .matcher(String.join("\n", configMap.getData().values()));
        while (property.find()) {
            properties.put(property.group(1), property.group(2));
        }
        return properties;
    }

    private String pluginPassword() {
        Secret secret = client.secrets().inNamespace(NS).withName(PLUGIN_PASSWORD_SECRET).get();
        assertNotNull(secret, "Secret " + PLUGIN_PASSWORD_SECRET + " in " + NS);
        return new String(Base64.getDecoder().decode(secret.getData().get("password")), StandardCharsets.UTF_8);
    }

    @Test
    void trinoNeverTakesGroupsFromRangersStoreEvenAskedThroughTheFormerOption() throws Exception {
        fixture.kerberos(true);
        HelmDeployRequest request = fixture.trino(true);
        request.getFormValues().put("ranger", new LinkedHashMap<>(Map.of("groupsFromRangerStore", true)));

        List<CommandEntity> steps = fixture.steps(fixture.plan(request));

        Map<String, String> security = pluginProperties(SECURITY_CONFIG_MAP);
        assertNull(security.get("ranger.plugin.trino.use.rangerGroups"), security::toString);
        assertNull(security.get("ranger.plugin.trino.use.only.rangerGroups"), security::toString);
        Map<?, ?> configs = (Map<?, ?>) fixture.params(step(steps, "RANGER_REPOSITORY_CREATION"))
                .get("_rangerServiceConfigs");
        assertFalse(configs.containsKey("userstore.download.auth.users"), configs::toString);
    }

    @Test
    void aReleaseFromOriginMasterWithoutADirectoryIsSaidToHaveNoSourceOfGroups() throws Exception {
        fixture.kerberos(true);
        HelmDeployRequest request = fixture.trino(true);
        String rootId = fixture.plan(request);
        Map<String, Object> params = fixture.params(step(fixture.steps(rootId), "HELM_DEPLOY"));
        Map<String, String> overrides = new LinkedHashMap<>();
        DeployPlanningFixture.overrides(params).forEach((k, v) -> overrides.put(k, String.valueOf(v)));

        Map<String, Object> values = new LinkedHashMap<>();
        fixture.service.applyGroupDirectory(params, NS, "trino", values, overrides, rootId, true);

        assertTrue(values.isEmpty(), "nothing added to the chart: " + values);
        assertTrue(new ReleaseMetadataService(fixture.view.context).provisioningOf(NS, "trino").noGroupSource(),
                "shown on the Releases page");
        String log = CommandLogService.get(fixture.view.context).read(rootId, 0, 1_000_000).content;
        assertTrue(log.contains("This release has no source of groups: rules given to a group match nobody"),
                "one line in the step's log: " + log);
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

    @Test
    void thePlanSaysThereIsNoSourceOfGroupsWhereItWritesThePluginConfiguration() throws Exception {
        // Review 11, R9-3: said and flagged when the plugin configuration is written (end of the plan), not only at the
        // install step, which a deploy failing in between never reaches.
        fixture.kerberos(true);

        String rootId = fixture.plan(fixture.trino(true));

        assertNotNull(client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get());
        assertTrue(new ReleaseMetadataService(fixture.view.context).provisioningOf(NS, "trino").noGroupSource(),
                "shown on the Releases page");
        awaitLog(rootId, "This release has no source of groups: rules given to a group match nobody");
    }

    @Test
    void aDeployRefusedAfterItsPlanLeavesThePluginConfigurationAndTheGroupsAsTheyWere() throws Exception {
        // Review 11, R9-3: the plugin configuration of a running release (here as origin/master wrote it, with Ranger's
        // store for groups) is not rewritten by a deploy that is then refused, so its groups never go without a word.
        fixture.secureCluster();
        Map<String, String> before = Map.of("ranger-trino-security.xml",
                "<configuration><property><name>ranger.plugin.trino.use.rangerGroups</name><value>true</value>"
                        + "</property></configuration>");
        client.configMaps().inNamespace(NS).resource(new io.fabric8.kubernetes.api.model.ConfigMapBuilder()
                .withNewMetadata().withName(SECURITY_CONFIG_MAP).withNamespace(NS).endMetadata().withData(before)
                .build()).create();
        HelmDeployRequest request = fixture.trino(true);
        request.setIngressTlsSelfSign(null);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class, () -> fixture.plan(request));

        assertEquals(CommandService.OIDC_NEEDS_INGRESS_TLS, refused.getMessage(), "refused at the very end of the plan");
        assertEquals(before, client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get().getData());
        assertFalse(new ReleaseMetadataService(fixture.view.context).provisioningOf(NS, "trino").noGroupSource());
    }

    @Test
    void aTrinoWithoutRangerIsNeverSaidToHaveNoSourceOfGroups() throws Exception {
        // Review 11, R9-10: groups matter to Ranger's rules only.
        fixture.kerberos(true);
        HelmDeployRequest first = fixture.trino(true);
        fixture.plan(first);
        assertTrue(new ReleaseMetadataService(fixture.view.context).provisioningOf(NS, "trino").noGroupSource());
        HelmDeployRequest request = fixture.trino(true);
        request.getFormValues().put("accessControl", new LinkedHashMap<>(Map.of("type", "properties")));

        String rootId = fixture.plan(request);
        Map<String, Object> params = fixture.params(step(fixture.steps(rootId), "HELM_DEPLOY"));
        Map<String, String> overrides = new LinkedHashMap<>();
        DeployPlanningFixture.overrides(params).forEach((k, v) -> overrides.put(k, String.valueOf(v)));
        fixture.service.applyGroupDirectory(params, NS, "trino", new LinkedHashMap<>(), overrides, rootId, true);

        assertFalse(new ReleaseMetadataService(fixture.view.context).provisioningOf(NS, "trino").noGroupSource(),
                "the flag an earlier deploy with Ranger set is gone, and the install step sets none");
        String log = CommandLogService.get(fixture.view.context).read(rootId, 0, 1_000_000).content;
        assertFalse(log.contains("no source of groups"), log);
    }

    /** An OIDC profile with a directory for groups, saved as the Global Security page saves it. */
    private void oidcProfileWithDirectoryForGroups(String password) {
        org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO cfg =
                new org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO();
        cfg.mode = "oidc";
        cfg.oidc = new org.apache.ambari.view.k8s.dto.security.OidcConfig();
        cfg.oidc.issuerUrl = "https://sso.example.com/realms/odp";
        cfg.oidc.clientId = "trino";
        cfg.groupDirectory = new org.apache.ambari.view.k8s.dto.security.GroupDirectoryConfig();
        cfg.groupDirectory.url = "ldaps://ipa.example.com:636";
        cfg.groupDirectory.bindDn = "uid=trino-groups,cn=users,cn=accounts,dc=example,dc=com";
        cfg.groupDirectory.bindPassword = password;
        cfg.groupDirectory.userBaseDn = "cn=users,cn=accounts,dc=example,dc=com";
        cfg.groupDirectory.userSearchFilter = "(uid={0})";
        new SecurityProfileService(fixture.view.context).writeProfile("ipa", cfg, false);
    }

    @Test
    void aReleaseWithItsOwnGroupFileAndAProfileWithADirectoryIsRefusedBeforeAnyPlatformChange() throws Exception {
        fixture.kerberos(true);
        oidcProfileWithDirectoryForGroups("Ldap-Bind-Pass-9");
        HelmDeployRequest request = fixture.trino(true);
        request.setSecurityProfile("ipa");
        DeployPlanningFixture.withInternalHttps(request.getValues());
        request.getValues().put("auth", new LinkedHashMap<>(Map.of("groups", "admins:alice")));

        Exception refused = assertThrows(Exception.class, () -> fixture.plan(request));

        assertTrue(String.valueOf(refused.getMessage()).contains("Trino takes groups from one provider only"),
                String.valueOf(refused.getMessage()));
        assertNull(client.configMaps().inNamespace(NS).withName(SECURITY_CONFIG_MAP).get(),
                "refused before the Ranger plugin configuration was written");
    }

    @Test
    void aSecretOfThatNameKdpsDidNotWriteIsRefusedAtTheDeployNamingIt() throws Exception {
        fixture.kerberos(true);
        oidcProfileWithDirectoryForGroups("Ldap-Bind-Pass-9");
        client.secrets().inNamespace(NS).resource(new io.fabric8.kubernetes.api.model.SecretBuilder()
                .withNewMetadata().withName("trino-kdps-group-provider").withNamespace(NS).endMetadata().build())
                .create();
        HelmDeployRequest request = fixture.trino(true);
        request.setSecurityProfile("ipa");
        DeployPlanningFixture.withInternalHttps(request.getValues());

        Exception refused = assertThrows(Exception.class, () -> fixture.plan(request));

        assertTrue(String.valueOf(refused.getMessage()).contains("trino-kdps-group-provider"),
                String.valueOf(refused.getMessage()));
    }

    @Test
    void anUntouchedProfileKeepsItsFingerprint() throws Exception {
        org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO cfg =
                new org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO();
        cfg.mode = "oidc";
        cfg.oidc = new org.apache.ambari.view.k8s.dto.security.OidcConfig();
        cfg.oidc.issuerUrl = "https://sso.example.com/realms/odp";
        String json = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(cfg);
        assertFalse(json.contains("groupDirectory"), "serialised as before the part existed: " + json);
        // The same profile as origin/master stored it (no such key) fingerprints the same.
        SecurityProfileService profiles = new SecurityProfileService(fixture.view.context);
        org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO stored = new com.fasterxml.jackson.databind.ObjectMapper()
                .readValue("{\"mode\":\"oidc\",\"oidc\":{\"issuerUrl\":\"https://sso.example.com/realms/odp\"}}",
                        org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO.class);
        assertEquals(profiles.fingerprint(stored), profiles.fingerprint(cfg));
    }

    @Test
    void emptyingThePartWithThePagesPayloadDeletesTheStoredPassword() throws Exception {
        oidcProfileWithDirectoryForGroups("Ldap-Bind-Pass-9");
        SecurityProfileService profiles = new SecurityProfileService(fixture.view.context);
        // What the Global Security page sends after the five text fields were cleared: every field, blank ones
        // included, the password blank (kept, were the part still filled).
        org.apache.ambari.view.k8s.dto.security.SecurityProfilesDTO page = profiles.loadMaskedProfiles();
        org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO sent = page.profiles.get("ipa");
        sent.groupDirectory.url = "";
        sent.groupDirectory.bindDn = "";
        sent.groupDirectory.bindPassword = "";
        sent.groupDirectory.userBaseDn = "";
        sent.groupDirectory.userSearchFilter = "";
        sent.groupDirectory.groupNameAttribute = "";
        page.loadedProfiles = List.copyOf(page.profiles.keySet());
        profiles.saveProfiles(page);

        org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO resolved = profiles.resolveProfile("ipa");
        assertNull(resolved.groupDirectory, "the part is empty");
        assertNull(profiles.loadMaskedProfiles().profiles.get("ipa").groupDirectory, "no password left behind");
        assertNull(org.apache.ambari.view.k8s.service.GroupDirectoryProvider.directoryOf(resolved, "ipa"));
    }

    @Test
    void theProfileCannotBeSavedWithAFilterWithoutTheUserName() throws Exception {
        oidcProfileWithDirectoryForGroups("Ldap-Bind-Pass-9");
        SecurityProfileService profiles = new SecurityProfileService(fixture.view.context);
        org.apache.ambari.view.k8s.dto.security.SecurityProfilesDTO page = profiles.loadMaskedProfiles();
        page.profiles.get("ipa").groupDirectory.userSearchFilter = "(objectClass=person)";
        page.profiles.get("ipa").groupDirectory.bindPassword = "";
        page.loadedProfiles = List.copyOf(page.profiles.keySet());

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> profiles.saveProfiles(page));
        assertTrue(refused.getMessage().contains("groupDirectory.userSearchFilter"), refused.getMessage());
        assertEquals("(uid={0})", profiles.resolveProfile("ipa").groupDirectory.userSearchFilter, "nothing saved");
    }

    @Test
    void aProfileWithADirectoryForGroupsGivesTrinoItsProviderFromASecretOfKdpsOnly() throws Exception {
        fixture.kerberos(true);
        oidcProfileWithDirectoryForGroups("Ldap-Bind-Pass-9");
        HelmDeployRequest request = fixture.trino(true);
        request.setSecurityProfile("ipa");
        DeployPlanningFixture.withInternalHttps(request.getValues());
        String rootId = fixture.plan(request);
        Map<String, Object> params = fixture.params(step(fixture.steps(rootId), "HELM_DEPLOY"));
        Map<String, String> overrides = new LinkedHashMap<>();
        DeployPlanningFixture.overrides(params).forEach((k, v) -> overrides.put(k, String.valueOf(v)));
        assertTrue(overrides.keySet().stream().noneMatch(k -> k.contains("group") || k.contains("ldap")),
                "the plan sets no chart value for the groups: " + overrides.keySet());

        // What the install step does before Helm: the profile read now, the Secret written, the mount added.
        Map<String, Object> values = DeployPlanningFixture.withInternalHttps(new LinkedHashMap<>());
        fixture.service.applyGroupDirectory(params, NS, "trino", values, overrides, rootId, true);

        Secret secret = client.secrets().inNamespace(NS).withName("trino-kdps-group-provider").get();
        assertNotNull(secret);
        assertEquals("ambari-k8s-view", secret.getMetadata().getLabels().get("app.kubernetes.io/managed-by"));
        assertEquals("trino", secret.getMetadata().getLabels().get("ambari.clemlab.com/release"));
        String file = new String(Base64.getDecoder().decode(secret.getData().get("group-provider.properties")),
                StandardCharsets.UTF_8);
        assertTrue(file.contains("ldap.admin-password=Ldap-Bind-Pass-9"), "the password is in the Secret only");
        assertTrue(file.contains("ldap.url=ldaps://ipa.example.com:636"), file);
        assertFalse(values.toString().contains("Ldap-Bind-Pass-9"), "never in the chart values");
        assertTrue(values.toString().contains("trino-kdps-group-provider"), values::toString);
        assertNull(pluginProperties(SECURITY_CONFIG_MAP).get("ranger.plugin.trino.use.rangerGroups"),
                "never from Ranger's user store");
        assertFalse(new ReleaseMetadataService(fixture.view.context).provisioningOf(NS, "trino").noGroupSource());
        assertStoredNowhereInClear("Ldap-Bind-Pass-9");
    }

    /** Neither the view's database nor a parameter file (encrypted) holds the value in clear. */
    private void assertStoredNowhereInClear(String value) throws Exception {
        List<String> stored = new ArrayList<>();
        for (CommandEntity command : fixture.view.dataStore.findAll(CommandEntity.class, null)) {
            stored.add(command.getParamsJson());
            if (command.getParamsJson() != null
                    && command.getParamsJson().startsWith(CommandParamsStore.FILE_REFERENCE)) {
                stored.add(Files.readString(Path.of(command.getParamsJson()
                        .substring(CommandParamsStore.FILE_REFERENCE.length())), StandardCharsets.UTF_8));
            }
        }
        for (CommandStatusEntity status : fixture.view.dataStore.findAll(CommandStatusEntity.class, null)) {
            stored.add(status.getResultJson());
            stored.add(status.getMessage());
        }
        for (String text : stored) {
            assertFalse(text != null && text.contains(value), "stored in clear: " + text);
        }
    }
}
