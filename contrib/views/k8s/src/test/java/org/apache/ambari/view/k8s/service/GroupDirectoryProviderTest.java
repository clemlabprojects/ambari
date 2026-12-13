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

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import org.apache.ambari.view.k8s.dto.security.GroupDirectoryConfig;
import org.apache.ambari.view.k8s.dto.security.LdapConfig;
import org.apache.ambari.view.k8s.dto.security.OidcConfig;
import org.apache.ambari.view.k8s.dto.security.SecurityConfigDTO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Trino's LDAP group provider from the security profile: which directory, what is refused, the file, and what the
 * deploy writes in the cluster and in the values.
 */
class GroupDirectoryProviderTest {

    private static final String NS = "analytics";
    private static final String RELEASE = "trino";
    private static final String PASSWORD = "Groups-Bind-Pass-3";
    private static final Map<String, Object> DEF = Map.of("name", "ldap", "memberOfAttribute", "memberOf");

    private static SecurityConfigDTO oidcWithPart() {
        SecurityConfigDTO cfg = new SecurityConfigDTO();
        cfg.mode = "oidc";
        cfg.oidc = new OidcConfig();
        cfg.oidc.issuerUrl = "https://sso.example.com/realms/odp";
        cfg.groupDirectory = new GroupDirectoryConfig();
        cfg.groupDirectory.url = "ldaps://ipa.example.com:636";
        cfg.groupDirectory.bindDn = "uid=reader,cn=users,cn=accounts,dc=example,dc=com";
        cfg.groupDirectory.bindPassword = PASSWORD;
        cfg.groupDirectory.userBaseDn = "cn=users,cn=accounts,dc=example,dc=com";
        cfg.groupDirectory.userSearchFilter = "(uid={0})";
        return cfg;
    }

    private static SecurityConfigDTO ldapSignIn() {
        SecurityConfigDTO cfg = new SecurityConfigDTO();
        cfg.mode = "ldap";
        cfg.ldap = new LdapConfig();
        cfg.ldap.url = "ldaps://ldap.example.com:636";
        cfg.ldap.bindDn = "uid=svc,ou=people,dc=example,dc=com";
        cfg.ldap.bindPassword = "Sign-In-Bind-Pass-1";
        cfg.ldap.baseDn = "ou=people,dc=example,dc=com";
        cfg.ldap.userSearchFilter = "(uid={0})";
        return cfg;
    }

    /** A Secret store in memory, as the release namespace holds them. */
    private static final class Store implements GroupDirectoryProvider.Store {
        final Map<String, Secret> secrets = new LinkedHashMap<>();
        int writes;

        @Override
        public Secret get(String name) {
            return secrets.get(name);
        }

        @Override
        public void write(String name, Map<String, byte[]> data, Map<String, String> labels,
                          Map<String, String> annotations) {
            writes++;
            Map<String, String> b64 = new LinkedHashMap<>();
            data.forEach((k, v) -> b64.put(k, Base64.getEncoder().encodeToString(v)));
            secrets.put(name, new SecretBuilder().withMetadata(new ObjectMetaBuilder().withName(name)
                    .withLabels(labels).withAnnotations(annotations).build()).withData(b64).build());
        }

        @Override
        public void delete(String name) {
            secrets.remove(name);
        }

        String file() {
            Secret s = secrets.get(GroupDirectoryProvider.secretName(RELEASE));
            return new String(Base64.getDecoder().decode(s.getData().get(GroupDirectoryProvider.FILE)),
                    StandardCharsets.UTF_8);
        }
    }

    private static GroupDirectoryProvider.Outcome deploy(SecurityConfigDTO cfg, Map<String, Object> values,
                                                         Map<String, String> overrides, Store store) {
        return GroupDirectoryProvider.apply(DEF, GroupDirectoryProvider.directoryOf(cfg, "p"), NS, RELEASE,
                values, overrides, store, true);
    }

    private static Properties read(String file) throws Exception {
        Properties p = new Properties();
        p.load(new StringReader(file));
        return p;
    }

    @SuppressWarnings("unchecked")
    private static Object at(Map<String, Object> values, String path) {
        Object cur = values;
        for (String part : path.split("\\.")) cur = ((Map<String, Object>) cur).get(part);
        return cur;
    }

    // ----- which directory -----

