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

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.apache.ambari.view.k8s.utils.AmbariActionClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Resolves a context-schema field's value live from Ambari for a MANAGED context, keyed by
 * the field's {@code managedResolver} (e.g. {@code atlas.url}, {@code ranger.url},
 * {@code kerberos.realm}). Host/port discovery mirrors {@code DiscoveryResource}.
 *
 * <p>One instance per resolution pass (memoizes component-host lookups). Unknown keys return
 * {@code null} so a fragment a downstream company adds without a built-in resolver simply
 * yields a blank live value (the operator can still set it on an external context).
 */
public class ManagedContextResolver {

    private static final Logger LOG = LoggerFactory.getLogger(ManagedContextResolver.class);

    private final AmbariActionClient ambari;
    private final String cluster;

    // Memoized lookups (per pass)
    private List<String> atlasHosts;
    private Boolean atlasResolved;
    private List<String> rangerHosts;
    private Boolean rangerResolved;
    private List<String> hms;
    private Boolean hmsResolved;
    private List<String> hs2;
    private Boolean hs2Resolved;

    /** Keys left without a value because Ambari could not be asked (see {@link #unread}). */
    private final Set<String> unread = new HashSet<>();
    /** Whether a call to Ambari failed while the current key was looked up. */
    private boolean callFailed;

    public ManagedContextResolver(AmbariActionClient ambari, String cluster) {
        this.ambari = ambari;
        this.cluster = cluster;
    }

    public boolean available() {
        return ambari != null && cluster != null && !cluster.isBlank();
    }

    /** Resolve a single {@code managedResolver} key, or null when unknown/unavailable. */
    public String resolve(String key) {
        if (key == null) {
            return null;
        }
        if (!available()) {
            unread.add(key);
            return null;
        }
        callFailed = false;
        String value = lookup(key);
        if (value == null && callFailed) {
            unread.add(key);
        }
        return value;
    }

    /**
     * Whether a key resolved to no value because Ambari could not be asked (no Ambari to ask, or a call to it
     * failed) rather than because the cluster does not set it. A caller that acts on a missing value, such as
     * removing what it no longer finds, must not read such a key as "not set".
     */
    public boolean unread(String key) {
        return unread.contains(key);
    }

