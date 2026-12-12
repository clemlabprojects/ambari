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

package org.apache.ambari.server.serveraction.ranger;

import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.ambari.server.AmbariException;
import org.apache.ambari.server.actionmanager.HostRoleStatus;
import org.apache.ambari.server.agent.CommandReport;
import org.apache.ambari.server.controller.AmbariManagementController;
import org.apache.ambari.server.serveraction.AbstractServerAction;
import org.apache.ambari.server.state.Cluster;
import org.apache.ambari.server.state.Clusters;
import org.apache.ambari.server.state.Config;
import org.apache.ambari.server.utils.SecretReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.inject.Inject;

/**
 * Ambari server-side action that grants a user read/other access on a Ranger
 * service repository, idempotently. It mirrors {@link CreateRangerServiceServerAction}'s
 * mechanism: the action runs inside the Ambari server JVM where {@code ranger-env}
 * holds the (decrypted) Ranger admin credentials, so callers (e.g. the KDPS k8s view)
 * never need to know the Ranger admin password.
 *
 * <p>Generic by design — it is NOT specific to Atlas. The caller supplies the target
 * service repo, the user, the access types, and the resource map; this action:
 * <ol>
 *   <li>ensures the user exists in Ranger (xusers) — Ranger rejects policies that
 *       reference unknown users;</li>
 *   <li>grants the access by either (a) appending a policy item to an existing policy
 *       that already owns the same resource scope, or (b) creating a new policy. Ranger
 *       refuses two policies with identical resources (error code 3010); when that
 *       happens on create, the conflicting policy name is parsed from the error and the
 *       grant is appended to it instead. Idempotent: re-running is a no-op when the user
 *       already has the access.</li>
 * </ol>
 *
 * <p>Command parameters (all strings):
 * <ul>
 *   <li>{@code clusterName} (required) — Ambari cluster name</li>
 *   <li>{@code rangerServiceName} (required) — target Ranger service repo (e.g. {@code <cluster>_atlas})</li>
 *   <li>{@code userName} (required) — user to grant</li>
 *   <li>{@code accessTypes} (required) — comma-separated access types (e.g. {@code entity-read})</li>
 *   <li>{@code resourcesJson} (required) — JSON object of resourceKey → array of values
 *       (e.g. {@code {"entity-type":["*"],"entity-classification":["*"],"entity":["*"]}})</li>
 *   <li>{@code policyNameHint} (required) — name to use if a new policy must be created</li>
 *   <li>{@code policyDescription} (optional)</li>
 *   <li>{@code timeoutSeconds} (optional, default 45) — propagation-poll budget</li>
 *   <li>{@code revoke} (optional, default {@code false}) — take the access back instead of
 *       granting it, see below</li>
 *   <li>{@code ownedPolicyOnly} (optional, default {@code false}, revoke only) — take the access back
 *       from the policy named {@code policyNameHint} only</li>
 * </ul>
 *
 * <p>Revoke mode removes the access types from the user (and groups) in every allow policy of the
 * service whose resources are exactly {@code resourcesJson}; whoever else a policy item names keeps
 * what it had. A policy named {@code policyNameHint} that grants nothing afterwards is deleted, so
 * that a later grant under that name starts from the resources it asks for rather than appending to
 * the old, wider ones. No user or group is created in this mode.
 *
 * <p>With {@code serviceAdmins=true} the action makes {@code userNames} and {@code groups} (comma-separated) the
 * administrators of the service ({@link RangerServiceAdmins}) and takes that status back from {@code revokeUserNames}
 * and {@code revokeGroups}; only {@code clusterName} and {@code rangerServiceName} are required then. Its structured
 * output lists the users and groups it added ({@code addedUsers}, {@code addedGroups}).
 *
 * <p>With {@code namedPolicies} (a JSON array of policies, see {@link RangerNamedPolicies}) and/or
 * {@code removeNamedPolicies} (a JSON array of names) the action keeps those policies of {@code rangerServiceName} by
 * their name: created when missing, updated when different, left alone when equal, deleted when asked; with
 * {@code serviceType} the service must be of that type. No other policy is read or changed.
 *
 * <p>With {@code ownedPolicyOnly} the revoke leaves every other policy alone. It is for an account that
 * also holds access of its own over the same resources, such as a service user listed in the
 * repository's default policies: whether a grant there came from the caller cannot be told, so it
 * is kept.
 */
public class EnsureRangerPolicyServerAction extends AbstractServerAction {

    private static final Logger LOG = LoggerFactory.getLogger(EnsureRangerPolicyServerAction.class);

    /** Parses the conflicting policy name out of Ranger's "matching resource" (code 3010) error. */
    private static final Pattern POLICY_NAME_IN_ERROR =
            Pattern.compile("policy-name=\\[(.*?)\\]");

    /**
     * Policies asked for per call when listing a service. Kept under Ranger's default page size
     * ({@code ranger.db.maxrows.default}, 200) so a short page reliably means the last one.
     */
    private static final int POLICY_PAGE_SIZE = 100;

    /** Every list of policy items a Ranger policy carries; a policy with all of them empty grants nothing. */
    private static final String[] ALL_ITEM_KEYS = {"policyItems", "denyPolicyItems", "allowExceptions",
            "denyExceptions", "dataMaskPolicyItems", "rowFilterPolicyItems"};

    @Inject
    private AmbariManagementController managementController;

