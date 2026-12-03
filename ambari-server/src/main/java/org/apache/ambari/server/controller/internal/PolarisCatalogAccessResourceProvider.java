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

package org.apache.ambari.server.controller.internal;

import static org.apache.ambari.server.controller.KerberosHelperImpl.BASE_LOG_DIR;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.apache.ambari.server.AmbariException;
import org.apache.ambari.server.Role;
import org.apache.ambari.server.RoleCommand;
import org.apache.ambari.server.StaticallyInject;
import org.apache.ambari.server.actionmanager.ActionManager;
import org.apache.ambari.server.actionmanager.Stage;
import org.apache.ambari.server.actionmanager.StageFactory;
import org.apache.ambari.server.controller.AmbariManagementController;
import org.apache.ambari.server.controller.ExecuteActionRequest;
import org.apache.ambari.server.controller.RequestStatusResponse;
import org.apache.ambari.server.controller.spi.NoSuchParentResourceException;
import org.apache.ambari.server.controller.spi.NoSuchResourceException;
import org.apache.ambari.server.controller.spi.Predicate;
import org.apache.ambari.server.controller.spi.Request;
import org.apache.ambari.server.controller.spi.RequestStatus;
import org.apache.ambari.server.controller.spi.Resource;
import org.apache.ambari.server.controller.spi.ResourceAlreadyExistsException;
import org.apache.ambari.server.controller.spi.SystemException;
import org.apache.ambari.server.controller.spi.UnsupportedPropertyException;
import org.apache.ambari.server.security.authorization.RoleAuthorization;
import org.apache.ambari.server.serveraction.polaris.EnsurePolarisCatalogAccessServerAction;
import org.apache.ambari.server.state.Cluster;
import org.apache.ambari.server.state.Clusters;
import org.apache.ambari.server.state.svccomphost.ServiceComponentHostServerActionEvent;
import org.apache.ambari.server.utils.StageUtils;
import org.apache.commons.lang.StringUtils;
import org.springframework.security.core.Authentication;

import com.google.gson.Gson;
import com.google.inject.Inject;

/**
 * Resource provider for {@code POST /api/v1/clusters/{cluster}/polaris_catalog_access}.
 *
 * <p>Schedules {@link EnsurePolarisCatalogAccessServerAction}, which gives an engine release its own principal on a
 * catalog of the cluster's Apache Polaris with the administrator credentials Ambari holds in {@code polaris-env}, or
 * with {@code revoke} set to {@code true} removes that principal (and the catalog with {@code dropCatalog}). The
 * Polaris endpoint is the cluster's own: the request cannot name another one.
 *
 * <p>Because it acts with those administrator credentials, only cluster administrators of the cluster named in the
 * request may ask for it.
 *
 * <p>Mirrors {@link RangerPolicyResourceProvider} in structure.
 */
@StaticallyInject
public class PolarisCatalogAccessResourceProvider extends AbstractControllerResourceProvider {

    private static final String CATEGORY = "PolarisCatalogAccess";

    private static final String PROPERTY_CLUSTER_NAME    = "cluster_name";
    private static final String PROPERTY_CLUSTER_NAME_NS = "Clusters/cluster_name";
    private static final String PROPERTY_CONTEXT         = "context";
    private static final String PROPERTY_CONTEXT_NS      = "RequestInfo/context";
    private static final String PROPERTY_TIMEOUT         = "timeoutSeconds";

    private static final String PROPERTY_PRINCIPAL_NAME  = "principalName";
    private static final String PROPERTY_CATALOG_NAME    = "catalogName";
    private static final String PROPERTY_CLIENT_SECRET   = "principalClientSecret";
    private static final String PROPERTY_REVOKE          = "revoke";
    private static final String PROPERTY_DROP_CATALOG    = "dropCatalog";

    /** What the request may say, passed to the action as it is; each is also accepted under {@code PolarisCatalogAccess/}. */
    private static final List<String> ACTION_PROPERTIES = Collections.unmodifiableList(Arrays.asList(
            PROPERTY_PRINCIPAL_NAME, "principalRoleName", PROPERTY_CLIENT_SECRET,
            PROPERTY_CATALOG_NAME, "catalogRoleName", "createCatalog", "baseLocation", "allowedLocations",
            "s3Endpoint", "s3Region", "s3PathStyleAccess", "stsUnavailable", "s3AccessKeyId", "s3SecretAccessKey",
            PROPERTY_REVOKE, PROPERTY_DROP_CATALOG));