    private String lookup(String key) {
        try {
            switch (key) {
                case "atlas.url":               return atlasUrl();
                case "atlas.authMode":          return atlasAuthMode();
                case "atlas.aclMode":           return atlasAclMode();
                // As for HDFS and Ozone: the service Atlas's own Ranger plugin reads, and none while the plugin is off.
                case "atlas.rangerServiceName": return atlasManaged() ? rangerPluginService("atlas", "atlas", "_atlas") : null;
                case "ranger.url":              return rangerUrl();
                case "ranger.auditSolrEnabled":     return rangerAuditFlag("xasecure.audit.destination.solr");
                case "ranger.auditSolrUrls":        return rangerAvailable() ? nullIfBlank(cfg("ranger-admin-site", "ranger.audit.solr.urls")) : null;
                case "ranger.auditSolrZookeepers":  return rangerAuditSolrZookeepers();
                case "ranger.auditSolrCollection":  return rangerAvailable() ? nullIfBlank(cfg("ranger-env", "ranger_solr_collection_name")) : null;
                case "ranger.auditHdfsEnabled":     return rangerAuditFlag("xasecure.audit.destination.hdfs");
                case "ranger.auditHdfsDir":         return rangerAuditHdfsDir();
                case "kerberos.realm":          return cfg("kerberos-env", "realm");
                case "kerberos.kdcHost":        return cfg("kerberos-env", "kdc_hosts");
                case "hive.metastoreUri":       return cfg("hive-site", "hive.metastore.uris");
                case "hive.hs2JdbcUrl":         return hs2JdbcUrl();
                case "hive.hs2HostPort":        return hs2HostPort();
                case "hive.scheme":             return hiveScheme();
                case "hive.transportMode":      return hiveTransportMode();
                case "hive.authMode":           return hiveAuthMode();
                case "hive.rangerServiceName":  return hs2Available() ? cluster + "_hive" : null;
                case "hive.servicePrincipal":   return cfg("hive-site", "hive.metastore.kerberos.principal");
                case "hive.warehouseDir":       return qualified(cfg("hive-site", "hive.metastore.warehouse.dir"));
                case "hive.externalWarehouseDir": return qualified(cfg("hive-site", "hive.metastore.warehouse.external.dir"));
                case "hadoop.hdfsRangerServiceName": return rangerPluginService("hdfs", "hdfs", "_hadoop");
                case "oidc.issuerUrl":          return oidcIssuer();
                case "oidc.realm":              return oidcRealm();
                case "oidc.adminRealm":         return cfg("oidc-env", "oidc_admin_realm");
                case "oidc.adminClientId":      return cfg("oidc-env", "oidc_admin_client_id");
                case "oidc.verifyTls":          return cfg("oidc-env", "oidc_verify_tls");
                case "oidc.principalDomain":    return cfg("oidc-env", "oidc_principal_domain");
                // ----- Apache Polaris (Iceberg REST catalog), managed by Ambari as the POLARIS service -----
                case "polaris.restUri":            return polarisRestUri();
                case "polaris.managementUri":      return polarisManagementUri();
                case "polaris.realm":              return polarisRealm();
                case "polaris.realms":             return polarisRealms();
                case "polaris.realmHeaderName":    return polarisAvailable() ? t(cfg("polaris-application-properties", "polaris.realm-context.header-name")) : null;
                case "polaris.realmHeaderRequired":return polarisAvailable() ? t(cfg("polaris-application-properties", "polaris.realm-context.require-header")) : null;
                case "polaris.catalog":            return polarisAvailable() ? t(cfg("polaris-env", "polaris_ozone_catalog_name")) : null;
                case "polaris.authType":           return polarisAvailable() ? t(cfg("polaris-application-properties", "polaris.authentication.type")) : null;
      case "polaris.adminUsername":      return polarisAvailable() ? t(cfg("polaris-env", "polaris_admin_username")) : null;
      case "polaris.adminPassword":      return polarisAvailable() ? t(cfg("polaris-env", "polaris_admin_password")) : null;
      case "polaris.tlsEnabled":         return polarisAvailable() ? String.valueOf(polarisTls()) : null;
                // ----- Apache Ozone S3 gateway: where Polaris-provisioned Iceberg tables live -----
                case "ozone.s3Endpoint":           return ozoneS3Endpoint();
                case "ozone.s3Region":             return ozoneAvailable() ? firstNonBlank(t(cfg("polaris-env", "polaris_ozone_s3_region")), "us-east-1") : null;
                case "ozone.s3PathStyleAccess":    return ozoneAvailable() ? firstNonBlank(t(cfg("polaris-env", "polaris_ozone_s3_path_style_access")), "true").toLowerCase() : null;
                case "ozone.s3AccessKeyId":        return ozoneS3AccessKeyId();
                // ----- Apache Ozone HttpFS gateway: files read and written with each person's rights -----
                case "ozone.httpfsUrl":            return ozoneHttpfsUrl();
                case "ozone.rangerServiceName":   return rangerPluginService("ozone", "ozone", "_ozone");
                case "ozone.omServiceId":         return ozoneAvailable() ? firstNonBlank(t(cfg("ozone-site", "ozone.om.internal.service.id")), firstOf(cfg("ozone-site", "ozone.om.service.ids"))) : null;
                default:
                    return null;
            }
        } catch (Exception e) {
            LOG.warn("ManagedContextResolver: resolve('{}') failed: {}", key, e.toString());
            callFailed = true;
            return null;
        }
    }

    // ----- Atlas -----

