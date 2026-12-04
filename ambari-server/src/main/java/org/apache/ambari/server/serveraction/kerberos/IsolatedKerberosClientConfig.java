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

package org.apache.ambari.server.serveraction.kerberos;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

import org.apache.commons.lang.StringUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Client configuration for one KDC session against a realm the Ambari server host is not set up for: a krb5.conf
 * naming the realm's KDC, and for FreeIPA the configuration and CA certificates of the {@code ipa} command, in a
 * directory of their own that only the Ambari server account can read. The host's {@code /etc/krb5.conf} and
 * {@code /etc/ipa/default.conf} are neither read nor changed.
 * <p>
 * The FreeIPA server is trusted through the CA certificate given for it and the certificate authorities the Ambari
 * server trusts, the ones an Active Directory's LDAPS certificate is checked against.
 */
final class IsolatedKerberosClientConfig {

  private static final Logger LOG = LoggerFactory.getLogger(IsolatedKerberosClientConfig.class);

  /** A realm or a host with an optional port: nothing that could add a line or a section to the files written. */
  private static final Pattern NAME = Pattern.compile("^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?(:[0-9]{1,5})?$");

  /** One or more PEM certificates and nothing else. */
  static final Pattern PEM = Pattern.compile(
      "^(-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----\\s*)+$");

  private final Path directory;
  private final Path krb5Conf;
  private final Path ipaConf;

  private IsolatedKerberosClientConfig(Path directory, Path krb5Conf, Path ipaConf) {
    this.directory = directory;
    this.krb5Conf = krb5Conf;
    this.ipaConf = ipaConf;
  }