    @Override
    public CommandReport execute(ConcurrentMap<String, Object> requestSharedDataContext)
            throws AmbariException {

        Map<String, String> commandParameters = getCommandParameters();
        if (commandParameters == null) {
            commandParameters = Map.of();
        }

        String clusterName       = trimToNull(commandParameters.get("clusterName"));
        String rangerServiceName = trimToNull(commandParameters.get("rangerServiceName"));
        String userName          = trimToNull(commandParameters.get("userName"));
        String accessTypes       = trimToNull(commandParameters.get("accessTypes"));
        String resourcesJson     = trimToNull(commandParameters.get("resourcesJson"));
        String policyNameHint    = trimToNull(commandParameters.get("policyNameHint"));
        String policyDescription = trimToNull(commandParameters.get("policyDescription"));
        long timeoutMs           = parseLong(commandParameters.get("timeoutSeconds"), 45L) * 1000L;
        // Policy shape: 0 = access (default), 1 = data masking, 2 = row filtering.
        GrantSpec spec = new GrantSpec();
        spec.policyType        = (int) parseLong(commandParameters.get("policyType"), 0L);
        spec.maskType          = trimToNull(commandParameters.get("maskType"));
        spec.maskConditionExpr = trimToNull(commandParameters.get("maskConditionExpr"));
        spec.maskValueExpr     = trimToNull(commandParameters.get("maskValueExpr"));
        spec.rowFilterExpr     = trimToNull(commandParameters.get("rowFilterExpr"));
        spec.groups            = splitCsv(trimToNull(commandParameters.get("groups")));
        if (accessTypes == null && spec.policyType != 0) {
            accessTypes = "select";
        }
        boolean revoke = Boolean.parseBoolean(trimToNull(commandParameters.get("revoke")));
        boolean ownedPolicyOnly = Boolean.parseBoolean(trimToNull(commandParameters.get("ownedPolicyOnly")));
        boolean serviceAdmins = Boolean.parseBoolean(trimToNull(commandParameters.get("serviceAdmins")));
        String namedPolicies = trimToNull(commandParameters.get("namedPolicies"));
        String removeNamedPolicies = trimToNull(commandParameters.get("removeNamedPolicies"));
        String storageUser = trimToNull(commandParameters.get("storageUser"));
        if (storageUser != null) {
            return runStorageUsers(clusterName, rangerServiceName, trimToNull(commandParameters.get("serviceType")),
                    storageUser, namedPolicies, removeNamedPolicies);
        }
        if (namedPolicies != null || removeNamedPolicies != null) {
            return runNamedPolicies(clusterName, rangerServiceName, trimToNull(commandParameters.get("serviceType")),
                    trimToNull(commandParameters.get("ownerMarker")), namedPolicies, removeNamedPolicies);
        }
        if (serviceAdmins) {
            String missingParameter = firstMissing("clusterName", clusterName, "rangerServiceName", rangerServiceName);
            if (missingParameter != null) {
                return fail("Required parameter '" + missingParameter + "' is missing or empty");
            }
        }

        LOG.info("EnsureRangerPolicyServerAction called: clusterName='{}', rangerServiceName='{}', "
                        + "userName='{}', accessTypes='{}', policyNameHint='{}'",
                clusterName, rangerServiceName, userName, accessTypes, policyNameHint);

        actionLog.writeStdOut("Starting EnsureRangerPolicyServerAction with:");
        actionLog.writeStdOut("  clusterName       = " + clusterName);
        actionLog.writeStdOut("  rangerServiceName = " + rangerServiceName);
        actionLog.writeStdOut("  userName          = " + userName);
        actionLog.writeStdOut("  accessTypes       = " + accessTypes);
        actionLog.writeStdOut("  policyNameHint    = " + policyNameHint);
        actionLog.writeStdOut("  policyType        = " + spec.policyType
                + (spec.maskType != null ? " maskType=" + spec.maskType : "")
                + (spec.rowFilterExpr != null ? " rowFilterExpr=" + spec.rowFilterExpr : "")
                + (spec.groups.isEmpty() ? "" : " groups=" + spec.groups));
        actionLog.writeStdOut("  revoke            = " + revoke + (ownedPolicyOnly ? " (owned policy only)" : ""));

        String missing = serviceAdmins ? null : firstMissing(
                "clusterName", clusterName,
                "rangerServiceName", rangerServiceName,
                "accessTypes", accessTypes,
                "resourcesJson", resourcesJson,
                "policyNameHint", policyNameHint);
        if (!serviceAdmins && missing == null && userName == null && spec.groups.isEmpty()) {
            missing = "userName (or groups)";
        }
        if (missing == null && spec.policyType == 1 && spec.maskType == null) {
            missing = "maskType (required for policyType=1)";
        }
        if (missing == null && spec.policyType == 2 && spec.rowFilterExpr == null) {
            missing = "rowFilterExpr (required for policyType=2)";
        }
        if (missing == null && (spec.policyType < 0 || spec.policyType > 2)) {
            missing = "policyType (0, 1 or 2)";
        }
        if (missing != null) {
            String message = "Required parameter '" + missing + "' is missing or empty";
            actionLog.writeStdErr(message);
            LOG.error(message);
            return createCommandReport(0, HostRoleStatus.FAILED, "{}", actionLog.getStdOut(), message);
        }
        if (revoke && spec.policyType != 0) {
            return fail("A revoke applies to access policies only (policyType=0), not policyType " + spec.policyType);
        }
        if (ownedPolicyOnly && !revoke) {
            return fail("ownedPolicyOnly applies to a revoke only");
        }

        try {
            Clusters clusters = managementController.getClusters();
            Cluster cluster   = clusters.getCluster(clusterName);

            Config adminProperties = cluster.getDesiredConfigByType("admin-properties");
            if (adminProperties == null) {
                return fail("Missing 'admin-properties' config for cluster " + clusterName);
            }
            String policymgrExternalUrl = trimToNull(
                    adminProperties.getProperties().get("policymgr_external_url"));
            if (policymgrExternalUrl == null) {
                return fail("admin-properties/policymgr_external_url is not set for cluster " + clusterName);
            }

            Config rangerEnv = cluster.getDesiredConfigByType("ranger-env");
            if (rangerEnv == null) {
                return fail("Missing 'ranger-env' config for cluster " + clusterName);
            }
            String rangerAdminUserName = trimToNull(
                    rangerEnv.getProperties().get("ranger_admin_username"));
            if (rangerAdminUserName == null) {
                return fail("ranger-env/ranger_admin_username is not set for cluster " + clusterName);
            }
            // Resolve the (possibly encrypted) password the same way CreateRangerServiceServerAction does.
            Map<String, String> rangerEnvProperties = rangerEnv.getProperties();
            SecretReference.replaceReferencesWithPasswords(rangerEnvProperties, cluster);
            String rangerAdminPassword = rangerEnv.getProperties().get("ranger_admin_password");
            if (rangerAdminPassword == null) {
                return fail("Could not resolve/decrypt ranger-env/ranger_admin_password for cluster " + clusterName);
            }

            String auth = buildBasicAuth(rangerAdminUserName, rangerAdminPassword);
            actionLog.writeStdOut("Using Ranger at " + policymgrExternalUrl
                    + " with admin user " + rangerAdminUserName);

            if (serviceAdmins) {
                return ensureServiceAdmins(policymgrExternalUrl, auth, clusterName, rangerServiceName,
                        splitCsv(trimToNull(commandParameters.get("userNames"))), spec.groups,
                        splitCsv(trimToNull(commandParameters.get("revokeUserNames"))),
                        splitCsv(trimToNull(commandParameters.get("revokeGroups"))));
            }

            if (revoke) {
                int changed = revokeGrant(policymgrExternalUrl, auth, rangerServiceName, userName, spec.groups,
                        accessTypes, resourcesJson, policyNameHint, ownedPolicyOnly);
                Map<String, Object> revokedOut = new HashMap<>();
                revokedOut.put("clusterName", clusterName);
                revokedOut.put("rangerServiceName", rangerServiceName);
                revokedOut.put("userName", userName);
                revokedOut.put("changedPolicies", changed);
                String revokedMessage = "Revoked '" + accessTypes + "' on Ranger service '" + rangerServiceName
                        + "' from " + describePrincipals(userName, spec.groups) + " in " + changed + " policies";
                actionLog.writeStdOut(revokedMessage);
                LOG.info(revokedMessage);
                return createCommandReport(0, HostRoleStatus.COMPLETED,
                        toJson(revokedOut), actionLog.getStdOut(), actionLog.getStdErr());
            }

            // 1) Ensure the user exists (Ranger rejects policy items that reference unknown users).
                        if (userName != null) {
                ensureUserExists(policymgrExternalUrl, auth, userName);
            }
            for (String g : spec.groups) {
                ensureGroupExists(policymgrExternalUrl, auth, g);
            }

            // 2) Grant the access (append-to-existing or create), then poll for readability.
            long policyId = ensureGrant(policymgrExternalUrl, auth, rangerServiceName, userName,
                    accessTypes, resourcesJson, policyNameHint, policyDescription, spec, timeoutMs);

            Map<String, Object> structuredOutMap = new HashMap<>();
            structuredOutMap.put("clusterName", clusterName);
            structuredOutMap.put("rangerServiceName", rangerServiceName);
            structuredOutMap.put("userName", userName);
            structuredOutMap.put("policyId", policyId);
            String structuredOut = toJson(structuredOutMap);

            String done = "Granted '" + accessTypes + "' on Ranger service '" + rangerServiceName
                    + "' to " + describePrincipals(userName, spec.groups)
                    + " (policyType=" + spec.policyType + ", policyId=" + policyId + ")";
            actionLog.writeStdOut(done);
            LOG.info(done);
            return createCommandReport(0, HostRoleStatus.COMPLETED,
                    structuredOut, actionLog.getStdOut(), actionLog.getStdErr());

        } catch (Exception exception) {
            String error = "Failed to ensure Ranger policy: " + exception.getMessage();
            LOG.error(error, exception);
            actionLog.writeStdErr(error);
            return createCommandReport(0, HostRoleStatus.FAILED, "{}", actionLog.getStdOut(), actionLog.getStdErr());
        }
    }

    /**
     * The {@code serviceAdmins} mode (see {@link RangerServiceAdmins}): takes the revoked users and groups out of the
     * service's service-wide policies, then gives the wanted ones, created in Ranger when missing, every access of
     * those policies with delegated administration. Users and groups that already hold it are left as they are.
     * Idempotent: a policy is written only when it changes. The structured output says who was added, so the caller
     * can take back later only what this action gave.
     */
    private CommandReport ensureServiceAdmins(String baseUrl, String auth, String clusterName, String serviceName,
                                              List<String> userNames, List<String> groups,
                                              List<String> revokeUserNames, List<String> revokeGroups) throws Exception {
        actionLog.writeStdOut("  service admins    = users " + userNames + ", groups " + groups
                + "; revoked users " + revokeUserNames + ", groups " + revokeGroups);
        Set<String> users = new LinkedHashSet<>(userNames);
        Set<String> groupSet = new LinkedHashSet<>(groups);
        Set<String> revokedUsers = new LinkedHashSet<>(revokeUserNames);
        revokedUsers.removeAll(users);
        Set<String> revokedGroups = new LinkedHashSet<>(revokeGroups);
        revokedGroups.removeAll(groupSet);
        for (String user : users) {
            ensureUserExists(baseUrl, auth, user);
        }
        for (String group : groupSet) {
            ensureGroupExists(baseUrl, auth, group);
        }
        RangerServiceAdmins.Principals added = new RangerServiceAdmins.Principals();
        int serviceWide = 0;
        int changed = 0;
        for (JsonObject policy : listPolicies(baseUrl, auth, serviceName)) {
            if (!RangerServiceAdmins.isServiceWide(policy)) {
                continue;
            }
            serviceWide++;
            boolean revokedHere = RangerServiceAdmins.revoke(policy, revokedUsers, revokedGroups);
            RangerServiceAdmins.Principals addedHere = RangerServiceAdmins.grant(policy, users, groupSet);
            if (!revokedHere && addedHere.isEmpty()) {
                continue;
            }
            long policyId = policy.get("id").getAsLong();
            String policyName = policy.has("name") ? policy.get("name").getAsString() : String.valueOf(policyId);
            HttpResponse put = http(baseUrl + "/service/public/v2/api/policy/" + policyId, "PUT", auth, policy.toString());
            if (put.statusCode / 100 != 2) {
                throw new IllegalStateException("Ranger policy update (id=" + policyId + ") failed: HTTP "
                        + put.statusCode + " — " + put.body);
            }
            actionLog.writeStdOut("Ranger policy '" + policyName + "': added users " + addedHere.users + ", groups "
                    + addedHere.groups + (revokedHere ? "; removed users " + revokedUsers + ", groups " + revokedGroups : ""));
            added.addAll(addedHere);
            changed++;
        }
        if (serviceWide == 0) {
            actionLog.writeStdOut("Ranger service '" + serviceName + "' has no service-wide policy: nobody was made an admin");
        }
        JsonObject out = new JsonObject();
        out.addProperty("clusterName", clusterName);
        out.addProperty("rangerServiceName", serviceName);
        JsonArray addedUsers = new JsonArray();
        added.users.forEach(addedUsers::add);
        JsonArray addedGroups = new JsonArray();
        added.groups.forEach(addedGroups::add);
        out.add("addedUsers", addedUsers);
        out.add("addedGroups", addedGroups);
        out.addProperty("serviceWidePolicies", serviceWide);
        out.addProperty("changedPolicies", changed);
        String done = "Ranger service '" + serviceName + "': " + changed + " of " + serviceWide
                + " service-wide policies changed";
        actionLog.writeStdOut(done);
        LOG.info(done);
        return createCommandReport(0, HostRoleStatus.COMPLETED, out.toString(), actionLog.getStdOut(),
                actionLog.getStdErr());
    }