    private boolean atlasManaged() throws Exception {
        if (atlasResolved == null) {
            atlasHosts = ambari.getComponentHosts(cluster, "ATLAS", "ATLAS_SERVER");
            atlasResolved = atlasHosts != null && !atlasHosts.isEmpty();
        }
        return atlasResolved;
    }

    private String atlasUrl() throws Exception {
        if (!atlasManaged()) return null;
        String httpsPort = cfg("application-properties", "atlas.server.https.port");
        String httpPort  = cfg("application-properties", "atlas.server.http.port");
        String tlsRaw    = cfg("application-properties", "atlas.enableTLS");
        boolean tls = "true".equalsIgnoreCase(tlsRaw == null ? "" : tlsRaw.trim());
        String port = tls ? (blank(httpsPort) ? "21443" : httpsPort.trim())
                          : (blank(httpPort) ? "21000" : httpPort.trim());
        return (tls ? "https://" : "http://") + atlasHosts.get(0) + ":" + port;
    }

    private String atlasAuthMode() throws Exception {
        if (!atlasManaged()) return null;
        if ("true".equalsIgnoreCase(t(cfg("application-properties", "atlas.authentication.method.file")))) return "basic";
        if ("true".equalsIgnoreCase(t(cfg("application-properties", "atlas.authentication.method.ldap")))) return "ldap";
        if ("true".equalsIgnoreCase(t(cfg("application-properties", "atlas.authentication.method.kerberos")))) return "kerberos";
        return "none";
    }

    private String atlasAclMode() throws Exception {
        if (!atlasManaged()) return null;
        String impl = cfg("application-properties", "atlas.authorizer.impl");
        return impl != null && impl.trim().toLowerCase().contains("ranger") ? "ranger" : "simple";
    }

    // ----- Ranger -----

    private boolean rangerAvailable() throws Exception {
        if (rangerResolved == null) {
            rangerHosts = ambari.getComponentHosts(cluster, "RANGER", "RANGER_ADMIN");
            rangerResolved = rangerHosts != null && !rangerHosts.isEmpty();
        }
        return rangerResolved;
    }

    private String rangerUrl() throws Exception {
        if (!rangerAvailable()) return null;
        String httpsPort = cfg("ranger-admin-site", "ranger.service.https.port");
        String httpPort  = cfg("ranger-admin-site", "ranger.service.http.port");
        String tlsRaw    = cfg("ranger-admin-site", "ranger.service.https.attrib.ssl.enabled");
        boolean tls = "true".equalsIgnoreCase(tlsRaw == null ? "" : tlsRaw.trim());
        String port = tls ? (blank(httpsPort) ? "6182" : httpsPort.trim())
                          : (blank(httpPort) ? "6080" : httpPort.trim());
        return (tls ? "https://" : "http://") + rangerHosts.get(0) + ":" + port;
    }

    // The audit destinations the cluster's Ranger writes to, which a Ranger plugin running outside the cluster
    // (a Trino pod, say) follows. Ambari keeps the cluster-wide switches in ranger-env and the Solr endpoints in
    // ranger-admin-site; every plugin of the cluster is configured from them.

    /** A ranger-env audit switch as "true" or "false", or null when Ranger is not installed or the switch is unset. */
    private String rangerAuditFlag(String property) throws Exception {
        if (!rangerAvailable()) return null;
        String v = t(cfg("ranger-env", property)).toLowerCase();
        return "true".equals(v) || "false".equals(v) ? v : null;
    }

    /** The ZooKeeper ensemble of a SolrCloud audit store; Ambari writes NONE when Solr is not run as a cloud. */
    private String rangerAuditSolrZookeepers() throws Exception {
        if (!rangerAvailable()) return null;
        String zk = t(cfg("ranger-admin-site", "ranger.audit.solr.zookeepers"));
        return zk.isEmpty() || "NONE".equalsIgnoreCase(zk) ? null : zk;
    }