    @Test
    void anOidcProfileWithTheDirectoryForGroupsGivesThatDirectory() {
        GroupDirectoryProvider.Directory d = GroupDirectoryProvider.directoryOf(oidcWithPart(), "p");
        assertEquals("ldaps://ipa.example.com:636", d.url());
        assertEquals("cn", d.groupNameAttribute(), "cn when empty");
        assertFalse(d.fromSignIn());
        assertFalse(d.toString().contains(PASSWORD));
    }

    @Test
    void theSignInDirectoryIsNeverLentWithoutTheTick() {
        assertNull(GroupDirectoryProvider.directoryOf(ldapSignIn(), "p"), "an LDAP profile with a bind account: no tick");
        assertTrue(GroupDirectoryProvider.signInDirectoryGap(ldapSignIn()).contains("Same directory as sign-in"));
        SecurityConfigDTO ticked = ldapSignIn();
        ticked.groupDirectory = new GroupDirectoryConfig();
        ticked.groupDirectory.sameAsSignIn = true;
        GroupDirectoryProvider.Directory d = GroupDirectoryProvider.directoryOf(ticked, "p");
        assertTrue(d.fromSignIn());
        assertEquals("ou=people,dc=example,dc=com", d.userBaseDn());
        assertEquals("Sign-In-Bind-Pass-1", d.bindPassword());
        assertNull(GroupDirectoryProvider.signInDirectoryGap(ticked));
    }

    @Test
    void aTickedSignInDirectoryThatCannotGiveGroupsGivesNoneAndSaysWhy() {
        SecurityConfigDTO noBind = ldapSignIn();
        noBind.ldap.bindDn = null;
        noBind.groupDirectory = new GroupDirectoryConfig();
        noBind.groupDirectory.sameAsSignIn = true;
        GroupDirectoryProvider.Selection s = GroupDirectoryProvider.select(noBind, "p");
        assertNull(s.directory());
        assertTrue(s.problem().contains("its bind DN"), s.problem());

        SecurityConfigDTO noArg = ldapSignIn();
        noArg.ldap.userSearchFilter = "(objectClass=person)";
        noArg.groupDirectory = new GroupDirectoryConfig();
        noArg.groupDirectory.sameAsSignIn = true;
        assertTrue(GroupDirectoryProvider.select(noArg, "p").problem().contains("{0}"));

        SecurityConfigDTO ad = ldapSignIn();
        ad.mode = "ad";
        ad.groupDirectory = new GroupDirectoryConfig();
        ad.groupDirectory.sameAsSignIn = true;
        assertNull(GroupDirectoryProvider.directoryOf(ad, "p"), "no sign-in directory lent for AD");
    }

    @Test
    void theTickCountsWithAnLdapSignInOnlyAndIsCheckedAtSaveAsTheDeployReadsIt() {
        // Review 11, R9-12: on another sign-in mode the tick (which the page does not offer there) no longer switches
        // the part's own checks off, nor drops its fields at Save; with LDAP, the lent directory is checked at Save for
        // what the deploy would refuse in it.
        SecurityConfigDTO oidc = oidcWithPart();
        oidc.groupDirectory.sameAsSignIn = true;
        oidc.groupDirectory.url = "https://ipa.example.com";
        assertTrue(GroupDirectoryProvider.saveProblems(oidc, false, false).get("groupDirectory.url")
                .contains("ldap:// or ldaps://"));
        oidc.groupDirectory.url = "ldaps://ipa.example.com:636";
        GroupDirectoryProvider.normalizeForSave(oidc);
        assertNull(oidc.groupDirectory.sameAsSignIn);
        assertEquals("ldaps://ipa.example.com:636", oidc.groupDirectory.url);
        assertNotNull(GroupDirectoryProvider.directoryOf(oidc, "p"), "the part's own directory is used");

        SecurityConfigDTO ticked = ldapSignIn();
        ticked.groupDirectory = new GroupDirectoryConfig();
        ticked.groupDirectory.sameAsSignIn = true;
        ticked.ldap.bindDn = "uid=${ENV:X},dc=example,dc=com";
        assertTrue(GroupDirectoryProvider.saveProblems(ticked, false, true).get("groupDirectory.sameAsSignIn")
                .contains("${name:key}"));
        ticked.ldap.bindDn = "uid=trino,dc=example,dc=com";
        ticked.ldap.url = "https://ldap.example.com";
        assertTrue(GroupDirectoryProvider.saveProblems(ticked, false, true).get("groupDirectory.sameAsSignIn")
                .contains("ldap:// or ldaps://"));
    }