    /**
     * The {@code namedPolicies} mode: the policies named in {@code namedPolicies} (a JSON array, see
     * {@link RangerNamedPolicies}) are made what is asked in the Ranger service {@code rangerServiceName}, found by
     * their name: created when missing, updated in place when different, left alone when the same. The policies named
     * in {@code removeNamedPolicies} (a JSON array of names) are deleted when they exist. No other policy is read or
     * changed. With {@code serviceType}, the service must be of that type (e.g. {@code ozone}, {@code hdfs}), or nothing
     * is done. {@code ownerMarker} must be well formed, every name (asked for or to remove) must start with the prefix
     * it owns, and every policy asked for must end its description with it; a stored policy is updated or deleted
     * only when its name has that prefix and its description ends with that exact marker, and otherwise the action
     * fails naming it. A policy whose resources another policy of the service already covers exactly is
     * refused by Ranger (error 3010): the action fails naming that policy.
     *
     * <p>Structured output: {@code created}, {@code updated}, {@code unchanged}, {@code deleted} (names).
     */
    private CommandReport runNamedPolicies(String clusterName, String serviceName, String serviceType,
                                           String ownerMarker, String namedPoliciesJson, String removeNamesJson) {
        if (clusterName == null || serviceName == null) {
            return fail("Required parameter '" + (clusterName == null ? "clusterName" : "rangerServiceName")
                    + "' is missing or empty");
        }
        JsonArray asked = new JsonArray();
        List<String> removed = new ArrayList<>();
        try {
            if (namedPoliciesJson != null) {
                asked = JsonParser.parseString(namedPoliciesJson).getAsJsonArray();
                String problem = RangerNamedPolicies.problem(asked, ownerMarker);
                if (problem != null) {
                    return fail("namedPolicies: " + problem);
                }
            }
            if (removeNamesJson != null) {
                removed = RangerNamedPolicies.strings(JsonParser.parseString(removeNamesJson));
                String problem = RangerNamedPolicies.removeProblem(removed, ownerMarker);
                if (problem != null) {
                    return fail("removeNamedPolicies: " + problem);
                }
            }
        } catch (RuntimeException malformed) {
            return fail("namedPolicies and removeNamedPolicies must be JSON arrays: " + malformed.getMessage());
        }
        actionLog.writeStdOut("Named Ranger policies of service '" + serviceName + "': " + asked.size()
                + " wanted, " + removed.size() + " to remove");
        try {
            Cluster cluster = managementController.getClusters().getCluster(clusterName);
            String[] ranger = rangerAdmin(cluster, clusterName);
            String baseUrl = ranger[0];
            String auth = ranger[1];

            if (serviceType != null) {
                HttpResponse service = http(baseUrl + "/service/public/v2/api/service/name/"
                        + pathSegmentEncode(serviceName), "GET", auth, null);
                if (service.statusCode == 404) {
                    return fail("Ranger has no service named '" + serviceName + "'");
                }
                if (service.statusCode != 200) {
                    return fail("Reading the Ranger service '" + serviceName + "' returned HTTP " + service.statusCode);
                }
                JsonObject found = JsonParser.parseString(service.body).getAsJsonObject();
                String type = found.has("type") && !found.get("type").isJsonNull() ? found.get("type").getAsString() : "";
                if (!serviceType.equalsIgnoreCase(type)) {
                    return fail("The Ranger service '" + serviceName + "' is of type '" + type + "', not '"
                            + serviceType + "': nothing was changed");
                }
            }

            if (serviceType != null && RangerNamedPolicies.GROUPS_MUST_EXIST.contains(
                    serviceType.toLowerCase(java.util.Locale.ROOT))) {
                // Groups of people: those Ranger knows (Usersync) only. A name typed wrong is refused, never created.
                for (JsonElement element : asked) {
                    for (String group : RangerNamedPolicies.groups(element.getAsJsonObject())) {
                        if (!groupExists(baseUrl, auth, group)) {
                            return fail(RangerNamedPolicies.unknownGroup(group,
                                    element.getAsJsonObject().get("name").getAsString()));
                        }
                    }
                }
            }
            JsonArray created = new JsonArray();
            JsonArray updated = new JsonArray();
            JsonArray unchanged = new JsonArray();
            JsonArray deleted = new JsonArray();
            for (JsonElement element : asked) {
                JsonObject one = element.getAsJsonObject();
                String name = one.get("name").getAsString();
                JsonObject wanted = RangerNamedPolicies.wanted(serviceName, one);
                JsonObject stored = policyByName(baseUrl, auth, serviceName, name);
                if (stored != null && !RangerNamedPolicies.ownedBy(stored, ownerMarker)) {
                    throw new IllegalStateException("The Ranger policy '" + name + "' was not written for "
                            + ownerMarker + ": nothing was changed in it");
                }
                if (stored != null && RangerNamedPolicies.same(stored, wanted)) {
                    unchanged.add(name);
                    continue;
                }
                for (String user : RangerNamedPolicies.users(one)) {
                    ensureUserExists(baseUrl, auth, user);
                }
                for (String group : RangerNamedPolicies.groups(one)) {
                    ensureGroupExists(baseUrl, auth, group);
                }
                if (stored == null) {
                    HttpResponse create = http(baseUrl + "/service/public/v2/api/policy", "POST", auth, wanted.toString());
                    if (create.statusCode / 100 != 2) {
                        String owner = create.statusCode == 400 && create.body != null
                                ? parseConflictingPolicyName(create.body) : null;
                        throw new IllegalStateException(owner != null
                                ? conflictMessage(owner, name)
                                : "Creating the Ranger policy '" + name + "' returned HTTP " + create.statusCode
                                  + ": " + create.body);
                    }
                    created.add(name);
                    actionLog.writeStdOut("Created Ranger policy '" + name + "'");
                } else {
                    long id = stored.get("id").getAsLong();
                    HttpResponse put = http(baseUrl + "/service/public/v2/api/policy/" + id, "PUT", auth,
                            RangerNamedPolicies.merged(stored, wanted).toString());
                    if (put.statusCode / 100 != 2) {
                        throw new IllegalStateException("Updating the Ranger policy '" + name + "' (id=" + id
                                + ") returned HTTP " + put.statusCode + ": " + put.body);
                    }
                    updated.add(name);
                    actionLog.writeStdOut("Updated Ranger policy '" + name + "'");
                }
            }
            for (String name : removed) {
                JsonObject stored = policyByName(baseUrl, auth, serviceName, name);
                if (stored == null) {
                    continue;
                }
                if (!RangerNamedPolicies.ownedBy(stored, ownerMarker)) {
                    throw new IllegalStateException("The Ranger policy '" + name + "' was not written for "
                            + ownerMarker + ": it was not deleted");
                }
                long id = stored.get("id").getAsLong();
                HttpResponse delete = http(baseUrl + "/service/public/v2/api/policy/" + id, "DELETE", auth, null);
                if (delete.statusCode / 100 != 2 && delete.statusCode != 404) {
                    throw new IllegalStateException("Deleting the Ranger policy '" + name + "' (id=" + id
                            + ") returned HTTP " + delete.statusCode + ": " + delete.body);
                }
                deleted.add(name);
                actionLog.writeStdOut("Deleted Ranger policy '" + name + "'");
            }
            JsonObject out = new JsonObject();
            out.addProperty("clusterName", clusterName);
            out.addProperty("rangerServiceName", serviceName);
            out.add("created", created);
            out.add("updated", updated);
            out.add("unchanged", unchanged);
            out.add("deleted", deleted);
            String done = "Ranger service '" + serviceName + "': " + created.size() + " created, " + updated.size()
                    + " updated, " + unchanged.size() + " unchanged, " + deleted.size() + " deleted";
            actionLog.writeStdOut(done);
            LOG.info(done);
            return createCommandReport(0, HostRoleStatus.COMPLETED, out.toString(), actionLog.getStdOut(),
                    actionLog.getStdErr());
        } catch (Exception exception) {
            String error = "Failed to ensure the named Ranger policies: " + exception.getMessage();
            LOG.error(error, exception);
            actionLog.writeStdErr(error);
            return createCommandReport(0, HostRoleStatus.FAILED, "{}", actionLog.getStdOut(), actionLog.getStdErr());
        }
    }