    /**
     * Where plugins write HDFS audit files. Ambari may keep only the file system (hdfs://nn:8020) in ranger-env,
     * leaving each plugin to add the directory; the Ranger convention /ranger/audit is added then.
     */
    private String rangerAuditHdfsDir() throws Exception {
        if (!rangerAvailable()) return null;
        String dir = t(cfg("ranger-env", "xasecure.audit.destination.hdfs.dir"));
        if (dir.isEmpty()) return null;
        int scheme = dir.indexOf("://");
        String rest = scheme >= 0 ? dir.substring(scheme + 3) : dir;
        int slash = rest.indexOf('/');
        boolean hasPath = slash >= 0 && !rest.substring(slash).replace("/", "").isEmpty();
        return hasPath ? dir : dir.replaceAll("/+$", "") + "/ranger/audit";
    }

    // ----- Hive -----

    private String hs2JdbcUrl() throws Exception {
        if (hs2Resolved == null) {
            hs2 = ambari.getComponentHosts(cluster, "HIVE", "HIVE_SERVER");
            hs2Resolved = hs2 != null && !hs2.isEmpty();
        }
        if (!hs2Resolved) return null;
        String port = cfg("hive-site", "hive.server2.thrift.port");
        return "jdbc:hive2://" + hs2.get(0) + ":" + (blank(port) ? "10000" : port.trim()) + "/";
    }

    private boolean hs2Available() throws Exception {
        if (hs2Resolved == null) {
            hs2 = ambari.getComponentHosts(cluster, "HIVE", "HIVE_SERVER");
            hs2Resolved = hs2 != null && !hs2.isEmpty();
        }
        return hs2Resolved;
    }

    /** true when HiveServer2 uses the HTTP transport (hive.server2.transport.mode=http). */
    private boolean hiveHttpTransport() {
        String m = cfg("hive-site", "hive.server2.transport.mode");
        return m != null && m.trim().equalsIgnoreCase("http");
    }

    /**
     * HiveServer2 host:port the OM connector should hit. For the HTTP transport this is the
     * dedicated HTTP port (hive.server2.thrift.http.port, default 10001) — NOT the binary
     * thrift port — which is the bug that made the connector dial :10000 with a hive+https
     * scheme. Falls back to the binary port (thrift.port, default 10000) for the binary transport.
     */
    private String hs2HostPort() throws Exception {
        if (!hs2Available()) return null;
        String port;
        if (hiveHttpTransport()) {
            port = cfg("hive-site", "hive.server2.thrift.http.port");
            if (blank(port)) port = "10001";
        } else {
            port = cfg("hive-site", "hive.server2.thrift.port");
            if (blank(port)) port = "10000";
        }
        return hs2.get(0) + ":" + port.trim();
    }

    /**
     * OM Hive connector scheme, computed from HS2 transport + TLS: hive+https (HTTP transport
     * with use.SSL=true), hive+http (HTTP transport, no TLS), or hive (binary transport). This is
     * what "KDPS delivers the scheme, not the operator" means — derived from hive-site, not typed.
     */
    private String hiveScheme() throws Exception {
        if (!hs2Available()) return null;
        if (hiveHttpTransport()) {
            return "true".equalsIgnoreCase(t(cfg("hive-site", "hive.server2.use.SSL"))) ? "hive+https" : "hive+http";
        }
        return "hive";
    }

    /**
     * HS2 transport mode as a plain token: "http" or "binary". Read straight from
     * hive.server2.transport.mode; "all" and any non-http value resolve to "binary" (the
     * binary listener is always present in those modes, and binary → hive:// is the clearer
     * SQLAlchemy driver for Superset). Superset uses this to pick hive:// vs impala://.
     */
    private String hiveTransportMode() throws Exception {
        if (!hs2Available()) return null;
        return hiveHttpTransport() ? "http" : "binary";
    }

