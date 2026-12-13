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

import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import org.apache.ambari.view.DataStore;
import org.apache.ambari.view.ViewContext;
import org.apache.ambari.view.k8s.requests.HelmDeployRequest;
import org.apache.ambari.view.k8s.security.FileBasedCredentialStore;
import org.apache.ambari.view.k8s.security.MasterKeyService;
import org.apache.ambari.view.k8s.service.om.FakeRangerAdmin;
import org.apache.ambari.view.k8s.store.K8sReleaseEntity;
import org.apache.ambari.view.k8s.utils.AmbariAliasResolver;
import org.apache.ambari.view.k8s.utils.TestCertificates;
import org.apache.ambari.view.k8s.utils.TlsPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The truststore of a release's Ranger plugin ({@code <release>-ranger-admin-truststore}) holds every CA of the
 * release's own truststore ({@code <release>-truststore}): once Ranger's Solr audit writer connects, it makes the
 * plugin's SSL context the JVM's default one (Ranger 2.9.0 {@code SolrAuditDestination.connect}), and Trino's LDAP
 * group provider, which relies on that default, then trusts only the plugin's truststore. It keeps everything the
 * Ambari server truststore holds, so Ranger Admin and Solr stay trusted.
 */
class CommandServiceRangerPluginTruststoreTest {

    private static final String NS = "analytics";
    private static final String RELEASE = "trino";
    private static final String SECRET = RELEASE + "-ranger-admin-truststore";
    private static final char[] PASSWORD = "changeit".toCharArray();

    private static String ambariServerCa;
    private static String internalCa;
    private static String directoryCa;
    private static String corporateCa;

    @TempDir
    Path tmp;

    private ViewContext ctx;
    private DataStore ds;
    private KubernetesService k8s;
    private CommandService service;
    private TruststoreRegistryService registry;
    private TrustBundleService trustBundle;
    private AmbariAliasResolver aliasResolver;
    private FakeRangerAdmin ranger;
    private final AtomicInteger bundlesAssembled = new AtomicInteger();
    /** The writes of the release's Ranger plugin truststore Secret, whichever way it is written. */
    private final List<Map<String, byte[]>> writes = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        if (ambariServerCa == null) {
            ambariServerCa = TestCertificates.caPem("CN=Ambari Server CA");
            internalCa = TestCertificates.caPem("CN=Ambari Internal CA");
            directoryCa = TestCertificates.caPem("CN=Directory CA");
            corporateCa = TestCertificates.caPem("CN=Corporate Root CA");
        }
        // The Ambari server truststore, which the plugin's truststore was a copy of.
        Path ambariTruststore = tmp.resolve("ambari-truststore.jks");
        KeyStore ks = KeyStore.getInstance("JKS");
        ks.load(null, null);
        ks.setCertificateEntry("ambari-server", cert(ambariServerCa));
        try (OutputStream out = Files.newOutputStream(ambariTruststore)) {
            ks.store(out, PASSWORD);
        }

        ctx = mock(ViewContext.class, RETURNS_DEEP_STUBS);
        doReturn("ranger-ts-" + Long.toHexString(System.nanoTime())).when(ctx).getInstanceName();
        doReturn(Map.of("k8s.view.working.dir", tmp.resolve("work").toString())).when(ctx).getProperties();
        ds = mock(DataStore.class);
        doReturn(new ArrayList<>()).when(ds).findAll(eq(K8sReleaseEntity.class), any());
        doReturn(ds).when(ctx).getDataStore();
        k8s = mock(KubernetesService.class);
        recordWrites();
        service = new CommandService(ctx, mock(HelmService.class), k8s);
        service.startupSweep.get(30, TimeUnit.SECONDS);
        doReturn(ambariTruststore.toString()).when(ctx).getAmbariProperty("ssl.trustStore.path");
        doReturn("JKS").when(ctx).getAmbariProperty("ssl.trustStore.type");
        doReturn("changeit").when(ctx).getAmbariProperty("ssl.trustStore.password");

        // The release truststore's sources: the same Ambari server truststore, the Ambari Internal CA and the
        // Truststores page.
        ViewContext bundleCtx = mock(ViewContext.class);
        when(bundleCtx.getDataStore()).thenReturn(new org.apache.ambari.view.k8s.store.InMemoryDataStore());
        when(bundleCtx.getAmbariProperty(anyString())).thenReturn(null);
        when(bundleCtx.getAmbariProperty("ssl.trustStore.path")).thenReturn(ambariTruststore.toString());
        when(bundleCtx.getAmbariProperty("ssl.trustStore.type")).thenReturn("JKS");
        when(bundleCtx.getAmbariProperty("ssl.trustStore.password")).thenReturn("changeit");
        when(bundleCtx.getProperties()).thenReturn(Map.of());
        WebHookConfigurationService webhook = mock(WebHookConfigurationService.class);
        when(webhook.ensureAmbariCertificateAuthority())
                .thenReturn(new WebHookConfigurationService.CertificateAuthorityMaterial(internalCa, null, null));
        registry = new TruststoreRegistryService(bundleCtx, k8s, new PkiNamespaces(bundleCtx, Map::of));
        trustBundle = new TrustBundleService(bundleCtx, k8s, webhook, registry);
        service.trustBundles = () -> {
            bundlesAssembled.incrementAndGet();
            return trustBundle;
        };