    /**
     * The {@code storageUser} mode (see {@link RangerStoragePolicies}): adds {@code storageUser} to the users of the
     * storage policies of {@code namedPolicies} (creating each when missing, putting its resources and fixed accesses
     * right when they differ, every other user kept) and takes it away from the policies of
     * {@code removeNamedPolicies} (deleting a policy nobody is left in). Each change is made on a policy read right
     * before, then read again to check it held, once more if not: two releases deploying at once both keep their
     * account. A policy that is not a KDPS storage policy (name and marker) is never touched, and an administrator's
     * policy over the same resources (error 3010) fails the action naming it.
     *
     * <p>Structured output: {@code added}, {@code unchanged}, {@code removed}, {@code deleted} (names).
     */
    private CommandReport runStorageUsers(String clusterName, String serviceName, String serviceType, String user,
                                          String namedPoliciesJson, String removeNamesJson) {
        if (clusterName == null || serviceName == null || serviceType == null) {
            return fail("clusterName, rangerServiceName and serviceType are required to keep storage policies");
        }
        JsonArray asked = new JsonArray();
        List<String> removed = new ArrayList<>();
        try {
            if (namedPoliciesJson != null) {
                asked = JsonParser.parseString(namedPoliciesJson).getAsJsonArray();
                String problem = RangerStoragePolicies.problem(asked, serviceType, user);
                if (problem != null) {
                    return fail("storage policies: " + problem);
                }
            }
            if (removeNamesJson != null) {
                removed = RangerNamedPolicies.strings(JsonParser.parseString(removeNamesJson));
            }
            String problem = RangerStoragePolicies.removeProblem(removed, serviceType, user);
            if (problem != null) {
                return fail("storage policies: " + problem);
            }
        } catch (RuntimeException malformed) {
            return fail("namedPolicies and removeNamedPolicies must be JSON arrays: " + malformed.getMessage());
        }
        try {
            Cluster cluster = managementController.getClusters().getCluster(clusterName);
            String[] ranger = rangerAdmin(cluster, clusterName);
            String baseUrl = ranger[0];
            String auth = ranger[1];
            HttpResponse service = http(baseUrl + "/service/public/v2/api/service/name/"
                    + pathSegmentEncode(serviceName), "GET", auth, null);
            if (service.statusCode != 200) {
                return fail("Ranger has no service named '" + serviceName + "' (HTTP " + service.statusCode + ")");
            }
            JsonObject found = JsonParser.parseString(service.body).getAsJsonObject();
            String type = found.has("type") && !found.get("type").isJsonNull() ? found.get("type").getAsString() : "";
            if (!serviceType.equalsIgnoreCase(type)) {
                return fail("The Ranger service '" + serviceName + "' is of type '" + type + "', not '"
                        + serviceType + "': nothing was changed");
            }
            JsonArray added = new JsonArray();
            JsonArray unchanged = new JsonArray();
            JsonArray removedFrom = new JsonArray();
            JsonArray deleted = new JsonArray();
            if (!asked.isEmpty()) {
                ensureUserExists(baseUrl, auth, user);
            }
            for (JsonElement element : asked) {
                JsonObject one = element.getAsJsonObject();
                String name = one.get("name").getAsString();
                boolean done = false;
                for (int attempt = 0; attempt < 2 && !done; attempt++) {
                    JsonObject stored = policyByName(baseUrl, auth, serviceName, name);
                    if (stored == null) {
                        HttpResponse create = http(baseUrl + "/service/public/v2/api/policy", "POST", auth,
                                RangerNamedPolicies.wanted(serviceName, one).toString());
                        if (create.statusCode / 100 != 2) {
                            String owner = create.statusCode == 400 && create.body != null
                                    ? parseConflictingPolicyName(create.body) : null;
                            if (name.equals(owner)) {
                                continue; // created meanwhile by another release: read it and add the account
                            }
                            throw new IllegalStateException(owner != null ? conflictMessage(owner, name)
                                    : "Creating the Ranger policy '" + name + "' returned HTTP " + create.statusCode
                                      + ": " + create.body);
                        }
                    } else {
                        if (!RangerStoragePolicies.marked(stored)) {
                            throw new IllegalStateException("The Ranger policy '" + name + "' is not a KDPS storage"
                                    + " policy: nothing was changed in it");
                        }
                        JsonObject next = RangerStoragePolicies.withUser(serviceName, stored, one, user);
                        if (next == null) {
                            unchanged.add(name);
                            done = true;
                            continue;
                        }
                        HttpResponse put = http(baseUrl + "/service/public/v2/api/policy/" + stored.get("id").getAsLong(),
                                "PUT", auth, next.toString());
                        if (put.statusCode / 100 != 2) {
                            throw new IllegalStateException("Updating the Ranger policy '" + name + "' returned HTTP "
                                    + put.statusCode + ": " + put.body);
                        }
                    }
                    JsonObject check = policyByName(baseUrl, auth, serviceName, name);
                    done = check != null && RangerStoragePolicies.users(check).contains(user);
                    if (done) {
                        added.add(name);
                        actionLog.writeStdOut("Ranger storage policy '" + name + "': " + user + " is among its users");
                    }
                }
                if (!done) {
                    throw new IllegalStateException("The account " + user + " could not be added to the Ranger policy '"
                            + name + "': it changed while KDPS was writing it. Deploy again.");
                }
            }
            for (String name : removed) {
                boolean done = false;
                for (int attempt = 0; attempt < 2 && !done; attempt++) {
                    JsonObject stored = policyByName(baseUrl, auth, serviceName, name);
                    if (stored == null) {
                        done = true;
                        continue;
                    }
                    if (!RangerStoragePolicies.marked(stored)) {
                        throw new IllegalStateException("The Ranger policy '" + name + "' is not a KDPS storage policy:"
                                + " the account was not taken away from it");
                    }
                    JsonObject next = RangerStoragePolicies.withoutUser(stored, user);
                    if (next == null) {
                        done = true;
                        continue;
                    }
                    long id = stored.get("id").getAsLong();
                    boolean last = RangerStoragePolicies.unused(next);
                    if (last) {
                        // Read again just before deleting: a release that joined meanwhile keeps the policy.
                        JsonObject fresh = policyByName(baseUrl, auth, serviceName, name);
                        if (fresh == null) {
                            done = true;
                            continue;
                        }
                        JsonObject again = RangerStoragePolicies.withoutUser(fresh, user);
                        if (again == null) {
                            done = true;
                            continue;
                        }
                        if (!RangerStoragePolicies.unused(again)) {
                            continue;
                        }
                    }
                    HttpResponse r = last
                            ? http(baseUrl + "/service/public/v2/api/policy/" + id, "DELETE", auth, null)
                            : http(baseUrl + "/service/public/v2/api/policy/" + id, "PUT", auth, next.toString());
                    if (r.statusCode / 100 != 2 && r.statusCode != 404) {
                        throw new IllegalStateException("Changing the Ranger policy '" + name + "' returned HTTP "
                                + r.statusCode + ": " + r.body);
                    }
                    JsonObject check = policyByName(baseUrl, auth, serviceName, name);
                    done = check == null || !RangerStoragePolicies.users(check).contains(user);
                    if (done) {
                        (check == null ? deleted : removedFrom).add(name);
                        actionLog.writeStdOut("Ranger storage policy '" + name + "': " + user + " taken away"
                                + (check == null ? ", policy deleted" : ""));
                    }
                }
                if (!done) {
                    throw new IllegalStateException("The account " + user + " could not be taken away from the Ranger"
                            + " policy '" + name + "': it changed while KDPS was writing it. Uninstall again.");
                }
            }
            JsonObject out = new JsonObject();
            out.addProperty("clusterName", clusterName);
            out.addProperty("rangerServiceName", serviceName);
            out.add("added", added);
            out.add("unchanged", unchanged);
            out.add("removed", removedFrom);
            out.add("deleted", deleted);
            return createCommandReport(0, HostRoleStatus.COMPLETED, out.toString(), actionLog.getStdOut(),
                    actionLog.getStdErr());
        } catch (Exception exception) {
            String error = "Failed to keep the storage policies: " + exception.getMessage();
            LOG.error(error, exception);
            actionLog.writeStdErr(error);
            return createCommandReport(0, HostRoleStatus.FAILED, "{}", actionLog.getStdOut(), actionLog.getStdErr());
        }
    }

