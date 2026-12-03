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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.apache.ambari.view.k8s.utils.HadoopSiteXml;
import org.junit.jupiter.api.Test;

import java.util.Map;

/**
 * On a platform context that gives no HDFS or Hive configuration (a KDC only), KDPS mounts placeholder site files.
 * The Ranger plugin of a Kerberized release logs in through Hadoop, which ignores the keytab unless core-site sets
 * Kerberos authentication: with an empty core-site the plugin asked Ranger for policies unauthenticated
 * (secureMode=false, "Unauthenticated access not allowed") and the release ran without any policy.
 */
class CommandServiceSitePlaceholderTest {

    @Test
    void aKerberizedReleaseGetsACoreSiteThatSaysKerberos() {
        assertEquals(Map.of("hadoop.security.authentication", "kerberos"),
                CommandService.placeholderSiteProperties("core-site", true));
        assertTrue(HadoopSiteXml.render(CommandService.placeholderSiteProperties("core-site", true))
                .contains("<value>kerberos</value>"));
    }

    @Test
    void theOtherFilesAndAReleaseWithoutKerberosStayEmpty() {
        assertTrue(CommandService.placeholderSiteProperties("hdfs-site", true).isEmpty());
        assertTrue(CommandService.placeholderSiteProperties("core-site", false).isEmpty());
    }

    @Test
    void anEarlierPlaceholderIsRecognisedSoARedeployCanCompleteIt() {
        String empty = HadoopSiteXml.render(Map.of());
        String kerberos = HadoopSiteXml.render(Map.of("hadoop.security.authentication", "kerberos"));

        assertTrue(CommandService.isSitePlaceholder(Map.of("core-site.xml", empty, "hdfs-site.xml", empty)));
        assertTrue(CommandService.isSitePlaceholder(Map.of("core-site.xml", kerberos, "hdfs-site.xml", empty)));
    }

    @Test
    void whatAnOperatorWroteIsNotAPlaceholder() {
        String empty = HadoopSiteXml.render(Map.of());
        String operators = HadoopSiteXml.render(Map.of("fs.defaultFS", "hdfs://ns1",
                "hadoop.security.authentication", "kerberos"));

        assertFalse(CommandService.isSitePlaceholder(Map.of("core-site.xml", operators, "hdfs-site.xml", empty)));
        assertFalse(CommandService.isSitePlaceholder(Map.of()));
        assertFalse(CommandService.isSitePlaceholder(null));
    }
}