        ranger = new FakeRangerAdmin();
        service.tagSyncAccounts = new TagSyncRangerAccountTest.MemoryRecords();
        service.tagSyncRangers = access -> contextId ->
                TagSyncRangerAccount.direct(TlsPolicy.JVM_DEFAULT, ranger.url(), "admin", "admin-pw");
        service.tagSyncInstance = () -> "kdps";

        FileBasedCredentialStore jceks = new FileBasedCredentialStore(tmp.resolve("credentials.jceks").toFile());
        jceks.setMasterKeyService(new MasterKeyService() {
            @Override
            public char[] getMasterSecret() {
                return "test-master-key".toCharArray();
            }

            @Override
            public boolean isMasterKeyInitialized() {
                return true;
            }
        });
        aliasResolver = new AmbariAliasResolver(ctx, jceks);
    }

    @AfterEach
    void tearDown() {
        ranger.close();
        service.shutdown();
    }

    // ----- helpers -----

    /**
     * Records every write of the plugin truststore Secret: as a Secret of its own, or as the copy of a local
     * truststore file an earlier version wrote.
     */
    @SuppressWarnings("unchecked")
    private void recordWrites() throws Exception {
        org.mockito.Mockito.doAnswer(call -> {
            writes.add(new LinkedHashMap<>((Map<String, byte[]>) call.getArgument(2)));
            return null;
        }).when(k8s).createOrUpdateOpaqueSecret(eq(NS), eq(SECRET), anyMap(), any(), any());
        org.mockito.Mockito.doAnswer(call -> {
            Map<String, byte[]> data = new LinkedHashMap<>();
            data.put(call.getArgument(5), Files.readAllBytes(Path.of((String) call.getArgument(2))));
            writes.add(data);
            return null;
        }).when(k8s).ensureOrRotateTruststoreSecretFromLocalFile(eq(NS), eq(SECRET), anyString(), any(), any(),
                any(), org.mockito.ArgumentMatchers.anyInt(), any());
    }

    private static X509Certificate cert(String pem) {
        return WebHookConfigurationService.parsePemCertificates(pem).get(0);
    }

    private static String fingerprint(java.security.cert.Certificate c) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(c.getEncoded()));
    }

    private static String fingerprint(String pem) throws Exception {
        return fingerprint(cert(pem));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> trinoRangerSpec() throws Exception {
        try (InputStream in = CommandServiceRangerPluginTruststoreTest.class
                .getResourceAsStream("/KDPS/services/TRINO/service.json")) {
            Map<String, Object> definition = new ObjectMapper().readValue(in, Map.class);
            return (Map<String, Map<String, Object>>) definition.get("ranger");
        }
    }

    private static HelmDeployRequest request(List<String> truststoreRefs, boolean ranger) throws Exception {
        HelmDeployRequest request = new HelmDeployRequest();
        request.setReleaseName(RELEASE);
        request.setNamespace(NS);
        request.setServiceKey("TRINO");
        request.setRanger(ranger ? trinoRangerSpec() : null);
        request.setTruststoreRefs(truststoreRefs);
        return request;
    }

    /** Plans the Ranger plugin objects of a deploy, as the deploy does; returns what the operation log is told. */
    @SuppressWarnings("unchecked")
    private List<String> deploy(HelmDeployRequest request) throws Exception {
        Method method = CommandService.class.getDeclaredMethod("materializeRangerResources",
                HelmDeployRequest.class, Map.class, Map.class, org.apache.ambari.view.k8s.utils.AmbariActionClient.class,
                String.class, AmbariAliasResolver.class, List.class);
        method.setAccessible(true);
        try {
            return (List<String>) method.invoke(service, request, new LinkedHashMap<String, Object>(),
                    new LinkedHashMap<String, Object>(), null, null, aliasResolver, new ArrayList<>());
        } catch (InvocationTargetException e) {
            throw (Exception) e.getCause();
        }
    }

    /** The data of the last write of the release's Ranger plugin truststore Secret. */
    private Map<String, byte[]> written() {
        assertFalse(writes.isEmpty(), "the plugin truststore Secret was written");
        return writes.get(writes.size() - 1);
    }

    /** The fingerprints of the certificates the plugin's truststore holds, read as the plugin reads it. */
    private static Set<String> fingerprints(Map<String, byte[]> data) throws Exception {
        KeyStore ks = KeyStore.getInstance("pkcs12"); // what ranger-policymgr-ssl-trino.xml declares
        ks.load(new ByteArrayInputStream(data.get("truststore.jks")), PASSWORD);
        Set<String> out = new TreeSet<>();
        for (String alias : java.util.Collections.list(ks.aliases())) {
            out.add(fingerprint(ks.getCertificate(alias)));
        }
        return out;
    }

    /** The release's own truststore as {@link TrustBundleService} assembles it for {@code <release>-truststore}. */
    private Set<String> releaseTruststore(List<String> refs) throws Exception {
        Set<String> out = new TreeSet<>();
        for (X509Certificate c : trustBundle.assemble(refs, NS, null).certs()) {
            out.add(fingerprint(c));
        }
        return out;
    }

    /** The Secret as the cluster holds it after {@code data} was written. */
    private static Secret asStored(Map<String, byte[]> data) {
        SecretBuilder b = new SecretBuilder().withNewMetadata().withNamespace(NS).withName(SECRET).endMetadata();
        data.forEach((k, v) -> b.addToData(k, Base64.getEncoder().encodeToString(v)));
        return b.build();
    }

    // ----- tests -----

    @Test
    void thePluginTruststoreHoldsTheCasOfTheTruststoresPageAndOfThePlatform() throws Exception {
        registry.create(null, "directory-ca", directoryCa, true, null);   // default: trusted by every release
        registry.create(null, "corp-ca", corporateCa, false, null);       // selected for this release
        List<String> refs = List.of("ambari-pki/corp-ca-truststore");

        deploy(request(refs, true));

        Set<String> plugin = fingerprints(written());
        for (String ca : List.of(ambariServerCa, internalCa, directoryCa, corporateCa)) {
            assertTrue(plugin.contains(fingerprint(ca)), "missing " + cert(ca).getSubjectX500Principal());
        }
        assertTrue(plugin.containsAll(releaseTruststore(refs)),
                "the plugin's truststore trusts at least what the release truststore trusts");
        verify(k8s).createOrUpdateOpaqueSecret(eq(NS), eq(SECRET), anyMap(),
                argThat(labels -> "ambari-truststore".equals(labels.get("component"))
                        && RELEASE.equals(labels.get("ambari.clemlab.com/release"))),
                anyMap());
    }

    @Test
    void aReleaseWithoutTheRangerPluginIsUnchanged() throws Exception {
        registry.create(null, "directory-ca", directoryCa, true, null);

        assertEquals(List.of(), deploy(request(List.of(), false)));

        assertTrue(writes.isEmpty());
        verify(k8s, never()).createOrUpdateOpaqueSecret(anyString(), argThat(n -> n.endsWith("-ranger-admin-truststore")),
                anyMap(), any(), any());
        verify(k8s, never()).getSecret(anyString(), argThat(n -> n != null && n.endsWith("-ranger-admin-truststore")));
        assertEquals(0, bundlesAssembled.get(), "nothing is assembled for a Ranger plugin it does not run");
    }

    @Test
    void aRedeployWithoutTheFormRebuildsItTheSameWay() throws Exception {
        registry.create(null, "directory-ca", directoryCa, true, null);
        registry.create(null, "corp-ca", corporateCa, false, null);
        List<String> refs = List.of("ambari-pki/corp-ca-truststore");
        deploy(request(refs, true));
        Map<String, byte[]> first = written();

        // A redeploy without the form names no truststore: the release's recorded ones count.
        K8sReleaseEntity record = new K8sReleaseEntity();
        record.setTruststoreRefs(refs);
        doReturn(record).when(ds).find(eq(K8sReleaseEntity.class), anyString());

        // Rebuilt from scratch (the Secret is gone): the same certificates.
        writes.clear();
        deploy(request(null, true));
        assertTrue(fingerprints(written()).contains(fingerprint(corporateCa)), "the recorded selection counts");
        assertEquals(fingerprints(first), fingerprints(written()));

        // The Secret is there and holds them: nothing is written, nothing is restarted.
        writes.clear();
        when(k8s.getSecret(NS, SECRET)).thenReturn(asStored(first));
        List<String> log = deploy(request(null, true));
        assertTrue(writes.isEmpty(), "an unchanged plugin truststore is not written again");
        assertFalse(log.stream().anyMatch(l -> l.contains("Ranger plugin truststore")), String.valueOf(log));
    }

    @Test
    void aCaRemovedFromTheTruststoresPageLeavesItAtTheNextDeploy() throws Exception {
        registry.create(null, "directory-ca", directoryCa, true, null);
        deploy(request(List.of(), true));
        Map<String, byte[]> first = written();
        assertTrue(fingerprints(first).contains(fingerprint(directoryCa)));

        registry.delete(null, "directory-ca");
        writes.clear();
        when(k8s.getSecret(NS, SECRET)).thenReturn(asStored(first));
        List<String> log = deploy(request(List.of(), true));

        Set<String> plugin = fingerprints(written());
        assertFalse(plugin.contains(fingerprint(directoryCa)));
        assertTrue(plugin.contains(fingerprint(ambariServerCa)), "what Ranger Admin and Solr need stays");
        assertTrue(plugin.contains(fingerprint(internalCa)));
        assertTrue(log.contains("The Ranger plugin truststore of analytics/trino changed: its pods are restarted once"
                + " the deploy is applied, so they use it."), String.valueOf(log));
    }
}