    private static final Set<String> PROPERTY_IDS;
    private static final Map<Resource.Type, String> KEY_PROPERTY_IDS;

    static {
        Set<String> propertyIds = new HashSet<>();
        Collections.addAll(propertyIds, PROPERTY_CLUSTER_NAME, PROPERTY_CLUSTER_NAME_NS,
                PROPERTY_CONTEXT, PROPERTY_CONTEXT_NS, PROPERTY_TIMEOUT, CATEGORY + "/" + PROPERTY_TIMEOUT);
        for (String property : ACTION_PROPERTIES) {
            propertyIds.add(property);
            propertyIds.add(CATEGORY + "/" + property);
        }
        PROPERTY_IDS = Collections.unmodifiableSet(propertyIds);

        Map<Resource.Type, String> keyPropertyIds = new HashMap<>();
        keyPropertyIds.put(Resource.Type.Cluster, PROPERTY_CLUSTER_NAME_NS);
        KEY_PROPERTY_IDS = Collections.unmodifiableMap(keyPropertyIds);
    }

    /**
     * The action acts as the Polaris administrator of the cluster, so it is reserved to cluster administrators, as
     * the Ranger grants of {@link RangerPolicyResourceProvider} are.
     */
    private static final Set<RoleAuthorization> REQUIRED_CREATE_AUTHORIZATIONS =
            EnumSet.of(RoleAuthorization.CLUSTER_TOGGLE_KERBEROS);

    private static final Gson GSON = new Gson();

    @Inject
    private static StageFactory stageFactory;

    private final AmbariManagementController managementController;
    private final Clusters clusters;
    private final ActionManager actionManager;

    @Inject
    public PolarisCatalogAccessResourceProvider(AmbariManagementController controller) {
        super(Resource.Type.POLARIS_CATALOG_ACCESS, PROPERTY_IDS, KEY_PROPERTY_IDS, controller);
        this.managementController = controller;
        this.clusters = controller.getClusters();
        this.actionManager = controller.getActionManager();
        setRequiredCreateAuthorizations(REQUIRED_CREATE_AUTHORIZATIONS);
    }

    @Override
    protected Set<String> getPKPropertyIds() {
        return new HashSet<>(KEY_PROPERTY_IDS.values());
    }

    @Override
    public Map<Resource.Type, String> getKeyPropertyIds() {
        return KEY_PROPERTY_IDS;
    }

    @Override
    public Set<String> getPropertyIds() {
        return PROPERTY_IDS;
    }

    @Override
    protected boolean isAuthorizedToCreateResources(Authentication authentication, Request request) {
        return isAuthorizedOnRequestedClusters(authentication, request,
                PolarisCatalogAccessResourceProvider::clusterNameOf, getRequiredCreateAuthorizations());
    }