  /**
   * Writes the configuration.
   *
   * @param realm           the realm
   * @param kdcHosts        its KDC hosts, separated by spaces or commas; when empty the administration server
   * @param adminServerHost its kadmin or FreeIPA server, with an optional port
   * @param forIpa          whether the {@code ipa} command's configuration is wanted too
   * @param caCertificates  PEM certificates of the FreeIPA server's authority, trusted in addition to the Ambari
   *                        server's own authorities; may be null
   * @throws KerberosOperationException when the realm or the hosts are missing or malformed, or nothing can be written
   */
  static IsolatedKerberosClientConfig create(String realm, String kdcHosts, String adminServerHost, boolean forIpa,
                                             String caCertificates) throws KerberosOperationException {
    List<String> kdcs = hosts(StringUtils.isBlank(kdcHosts) ? adminServerHost : kdcHosts);
    String admin = StringUtils.isBlank(adminServerHost) ? (kdcs.isEmpty() ? null : kdcs.get(0)) : adminServerHost.trim();
    if (StringUtils.isBlank(realm) || !NAME.matcher(realm.trim()).matches() || realm.contains(":")) {
      throw new KerberosOperationException("The realm is missing or malformed");
    }
    if (kdcs.isEmpty() || admin == null || !NAME.matcher(admin).matches()) {
      throw new KerberosOperationException("The KDC host of realm " + realm + " is missing or malformed: this host is "
          + "not set up for that realm, so the KDC has to be named");
    }
    try {
      Path directory = Files.createTempDirectory("ambari_krb_conf_",
          PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
      Path krb5 = directory.resolve("krb5.conf");
      Files.write(krb5, krb5Conf(realm.trim(), kdcs, admin).getBytes(StandardCharsets.UTF_8));
      Path ipa = null;
      if (forIpa) {
        Path ca = directory.resolve("ca.crt");
        String given = StringUtils.isBlank(caCertificates) ? "" : caCertificates.trim() + "\n";
        if (!given.isEmpty() && !PEM.matcher(given).matches()) {
          throw new KerberosOperationException("The CA certificate of realm " + realm + " is not PEM");
        }
        Files.write(ca, (given + trustedAuthoritiesPem()).getBytes(StandardCharsets.US_ASCII));
        ipa = directory.resolve("ipa.conf");
        Files.write(ipa, ipaConf(realm.trim(), hostOnly(admin), localHostName(), ca.toString())
            .getBytes(StandardCharsets.UTF_8));
      }
      return new IsolatedKerberosClientConfig(directory, krb5, ipa);
    } catch (IOException | UnsupportedOperationException e) {
      throw new KerberosOperationException("Failed to write the Kerberos client configuration of realm " + realm + ": "
          + e.getMessage(), e);
    }
  }

  /** The krb5.conf, for the {@code KRB5_CONFIG} variable of the commands of the session. */
  String krb5ConfPath() {
    return krb5Conf.toString();
  }

  /** The configuration file for {@code ipa -c}, or null when it was not asked for. */
  String ipaConfPath() {
    return ipaConf == null ? null : ipaConf.toString();
  }

  /**
   * The options that make the {@code ipa} command use this configuration, or none when it was not asked for. The CA
   * file is given as an option of its own: the command does not take {@code tls_ca_cert} from the file it is given
   * with {@code -c} (checked with ipa 4.13).
   */
  String[] ipaOptions() {
    if (ipaConf == null) {
      return new String[0];
    }
    return new String[]{"-c", ipaConf.toString(), "-e", "tls_ca_cert=" + directory.resolve("ca.crt")};
  }

  /**
   * The options that make {@code ipa-getkeytab} trust this FreeIPA server, or none when no ipa configuration was
   * asked for: without them it checks the server against the host's own {@code /etc/ipa/ca.crt}.
   */
  String[] ipaGetKeytabOptions() {
    if (ipaConf == null) {
      return new String[0];
    }
    return new String[]{"--cacert", directory.resolve("ca.crt").toString()};
  }

  /** Removes the files. */
  void delete() {
    File[] files = directory.toFile().listFiles();
    if (files != null) {
      for (File file : files) {
        if (!file.delete()) {
          LOG.debug("Failed to remove {}", file);
        }
      }
    }
    if (!directory.toFile().delete()) {
      LOG.debug("Failed to remove {}", directory);
    }
  }

  /** A krb5.conf that knows this realm only and finds its KDC without DNS. */
  static String krb5Conf(String realm, List<String> kdcHosts, String adminServerHost) {
    StringBuilder conf = new StringBuilder();
    conf.append("[libdefaults]\n")
        .append("  default_realm = ").append(realm).append('\n')
        .append("  dns_lookup_realm = false\n")
        .append("  dns_lookup_kdc = false\n")
        .append("  rdns = false\n")
        .append("  udp_preference_limit = 1\n")
        .append("  forwardable = true\n")
        .append("\n[realms]\n")
        .append("  ").append(realm).append(" = {\n");
    for (String kdc : kdcHosts) {
      conf.append("    kdc = ").append(kdc).append('\n');
    }
    conf.append("    admin_server = ").append(adminServerHost).append('\n')
        .append("  }\n")
        .append("\n[domain_realm]\n");
    String domain = realm.toLowerCase(Locale.ROOT);
    conf.append("  .").append(domain).append(" = ").append(realm).append('\n')
        .append("  ").append(domain).append(" = ").append(realm).append('\n');
    return conf.toString();
  }

  /**
   * What {@code ipa-client-install} writes to {@code /etc/ipa/default.conf}, for this FreeIPA server. A FreeIPA
   * domain is its realm in lower case.
   */
  static String ipaConf(String realm, String server, String localHost, String caCertificates) {
    String domain = realm.toLowerCase(Locale.ROOT);
    return "[global]\n"
        + "basedn = dc=" + domain.replace(".", ",dc=") + "\n"
        + "realm = " + realm + "\n"
        + "domain = " + domain + "\n"
        + "server = " + server + "\n"
        + "host = " + localHost + "\n"
        + "xmlrpc_uri = https://" + server + "/ipa/xml\n"
        + "enable_ra = True\n"
        + "tls_ca_cert = " + caCertificates + "\n";
  }

  private static List<String> hosts(String value) throws KerberosOperationException {
    List<String> hosts = new ArrayList<>();
    if (value != null) {
      for (String host : value.trim().split("[ ,]+")) {
        if (host.isEmpty()) {
          continue;
        }
        if (!NAME.matcher(host).matches()) {
          throw new KerberosOperationException("'" + host + "' is not a host name");
        }
        hosts.add(host);
      }
    }
    return hosts;
  }

  private static String hostOnly(String hostAndPort) {
    int colon = hostAndPort.indexOf(':');
    return colon < 0 ? hostAndPort : hostAndPort.substring(0, colon);
  }

  private static String localHostName() {
    try {
      return InetAddress.getLocalHost().getCanonicalHostName();
    } catch (IOException e) {
      return "localhost";
    }
  }

  /** The certificate authorities the Ambari server trusts (its truststore, else the JVM's), as PEM. */
  static String trustedAuthoritiesPem() {
    StringBuilder pem = new StringBuilder();
    try {
      TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      factory.init((KeyStore) null);
      Base64.Encoder encoder = Base64.getMimeEncoder(64, new byte[]{'\n'});
      for (TrustManager manager : factory.getTrustManagers()) {
        if (manager instanceof X509TrustManager) {
          for (X509Certificate certificate : ((X509TrustManager) manager).getAcceptedIssuers()) {
            pem.append("-----BEGIN CERTIFICATE-----\n")
                .append(encoder.encodeToString(certificate.getEncoded()))
                .append("\n-----END CERTIFICATE-----\n");
          }
        }
      }
    } catch (Exception e) {
      LOG.warn("Could not read the certificate authorities the Ambari server trusts: {}", e.toString());
    }
    return pem.toString();
  }
}