    /** OM Hive auth mode from hive.server2.authentication (KERBEROS/LDAP/NONE/NOSASL). */
    private String hiveAuthMode() throws Exception {
        if (!hs2Available()) return null;
        String a = cfg("hive-site", "hive.server2.authentication");
        if (a == null) return "none";
        switch (a.trim().toUpperCase()) {
            case "KERBEROS": return "kerberos";
            case "LDAP":     return "ldap";
            default:         return "none";
        }
    }

    // ----- OIDC (best-effort) -----

    private String oidcIssuer() {
        // KDPS clusters carry the OIDC issuer in oidc-env/oidc_issuer_url — the same source the
        // service dynamicValues (AMBARI_OIDC_ISSUER_URL) read, so the context stays consistent with
        // what services actually deploy with.
        String explicit = cfg("oidc-env", "oidc_issuer_url");
        if (explicit != null && !explicit.isBlank()) {
            return explicit;
        }
        // Many clusters set only oidc_admin_url + oidc_realm; compose the issuer exactly as the
        // service dynamicValues fallback does (DynamicValuesResolver.oidcIssuerUrl), so the context
        // matches what services deploy with.
        String adminUrl = cfg("oidc-env", "oidc_admin_url");
        String realm    = cfg("oidc-env", "oidc_realm");
        if (adminUrl != null && !adminUrl.isBlank() && realm != null && !realm.isBlank()) {
            return adminUrl.replaceAll("/$", "") + "/realms/" + realm;
        }
        // Fall back to Ambari SSO config for non-KDPS clusters.
        return cfg("sso-configuration", "ambari.sso.provider.originalUrl");
    }

    private String oidcRealm() {
        return cfg("oidc-env", "oidc_realm");
    }

    // ----- helpers -----


    // ----- Polaris (Iceberg REST catalog) -----
    // Resolved from the Ambari-managed POLARIS service: POLARIS_SERVER host + polaris-env
    // (polaris_ssl_enabled, polaris_ozone_catalog_name) + polaris-application-properties
    // (quarkus.http.port / quarkus.http.ssl-port, realm-context.*, authentication.type). All
    // return null when POLARIS is not installed, so the capability stays unresolved and the Trino
    // "Iceberg catalog (Polaris)" group is neither auto-enabled nor pre-filled.
    private List<String> polarisHosts;
    private Boolean polarisResolved;
    /** Whether Ambari could not be asked for the Polaris hosts: every Polaris key is then unread, not "no Polaris". */
    private boolean polarisHostsUnread;

    private boolean polarisAvailable() throws Exception {
        if (polarisResolved == null) {
            try {
                polarisHosts = ambari.getComponentHosts(cluster, "POLARIS", "POLARIS_SERVER");
            } catch (Exception e) {
                polarisHosts = Collections.emptyList();
                // Ambari answers 404 for a cluster without the POLARIS service: that one has no Polaris.
                polarisHostsUnread = !(e instanceof java.io.FileNotFoundException)
                        && !String.valueOf(e.getMessage()).contains("404");
            }
            polarisResolved = polarisHosts != null && !polarisHosts.isEmpty();
        }
        // Review 16, R11-8: the wizard greys the Polaris option for a context without Polaris and unticks it; a failed
        // call must not read as that.
        if (polarisHostsUnread) callFailed = true;
        return polarisResolved;
    }

    private boolean polarisTls() {
        return "true".equalsIgnoreCase(t(cfg("polaris-env", "polaris_ssl_enabled")));
    }

    private String polarisBase() throws Exception {
        if (!polarisAvailable()) return null;
        boolean tls = polarisTls();
        String port = tls ? cfg("polaris-application-properties", "quarkus.http.ssl-port")
                          : cfg("polaris-application-properties", "quarkus.http.port");
        if (blank(port)) port = tls ? "8443" : "8181";
        return (tls ? "https" : "http") + "://" + polarisHosts.get(0) + ":" + t(port);
    }