    /** The URL of the cluster's Ranger Admin and the basic authorization of its administrator, from ranger-env. */
    private String[] rangerAdmin(Cluster cluster, String clusterName) throws AmbariException {
        Config adminProperties = cluster.getDesiredConfigByType("admin-properties");
        String url = adminProperties == null ? null
                : trimToNull(adminProperties.getProperties().get("policymgr_external_url"));
        if (url == null) {
            throw new AmbariException("admin-properties/policymgr_external_url is not set for cluster " + clusterName);
        }
        Config rangerEnv = cluster.getDesiredConfigByType("ranger-env");
        if (rangerEnv == null) {
            throw new AmbariException("Missing 'ranger-env' config for cluster " + clusterName);
        }
        Map<String, String> properties = rangerEnv.getProperties();
        String user = trimToNull(properties.get("ranger_admin_username"));
        SecretReference.replaceReferencesWithPasswords(properties, cluster);
        String password = properties.get("ranger_admin_password");
        if (user == null || password == null) {
            throw new AmbariException("The Ranger administrator of cluster " + clusterName + " is not set in ranger-env");
        }
        actionLog.writeStdOut("Using Ranger at " + url + " with admin user " + user);
        return new String[]{url, buildBasicAuth(user, password)};
    }

    /**
     * The policy of {@code serviceName} named exactly {@code name}, or null when it has none. Looked up with the
     * {@code policyName} filter rather than in the path: the names hold a '/', which Ranger's web server refuses
     * encoded in a path.
     */
    private JsonObject policyByName(String baseUrl, String auth, String serviceName, String name) throws Exception {
        HttpResponse r = http(baseUrl + "/service/public/v2/api/service/" + pathSegmentEncode(serviceName)
                + "/policy?policyName=" + urlEncode(name), "GET", auth, null);
        if (r.statusCode == 404) {
            return null;
        }
        if (r.statusCode != 200 || r.body == null || r.body.isBlank()) {
            throw new IllegalStateException("Reading the Ranger policy '" + name + "' returned HTTP " + r.statusCode
                    + ": " + r.body);
        }
        for (JsonElement e : JsonParser.parseString(r.body).getAsJsonArray()) {
            JsonObject policy = e.getAsJsonObject();
            if (policy.has("id") && policy.has("name") && name.equals(policy.get("name").getAsString())) {
                return policy;
            }
        }
        return null;
    }

    /** What the operator reads when Ranger already has a policy over the same resources (error 3010). */
    static String conflictMessage(String existing, String wanted) {
        return "Ranger already has the policy '" + existing + "' over the same resources as '" + wanted + "'. KDPS"
                + " does not change a policy it did not write: give the account what it needs in '" + existing
                + "', or remove that policy, then run the deploy again.";
    }

    private CommandReport fail(String message) {
        actionLog.writeStdErr(message);
        LOG.error(message);
        return createCommandReport(0, HostRoleStatus.FAILED, "{}", actionLog.getStdOut(), message);
    }

    // ------------------------------------------------------------------
    // Ranger user
    // ------------------------------------------------------------------

    /** Idempotently ensures {@code userName} exists in Ranger's xusers store. */
    private void ensureUserExists(String baseUrl, String auth, String userName) throws Exception {
        String lookupUrl = baseUrl + "/service/xusers/users?name=" + urlEncode(userName);
        HttpResponse lookup = http(lookupUrl, "GET", auth, null);
        if (lookup.statusCode == 200 && lookup.body != null
                && lookup.body.contains("\"name\":\"" + escape(userName) + "\"")) {
            actionLog.writeStdOut("Ranger user '" + userName + "' already exists; skipping creation");
            LOG.info("Ranger user '{}' already exists", userName);
            return;
        }

        // Create as an internal secure user. The password is never used to authenticate
        // to Ranger (the user authenticates to the protected service, e.g. Atlas), so a
        // strong random value is fine.
        JsonObject xuser = new JsonObject();
        xuser.addProperty("status", 1);
        JsonArray roles = new JsonArray();
        roles.add("ROLE_USER");
        xuser.add("userRoleList", roles);
        xuser.addProperty("name", userName);
        xuser.addProperty("firstName", userName);
        xuser.addProperty("lastName", "(KDPS)");
        xuser.addProperty("emailAddress", "");
        xuser.addProperty("password", UUID.randomUUID().toString() + "Aa1!");
        xuser.addProperty("description", "Provisioned by Ambari for KDPS service integration");

        HttpResponse created = http(baseUrl + "/service/xusers/secure/users", "POST", auth, xuser.toString());
        if (created.statusCode / 100 == 2) {
            actionLog.writeStdOut("Created Ranger user '" + userName + "'");
            LOG.info("Created Ranger user '{}'", userName);
            return;
        }
        // Benign race: another sync created it.
        if (created.statusCode == 400 && created.body != null
                && created.body.toLowerCase().contains("already exists")) {
            actionLog.writeStdOut("Ranger user '" + userName + "' already exists (raced); continuing");
            return;
        }
        throw new IllegalStateException("Failed to create Ranger user '" + userName
                + "': HTTP " + created.statusCode + ", body=" + created.body);
    }

    // ------------------------------------------------------------------
    // Ranger policy grant
    // ------------------------------------------------------------------

    /** Whether Ranger has a group of exactly that name. */
    private boolean groupExists(String baseUrl, String auth, String groupName) throws Exception {
        HttpResponse lookup = http(baseUrl + "/service/xusers/groups?name=" + urlEncode(groupName), "GET", auth, null);
        return lookup.statusCode == 200 && lookup.body != null
                && lookup.body.contains("\"name\":\"" + escape(groupName) + "\"");
    }

        /** Ranger refuses a policy that names an unknown group; create it as an internal group like we do for users. */
    private void ensureGroupExists(String baseUrl, String auth, String groupName) throws Exception {
        if (groupExists(baseUrl, auth, groupName)) {
            actionLog.writeStdOut("Ranger group '" + groupName + "' already exists");
            return;
        }
        JsonObject group = new JsonObject();
        group.addProperty("name", groupName);
        group.addProperty("description", "Provisioned by Ambari for KDPS policies");
        HttpResponse created = http(baseUrl + "/service/xusers/secure/groups", "POST", auth, group.toString());
        if (created.statusCode / 100 == 2
                || (created.statusCode == 400 && created.body != null && created.body.toLowerCase().contains("already exists"))) {
            actionLog.writeStdOut("Created Ranger group '" + groupName + "'");
            LOG.info("Created Ranger group '{}'", groupName);
            return;
        }
        throw new IllegalStateException("Failed to create Ranger group '" + groupName + "': HTTP " + created.statusCode
                + ", body=" + created.body);
    }

    private long ensureGrant(String baseUrl, String auth, String serviceName, String userName,
                             String accessTypes, String resourcesJson, String policyNameHint,
                             String policyDescription, GrantSpec spec, long timeoutMs) throws Exception {

        // (a) If a policy with our hinted name already exists, append to it.
        Long existing = lookupPolicyIdByName(baseUrl, auth, serviceName, policyNameHint);
        if (existing != null) {
            appendGrant(baseUrl, auth, existing, userName, accessTypes, spec);
            return pollReadable(baseUrl, auth, existing, timeoutMs);
        }

        // (b) Try to create a fresh policy.
        JsonObject policy = buildPolicy(serviceName, policyNameHint, policyDescription,
                userName, accessTypes, resourcesJson, spec);
        HttpResponse create = http(baseUrl + "/service/public/v2/api/policy", "POST", auth, policy.toString());
        if (create.statusCode / 100 == 2) {
            long id = JsonParser.parseString(create.body).getAsJsonObject().get("id").getAsLong();
            actionLog.writeStdOut("Created Ranger policy '" + policyNameHint + "' (id=" + id + ")");
            LOG.info("Created Ranger policy '{}' (id={})", policyNameHint, id);
            return pollReadable(baseUrl, auth, id, timeoutMs);
        }

        // (c) Ranger rejects duplicate resource scope (code 3010). Parse the owning policy
        // name from the error and append our grant to it instead.
        if (create.statusCode == 400 && create.body != null) {
            String ownerName = parseConflictingPolicyName(create.body);
            if (ownerName != null) {
                actionLog.writeStdOut("Resource scope already owned by policy '" + ownerName
                        + "'; appending grant to it");
                LOG.info("Resource scope owned by policy '{}'; appending grant", ownerName);
                Long ownerId = lookupPolicyIdByName(baseUrl, auth, serviceName, ownerName);
                if (ownerId == null) {
                    throw new IllegalStateException("Ranger reported conflicting policy '" + ownerName
                            + "' but it could not be looked up by name");
                }
                appendGrant(baseUrl, auth, ownerId, userName, accessTypes, spec);
                return pollReadable(baseUrl, auth, ownerId, timeoutMs);
            }
        }
        throw new IllegalStateException("Ranger policy create failed: HTTP " + create.statusCode
                + " — " + create.body);
    }