    @Test
    void anLdapSignInWithStartTlsOnAPlainAddressIsLentWhenTicked() {
        SecurityConfigDTO startTls = ldapSignIn();
        startTls.ldap.url = "ldap://ldap.example.com:389";
        startTls.groupDirectory = new GroupDirectoryConfig();
        startTls.groupDirectory.sameAsSignIn = true;
        GroupDirectoryProvider.Directory d = GroupDirectoryProvider.directoryOf(startTls, "p");
        assertEquals("ldap://ldap.example.com:389", d.url(), "never refused: Trino 484 reads ldap:// too");
    }

    @Test
    void nothingFilledGivesNoDirectory() {
        SecurityConfigDTO oidc = oidcWithPart();
        oidc.groupDirectory = new GroupDirectoryConfig(); // what the page sends for an empty part
        oidc.groupDirectory.url = "";
        assertNull(GroupDirectoryProvider.directoryOf(oidc, "p"));
        assertNull(GroupDirectoryProvider.directoryOf(null, null));
        // A stored password alone is not a directory (1276-3).
        SecurityConfigDTO passwordOnly = oidcWithPart();
        passwordOnly.groupDirectory = new GroupDirectoryConfig();
        passwordOnly.groupDirectory.bindPasswordSet = true;
        assertNull(GroupDirectoryProvider.select(passwordOnly, "p").directory());
        assertNull(GroupDirectoryProvider.select(passwordOnly, "p").problem());
    }

    // ----- what is refused, and where -----

    @Test
    void anIncompletePartGivesNoDirectoryAtDeployAndIsRefusedAtSave() {
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory.bindPassword = null;
        cfg.groupDirectory.userSearchFilter = " ";
        cfg.groupDirectory.userBaseDn = "";
        GroupDirectoryProvider.Selection s = GroupDirectoryProvider.select(cfg, "corp");
        assertNull(s.directory());
        assertEquals("The directory for groups of the security profile 'corp' is missing: bind password, user base"
                + " DN.", s.problem());
        Map<String, String> save = GroupDirectoryProvider.saveProblems(cfg, false, false);
        assertEquals(java.util.Set.of("groupDirectory.bindPassword", "groupDirectory.userBaseDn"), save.keySet(),
                "a blank filter is not missing: it is the default");
        // A password stored earlier counts: the page sends it blank to keep it.
        cfg.groupDirectory.userBaseDn = "cn=users,cn=accounts,dc=example,dc=com";
        assertTrue(GroupDirectoryProvider.saveProblems(cfg, true, false).isEmpty());
    }