    private String polarisRestUri() throws Exception {
        String base = polarisBase();
        return base == null ? null : base + "/api/catalog";
    }

    private String polarisManagementUri() throws Exception {
        String base = polarisBase();
        return base == null ? null : base + "/api/management/v1";
    }

    private String polarisRealm() throws Exception {
        if (!polarisAvailable()) return null;
        String realms = cfg("polaris-application-properties", "polaris.realm-context.realms");
        if (blank(realms)) realms = cfg("polaris-env", "polaris_bootstrap_realms");
        if (blank(realms)) return "POLARIS";
        return realms.split(",")[0].trim();
    }

    /**
     * Every realm Polaris serves ({@code polaris.realm-context.realms}, Polaris's own default POLARIS when blank),
     * comma-separated: read as KDPS reads it before turning the realm header requirement off (one realm only).
     */
    private String polarisRealms() throws Exception {
        if (!polarisAvailable()) return null;
        String realms = cfg("polaris-application-properties", "polaris.realm-context.realms");
        List<String> list = new java.util.ArrayList<>();
        for (String r : (blank(realms) ? "POLARIS" : realms).split(",")) {
            if (!r.isBlank()) list.add(r.trim());
        }
        return String.join(",", list);
    }

    // ----- Ozone -----

    private List<String> ozoneS3gHosts;
    private Boolean ozoneResolved;

    private boolean ozoneAvailable() throws Exception {
        if (ozoneResolved == null) {
            try {
                ozoneS3gHosts = ambari.getComponentHosts(cluster, "OZONE", "OZONE_S3_GATEWAY");
            } catch (Exception e) {
                ozoneS3gHosts = Collections.emptyList();
            }
            ozoneResolved = ozoneS3gHosts != null && !ozoneS3gHosts.isEmpty();
        }
        return ozoneResolved;
    }

    /**
     * The S3 gateway URL, the way the Polaris service itself derives it (params.py): an explicit
     * polaris_ozone_s3_endpoint wins; otherwise the https then http address from ozone-site, with a
     * wildcard bind host replaced by the first S3 gateway host.
     */
    private String ozoneS3Endpoint() throws Exception {
        if (!ozoneAvailable()) return null;
        String explicit = t(cfg("polaris-env", "polaris_ozone_s3_endpoint"));
        if (!blank(explicit)) return explicit;
        String https = t(cfg("ozone-site", "ozone.s3g.https-address"));
        String http  = t(cfg("ozone-site", "ozone.s3g.http-address"));
        String scheme; String address; String port;
        if (!blank(https)) { scheme = "https"; address = https; port = firstNonBlank(t(cfg("ozone-site", "ozone.s3g.https-port")), "9879"); }
        else if (!blank(http)) { scheme = "http"; address = http; port = firstNonBlank(t(cfg("ozone-site", "ozone.s3g.http-port")), "9878"); }
        else { scheme = "http"; address = ozoneS3gHosts.get(0); port = firstNonBlank(t(cfg("ozone-site", "ozone.s3g.http-port")), "9878"); }
        String host = address.contains(":") ? address.substring(0, address.indexOf(':')) : address;
        if (blank(host) || "0.0.0.0".equals(host) || "::".equals(host) || "localhost".equals(host)) host = ozoneS3gHosts.get(0);
        return scheme + "://" + host + ":" + port;
    }