    /** GET a policy by (service, name); returns its id or null if 404. */
    private Long lookupPolicyIdByName(String baseUrl, String auth, String serviceName, String policyName)
            throws Exception {
        String url = baseUrl + "/service/public/v2/api/service/" + pathSegmentEncode(serviceName)
                + "/policy/" + pathSegmentEncode(policyName);
        HttpResponse r = http(url, "GET", auth, null);
        if (r.statusCode == 200 && r.body != null && !r.body.isBlank()) {
            JsonObject o = JsonParser.parseString(r.body).getAsJsonObject();
            return o.has("id") ? o.get("id").getAsLong() : null;
        }
        if (r.statusCode == 404) {
            return null;
        }
        throw new IllegalStateException("Ranger policy lookup-by-name returned HTTP " + r.statusCode
                + ": " + r.body);
    }

    /** GET policy by id, append an allow policyItem for (user, accessTypes), PUT back. Idempotent. */
    private void appendGrant(String baseUrl, String auth, long policyId, String userName, String accessTypes,
                             GrantSpec spec) throws Exception {
        HttpResponse get = http(baseUrl + "/service/public/v2/api/policy/" + policyId, "GET", auth, null);
        if (get.statusCode != 200) {
            throw new IllegalStateException("Ranger policy GET by id=" + policyId + " returned HTTP "
                    + get.statusCode + ": " + get.body);
        }
        JsonObject policy = JsonParser.parseString(get.body).getAsJsonObject();
        int existingType = policy.has("policyType") && !policy.get("policyType").isJsonNull()
                ? policy.get("policyType").getAsInt() : 0;
        if (existingType != spec.policyType) {
            throw new IllegalStateException("Ranger policy id=" + policyId + " ('" + policy.get("name")
                    + "') is of policyType " + existingType + " but policyType " + spec.policyType
                    + " was requested — use a different policyNameHint");
        }
        String itemsKey = itemsKeyFor(spec.policyType);
        JsonArray policyItems = policy.has(itemsKey) && policy.get(itemsKey).isJsonArray()
                ? policy.getAsJsonArray(itemsKey)
                : new JsonArray();

        String[] wanted = accessTypes.split(",");
        // Idempotency (allow policies): skip if the user already has all requested accesses in some item.
        if (spec.policyType == 0 && userName != null && spec.groups.isEmpty()
                && userHasAllAccesses(policyItems, userName, wanted)) {
            actionLog.writeStdOut("Ranger policy id=" + policyId + " already grants requested access to '"
                    + userName + "'; no-op");
            LOG.info("Ranger policy id={} already grants '{}' to '{}'; no-op", policyId, accessTypes, userName);
            return;
        }
        JsonObject item = buildPolicyItem(userName, spec.groups, wanted, spec);
        if (spec.policyType != 0) {
            // A principal gets ONE mask / ONE row filter per policy: replace the item that already
            // targets exactly these users/groups (the expression may have changed), else append.
            JsonArray kept = new JsonArray();
            boolean replaced = false;
            for (JsonElement e : policyItems) {
                JsonObject it = e.getAsJsonObject();
                if (!replaced && samePrincipals(it, userName, spec.groups)) {
                    kept.add(item);
                    replaced = true;
                } else {
                    kept.add(it);
                }
            }
            if (!replaced) {
                kept.add(item);
            }
            policyItems = kept;
            actionLog.writeStdOut((replaced ? "Replaced" : "Appended") + " " + itemsKey + " entry for "
                    + describePrincipals(userName, spec.groups) + " in Ranger policy id=" + policyId);
        } else {
            policyItems.add(item);
        }
        policy.add(itemsKey, policyItems);
        HttpResponse put = http(baseUrl + "/service/public/v2/api/policy/" + policyId, "PUT", auth,
                policy.toString());
        if (put.statusCode / 100 != 2) {
            throw new IllegalStateException("Ranger policy update (id=" + policyId + ") failed: HTTP "
                    + put.statusCode + " — " + put.body);
        }
        actionLog.writeStdOut("Appended grant (" + describePrincipals(userName, spec.groups) + ", access='" + accessTypes
                + "') to Ranger policy id=" + policyId);
        LOG.info("Appended grant ({}, access='{}') to Ranger policy id={}", describePrincipals(userName, spec.groups),
                accessTypes, policyId);
    }

    // ------------------------------------------------------------------
    // Ranger policy revoke
    // ------------------------------------------------------------------

    /**
     * Removes {@code accessTypes} from the user and groups in every allow policy of the service whose
     * resources are exactly {@code resourcesJson}, and returns how many policies changed. A policy
     * named {@code ownedPolicyName} that grants nothing afterwards is deleted rather than left empty.
     * With {@code ownedPolicyOnly}, that policy is the only one looked at. Idempotent: once nothing is
     * left to take back, no policy is written.
     */
    private int revokeGrant(String baseUrl, String auth, String serviceName, String userName, List<String> groups,
                            String accessTypes, String resourcesJson, String ownedPolicyName,
                            boolean ownedPolicyOnly) throws Exception {
        JsonObject scope = JsonParser.parseString(resourcesJson).getAsJsonObject();
        Set<String> revoked = new HashSet<>(splitCsv(accessTypes));
        int changed = 0;
        for (JsonObject policy : listPolicies(baseUrl, auth, serviceName)) {
            if (!isAccessPolicy(policy) || !coversExactly(policy, scope)) {
                continue;
            }
            if (ownedPolicyOnly && !ownedPolicyName.equals(policy.has("name") ? policy.get("name").getAsString() : "")) {
                continue;
            }
            JsonArray items = policy.has("policyItems") && policy.get("policyItems").isJsonArray()
                    ? policy.getAsJsonArray("policyItems") : new JsonArray();
            JsonArray kept = withoutAccess(items, userName, groups, revoked);
            if (kept == null) {
                continue;
            }
            policy.add("policyItems", kept);
            long policyId = policy.get("id").getAsLong();
            String policyName = policy.has("name") ? policy.get("name").getAsString() : "";
            String who = describePrincipals(userName, groups);
            if (policyName.equals(ownedPolicyName) && grantsNothing(policy)) {
                HttpResponse delete = http(baseUrl + "/service/public/v2/api/policy/" + policyId, "DELETE", auth, null);
                if (delete.statusCode / 100 != 2 && delete.statusCode != 404) {
                    throw new IllegalStateException("Ranger policy delete (id=" + policyId + ") failed: HTTP "
                            + delete.statusCode + " — " + delete.body);
                }
                actionLog.writeStdOut("Deleted Ranger policy '" + policyName + "' (id=" + policyId
                        + "): it granted nothing once '" + accessTypes + "' of " + who + " was removed");
                LOG.info("Deleted Ranger policy '{}' (id={}) left empty by the revoke of '{}' from {}",
                        policyName, policyId, accessTypes, who);
            } else {
                HttpResponse put = http(baseUrl + "/service/public/v2/api/policy/" + policyId, "PUT", auth,
                        policy.toString());
                if (put.statusCode / 100 != 2) {
                    throw new IllegalStateException("Ranger policy update (id=" + policyId + ") failed: HTTP "
                            + put.statusCode + " — " + put.body);
                }
                actionLog.writeStdOut("Removed '" + accessTypes + "' of " + who + " from Ranger policy '"
                        + policyName + "' (id=" + policyId + ")");
                LOG.info("Removed '{}' of {} from Ranger policy '{}' (id={})", accessTypes, who, policyName, policyId);
            }
            changed++;
        }
        return changed;
    }