    @Override
    protected RequestStatus createResourcesAuthorized(Request request)
            throws SystemException, UnsupportedPropertyException,
            ResourceAlreadyExistsException, NoSuchParentResourceException {

        Set<Map<String, Object>> items = request.getProperties();
        if (items == null || items.isEmpty()) {
            throw new SystemException("No properties supplied");
        }

        RequestStatusResponse statusResponse = null;

        for (Map<String, Object> properties : items) {
            String clusterName = clusterNameOf(properties);
            if (StringUtils.isBlank(clusterName)) {
                throw new SystemException("clusterName is required");
            }

            Map<String, String> commandParameters = new LinkedHashMap<>();
            commandParameters.put("clusterName", clusterName);
            for (String property : ACTION_PROPERTIES) {
                String value = valueOf(properties, property);
                if (StringUtils.isNotBlank(value)) {
                    commandParameters.put(property, value);
                }
            }
            boolean revoke = Boolean.parseBoolean(commandParameters.get(PROPERTY_REVOKE));
            boolean dropCatalog = Boolean.parseBoolean(commandParameters.get(PROPERTY_DROP_CATALOG));
            String principalName = commandParameters.get(PROPERTY_PRINCIPAL_NAME);
            if (StringUtils.isBlank(principalName)) {
                throw new SystemException("principalName is required");
            }
            if (dropCatalog && !revoke) {
                throw new SystemException("dropCatalog applies to a revoke only");
            }
            if (StringUtils.isBlank(commandParameters.get(PROPERTY_CATALOG_NAME)) && (!revoke || dropCatalog)) {
                throw new SystemException("catalogName is required");
            }
            if (!revoke && StringUtils.isBlank(commandParameters.get(PROPERTY_CLIENT_SECRET))) {
                throw new SystemException("principalClientSecret is required");
            }
            String context = firstNonBlank(
                    stringValue(properties.get(PROPERTY_CONTEXT)),
                    stringValue(properties.get(PROPERTY_CONTEXT_NS)),
                    revoke ? "Revoke Polaris catalog access" : "Ensure Polaris catalog access");
            int timeoutSeconds = 180;
            try {
                String timeout = valueOf(properties, PROPERTY_TIMEOUT);
                if (StringUtils.isNotBlank(timeout)) {
                    timeoutSeconds = (int) Double.parseDouble(timeout);
                }
            } catch (NumberFormatException notANumber) {
                throw new SystemException("timeoutSeconds must be a number of seconds");
            }
            commandParameters.put(PROPERTY_TIMEOUT, String.valueOf(timeoutSeconds));

            try {
                Cluster cluster     = clusters.getCluster(clusterName);
                long requestId      = actionManager.getNextRequestId();
                String logDirectory = BASE_LOG_DIR + File.separator + requestId;

                Stage stage = stageFactory.createNew(
                        requestId,
                        logDirectory,
                        cluster.getClusterName(),
                        cluster.getClusterId(),
                        context,
                        GSON.toJson(commandParameters),
                        "{}"
                );
                stage.setStageId(1L);

                stage.addServerActionCommand(
                        EnsurePolarisCatalogAccessServerAction.class.getName(),
                        null,
                        Role.AMBARI_SERVER_ACTION,
                        RoleCommand.EXECUTE,
                        cluster.getClusterName(),
                        new ServiceComponentHostServerActionEvent(null, System.currentTimeMillis()),
                        commandParameters,
                        revoke ? "Revoke Polaris catalog access" : "Ensure Polaris catalog access",
                        managementController.findConfigurationTagsWithOverrides(cluster, null, null),
                        timeoutSeconds,
                        false,
                        false
                );

                String clusterHostInfo = StageUtils.getGson().toJson(StageUtils.getClusterHostInfo(cluster));
                ExecuteActionRequest executeActionRequest = new ExecuteActionRequest(cluster.getClusterName(),
                        "ENSURE_POLARIS_CATALOG_ACCESS", Collections.emptyMap(), false);

                actionManager.sendActions(Collections.singletonList(stage), clusterHostInfo, executeActionRequest);
                statusResponse = new RequestStatusResponse(requestId);

            } catch (AmbariException exception) {
                throw new SystemException("Cluster not found: " + clusterName, exception);
            } catch (Exception exception) {
                throw new SystemException("Failed to enqueue the Polaris catalog access of principal '"
                        + principalName + "': " + exception.getMessage(), exception);
            }
        }

        return getRequestStatus(statusResponse, null);
    }

    @Override
    public Set<Resource> getResources(Request request, Predicate predicate)
            throws SystemException, UnsupportedPropertyException, NoSuchResourceException, NoSuchParentResourceException {
        throw new UnsupportedOperationException("GET not supported for PolarisCatalogAccess");
    }

    @Override
    public RequestStatus updateResources(Request request, Predicate predicate)
            throws SystemException, UnsupportedPropertyException, NoSuchResourceException, NoSuchParentResourceException {
        throw new UnsupportedOperationException("PUT not supported for PolarisCatalogAccess");
    }

    /**
     * The cluster a request item acts on. Authorization and the operation both resolve it here so
     * that the permission check is made on the cluster that is really touched.
     */
    private static String clusterNameOf(Map<String, Object> properties) {
        return firstNonBlank(
                stringValue(properties.get(PROPERTY_CLUSTER_NAME)),
                stringValue(properties.get(PROPERTY_CLUSTER_NAME_NS)));
    }

    /** A property of the request, named plainly or under {@code PolarisCatalogAccess/}. */
    private static String valueOf(Map<String, Object> properties, String name) {
        return firstNonBlank(stringValue(properties.get(name)), stringValue(properties.get(CATEGORY + "/" + name)));
    }

    private static String stringValue(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (StringUtils.isNotBlank(value)) {
                return value;
            }
        }
        return null;
    }
}
