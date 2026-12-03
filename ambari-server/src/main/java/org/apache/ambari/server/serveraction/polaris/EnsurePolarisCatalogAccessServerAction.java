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

package org.apache.ambari.server.serveraction.polaris;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentMap;

import org.apache.ambari.server.AmbariException;
import org.apache.ambari.server.actionmanager.HostRoleStatus;
import org.apache.ambari.server.agent.CommandReport;
import org.apache.ambari.server.controller.AmbariManagementController;
import org.apache.ambari.server.serveraction.AbstractServerAction;
import org.apache.ambari.server.state.Cluster;
import org.apache.ambari.server.state.Config;
import org.apache.ambari.server.utils.SecretReference;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.google.gson.Gson;
import com.google.inject.Inject;

/**
 * Gives an engine release its own access to a catalog of the cluster's Apache Polaris, with the Polaris administrator
 * credentials Ambari holds in {@code polaris-env}, or with {@code revoke=true} takes it back (see
 * {@link PolarisCatalogAccess}). Callers such as the KDPS view cannot read that administrator's password, which the
 * REST API only ever answers as a secret reference.
 *
 * <p>The Polaris endpoint and realm come from the cluster's own configuration, never from the request, so the
 * administrator credentials cannot be sent anywhere else.
 *
 * <p>The structured output reports {@code clientId}, the principal's client id (not a secret), and what was created;
 * the principal's secret is the one the caller sent as {@code principalClientSecret}.
 */
public class EnsurePolarisCatalogAccessServerAction extends AbstractServerAction {

    private static final Logger LOG = LoggerFactory.getLogger(EnsurePolarisCatalogAccessServerAction.class);

    private static final Gson GSON = new Gson();

    static final String POLARIS_ENV = "polaris-env";
    static final String POLARIS_APPLICATION = "polaris-application-properties";

    @Inject
    private AmbariManagementController managementController;

    @Override
    public CommandReport execute(ConcurrentMap<String, Object> requestSharedDataContext) throws AmbariException {
        Map<String, String> params = getCommandParameters();
        if (params == null) {
            params = Map.of();
        }
        String clusterName = trimToNull(params.get("clusterName"));
        boolean revoke = "true".equalsIgnoreCase(trimToNull(params.get("revoke")));
        boolean dropCatalog = "true".equalsIgnoreCase(trimToNull(params.get("dropCatalog")));

        PolarisCatalogAccess.Request req = new PolarisCatalogAccess.Request();
        req.principalName = trimToNull(params.get("principalName"));
        req.principalRoleName = firstNonBlank(params.get("principalRoleName"),
                req.principalName == null ? null : req.principalName + "-role");
        req.catalogName = trimToNull(params.get("catalogName"));
        req.catalogRoleName = firstNonBlank(params.get("catalogRoleName"), "content-admin");
        req.principalClientSecret = trimToNull(params.get("principalClientSecret"));
        req.createCatalog = "true".equalsIgnoreCase(trimToNull(params.get("createCatalog")));
        req.baseLocation = trimToNull(params.get("baseLocation"));
        req.allowedLocations = splitCsv(params.get("allowedLocations"));
        req.s3Endpoint = trimToNull(params.get("s3Endpoint"));
        req.s3Region = firstNonBlank(params.get("s3Region"), "us-east-1");
        req.s3PathStyleAccess = !"false".equalsIgnoreCase(trimToNull(params.get("s3PathStyleAccess")));
        req.stsUnavailable = !"false".equalsIgnoreCase(trimToNull(params.get("stsUnavailable")));
        req.s3AccessKeyId = trimToNull(params.get("s3AccessKeyId"));
        req.s3SecretAccessKey = trimToNull(params.get("s3SecretAccessKey"));

        actionLog.writeStdOut((revoke ? "Revoking" : "Ensuring") + " Polaris catalog access: cluster=" + clusterName
                + ", principal=" + req.principalName + ", catalog=" + req.catalogName
                + (revoke ? ", drop catalog=" + dropCatalog : ", create catalog=" + req.createCatalog));

        if (clusterName == null) {
            return fail("Required parameter 'clusterName' is missing or empty");
        }
        if (req.principalName == null) {
            return fail("Required parameter 'principalName' is missing or empty");
        }
        if (req.catalogName == null && (!revoke || dropCatalog)) {
            return fail("Required parameter 'catalogName' is missing or empty");
        }
        if (!revoke) {
            if (req.principalClientSecret == null || !req.principalClientSecret.matches("^[0-9a-f]{32}$")) {
                return fail("Parameter 'principalClientSecret' must be 32 lower-case hexadecimal characters, the only"
                        + " form Polaris accepts for a client secret");
            }
            if (req.createCatalog && req.baseLocation == null) {
                return fail("Parameter 'baseLocation' is required to create the catalog");
            }
        }

        try {
            Cluster cluster = managementController.getClusters().getCluster(clusterName);
            String problem = readPolaris(cluster, clusterName, req);
            if (problem != null) {
                return fail(problem);
            }
            actionLog.writeStdOut("Using Polaris at " + req.managementUri + " (realm " + req.realm
                    + ") with administrator " + req.adminClientId);

            PolarisCatalogAccess polaris = new PolarisCatalogAccess();
            PolarisCatalogAccess.Result result = revoke ? polaris.revoke(req, dropCatalog) : polaris.ensure(req);

            Map<String, Object> out = new HashMap<>();
            out.put("clusterName", clusterName);
            out.put("principalName", req.principalName);
            out.put("catalogName", req.catalogName);
            out.put("restUri", req.restUri);
            out.put("managementUri", req.managementUri);
            out.put("realm", req.realm);
            String message;
            if (revoke) {
                out.put("principalRemoved", result.principalRemoved);
                out.put("catalogDropped", result.catalogDropped);
                message = "Polaris principal '" + req.principalName + "' "
                        + (result.principalRemoved ? "removed" : "was already gone")
                        + (dropCatalog ? "; catalog '" + req.catalogName + "' "
                        + (result.catalogDropped ? "dropped" : "kept") : "");
            } else {
                out.put("clientId", result.clientId);
                out.put("principalCreated", result.principalCreated);
                out.put("catalogCreated", result.catalogCreated);
                out.put("grantsApplied", result.grantsApplied);
                message = "Polaris principal '" + req.principalName + "' "
                        + (result.principalCreated ? "created" : "already existed") + " and its credential set; catalog '"
                        + req.catalogName + "' " + (result.catalogCreated ? "created" : "left as it is") + "; role grants "
                        + (result.grantsApplied ? "applied" : "refused");
            }
            if (result.warning != null) {
                out.put("warning", result.warning);
                actionLog.writeStdOut(result.warning);
            }
            actionLog.writeStdOut(message);
            LOG.info("{} (cluster '{}')", message, clusterName);
            return createCommandReport(0, HostRoleStatus.COMPLETED, GSON.toJson(out), actionLog.getStdOut(),
                    actionLog.getStdErr());
        } catch (Exception exception) {
            String error = "Failed to " + (revoke ? "revoke" : "ensure") + " Polaris catalog access for principal '"
                    + req.principalName + "': " + exception.getMessage();
            LOG.error(error, exception);
            return fail(error);
        }
    }