    @Test
    void aPlainLdapAddressIsUsedWithAllowInsecureAndAnythingElseIsRefusedAtSave() throws Exception {
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory.url = "ldap://ipa.example.com:389";
        assertTrue(GroupDirectoryProvider.saveProblems(cfg, false, false).isEmpty(), "ldap:// is accepted");
        Properties p = read(GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(cfg, "corp"), null,
                GroupDirectoryProvider.Chart.of(DEF)));
        assertEquals("true", p.getProperty("ldap.allow-insecure"), "Trino 484 does not start on ldap:// without it");
        assertNull(read(GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(oidcWithPart(), "c"), null,
                GroupDirectoryProvider.Chart.of(DEF))).getProperty("ldap.allow-insecure"), "never for ldaps://");

        cfg.groupDirectory.url = "https://ipa.example.com";
        assertTrue(GroupDirectoryProvider.saveProblems(cfg, false, false).get("groupDirectory.url")
                .contains("ldap:// or ldaps://"));
        assertNull(GroupDirectoryProvider.directoryOf(cfg, "corp"));
    }

    @Test
    void aPartLeftWithoutAFilterGetsTheDefaultOfItsSignInModeInTheProviderFile() throws Exception {
        // LDAP-style directory (an OIDC profile here, its part reading FreeIPA): (uid={0}).
        SecurityConfigDTO oidc = oidcWithPart();
        oidc.groupDirectory.userSearchFilter = "  ";
        assertTrue(GroupDirectoryProvider.saveProblems(oidc, false, false).isEmpty(), "accepted at Save");
        GroupDirectoryProvider.normalizeForSave(oidc);
        assertEquals("  ", oidc.groupDirectory.userSearchFilter, "the default is never stored");
        Properties p = read(GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(oidc, "corp"), null,
                GroupDirectoryProvider.Chart.of(DEF)));
        assertEquals("(uid={0})", p.getProperty("ldap.user-search-filter"));

        // A profile signing in with Active Directory: (sAMAccountName={0}).
        SecurityConfigDTO ad = oidcWithPart();
        ad.mode = "ad";
        ad.oidc = null;
        ad.groupDirectory.userSearchFilter = null;
        assertTrue(GroupDirectoryProvider.saveProblems(ad, false, false).isEmpty());
        p = read(GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(ad, "corp-ad"), null,
                GroupDirectoryProvider.Chart.of(DEF)));
        assertEquals("(sAMAccountName={0})", p.getProperty("ldap.user-search-filter"));

        // A typed filter is written as typed.
        ad.groupDirectory.userSearchFilter = "(&(objectClass=user)(sAMAccountName={0}))";
        p = read(GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(ad, "corp-ad"), null,
                GroupDirectoryProvider.Chart.of(DEF)));
        assertEquals("(&(objectClass=user)(sAMAccountName={0}))", p.getProperty("ldap.user-search-filter"));
    }

    @Test
    void theDefaultFilterDoesNotFillAPart() {
        // Every field but the password cleared: the part is emptied, the default making nothing of it.
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory = new GroupDirectoryConfig();
        cfg.groupDirectory.bindPassword = PASSWORD;
        assertFalse(GroupDirectoryProvider.isFilled(cfg.groupDirectory));
        assertNull(GroupDirectoryProvider.select(cfg, "p").directory());
        assertNull(GroupDirectoryProvider.select(cfg, "p").problem());
        GroupDirectoryProvider.normalizeForSave(cfg);
        assertNull(cfg.groupDirectory);
    }

    @Test
    void theSignInDirectoryLentWithoutAFilterIsRefusedAsBefore() throws Exception {
        // The default is for the part's own field only: "Same directory as sign-in" still needs the sign-in profile's
        // own filter, as on origin/master (same message at Save, no directory at the deploy, the same reason logged).
        for (String filter : new String[] {null, "", "  "}) {
            SecurityConfigDTO ticked = ldapSignIn();
            ticked.ldap.userSearchFilter = filter;
            ticked.groupDirectory = new GroupDirectoryConfig();
            ticked.groupDirectory.sameAsSignIn = true;
            assertEquals(Map.of("groupDirectory.sameAsSignIn",
                    "The sign-in directory gives nobody groups: it has no its user search filter."),
                    GroupDirectoryProvider.saveProblems(ticked, false, true));
            GroupDirectoryProvider.Selection s = GroupDirectoryProvider.select(ticked, "p");
            assertNull(s.directory());
            assertEquals("The directory for groups of the security profile 'p' is the sign-in directory, but it has no"
                    + " its user search filter.", s.problem());
            assertEquals("it has no its user search filter", GroupDirectoryProvider.signInProblem(ticked, true));
        }
        // Typed without {0}, refused as before; typed with {0}, lent as typed.
        SecurityConfigDTO ticked = ldapSignIn();
        ticked.groupDirectory = new GroupDirectoryConfig();
        ticked.groupDirectory.sameAsSignIn = true;
        ticked.ldap.userSearchFilter = "(objectClass=person)";
        assertTrue(GroupDirectoryProvider.saveProblems(ticked, false, true).get("groupDirectory.sameAsSignIn")
                .contains("{0}"));
        assertNull(GroupDirectoryProvider.directoryOf(ticked, "p"));
        ticked.ldap.userSearchFilter = " (&(objectClass=person)(uid={0})) ";
        GroupDirectoryProvider.Directory d = GroupDirectoryProvider.directoryOf(ticked, "p");
        assertTrue(d.fromSignIn());
        assertEquals("(&(objectClass=person)(uid={0}))", read(GroupDirectoryProvider.content(d, null,
                GroupDirectoryProvider.Chart.of(DEF))).getProperty("ldap.user-search-filter"));
    }

    @Test
    void aFilterWithoutTheUserNameIsRefusedAtSaveAndNeverUsed() {
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory.userSearchFilter = "(objectClass=person)";
        assertTrue(GroupDirectoryProvider.saveProblems(cfg, false, false).get("groupDirectory.userSearchFilter")
                .contains("someone else's groups"));
        assertNull(GroupDirectoryProvider.directoryOf(cfg, "corp"));
    }

    @Test
    void lineBreaksAndSecretReferencesAreRefusedButOtherBracesAreKept() throws Exception {
        for (String filter : List.of("(uid={0})\nldap.allow-insecure=true", "(uid=\r{0})", "(uid={0})${ENV:X}",
                "(uid={0}${file:/etc/passwd})")) {
            SecurityConfigDTO cfg = oidcWithPart();
            cfg.groupDirectory.userSearchFilter = filter;
            assertNotNull(GroupDirectoryProvider.saveProblems(cfg, false, false).get("groupDirectory.userSearchFilter"),
                    filter);
            assertNull(GroupDirectoryProvider.directoryOf(cfg, "corp"), filter);
        }
        // Not Trino's secrets syntax, and the file never goes through Helm's templates: kept as written.
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory.bindPassword = "a${b}c{{ .x }}";
        assertTrue(GroupDirectoryProvider.saveProblems(cfg, false, false).isEmpty());
        assertEquals("a${b}c{{ .x }}", read(GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(cfg, "c"),
                null, GroupDirectoryProvider.Chart.of(DEF))).getProperty("ldap.admin-password"));
    }

    @Test
    void aPasswordWithALineBreakIsRefusedWithoutBeingQuoted() {
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory.bindPassword = "Secret-1\nldap.allow-insecure=true";
        String reason = GroupDirectoryProvider.saveProblems(cfg, false, false).get("groupDirectory.bindPassword");
        assertTrue(reason.contains("line break"), reason);
        assertFalse(reason.contains("Secret-1"));
        assertFalse(GroupDirectoryProvider.select(cfg, "corp").problem().contains("Secret-1"));
    }

    @Test
    void aBlankPartIsEmptiedAtSaveAndATickedOneKeepsOnlyTheTick() {
        // What the page sends when the five text fields were cleared: every field, blank ones included.
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory.url = "";
        cfg.groupDirectory.bindDn = "";
        cfg.groupDirectory.bindPassword = "";
        cfg.groupDirectory.userBaseDn = "";
        cfg.groupDirectory.userSearchFilter = "";
        cfg.groupDirectory.groupNameAttribute = "";
        GroupDirectoryProvider.normalizeForSave(cfg);
        assertNull(cfg.groupDirectory);

        SecurityConfigDTO ticked = ldapSignIn();
        ticked.groupDirectory = oidcWithPart().groupDirectory;
        ticked.groupDirectory.sameAsSignIn = true;
        GroupDirectoryProvider.normalizeForSave(ticked);
        assertEquals(Boolean.TRUE, ticked.groupDirectory.sameAsSignIn);
        assertNull(ticked.groupDirectory.url);
        assertNull(ticked.groupDirectory.bindPassword);
        assertTrue(GroupDirectoryProvider.saveProblems(ticked, false, true).isEmpty());
        ticked.ldap.userSearchFilter = "(objectClass=person)";
        assertTrue(GroupDirectoryProvider.saveProblems(ticked, false, true).get("groupDirectory.sameAsSignIn")
                .contains("{0}"));
    }

    @Test
    void aGroupProviderOfTheOperatorsOwnIsNeverReplaced() {
        for (Map<String, Object> values : List.of(
                Map.<String, Object>of("auth", Map.of("groups", "admins:alice")),
                Map.<String, Object>of("auth", Map.of("groupsAuthSecret", "my-groups")),
                Map.<String, Object>of("coordinator", Map.of("additionalConfigFiles",
                        Map.of("group-provider.properties", "group-provider.name=file"))),
                // as KDPS's values expansion leaves a dotted file name
                Map.<String, Object>of("coordinator", Map.of("additionalConfigFiles",
                        Map.of("group-provider", Map.of("properties", "group-provider.name=file")))),
                Map.<String, Object>of("coordinator", Map.of("secretMounts", List.of(Map.of("name", "mine",
                        "secretName", "mine", "path", "/etc/trino/group-provider.properties")))),
                // The chart's three other mount lists (1276-10).
                Map.<String, Object>of("coordinator", Map.of("configMounts", List.of(Map.of("name", "mine",
                        "configMap", "mine", "path", "/etc/trino/group-provider.properties")))),
                Map.<String, Object>of("secretMounts", List.of(Map.of("name", "mine", "secretName", "mine",
                        "path", "/etc/trino/group-provider.properties"))),
                Map.<String, Object>of("configMounts", List.of(Map.of("name", "mine", "configMap", "mine",
                        "path", "/etc/trino/group-provider.properties"))))) {
            Store store = new Store();
            Map<String, Object> copy = new LinkedHashMap<>(values);
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> deploy(oidcWithPart(), copy, Map.of(), store), values::toString);
            assertTrue(e.getMessage().contains("Trino takes groups from one provider only"), e.getMessage());
            // Review 11, R9-6: the field (the chart value) and the steps to go back to are named.
            assertTrue(e.getMessage().contains(" in the chart values)"), e.getMessage());
            // Review 16, R11-7: the step as it is titled in an install and in Upgrade / Config, the panel as titled.
            assertTrue(e.getMessage().contains("(" + GroupDirectoryProvider.PROFILE_STEP + ")")
                    && e.getMessage().contains("(Global Security page)"), e.getMessage());
            assertTrue(e.getMessage().contains("'Upgrade – General' in Upgrade / Config"), e.getMessage());
            assertTrue(e.getMessage().contains("'values.yaml preview' panel beside the wizard, Editor view"),
                    e.getMessage());
            assertTrue(store.secrets.isEmpty(), "nothing written");
        }
        Store store = new Store();
        assertThrows(IllegalArgumentException.class, () -> deploy(oidcWithPart(), new LinkedHashMap<>(),
                Map.of("auth.groups", "admins:alice"), store));
        assertThrows(IllegalArgumentException.class, () -> deploy(oidcWithPart(), new LinkedHashMap<>(),
                Map.of("coordinator.secretMounts[0].name", "x"), store));
    }

    @Test
    void aSecretOfThatNameKdpsDidNotWriteIsNeverReplaced() {
        Store store = new Store();
        String name = GroupDirectoryProvider.secretName(RELEASE);
        store.secrets.put(name, new SecretBuilder().withNewMetadata().withName(name).endMetadata().build());
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> deploy(oidcWithPart(), new LinkedHashMap<>(), Map.of(), store));
        assertTrue(e.getMessage().contains("KDPS did not write it"), e.getMessage());
        assertTrue(e.getMessage().contains("(" + GroupDirectoryProvider.PROFILE_STEP + ")"), e.getMessage());
        // Nor removed when there is no directory.
        deploy(null, new LinkedHashMap<>(), Map.of(), store);
        assertNotNull(store.secrets.get(name));
    }

    // ----- the file -----

    @Test
    void theFileUsesTrino484NamesAndReadsBackAsGiven() throws Exception {
        SecurityConfigDTO cfg = oidcWithPart();
        cfg.groupDirectory.bindPassword = " P\\ass:=#é";
        String file = GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(cfg, "p"), null,
                GroupDirectoryProvider.Chart.of(DEF));
        Properties p = read(file);
        assertEquals(Map.of(
                "group-provider.name", "ldap",
                "ldap.url", "ldaps://ipa.example.com:636",
                "ldap.admin-user", "uid=reader,cn=users,cn=accounts,dc=example,dc=com",
                "ldap.admin-password", " P\\ass:=#é",
                "ldap.user-base-dn", "cn=users,cn=accounts,dc=example,dc=com",
                "ldap.user-search-filter", "(uid={0})",
                "ldap.use-group-filter", "false",
                "ldap.user-member-of-attribute", "memberOf",
                "ldap.group-name-attribute", "cn"), new LinkedHashMap<>(p));
        assertFalse(file.contains("allow-insecure"));
        assertTrue(file.chars().allMatch(c -> c < 0x7f), "ASCII only");
    }

    @Test
    void theTruststoreTheChartMakesJavasDefaultIsNotNamedInTheFile() throws Exception {
        // What KDPS gives a release with a truststore (TrustBundleService#releaseTruststoreOverrides): JKS, which the
        // chart also names with -Djavax.net.ssl.trustStore on the coordinator. Named in the file, Trino 484 used its own
        // LDAP socket factory and every lookup failed on JDK 25 ("SSLContext was not set").
        Map<String, String> kdps = Map.of("global.security.tls.enabled", "true",
                "global.security.tls.truststore.enabled", "true",
                "global.security.tls.truststoreSecret", "trino-truststore",
                "global.security.tls.truststoreKey", "truststore.jks",
                "global.security.tls.truststorePasswordKey", "truststore.password");
        GroupDirectoryProvider.Truststore jks = GroupDirectoryProvider.truststore(new LinkedHashMap<>(), kdps);
        assertTrue(jks.jvmDefault());
        String file = GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(oidcWithPart(), "p"), jks,
                GroupDirectoryProvider.Chart.of(DEF));
        assertFalse(file.contains("ldap.ssl."), file);
        assertEquals(file, GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(oidcWithPart(), "p"), null,
                GroupDirectoryProvider.Chart.of(DEF)), "the same file as without a truststore");
        // A variable name of the operator's no longer matters there, and is not refused.
        Map<String, String> renamed = new LinkedHashMap<>(kdps);
        renamed.put("global.security.tls.env.pathEnv", "BAD NAME");
        assertTrue(GroupDirectoryProvider.truststore(new LinkedHashMap<>(), renamed).jvmDefault());

        // The deploy says, in the step's log, what the certificate is checked against.
        Store store = new Store();
        Map<String, Object> values = new LinkedHashMap<>();
        GroupDirectoryProvider.Outcome outcome = deploy(oidcWithPart(), values, kdps, store);
        assertFalse(store.file().contains("ldap.ssl."), store.file());
        assertTrue(outcome.note().contains("checked against this Trino's truststore"), outcome.note());
    }

    @Test
    void aPemTruststoreIsNamedThroughItsVariableWithoutPassword() throws Exception {
        // In PEM the chart mounts ca.crt while its -Djavax.net.ssl.trustStore still names the JKS path, where nothing
        // is mounted: the two differ, and the file names the mounted one.
        Map<String, Object> tls = new LinkedHashMap<>(Map.of("enabled", true, "truststoreSecret", "trino-truststore",
                "truststore", new LinkedHashMap<>(Map.of("enabled", true, "format", "pem"))));
        Map<String, Object> values = new LinkedHashMap<>(Map.of("global", Map.of("security", Map.of("tls", tls))));
        GroupDirectoryProvider.Truststore pem = GroupDirectoryProvider.truststore(values,
                Map.of("global.security.tls.env.pathEnv", "CA_PATH"));
        assertEquals(new GroupDirectoryProvider.Truststore("CA_PATH", null, false), pem);
        Properties p = read(GroupDirectoryProvider.content(GroupDirectoryProvider.directoryOf(oidcWithPart(), "p"),
                pem, GroupDirectoryProvider.Chart.of(DEF)));
        assertEquals("${ENV:CA_PATH}", p.getProperty("ldap.ssl.truststore.path"));
        assertNull(p.getProperty("ldap.ssl.truststore.password"));

        assertNull(GroupDirectoryProvider.truststore(values, Map.of("global.security.tls.enabled", "false")));
        IllegalArgumentException badName = assertThrows(IllegalArgumentException.class,
                () -> GroupDirectoryProvider.truststore(values, Map.of("global.security.tls.env.pathEnv", "BAD NAME")));
        assertTrue(badName.getMessage().contains("from global.security.tls.env.pathEnv in the chart values"),
                badName.getMessage());
    }

    // ----- the deploy -----

    @Test
    void theDeployWritesTheSecretMountsItOnTheCoordinatorAfterTheOperatorsAndAnnotatesThePod() throws Exception {
        Store store = new Store();
        Map<String, Object> theirs = new LinkedHashMap<>(Map.of("name", "extra", "secretName", "extra",
                "path", "/etc/extra"));
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("coordinator", new LinkedHashMap<>(Map.of("secretMounts", new ArrayList<>(List.of(theirs)),
                "annotations", new LinkedHashMap<>(Map.of("team", "data")))));
        values.put("server.config.path", "/etc/trino/");

        GroupDirectoryProvider.Outcome outcome = deploy(oidcWithPart(), values, Map.of(), store);

        Secret secret = store.secrets.get("trino-kdps-group-provider");
        assertEquals(KdpsReleaseObjects.labels(RELEASE), secret.getMetadata().getLabels());
        assertEquals(NS, secret.getMetadata().getAnnotations().get(KdpsReleaseObjects.ANNOTATION_NAMESPACE));
        assertEquals(PASSWORD, read(store.file()).getProperty("ldap.admin-password"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> mounts = (List<Map<String, Object>>) at(values, "coordinator.secretMounts");
        assertEquals(2, mounts.size());
        assertEquals(theirs, mounts.get(0), "the operator's first, unchanged");
        assertEquals(Map.of("name", "kdps-group-provider", "secretName", "trino-kdps-group-provider",
                "path", "/etc/trino/group-provider.properties", "subPath", "group-provider.properties"), mounts.get(1));
        @SuppressWarnings("unchecked")
        Map<String, Object> annotations = (Map<String, Object>) at(values, "coordinator.annotations");
        assertEquals("data", annotations.get("team"));
        String revision = new String(Base64.getDecoder().decode(secret.getData().get("revision")),
                StandardCharsets.UTF_8);
        assertEquals(revision, annotations.get(GroupDirectoryProvider.ANNOTATION));
        assertFalse(values.toString().contains(PASSWORD), "never in the values");
        assertFalse(outcome.note().contains(PASSWORD));
        assertTrue(outcome.note().contains("No truststore is mounted"), outcome.note());
    }

    @Test
    void theSameFileKeepsItsRevisionAndAChangedPasswordRestartsTheCoordinator() {
        Store store = new Store();
        Map<String, Object> first = new LinkedHashMap<>();
        deploy(oidcWithPart(), first, Map.of(), store);
        Object revision = at(first, "coordinator.annotations").toString();

        // Deployed again with the values Helm kept (KDPS's entries in them): one mount, the same revision, no write.
        Map<String, Object> again = new LinkedHashMap<>(first);
        deploy(oidcWithPart(), again, Map.of(), store);
        assertEquals(1, ((List<?>) at(again, "coordinator.secretMounts")).size());
        assertEquals(revision, at(again, "coordinator.annotations").toString());
        assertEquals(1, store.writes);

        SecurityConfigDTO changed = oidcWithPart();
        changed.groupDirectory.bindPassword = "Another-Pass-4";
        Map<String, Object> third = new LinkedHashMap<>(again);
        deploy(changed, third, Map.of(), store);
        assertNotEquals(revision, at(third, "coordinator.annotations").toString());
        assertEquals(2, store.writes);
    }

    @Test
    void withoutADirectoryNothingChangesAndAnEarlierProviderIsTakenOut() {
        Store store = new Store();
        Map<String, Object> plain = new LinkedHashMap<>(Map.of("coordinator.annotations.team", "data"));
        GroupDirectoryProvider.Outcome none = deploy(null, plain, Map.of(), store);
        assertNull(none.note());
        assertEquals(Map.of("coordinator.annotations.team", "data"), plain, "values left exactly as given");

        Map<String, Object> values = new LinkedHashMap<>();
        deploy(oidcWithPart(), values, Map.of(), store);
        SecurityConfigDTO emptied = oidcWithPart();
        emptied.groupDirectory = null;
        GroupDirectoryProvider.Outcome removed = deploy(emptied, values, Map.of(), store);
        assertFalse(store.secrets.isEmpty(), "kept until the release no longer mounts it (1276-5)");
        assertTrue(removed.secretToDelete());
        assertEquals(List.of(), at(values, "coordinator.secretMounts"));
        assertEquals(Map.of(), at(values, "coordinator.annotations"));
        assertTrue(removed.note().contains("no longer reads"), removed.note());
        // Helm returned (or Flux is ready) with values that no longer mount it: now it goes.
        assertTrue(GroupDirectoryProvider.sweep(DEF, NS, RELEASE, values, store));
        assertTrue(store.secrets.isEmpty());
    }

    @Test
    void theSweepLeavesASecretTheReleaseStillMountsOrKdpsDidNotWrite() {
        Store store = new Store();
        Map<String, Object> values = new LinkedHashMap<>();
        deploy(oidcWithPart(), values, Map.of(), store);
        // A failed or rolled-back upgrade: what runs still mounts it.
        assertFalse(GroupDirectoryProvider.sweep(DEF, NS, RELEASE, values, store));
        assertFalse(store.secrets.isEmpty());

        Store theirs = new Store();
        String name = GroupDirectoryProvider.secretName(RELEASE);
        theirs.secrets.put(name, new SecretBuilder().withNewMetadata().withName(name).endMetadata().build());
        assertFalse(GroupDirectoryProvider.sweep(DEF, NS, RELEASE, Map.of(), theirs));
        assertNotNull(theirs.secrets.get(name));
    }

    @Test
    void staticGroupsOfTheChartAreASourceKdpsLeavesAlone() {
        assertTrue(GroupDirectoryProvider.staticGroups(DEF, Map.of("auth", Map.of("groups", "admins:alice")), Map.of()));
        assertTrue(GroupDirectoryProvider.staticGroups(DEF, Map.of(), Map.of("auth.groupsAuthSecret", "g")));
        assertFalse(GroupDirectoryProvider.staticGroups(DEF, Map.of("coordinator", Map.of("annotations",
                Map.of("a", "b"))), Map.of()));
    }

    @Test
    void aDryRunWritesNothing() {
        Store store = new Store();
        Map<String, Object> values = new LinkedHashMap<>();
        GroupDirectoryProvider.apply(DEF, GroupDirectoryProvider.directoryOf(oidcWithPart(), "p"), NS, RELEASE,
                values, Map.of(), store, false);
        assertTrue(store.secrets.isEmpty());
        assertEquals(1, ((List<?>) at(values, "coordinator.secretMounts")).size(), "the dry run renders the mount");
    }
}