    /**
     * Every policy of the service, read page by page. Pages are merged by policy id, so a Ranger that
     * ignores the paging parameters and repeats a page still ends the listing.
     */
    private List<JsonObject> listPolicies(String baseUrl, String auth, String serviceName) throws Exception {
        Map<Long, JsonObject> byId = new LinkedHashMap<>();
        for (int start = 0; ; start += POLICY_PAGE_SIZE) {
            HttpResponse r = http(baseUrl + "/service/public/v2/api/service/" + pathSegmentEncode(serviceName)
                    + "/policy?startIndex=" + start + "&pageSize=" + POLICY_PAGE_SIZE, "GET", auth, null);
            if (r.statusCode != 200) {
                throw new IllegalStateException("Listing the policies of Ranger service '" + serviceName
                        + "' returned HTTP " + r.statusCode + ": " + r.body);
            }
            JsonArray page = JsonParser.parseString(r.body).getAsJsonArray();
            int before = byId.size();
            for (JsonElement e : page) {
                JsonObject policy = e.getAsJsonObject();
                if (policy.has("id")) {
                    byId.putIfAbsent(policy.get("id").getAsLong(), policy);
                }
            }
            if (page.size() < POLICY_PAGE_SIZE || byId.size() == before) {
                return new ArrayList<>(byId.values());
            }
        }
    }

    /** True for an access policy (policyType 0 or absent), the only kind a revoke edits. */
    static boolean isAccessPolicy(JsonObject policy) {
        return !policy.has("policyType") || policy.get("policyType").isJsonNull()
                || policy.get("policyType").getAsInt() == 0;
    }

