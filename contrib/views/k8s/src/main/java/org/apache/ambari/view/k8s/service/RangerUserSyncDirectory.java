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

import io.fabric8.kubernetes.api.model.Secret;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Ranger UserSync of a KDPS Ranger reads users and groups from the directory of the release's security profile: the
 * same directory Trino reads groups from ({@link GroupDirectoryProvider#select}), its "Directory for groups", or its
 * LDAP sign-in directory when that part has the tick "Same directory as sign-in". The KDPS Ranger and the platform
 * context's Ranger then hold the same people when both sync from that directory, which the policy syncer checks.
 *
 * <p>The directory becomes the chart's {@code usersync.ldap.*} values: its user filter, which looks one person up
 * ({@code (uid={0})}), lists everyone ({@code (uid=*)}), its attribute names the user, and the groups are those of the
 * person's member-of attribute (group search off), as for Trino. The bind password is kept in a Secret of the release
 * namespace that KDPS writes and labels as the release's ({@code <release>-kdps-usersync}, removed with the release);
 * the chart reads it from there ({@code usersync.ldap.bindPasswordSecret}), never through the values or a ConfigMap.
 * UserSync's pod carries the Secret's revision ({@code usersync.directoryRevision}): a new password restarts it.</p>
 *
 * <p>Turned on by the definition's {@code rangerUserSync} ({@code enabledValue}: the chart value that switches UserSync
 * on, {@code usersync.enabled} by default).</p>
 */
final class RangerUserSyncDirectory {

    /** The Secret key holding the bind password. */
    static final String PASSWORD_KEY = "bind-password";
    /** The Secret key holding the revision UserSync's pod carries. */
    static final String REVISION_KEY = "revision";

    private static final Pattern FILTER_ATTRIBUTE = Pattern.compile("\\(\\s*([A-Za-z][A-Za-z0-9_-]*)\\s*=\\s*\\{0}\\s*\\)");
    private static final SecureRandom RANDOM = new SecureRandom();

    private RangerUserSyncDirectory() {
    }

    /** The Secret KDPS writes for a release. */
    static String secretName(String release) {
        return release + "-kdps-usersync";
    }

    /** What a deploy does: a sentence for the step's log, {@code null} for nothing to say. */
    record Outcome(String note) {
    }

    /** Whether the release turns UserSync on: an override wins over the values. */
    static boolean enabled(Map<String, Object> def, Map<String, Object> values, Map<String, String> overrides) {
        String path = def == null || def.get("enabledValue") == null ? "usersync.enabled"
                : String.valueOf(def.get("enabledValue"));
        if (overrides != null && overrides.containsKey(path)) {
            return "true".equalsIgnoreCase(String.valueOf(overrides.get(path)).trim());
        }
        Object value = GroupDirectoryProvider.value(HelmService.expandDotPaths(values == null ? Map.of() : values),
                Map.of(), path);
        return value != null && "true".equalsIgnoreCase(String.valueOf(value).trim());
    }

    /** The filter listing every person: the profile's lookup filter with {@code {0}} replaced by {@code *}. */
    static String listFilter(String lookupFilter) {
        if (lookupFilter == null || lookupFilter.isBlank()) return "";
        return lookupFilter.trim().replace("{0}", "*");
    }

    /** The attribute naming a person: the one the lookup filter compares with {@code {0}}, else {@code uid}. */
    static String userNameAttribute(String lookupFilter) {
        if (lookupFilter != null) {
            Matcher m = FILTER_ATTRIBUTE.matcher(lookupFilter);
            if (m.find()) return m.group(1);
        }
        return "uid";
    }

    /** The chart values UserSync gets from the directory (the password excepted: see the class). */
    static Map<String, String> values(GroupDirectoryProvider.Directory directory, String secretName, String revision) {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("usersync.source", "ldap");
        out.put("usersync.ldap.url", directory.url());
        out.put("usersync.ldap.bindDn", directory.bindDn());
        out.put("usersync.ldap.searchBase", directory.userBaseDn());
        out.put("usersync.ldap.userSearchBase", directory.userBaseDn());
        out.put("usersync.ldap.userSearchFilter", listFilter(directory.userSearchFilter()));
        out.put("usersync.ldap.userNameAttribute", userNameAttribute(directory.userSearchFilter()));
        out.put("usersync.ldap.userGroupNameAttribute", "memberof,ismemberof");
        out.put("usersync.ldap.groupSearchEnabled", "false");
        out.put("usersync.ldap.groupNameAttribute", directory.groupNameAttribute());
        out.put("usersync.ldap.bindPasswordSecret.name", secretName);
        out.put("usersync.ldap.bindPasswordSecret.key", PASSWORD_KEY);
        out.put("usersync.directoryRevision", revision);
        return out;
    }

    /**
     * Before the chart is installed or committed: UserSync's directory as the security profile now gives it, written
     * into the overrides; the Secret only when {@code write} (not by a dry run).
     *
     * @param def          the definition's {@code rangerUserSync}
     * @param selection    the profile's directory ({@link GroupDirectoryProvider#select})
     * @param profileName  the profile's name, for the messages
     * @param overrides    the overrides applied on top of the values, changed in place
     * @throws IllegalArgumentException when UserSync is on and the profile gives no directory
     * @throws IllegalStateException    when a Secret of that name exists that KDPS did not write for the release
     */
    static Outcome apply(Map<String, Object> def, GroupDirectoryProvider.Selection selection, String profileName,
                         String namespace, String release, Map<String, Object> values, Map<String, String> overrides,
                         GroupDirectoryProvider.Store store, boolean write) {
        if (!enabled(def, values, overrides)) {
            return new Outcome(null);
        }
        GroupDirectoryProvider.Directory directory = selection == null ? null : selection.directory();
        if (directory == null) {
            String why = selection != null && selection.problem() != null ? " " + selection.problem() : "";
            throw new IllegalArgumentException("UserSync is on, but the security profile"
                    + (profileName == null || profileName.isBlank() ? "" : " '" + profileName + "'")
                    + " gives no directory to read users and groups from: fill its 'Directory for groups', or tick"
                    + " 'Same directory as sign-in' on an LDAP profile (" + GroupDirectoryProvider.PROFILE_STEP
                    + "), or turn UserSync off." + why);
        }
        String secretName = secretName(release);
        Secret existing = store.get(secretName);
        boolean ours = existing != null && KdpsReleaseObjects.ofRelease(existing.getMetadata(), namespace, release);
        if (existing != null && !ours) {
            throw new IllegalStateException("A Secret " + secretName + " already exists in " + namespace + " and KDPS"
                    + " did not write it for this release: KDPS does not replace it. Rename or delete it, then deploy"
                    + " again, or turn UserSync off.");
        }
        String password = directory.bindPassword() == null ? "" : directory.bindPassword();
        String revision = ours ? sameRevision(existing, password) : null;
        boolean unchanged = revision != null;
        if (revision == null) {
            byte[] bytes = new byte[8];
            RANDOM.nextBytes(bytes);
            revision = HexFormat.of().formatHex(bytes);
        }
        if (write && !unchanged) {
            Map<String, byte[]> data = new LinkedHashMap<>();
            data.put(PASSWORD_KEY, password.getBytes(StandardCharsets.UTF_8));
            data.put(REVISION_KEY, revision.getBytes(StandardCharsets.UTF_8));
            store.write(secretName, data, KdpsReleaseObjects.labels(release), KdpsReleaseObjects.annotations(namespace));
        }
        overrides.putAll(values(directory, secretName, revision));
        StringBuilder note = new StringBuilder("UserSync reads users and groups from the security profile's ")
                .append(directory.fromSignIn() ? "sign-in directory" : "directory for groups")
                .append(" (Secret ").append(secretName).append(unchanged ? ", unchanged)." : ").");
        if (directory.url().toLowerCase(java.util.Locale.ROOT).startsWith("ldap://")) {
            note.append(" ⚠ Its address is a plain ldap:// one: the bind password travels unencrypted.");
        }
        return new Outcome(note.toString());
    }

    /** The revision kept in the release's Secret when it holds the same password, else {@code null}. */
    private static String sameRevision(Secret existing, String password) {
        Map<String, String> data = existing.getData();
        if (data == null) return null;
        String held = data.get(PASSWORD_KEY);
        String revision = data.get(REVISION_KEY);
        if (held == null || revision == null) return null;
        byte[] heldBytes = Base64.getDecoder().decode(held);
        if (!java.security.MessageDigest.isEqual(heldBytes, password.getBytes(StandardCharsets.UTF_8))) return null;
        return new String(Base64.getDecoder().decode(revision), StandardCharsets.UTF_8);
    }
}
