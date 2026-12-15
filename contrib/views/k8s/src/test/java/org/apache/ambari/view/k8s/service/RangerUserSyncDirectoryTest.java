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

import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Ranger UserSync of a KDPS Ranger reads the security profile's directory: what the chart gets, and what is refused. */
class RangerUserSyncDirectoryTest {

    private static final String NS = "ranger-ns";
    private static final String RELEASE = "ranger-kdps";
    private static final Map<String, Object> DEF = Map.of("enabledValue", "usersync.enabled");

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

        String password() {
            Secret s = secrets.get(RangerUserSyncDirectory.secretName(RELEASE));
            return new String(Base64.getDecoder().decode(s.getData().get(RangerUserSyncDirectory.PASSWORD_KEY)),
                    StandardCharsets.UTF_8);
        }
    }

    private static GroupDirectoryProvider.Selection directory(String password) {
        return new GroupDirectoryProvider.Selection(new GroupDirectoryProvider.Directory("ldaps://ipa.example.com:636",
                "uid=svc,cn=users,dc=example,dc=com", password, "cn=users,cn=accounts,dc=example,dc=com",
                "(&(objectClass=person)(uid={0}))", "cn", false), null);
    }

    private static Map<String, Object> usersyncOn() {
        Map<String, Object> values = new LinkedHashMap<>();
        values.put("usersync", new LinkedHashMap<>(Map.of("enabled", true)));
        return values;
    }

    @Test
    void theLookupFilterBecomesAListingFilterAndNamesTheUserAttribute() {
        assertEquals("(&(objectClass=person)(uid=*))", RangerUserSyncDirectory.listFilter("(&(objectClass=person)(uid={0}))"));
        assertEquals("uid", RangerUserSyncDirectory.userNameAttribute("(&(objectClass=person)(uid={0}))"));
        assertEquals("sAMAccountName", RangerUserSyncDirectory.userNameAttribute("(sAMAccountName={0})"));
        assertEquals("uid", RangerUserSyncDirectory.userNameAttribute("(objectClass=person)"));
        assertEquals("", RangerUserSyncDirectory.listFilter(null));
    }

    @Test
    void usersyncOffChangesNothing() {
        Store store = new Store();
        Map<String, String> overrides = new LinkedHashMap<>();
        RangerUserSyncDirectory.Outcome out = RangerUserSyncDirectory.apply(DEF, directory("pw"), "dev", NS, RELEASE,
                new LinkedHashMap<>(), overrides, store, true);
        assertNull(out.note());
        assertTrue(overrides.isEmpty());
        assertEquals(0, store.writes);
    }

    @Test
    void usersyncOnReadsTheProfileDirectoryAndKeepsThePasswordInASecret() {
        Store store = new Store();
        Map<String, String> overrides = new LinkedHashMap<>();
        RangerUserSyncDirectory.Outcome out = RangerUserSyncDirectory.apply(DEF, directory("s3cret"), "dev", NS, RELEASE,
                usersyncOn(), overrides, store, true);
        assertEquals("ldap", overrides.get("usersync.source"));
        assertEquals("ldaps://ipa.example.com:636", overrides.get("usersync.ldap.url"));
        assertEquals("(&(objectClass=person)(uid=*))", overrides.get("usersync.ldap.userSearchFilter"));
        assertEquals("uid", overrides.get("usersync.ldap.userNameAttribute"));
        assertEquals("false", overrides.get("usersync.ldap.groupSearchEnabled"));
        assertEquals(RangerUserSyncDirectory.secretName(RELEASE), overrides.get("usersync.ldap.bindPasswordSecret.name"));
        assertFalse(overrides.containsValue("s3cret"), "the password never goes to the overrides");
        assertEquals("s3cret", store.password());
        assertEquals(KdpsReleaseObjects.labels(RELEASE),
                store.secrets.get(RangerUserSyncDirectory.secretName(RELEASE)).getMetadata().getLabels());
        assertTrue(out.note().contains("directory for groups"), out.note());
    }

    @Test
    void theSamePasswordKeepsTheRevisionAndANewOneRestartsUserSync() {
        Store store = new Store();
        Map<String, String> first = new LinkedHashMap<>();
        RangerUserSyncDirectory.apply(DEF, directory("one"), "dev", NS, RELEASE, usersyncOn(), first, store, true);
        Map<String, String> again = new LinkedHashMap<>();
        RangerUserSyncDirectory.apply(DEF, directory("one"), "dev", NS, RELEASE, usersyncOn(), again, store, true);
        assertEquals(1, store.writes, "the same password is not written again");
        assertEquals(first.get("usersync.directoryRevision"), again.get("usersync.directoryRevision"));
        Map<String, String> changed = new LinkedHashMap<>();
        RangerUserSyncDirectory.apply(DEF, directory("two"), "dev", NS, RELEASE, usersyncOn(), changed, store, true);
        assertEquals(2, store.writes);
        assertNotEquals(first.get("usersync.directoryRevision"), changed.get("usersync.directoryRevision"));
        assertEquals("two", store.password());
    }

    @Test
    void aDryRunWritesNothing() {
        Store store = new Store();
        Map<String, String> overrides = new LinkedHashMap<>();
        RangerUserSyncDirectory.apply(DEF, directory("pw"), "dev", NS, RELEASE, usersyncOn(), overrides, store, false);
        assertEquals(0, store.writes);
        assertEquals("ldap", overrides.get("usersync.source"));
    }

    @Test
    void usersyncOnWithoutADirectoryIsRefusedWithWhatToDo() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> RangerUserSyncDirectory.apply(
                DEF, new GroupDirectoryProvider.Selection(null, null), "dev", NS, RELEASE, usersyncOn(),
                new LinkedHashMap<>(), new Store(), false));
        assertTrue(e.getMessage().contains("Directory for groups"), e.getMessage());
        assertTrue(e.getMessage().contains("turn UserSync off"), e.getMessage());
    }

    @Test
    void anOverrideTurningUserSyncOnCounts() {
        Map<String, String> overrides = new LinkedHashMap<>(Map.of("usersync.enabled", "true"));
        assertTrue(RangerUserSyncDirectory.enabled(DEF, new LinkedHashMap<>(), overrides));
        assertFalse(RangerUserSyncDirectory.enabled(DEF, usersyncOn(), Map.of("usersync.enabled", "false")));
    }

    @Test
    void aSecretKdpsDidNotWriteIsNotReplaced() {
        Store store = new Store();
        store.secrets.put(RangerUserSyncDirectory.secretName(RELEASE), new SecretBuilder()
                .withMetadata(new ObjectMetaBuilder().withName(RangerUserSyncDirectory.secretName(RELEASE)).build())
                .withData(Map.of()).build());
        assertThrows(IllegalStateException.class, () -> RangerUserSyncDirectory.apply(DEF, directory("pw"), "dev", NS,
                RELEASE, usersyncOn(), new LinkedHashMap<>(), store, true));
    }
}