    /**
     * True when the policy's resources are exactly {@code scope}: the same resource names, each with
     * the same set of values and no exclusion. A policy over a narrower or wider set is left alone.
     */
    static boolean coversExactly(JsonObject policy, JsonObject scope) {
        if (!policy.has("resources") || !policy.get("resources").isJsonObject()) {
            return false;
        }
        JsonObject resources = policy.getAsJsonObject("resources");
        if (!resources.keySet().equals(scope.keySet())) {
            return false;
        }
        for (String name : scope.keySet()) {
            if (!resources.get(name).isJsonObject()) {
                return false;
            }
            JsonObject resource = resources.getAsJsonObject(name);
            if (resource.has("isExcludes") && resource.get("isExcludes").getAsBoolean()) {
                return false;
            }
            if (!stringSet(resource.get("values")).equals(stringSet(scope.get(name)))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The policy items once {@code revoked} accesses are taken from the user and groups, or null when
     * no item gave them any of those accesses. An item shared with other principals keeps them with
     * everything it had; the revoked principals keep, in an item of their own, only the accesses not
     * revoked. An item left with no principal or no access is dropped.
     */
    static JsonArray withoutAccess(JsonArray items, String userName, List<String> groups, Set<String> revoked) {
        Set<String> users = userName == null ? Collections.emptySet() : Collections.singleton(userName);
        Set<String> groupSet = groups == null ? Collections.emptySet() : new HashSet<>(groups);
        JsonArray out = new JsonArray();
        boolean changed = false;
        for (JsonElement e : items) {
            JsonObject item = e.getAsJsonObject();
            Set<String> itemUsers = stringSet(item.get("users"));
            Set<String> itemGroups = stringSet(item.get("groups"));
            Set<String> hitUsers = new LinkedHashSet<>(itemUsers);
            hitUsers.retainAll(users);
            Set<String> hitGroups = new LinkedHashSet<>(itemGroups);
            hitGroups.retainAll(groupSet);
            JsonArray accesses = item.has("accesses") && item.get("accesses").isJsonArray()
                    ? item.getAsJsonArray("accesses") : new JsonArray();
            JsonArray rest = new JsonArray();
            boolean grantsRevoked = false;
            for (JsonElement a : accesses) {
                JsonObject access = a.getAsJsonObject();
                String type = access.has("type") ? access.get("type").getAsString() : null;
                if (revoked.contains(type)) {
                    grantsRevoked = true;
                } else {
                    rest.add(access);
                }
            }
            if ((hitUsers.isEmpty() && hitGroups.isEmpty()) || !grantsRevoked) {
                out.add(item);
                continue;
            }
            changed = true;

            JsonObject others = item.deepCopy();
            Set<String> otherUsers = new LinkedHashSet<>(itemUsers);
            otherUsers.removeAll(hitUsers);
            Set<String> otherGroups = new LinkedHashSet<>(itemGroups);
            otherGroups.removeAll(hitGroups);
            others.add("users", toJsonArray(otherUsers));
            others.add("groups", toJsonArray(otherGroups));
            if (!otherUsers.isEmpty() || !otherGroups.isEmpty() || !stringSet(item.get("roles")).isEmpty()) {
                out.add(others);
            }

            if (rest.size() > 0) {
                JsonObject theirs = item.deepCopy();
                theirs.add("users", toJsonArray(hitUsers));
                theirs.add("groups", toJsonArray(hitGroups));
                theirs.add("roles", new JsonArray());
                theirs.add("accesses", rest);
                out.add(theirs);
            }
        }
        return changed ? out : null;
    }

    /** True when the policy carries no item of any kind, i.e. grants and denies nothing. */
    static boolean grantsNothing(JsonObject policy) {
        for (String key : ALL_ITEM_KEYS) {
            if (policy.has(key) && policy.get(key).isJsonArray() && policy.getAsJsonArray(key).size() > 0) {
                return false;
            }
        }
        return true;
    }

    private static Set<String> stringSet(JsonElement array) {
        Set<String> out = new LinkedHashSet<>();
        if (array != null && array.isJsonArray()) {
            for (JsonElement v : array.getAsJsonArray()) {
                if (v != null && !v.isJsonNull()) {
                    out.add(v.getAsString());
                }
            }
        }
        return out;
    }

    private static JsonArray toJsonArray(Set<String> values) {
        JsonArray out = new JsonArray();
        for (String v : values) {
            out.add(v);
        }
        return out;
    }

    /** Which policy array a policy type's items live in. */
    static String itemsKeyFor(int policyType) {
        switch (policyType) {
            case 1:
                return "dataMaskPolicyItems";
            case 2:
                return "rowFilterPolicyItems";
            default:
                return "policyItems";
        }
    }

    static boolean samePrincipals(JsonObject item, String userName, List<String> groups) {
        Set<String> users = new HashSet<>();
        if (item.has("users") && item.get("users").isJsonArray()) {
            for (JsonElement u : item.getAsJsonArray("users")) {
                users.add(u.getAsString());
            }
        }
        Set<String> itemGroups = new HashSet<>();
        if (item.has("groups") && item.get("groups").isJsonArray()) {
            for (JsonElement g : item.getAsJsonArray("groups")) {
                itemGroups.add(g.getAsString());
            }
        }
        Set<String> wantUsers = userName == null ? new HashSet<>() : new HashSet<>(Collections.singleton(userName));
        return users.equals(wantUsers) && itemGroups.equals(new HashSet<>(groups));
    }

    static String describePrincipals(String userName, List<String> groups) {
        StringBuilder sb = new StringBuilder();
        if (userName != null) {
            sb.append("user '").append(userName).append("'");
        }
        if (groups != null && !groups.isEmpty()) {
            if (sb.length() > 0) {
                sb.append(" and ");
            }
            sb.append("groups ").append(groups);
        }
        return sb.toString();
    }

    static List<String> splitCsv(String csv) {
        List<String> out = new ArrayList<>();
        if (csv == null) {
            return out;
        }
        for (String g : csv.split(",")) {
            if (!g.trim().isEmpty()) {
                out.add(g.trim());
            }
        }
        return out;
    }

    /**
     * One policy item (allow / mask / row-filter) for the given principals. Masking items carry
     * {@code dataMaskInfo} (Ranger mask type such as MASK, MASK_HASH, MASK_NULL, MASK_SHOW_LAST_4,
     * or CUSTOM with a value expression); row-filter items carry {@code rowFilterInfo}.
     */
    static JsonObject buildPolicyItem(String userName, List<String> groups, String[] accessTypes, GrantSpec spec) {
        JsonObject item = new JsonObject();
        JsonArray users = new JsonArray();
        if (userName != null) {
            users.add(userName);
        }
        item.add("users", users);
        JsonArray groupArray = new JsonArray();
        if (groups != null) {
            for (String g : groups) {
                groupArray.add(g);
            }
        }
        item.add("groups", groupArray);
        item.add("roles", new JsonArray());
        JsonArray accesses = new JsonArray();
        for (String a : accessTypes) {
            String t = a.trim();
            if (t.isEmpty()) {
                continue;
            }
            JsonObject acc = new JsonObject();
            acc.addProperty("type", t);
            acc.addProperty("isAllowed", true);
            accesses.add(acc);
        }
        item.add("accesses", accesses);
        item.addProperty("delegateAdmin", false);
        if (spec != null && spec.policyType == 1) {
            JsonObject mask = new JsonObject();
            mask.addProperty("dataMaskType", spec.maskType);
            if (spec.maskConditionExpr != null) {
                mask.addProperty("conditionExpr", spec.maskConditionExpr);
            }
            if (spec.maskValueExpr != null) {
                mask.addProperty("valueExpr", spec.maskValueExpr);
            }
            item.add("dataMaskInfo", mask);
        } else if (spec != null && spec.policyType == 2) {
            JsonObject filter = new JsonObject();
            filter.addProperty("filterExpr", spec.rowFilterExpr);
            item.add("rowFilterInfo", filter);
        }
        return item;
    }

        /**
     * The extra shape of a grant beyond resources + access types. Defaults to a plain allow policy.
     * Mask types are Ranger's ({@code MASK}, {@code MASK_HASH}, {@code MASK_NULL}, {@code MASK_SHOW_LAST_4},
     * {@code CUSTOM} ...); on a tag service they are component-prefixed ({@code trino:MASK_HASH}), as are
     * the access types ({@code trino:select}).
     */
    static final class GrantSpec {
        int policyType = 0;
        String maskType;
        String maskConditionExpr;
        String maskValueExpr;
        String rowFilterExpr;
        List<String> groups = new ArrayList<>();
    }

    /**
     * Extracts the conflicting policy name from Ranger's "matching resource" (code 3010)
     * validation error, e.g. {@code policy-name=[all - entity-type, entity-classification, entity]}.
     * Returns null when the error body does not carry a policy name.
     * Package-private for unit testing.
     */
    static String parseConflictingPolicyName(String errorBody) {
        if (errorBody == null) {
            return null;
        }
        Matcher m = POLICY_NAME_IN_ERROR.matcher(errorBody);
        return m.find() ? m.group(1) : null;
    }

    static boolean userHasAllAccesses(JsonArray policyItems, String userName, String[] wanted) {
        for (JsonElement e : policyItems) {
            JsonObject it = e.getAsJsonObject();
            JsonArray users = it.has("users") ? it.getAsJsonArray("users") : new JsonArray();
            boolean hasUser = false;
            for (JsonElement u : users) {
                if (userName.equals(u.getAsString())) {
                    hasUser = true;
                    break;
                }
            }
            if (!hasUser) {
                continue;
            }
            JsonArray accesses = it.has("accesses") ? it.getAsJsonArray("accesses") : new JsonArray();
            boolean allPresent = true;
            for (String w : wanted) {
                String want = w.trim();
                if (want.isEmpty()) {
                    continue;
                }
                boolean found = false;
                for (JsonElement ae : accesses) {
                    JsonObject acc = ae.getAsJsonObject();
                    if (want.equals(acc.has("type") ? acc.get("type").getAsString() : null)
                            && acc.has("isAllowed") && acc.get("isAllowed").getAsBoolean()) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    allPresent = false;
                    break;
                }
            }
            if (allPresent) {
                return true;
            }
        }
        return false;
    }

    /** Build a brand-new allow policy for the given resource map + access. Package-private for testing. */
    static JsonObject buildPolicy(String serviceName, String policyName, String description,
                                  String userName, String accessTypes, String resourcesJson) {
        return buildPolicy(serviceName, policyName, description, userName, accessTypes, resourcesJson, new GrantSpec());
    }

    static JsonObject buildPolicy(String serviceName, String policyName, String description,
                                  String userName, String accessTypes, String resourcesJson, GrantSpec spec) {
        JsonObject p = new JsonObject();
        p.addProperty("service", serviceName);
        p.addProperty("name", policyName);
        if (description != null) {
            p.addProperty("description", description);
        }
        p.addProperty("isAuditEnabled", true);
        p.addProperty("isEnabled", true);
        p.addProperty("policyType", spec.policyType);
        p.addProperty("policyPriority", 0);

        JsonObject resources = new JsonObject();
        JsonObject parsed = JsonParser.parseString(resourcesJson).getAsJsonObject();
        for (Map.Entry<String, JsonElement> e : parsed.entrySet()) {
            JsonObject r = new JsonObject();
            JsonArray values = e.getValue().isJsonArray() ? e.getValue().getAsJsonArray() : new JsonArray();
            r.add("values", values);
            r.addProperty("isExcludes", false);
            r.addProperty("isRecursive", false);
            resources.add(e.getKey(), r);
        }
        p.add("resources", resources);

        JsonObject item = buildPolicyItem(userName, spec.groups, accessTypes.split(","), spec);
        JsonArray policyItems = new JsonArray();
        policyItems.add(item);
        p.add("policyItems", spec.policyType == 0 ? policyItems : new JsonArray());

        p.add("denyPolicyItems", new JsonArray());
        p.add("allowExceptions", new JsonArray());
        p.add("denyExceptions", new JsonArray());
        p.add("dataMaskPolicyItems", spec.policyType == 1 ? policyItems : new JsonArray());
        p.add("rowFilterPolicyItems", spec.policyType == 2 ? policyItems : new JsonArray());
        return p;
    }

    /** Poll GET-by-id until the policy is readable (proxy for "persisted + indexed"). */
    private long pollReadable(String baseUrl, String auth, long policyId, long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
        Exception lastErr = null;
        while (System.nanoTime() < deadline) {
            try {
                HttpResponse r = http(baseUrl + "/service/public/v2/api/policy/" + policyId, "GET", auth, null);
                if (r.statusCode == 200) {
                    LOG.info("Ranger policy id={} verified readable", policyId);
                    return policyId;
                }
                lastErr = new IllegalStateException("policy GET returned HTTP " + r.statusCode);
            } catch (Exception e) {
                lastErr = e;
            }
            Thread.sleep(2000);
        }
        throw new IllegalStateException("Ranger policy id=" + policyId
                + " not readable within " + timeoutMs + "ms — last error: "
                + (lastErr == null ? "n/a" : lastErr.getMessage()));
    }

    // ------------------------------------------------------------------
    // HTTP + small helpers (mirrors CreateRangerServiceServerAction)
    // ------------------------------------------------------------------

    private HttpResponse http(String urlAsString, String method, String auth, String jsonBody) throws Exception {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(urlAsString);
            connection = (HttpURLConnection) url.openConnection();
            connection.setRequestMethod(method);
            connection.setConnectTimeout(20000);
            connection.setReadTimeout(20000);
            connection.setRequestProperty("Accept", "application/json");
            if (auth != null) {
                connection.setRequestProperty("Authorization", auth);
            }
            if (jsonBody != null) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json");
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                connection.getOutputStream().write(bytes);
                connection.getOutputStream().flush();
            }
            int code = connection.getResponseCode();
            String body;
            try (var in = (code >= 200 && code < 400)
                    ? connection.getInputStream()
                    : connection.getErrorStream()) {
                body = (in != null) ? new String(in.readAllBytes(), StandardCharsets.UTF_8) : "";
            }
            LOG.debug("HTTP {} '{}' returned {} body='{}'", method, urlAsString, code, body);
            return new HttpResponse(code, body);
        } finally {
            if (connection != null) {
                connection.disconnect();
            }
        }
    }

    private static String buildBasicAuth(String userName, String password) {
        String raw = userName + ":" + password;
        return "Basic " + Base64.getEncoder().encodeToString(raw.getBytes(StandardCharsets.UTF_8));
    }

    /** Query-string encoding (form rules: space → '+'). */
    private static String urlEncode(String value) {
        try {
            return URLEncoder.encode(value, StandardCharsets.UTF_8.name());
        } catch (Exception e) {
            return value;
        }
    }

    /** Path-segment encoding (RFC-3986: space → %20). Ranger 404s on '+' in policy-name path segments. */
    private static String pathSegmentEncode(String value) {
        return urlEncode(value).replace("+", "%20");
    }

    private static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static long parseLong(String value, long defaultValue) {
        if (isBlank(value)) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /** Returns the name of the first blank required param (name,value pairs), or null if all present. */
    private static String firstMissing(String... namesAndValues) {
        for (int i = 0; i + 1 < namesAndValues.length; i += 2) {
            if (isBlank(namesAndValues[i + 1])) {
                return namesAndValues[i];
            }
        }
        return null;
    }

    private static String escape(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private static String toJson(Map<String, Object> map) {
        StringBuilder builder = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, Object> entry : map.entrySet()) {
            if (!first) {
                builder.append(',');
            }
            first = false;
            builder.append('"').append(escape(entry.getKey())).append('"').append(':');
            Object value = entry.getValue();
            if (value == null) {
                builder.append("null");
            } else if (value instanceof Number || value instanceof Boolean) {
                builder.append(value.toString());
            } else {
                builder.append('"').append(escape(String.valueOf(value))).append('"');
            }
        }
        builder.append('}');
        return builder.toString();
    }

    private static class HttpResponse {
        final int statusCode;
        final String body;

        HttpResponse(int statusCode, String body) {
            this.statusCode = statusCode;
            this.body = body;
        }
    }
}
