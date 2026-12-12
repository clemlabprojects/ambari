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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The object store of the default catalog of a Polaris release KDPS installs: what the wizard's "Default catalog"
 * fields become for the step that prepares the store ({@code POLARIS_DEFAULT_CATALOG_STORAGE}) and for the chart.
 *
 * <p>The step and the chart are planned from the same answers here, so that the chart is never pointed at a Secret
 * or a bucket the step does not prepare.
 */
public final class PolarisCatalogStorage {

    /** The {@code platformOps} entry of a service definition that asks for the step. */
    public static final String PLATFORM_OP = "polaris.defaultCatalogStorage";
    /** The wizard toggle the entry is gated on unless it names another ({@code when}). */
    public static final String ENABLED_FIELD = "defaultCatalog.enabled";
    /** The keys of the Secret the chart's catalog Job reads the S3 key from. */
    public static final String ACCESS_KEY = "access-key";
    public static final String SECRET_KEY = "secret-key";

    private PolarisCatalogStorage() {}

    /** Whether the wizard turned the default catalog on. An untouched form prepares nothing. */
    public static boolean enabled(Map<String, Object> formValues, String field) {
        Object raw = formValues == null ? null : ConfigResolutionService.getByDottedPath(formValues, field);
        return raw != null && "true".equalsIgnoreCase(String.valueOf(raw).trim());
    }

    /** The Secret KDPS writes the S3 key of the release's default catalog to. */
    public static String secretName(String releaseName) {
        return releaseName + "-default-catalog-s3";
    }

    /** The step's parameters, from the wizard's form. */
    public static Map<String, Object> stepParams(Map<String, Object> formValues, String releaseName, String namespace,
                                                 String serviceKey) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("releaseName", releaseName);
        params.put("namespace", namespace);
        params.put("serviceKey", serviceKey);
        params.put("bucketName", form(formValues, "defaultCatalog.bucket"));
        params.put("s3Endpoint", form(formValues, "defaultCatalog.s3Endpoint"));
        params.put("s3Region", form(formValues, "defaultCatalog.s3Region"));
        params.put("s3AccessKeyId", form(formValues, "defaultCatalog.accessKey"));
        params.put("s3SecretAccessKey", form(formValues, "defaultCatalog.secretKey"));
        params.put("s3CredentialSecret", form(formValues, "defaultCatalog.credentialSecret"));
        String contextId = form(formValues, "platformContextId");
        if (!contextId.isBlank()) {
            params.put("_platformContextId", contextId);
        }
        return params;
    }

    /** The bucket of the catalog: the one named in the wizard, else one named after the release and namespace. */
    public static String bucket(Map<String, Object> stepParams) {
        String named = text(stepParams.get("bucketName"));
        return named.isBlank()
                ? PolarisProvisioningService.deterministicBucketName(text(stepParams.get("releaseName")),
                        text(stepParams.get("namespace")))
                : named;
    }

    /**
     * The chart values that point the catalog Job at what the step prepares (Helm path to value).
     *
     * @param stepParams      the step's parameters, see {@link #stepParams}
     * @param contextResolved the platform context's resolved fields ({@code ozone.s3Endpoint}, ...), or null
     */
    public static Map<String, String> chartOverrides(Map<String, Object> stepParams,
                                                     Map<String, String> contextResolved) {
        Map<String, String> context = contextResolved == null ? Map.of() : contextResolved;
        Map<String, String> overrides = new LinkedHashMap<>();
        String operatorSecret = text(stepParams.get("s3CredentialSecret"));
        overrides.put("defaultCatalog.s3.existingSecret",
                operatorSecret.isBlank() ? secretName(text(stepParams.get("releaseName"))) : operatorSecret);
        overrides.put("defaultCatalog.s3.accessKeyKey", ACCESS_KEY);
        overrides.put("defaultCatalog.s3.secretKeyKey", SECRET_KEY);
        overrides.put("defaultCatalog.baseLocation", "s3://" + bucket(stepParams) + "/warehouse/");
        String endpoint = firstNonBlank(text(stepParams.get("s3Endpoint")), context.get("ozone.s3Endpoint"));
        if (endpoint != null) {
            overrides.put("defaultCatalog.s3.endpoint", endpoint);
        }
        overrides.put("defaultCatalog.s3.region",
                firstNonBlank(text(stepParams.get("s3Region")), context.get("ozone.s3Region"), "us-east-1"));
        overrides.put("defaultCatalog.s3.pathStyleAccess",
                "false".equalsIgnoreCase(firstNonBlank(context.get("ozone.s3PathStyleAccess"), "true")) ? "false" : "true");
        return overrides;
    }

    private static String form(Map<String, Object> formValues, String field) {
        return formValues == null ? "" : text(ConfigResolutionService.getByDottedPath(formValues, field));
    }

    private static String text(Object value) {
        return value == null ? "" : String.valueOf(value).trim();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value.trim();
            }
        }
        return null;
    }
}
