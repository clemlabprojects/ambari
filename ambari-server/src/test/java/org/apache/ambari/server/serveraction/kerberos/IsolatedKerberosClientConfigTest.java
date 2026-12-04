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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;

import org.junit.Test;

public class IsolatedKerberosClientConfigTest {

  private static final String REALM = "DEV01.HADOOP.EXAMPLE.COM";
  private static final String PEM = "-----BEGIN CERTIFICATE-----\nMIIBszCCAVmgAwIBAgIU\n-----END CERTIFICATE-----";

  @Test
  public void theKrb5ConfKnowsTheRealmAndItsKdcWithoutDns() {
    String conf = IsolatedKerberosClientConfig.krb5Conf(REALM, Arrays.asList("kdc1.example.com", "kdc2.example.com:88"),
        "ipa.example.com");

    assertTrue(conf, conf.contains("default_realm = " + REALM));
    assertTrue(conf, conf.contains("dns_lookup_kdc = false"));
    assertTrue(conf, conf.contains("  " + REALM + " = {\n    kdc = kdc1.example.com\n    kdc = kdc2.example.com:88\n"
        + "    admin_server = ipa.example.com\n  }"));
    assertTrue(conf, conf.contains(".dev01.hadoop.example.com = " + REALM));
  }

  @Test
  public void theIpaConfPointsTheIpaCommandAtThatDomainAndItsOwnAuthorities() {
    String conf = IsolatedKerberosClientConfig.ipaConf(REALM, "ipa.example.com", "ambari.example.org", "/tmp/x/ca.crt");

    assertTrue(conf, conf.startsWith("[global]\n"));
    assertTrue(conf, conf.contains("basedn = dc=dev01,dc=hadoop,dc=example,dc=com\n"));
    assertTrue(conf, conf.contains("realm = " + REALM + "\n"));
    assertTrue(conf, conf.contains("domain = dev01.hadoop.example.com\n"));
    assertTrue(conf, conf.contains("server = ipa.example.com\n"));
    assertTrue(conf, conf.contains("xmlrpc_uri = https://ipa.example.com/ipa/xml\n"));
    assertTrue(conf, conf.contains("host = ambari.example.org\n"));
    assertTrue(conf, conf.contains("tls_ca_cert = /tmp/x/ca.crt\n"));
  }

  @Test
  public void theFilesAreWrittenForTheAmbariAccountOnlyAndRemoved() throws Exception {
    IsolatedKerberosClientConfig config = IsolatedKerberosClientConfig.create(REALM, "kdc1.example.com, kdc2.example.com",
        "ipa.example.com:749", true, PEM);
    File krb5 = new File(config.krb5ConfPath());
    File ipa = new File(config.ipaConfPath());
    try {
      assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(krb5.getParentFile().toPath())));
      String krb5Conf = new String(Files.readAllBytes(krb5.toPath()), StandardCharsets.UTF_8);
      assertTrue(krb5Conf, krb5Conf.contains("kdc = kdc1.example.com\n    kdc = kdc2.example.com\n"));
      assertTrue(krb5Conf, krb5Conf.contains("admin_server = ipa.example.com:749"));
      String ipaConf = new String(Files.readAllBytes(ipa.toPath()), StandardCharsets.UTF_8);
      // The ipa command talks HTTPS to the server name, never to the kadmin port.
      assertTrue(ipaConf, ipaConf.contains("server = ipa.example.com\n"));
      String ca = ipaConf.substring(ipaConf.indexOf("tls_ca_cert = ") + "tls_ca_cert = ".length()).trim();
      assertTrue(ca, Files.exists(Paths.get(ca)));
      assertEquals(krb5.getParent(), new File(ca).getParent());
      // The ipa command takes its configuration with -c, and the CA file as an option of its own.
      assertEquals(Arrays.asList("-c", ipa.getPath(), "-e", "tls_ca_cert=" + ca), Arrays.asList(config.ipaOptions()));
      assertEquals(Arrays.asList("--cacert", ca), Arrays.asList(config.ipaGetKeytabOptions()));
      // The authority given for this FreeIPA comes first, then the ones the Ambari server trusts.
      assertTrue(new String(Files.readAllBytes(Paths.get(ca)), StandardCharsets.US_ASCII).startsWith(PEM + "\n"));
    } finally {
      config.delete();
    }
    assertFalse(krb5.exists());
    assertFalse(ipa.exists());
    assertFalse(krb5.getParentFile().exists());
  }

  @Test
  public void aRealmWithoutIpaGetsNoIpaConfiguration() throws Exception {
    IsolatedKerberosClientConfig config = IsolatedKerberosClientConfig.create(REALM, null, "kadmin.example.com", false, null);
    try {
      assertNull(config.ipaConfPath());
      assertEquals(0, config.ipaOptions().length);
      assertEquals(0, config.ipaGetKeytabOptions().length);
      String krb5Conf = new String(Files.readAllBytes(Paths.get(config.krb5ConfPath())), StandardCharsets.UTF_8);
      // Without KDC hosts the administration server is the KDC.
      assertTrue(krb5Conf, krb5Conf.contains("kdc = kadmin.example.com\n"));
    } finally {
      config.delete();
    }
  }

  @Test
  public void aRealmOrAHostThatCouldAddLinesToTheFilesIsRefused() {
    String[][] refused = {
        {REALM, "", ""},
        {REALM, "kdc.example.com\n[realms]", "ipa.example.com"},
        {REALM, "kdc.example.com", "ipa.example.com }"},
        {"EXAMPLE.COM = {", "kdc.example.com", "ipa.example.com"},
        {"", "kdc.example.com", "ipa.example.com"},
    };
    for (String[] values : refused) {
      try {
        IsolatedKerberosClientConfig.create(values[0], values[1], values[2], true, null).delete();
        fail("accepted " + Arrays.toString(values));
      } catch (KerberosOperationException expected) {
        // refused before anything is written
      }
    }
  }

  @Test
  public void aCaCertificateThatIsNotPemIsRefused() {
    try {
      IsolatedKerberosClientConfig.create(REALM, "kdc.example.com", "ipa.example.com", true,
          "tls_ca_cert = /etc/passwd").delete();
      fail("accepted");
    } catch (KerberosOperationException expected) {
      assertTrue(expected.getMessage(), expected.getMessage().contains("is not PEM"));
    }
  }

  @Test
  public void theAuthoritiesTheAmbariServerTrustsAreWrittenAsPem() {
    String pem = IsolatedKerberosClientConfig.trustedAuthoritiesPem();

    assertTrue(pem.isEmpty() || pem.startsWith("-----BEGIN CERTIFICATE-----\n"));
  }
}