    /**
     * Fills in where the cluster's Polaris is and who its administrator is, from the POLARIS service: the first
     * {@code POLARIS_SERVER} host by name, the TLS switch and ports, the realm and its header, and {@code polaris-env}'s
     * administrator.
     *
     * @return what is missing, or {@code null} when the request is complete
     */
    private String readPolaris(Cluster cluster, String clusterName, PolarisCatalogAccess.Request req)
            throws AmbariException {
        Config env = cluster.getDesiredConfigByType(POLARIS_ENV);
        if (env == null) {
            return "Cluster " + clusterName + " has no '" + POLARIS_ENV + "' configuration: the POLARIS service is not"
                    + " installed";
        }
        TreeSet<String> hosts;
        try {
            hosts = new TreeSet<>(cluster.getService("POLARIS").getServiceComponent("POLARIS_SERVER")
                    .getServiceComponentHosts().keySet());
        } catch (AmbariException | RuntimeException noPolaris) {
            return "Cluster " + clusterName + " has no POLARIS_SERVER component: " + noPolaris.getMessage();
        }
        if (hosts.isEmpty()) {
            return "Cluster " + clusterName + " has no host running POLARIS_SERVER";
        }
        Map<String, String> envProperties = new HashMap<>(env.getProperties());
        Config application = cluster.getDesiredConfigByType(POLARIS_APPLICATION);
        Map<String, String> applicationProperties = application == null ? Map.of() : application.getProperties();

        boolean tls = "true".equalsIgnoreCase(trimToNull(envProperties.get("polaris_ssl_enabled")));
        String port = firstNonBlank(
                applicationProperties.get(tls ? "quarkus.http.ssl-port" : "quarkus.http.port"), tls ? "8443" : "8181");
        String base = (tls ? "https" : "http") + "://" + hosts.first() + ":" + port;
        req.restUri = base + "/api/catalog";
        req.managementUri = base + "/api/management/v1";

        String realms = firstNonBlank(applicationProperties.get("polaris.realm-context.realms"),
                envProperties.get("polaris_bootstrap_realms"), "POLARIS");
        req.realm = realms.split(",")[0].trim();
        req.realmHeaderName = trimToNull(applicationProperties.get("polaris.realm-context.header-name"));
        req.realmHeaderRequired =
                "true".equalsIgnoreCase(trimToNull(applicationProperties.get("polaris.realm-context.require-header")));

        req.adminClientId = trimToNull(envProperties.get("polaris_admin_username"));
        if (req.adminClientId == null) {
            return POLARIS_ENV + "/polaris_admin_username is not set for cluster " + clusterName;
        }
        SecretReference.replaceReferencesWithPasswords(envProperties, cluster);
        req.adminClientSecret = trimToNull(envProperties.get("polaris_admin_password"));
        if (req.adminClientSecret == null) {
            return "Could not resolve " + POLARIS_ENV + "/polaris_admin_password for cluster " + clusterName;
        }
        return null;
    }

    private CommandReport fail(String message) {
        actionLog.writeStdErr(message);
        LOG.error(message);
        return createCommandReport(0, HostRoleStatus.FAILED, "{}", actionLog.getStdOut(), actionLog.getStdErr());
    }

    private static List<String> splitCsv(String csv) {
        List<String> out = new ArrayList<>();
        if (csv != null) {
            for (String part : csv.split(",")) {
                if (!part.trim().isEmpty()) {
                    out.add(part.trim());
                }
            }
        }
        return out;
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            String trimmed = trimToNull(value);
            if (trimmed != null) {
                return trimmed;
            }
        }
        return null;
    }

    private static String trimToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
