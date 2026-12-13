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
package org.apache.ambari.view.k8s.model;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Defaults of the Ranger plugin embedded in Apache Polaris, as the files KDPS writes for the polaris chart.
 *
 * <p>Polaris reads no {@code ranger-*.xml}: the chart turns each {@code ranger.plugin.polaris.<suffix>} property of
 * the security file into {@code polaris.authorization.ranger.authz.default.<suffix>}, passes {@code xasecure.*}
 * through, and leaves out the properties without a value. The paths are the chart's own mount points.
 */
public final class RangerPolarisConfigDefaults {

    /** The directory the chart mounts a writable volume on for the plugin (ranger.policyCacheDir). */
    public static final String POLICY_CACHE_DIR = "/var/lib/polaris/ranger/policycache";

    private static final String AUDIT_SPOOL_DIR = POLICY_CACHE_DIR + "/audit";

    private RangerPolarisConfigDefaults() {}

    /** Core plugin settings: policy source, polling and cache directory. */
    public static Map<String, String> pluginProperties(String serviceName) {
        String prefix = "ranger.plugin." + serviceName + ".";
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put(prefix + "service.name", serviceName);
        properties.put(prefix + "policy.rest.url", "");
        properties.put(prefix + "policy.source.impl", "org.apache.ranger.admin.client.RangerAdminRESTClient");
        properties.put(prefix + "policy.pollIntervalMs", "30000");
        properties.put(prefix + "policy.cache.dir", POLICY_CACHE_DIR);
        properties.put(prefix + "policy.rest.client.connection.timeoutMs", "120000");
        properties.put(prefix + "policy.rest.client.read.timeoutMs", "30000");
        return properties;
    }

    /** Client TLS of the plugin towards Ranger Admin; the chart rewrites the truststore and credential paths. */
    public static Map<String, String> policymgrSsl() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("xasecure.policymgr.clientssl.truststore", "/etc/polaris/ranger/ssl/truststore.jks");
        properties.put("xasecure.policymgr.clientssl.truststore.password", "changeit");
        properties.put("xasecure.policymgr.clientssl.truststore.type", "jks");
        properties.put("xasecure.policymgr.clientssl.keystore", "");
        properties.put("xasecure.policymgr.clientssl.keystore.password", "");
        properties.put("xasecure.policymgr.clientssl.keystore.type", "jks");
        return properties;
    }

    /** Kerberos login of the plugin: off unless the deploy turns it on with the release's keytab. */
    public static Map<String, String> security(String serviceName) {
        String prefix = "ranger.plugin." + serviceName + ".";
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put(prefix + "ugi.initialize", "false");
        properties.put(prefix + "ugi.login.type", "keytab");
        properties.put(prefix + "ugi.keytab.file", "/etc/security/keytabs/service.keytab");
        properties.put(prefix + "ugi.keytab.principal", "");
        return properties;
    }

    /**
     * No audit destination by default: Polaris bundles Ranger's file, HDFS and Solr writers, not the log4j one. Solr is
     * switched on from the platform context's Ranger audit settings (see
     * {@link org.apache.ambari.view.k8s.utils.RangerAuditDestinations}).
     */
    public static Map<String, String> audit() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("xasecure.audit.is.enabled", "true");
        // Polaris does not bundle Ranger's log4j audit writer: a log4j destination fails every authorization.
        properties.put("xasecure.audit.destination.log4j", "false");
        properties.put("xasecure.audit.destination.solr", "false");
        properties.put("xasecure.audit.destination.solr.urls", "");
        properties.put("xasecure.audit.destination.solr.zookeepers", "");
        properties.put("xasecure.audit.solr.collection.name", "ranger_audits");
        properties.put("xasecure.audit.destination.solr.batch.filespool.dir", AUDIT_SPOOL_DIR + "/solr");
        properties.put("xasecure.audit.destination.hdfs", "false");
        properties.put("xasecure.audit.destination.hdfs.batch.filespool.dir", AUDIT_SPOOL_DIR + "/hdfs");
        properties.put("xasecure.audit.destination.db", "false");
        return properties;
    }
}