    /**
     * The HttpFS gateway of Ozone (its WebHDFS API), the way the OZONE service scripts start it (params_linux.py):
     * the first OZONE_HTTPFS_GATEWAY host; the port of ozone-httpfs-site/httpfs.http.port, the one the gateway
     * reads, else ozone-httpfs-env/httpfs_http_port, which the scripts write there, else 14000, Ozone's default;
     * https when ozone-httpfs-site/httpfs.ssl.enabled is true. Independent of the S3 gateway: a cluster may run either.
     */
    private String ozoneHttpfsUrl() throws Exception {
        List<String> hosts;
        try {
            hosts = ambari.getComponentHosts(cluster, "OZONE", "OZONE_HTTPFS_GATEWAY");
        } catch (Exception e) {
            callFailed = true;
            return null;
        }
        if (hosts == null || hosts.isEmpty() || blank(hosts.get(0))) return null;
        String scheme = "true".equalsIgnoreCase(t(cfg("ozone-httpfs-site", "httpfs.ssl.enabled"))) ? "https" : "http";
        String port = firstNonBlank(t(cfg("ozone-httpfs-site", "httpfs.http.port")),
                t(cfg("ozone-httpfs-env", "httpfs_http_port")), "14000");
        return scheme + "://" + hosts.get(0).trim().toLowerCase() + ":" + port;
    }

    /**
     * The identity Polaris uses on the gateway:`ozone s3 getsecret` names the access id after the
     * Kerberos principal, so it is polaris/<host>@REALM on a kerberized cluster and the polaris user
     * otherwise — the same rule params.py applies for the server's own AWS_ACCESS_KEY_ID.
     */
    private String ozoneS3AccessKeyId() throws Exception {
        if (!ozoneAvailable() || !polarisAvailable()) return null;
        String realm = t(cfg("kerberos-env", "realm"));
        String user = firstNonBlank(t(cfg("polaris-env", "polaris_user")), "polaris");
        if (blank(realm)) return user;
        String principal = t(cfg("polaris-env", "polaris_principal_name"));
        if (blank(principal)) principal = user + "/_HOST@" + realm;
        return principal.replace("_HOST", polarisHosts.get(0).toLowerCase());
    }

    private static String firstNonBlank(String... v) { for (String s : v) if (!blank(s)) return s; return null; }
    private static String firstOf(String csv) { return blank(csv) ? null : csv.split(",")[0].trim(); }

    private String cfg(String type, String key) {
        try {
            return ambari.getDesiredConfigProperty(cluster, type, key);
        } catch (Exception e) {
            // Ambari answers null for a property it does not set; an exception means it could not be asked.
            callFailed = true;
            return null;
        }
    }

    private static boolean blank(String s) { return s == null || s.trim().isEmpty(); }
    /**
     * The Ranger service (repository) of a plugin of the cluster, when Ranger is installed and the plugin is on
     * ({@code ranger-<plugin>-plugin-properties/ranger-<plugin>-plugin-enabled} is Yes): its
     * {@code ranger.plugin.<type>.service.name}, or {@code <cluster><suffix>} when the stack leaves it templated or
     * blank. Null otherwise: KDPS cannot write policies a plugin does not read.
     */
    private String rangerPluginService(String plugin, String type, String suffix) throws Exception {
        if (!rangerAvailable()) return null;
        String enabled = t(cfg("ranger-" + plugin + "-plugin-properties", "ranger-" + plugin + "-plugin-enabled"));
        if (!"yes".equalsIgnoreCase(enabled) && !"true".equalsIgnoreCase(enabled)) return null;
        String name = t(cfg("ranger-" + plugin + "-security", "ranger.plugin." + type + ".service.name"));
        return name.isEmpty() || name.contains("{{") ? cluster + suffix : name;
    }

    /** A path of hive-site with the cluster's default file system in front when it has no scheme of its own. */
    private String qualified(String path) {
        if (blank(path)) return null;
        String p = path.trim();
        if (p.contains("://")) return p;
        String fs = t(cfg("core-site", "fs.defaultFS"));
        if (fs.isEmpty()) return p;
        return fs.replaceAll("/+$", "") + (p.startsWith("/") ? p : "/" + p);
    }

    private static String t(String s) { return s == null ? "" : s.trim(); }
    private static String nullIfBlank(String s) { return blank(s) ? null : s.trim(); }
}
