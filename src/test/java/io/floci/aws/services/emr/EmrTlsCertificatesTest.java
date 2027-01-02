package io.floci.aws.services.emr;

import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.ZipFixtures;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static io.floci.aws.services.emr.EmrCertificateFixtures.CERTIFICATE;
import static io.floci.aws.services.emr.EmrCertificateFixtures.certificateFiles;
import static io.floci.aws.services.emr.EmrCertificateFixtures.certificatesZip;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EmrTlsCertificatesTest {

    private static final String LOCATION = "s3://certificates/artifacts/certs.zip";

    @Test
    void theZipFilesCertificatesGiveANodeKeyStoresItsSslFilesNameWithTheClustersOwnPropertiesOverThem()
            throws Exception {
        byte[] zip = certificatesZip();

        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, zip,
                Map.of("ssl.server.exclude.cipher.list", "TLS_RSA_WITH_AES_128_CBC_SHA"),
                Map.of("ssl.client.truststore.type", "JKS", "ssl.client.truststore.reload.interval", "5000"));

        Map<String, String> server = stores.sslServer();
        assertEquals(EmrTlsCertificates.KEY_STORE, server.get("ssl.server.keystore.location"));
        assertEquals("jks", server.get("ssl.server.keystore.type"));
        assertEquals(EmrTlsCertificates.TRUST_STORE, server.get("ssl.server.truststore.location"));
        assertEquals("TLS_RSA_WITH_AES_128_CBC_SHA", server.get("ssl.server.exclude.cipher.list"));
        // Its key store holds the private key with the certificate chain, under its password.
        KeyStore keys = load(stores.keyStore(), server.get("ssl.server.keystore.password"));
        assertEquals(List.of("emr"), Collections.list(keys.aliases()));
        assertArrayEquals(Pem.readPrivateKey(CERTIFICATE.privateKeyPem()).getEncoded(),
                keys.getKey("emr", server.get("ssl.server.keystore.keypassword").toCharArray()).getEncoded());
        Certificate[] chain = keys.getCertificateChain("emr");
        assertEquals(List.of(Pem.parseCertificate(CERTIFICATE.certificatePem())), List.of(chain));
        // Its trust store the trusted certificates, under a password of its own.
        KeyStore trust = load(stores.trustStore(), server.get("ssl.server.truststore.password"));
        assertEquals(Pem.parseCertificate(CERTIFICATE.certificatePem()), trust.getCertificate("trusted-0"));
        assertNotEquals(server.get("ssl.server.keystore.password"), server.get("ssl.server.truststore.password"));
        assertEquals(server.get("ssl.server.truststore.password"), stores.trustPassword());
        // Its clients trust the same, with what the cluster's hadoop-ssl-client adds, and show no certificate.
        Map<String, String> client = stores.sslClient();
        assertEquals(EmrTlsCertificates.TRUST_STORE, client.get("ssl.client.truststore.location"));
        assertEquals(server.get("ssl.server.truststore.password"), client.get("ssl.client.truststore.password"));
        assertTrue(client.keySet().stream().noneMatch(name -> name.contains("keystore")), client::toString);
        assertEquals("5000", client.get("ssl.client.truststore.reload.interval"));
        assertEquals("JKS", client.get("ssl.client.truststore.type"));
        // Each node's stores have passwords of their own.
        EmrTlsCertificates.Stores another = EmrTlsCertificates.stores(LOCATION, zip, Map.of(), Map.of());
        assertNotEquals(server.get("ssl.server.keystore.password"),
                another.sslServer().get("ssl.server.keystore.password"));
    }

    @Test
    void withoutTrustedCertificatesANodeHasNoTrustStoreAndTrustsJavasOwnAuthorities() {
        Map<String, String> files = certificateFiles();
        files.remove(EmrTlsCertificates.TRUSTED_CERTIFICATES);

        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, ZipFixtures.zipOf(files), Map.of(),
                Map.of());

        assertNull(stores.trustStore());
        assertNull(stores.trustPassword());
        assertTrue(stores.sslServer().keySet().stream().noneMatch(name -> name.contains("truststore")),
                stores.sslServer()::toString);
        assertEquals(Map.of(), stores.sslClient());
        assertEquals(EmrTlsCertificates.KEY_STORE, stores.sslServer().get("ssl.server.keystore.location"));
    }

    @Test
    void certificatesWithoutTheFilesTheGuideRequiresOrWithAKeyThatIsNotTheirsOrThatAPassphraseProtectsAreRefused() {
        String missing = "The zip file " + LOCATION
                + " must contain files named exactly privateKey.pem and certificateChain.pem";
        assertEquals(missing, refused(ZipFixtures.zipOf(Map.of(EmrTlsCertificates.PRIVATE_KEY,
                CERTIFICATE.privateKeyPem()))));
        // Named exactly so, at the top of the zip file.
        assertEquals(missing, refused(ZipFixtures.zipOf(Map.of("certs/" + EmrTlsCertificates.PRIVATE_KEY,
                CERTIFICATE.privateKeyPem(), "certs/" + EmrTlsCertificates.CERTIFICATE_CHAIN,
                CERTIFICATE.certificatePem()))));
        // AWS's words for a private key it cannot read, as one a passphrase protects.
        String encrypted = new CertificateGenerator().encryptPrivateKey(CERTIFICATE.privateKeyPem(), "secret");
        assertEquals("Failed to read the private key from /emr/instance-controller/emr-encryption/privateKey.pem",
                refused(ZipFixtures.zipOf(Map.of(EmrTlsCertificates.PRIVATE_KEY, encrypted,
                        EmrTlsCertificates.CERTIFICATE_CHAIN, CERTIFICATE.certificatePem()))));
        assertEquals("The certificateChain.pem of the zip file " + LOCATION + " holds no PEM CERTIFICATE",
                refused(ZipFixtures.zipOf(Map.of(EmrTlsCertificates.PRIVATE_KEY, CERTIFICATE.privateKeyPem(),
                        EmrTlsCertificates.CERTIFICATE_CHAIN, "not a certificate"))));
        assertEquals("The certificates " + LOCATION + " are not a zip file",
                refused(CERTIFICATE.certificatePem().getBytes(StandardCharsets.UTF_8)));
        // A key other than the certificate's, which no TLS client would take the certificate from.
        Map<String, String> otherKey = certificateFiles();
        otherKey.put(EmrTlsCertificates.PRIVATE_KEY, new CertificateGenerator()
                .generateSelfSignedCertificate("*.ec2.internal", List.of(), KeyAlgorithm.RSA_2048).privateKeyPem());
        assertEquals("The privateKey.pem of the zip file " + LOCATION
                + " is not the key of the first certificate of its certificateChain.pem",
                refused(ZipFixtures.zipOf(otherKey)));
        // A zip file far larger than any of PEM certificates is not read, nor one whose files, each of them, inflate
        // past it.
        assertEquals("The certificates " + LOCATION + " are larger than 1048576 bytes",
                refused(new byte[EmrTlsCertificates.MAX_BYTES + 1]));
        Map<String, String> inflating = certificateFiles();
        inflating.put("README.txt", " ".repeat(EmrTlsCertificates.MAX_BYTES));
        assertEquals("The files of the zip file " + LOCATION + " are larger than 1048576 bytes",
                refused(ZipFixtures.zipOf(inflating)));
    }

    @Test
    void theCertificatesAreTheObjectAnS3PathOrAnS3ArnNames() {
        assertEquals(new S3Uri("certificates", "artifacts/certs.zip"), EmrTlsCertificates.object(LOCATION));
        assertEquals(new S3Uri("certificates", "artifacts/certs.zip"),
                EmrTlsCertificates.object("arn:aws:s3:::certificates/artifacts/certs.zip"));
        for (String none : List.of("s3://certificates", "s3://certificates/artifacts/", "certificates/certs.zip",
                "arn:aws:s3:::certificates")) {
            assertEquals("The certificates " + none + " name no object in S3", assertThrows(
                    IllegalArgumentException.class, () -> EmrTlsCertificates.object(none)).getMessage(), none);
        }
        // A PEM provider's S3Object, which "must be a reference to the location in Amazon S3 of a zip file", missing.
        assertEquals("The PEM certificates of the security configuration name no S3Object", assertThrows(
                IllegalArgumentException.class, () -> EmrTlsCertificates.object("")).getMessage());
    }

    @Test
    void aNodesStoresAreWrittenInEmrsFolderOfThemWithItsSslFilesBesideAndTheZipsPemFilesInEmrsFolderOfThem()
            throws Exception {
        byte[] zip = certificatesZip();
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, zip, Map.of(), Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        EmrTlsCertificates.write(stores, out);

        Map<String, byte[]> entries = entries(out.toByteArray());
        assertEquals(List.of("usr/share/aws/emr/security/", "usr/share/aws/emr/security/conf/", "emr/",
                "emr/instance-controller/", "emr/instance-controller/emr-encryption/",
                "usr/share/aws/emr/security/conf/keystore.jks", "usr/share/aws/emr/security/conf/keystore-thrift.jks",
                "usr/share/aws/emr/security/conf/truststore.jks",
                "usr/share/aws/emr/security/conf/ssl-server.xml", "usr/share/aws/emr/security/conf/ssl-client.xml",
                "usr/share/aws/emr/security/conf/spark-history-ssl.conf",
                "usr/share/aws/emr/security/conf/hive-ssl.xml",
                "emr/instance-controller/emr-encryption/privateKey.pem",
                "emr/instance-controller/emr-encryption/certificateChain.pem"), new ArrayList<>(entries.keySet()));
        Map<String, String> files = certificateFiles();
        assertEquals(List.of(files.get(EmrTlsCertificates.PRIVATE_KEY),
                files.get(EmrTlsCertificates.CERTIFICATE_CHAIN)),
                List.of(new String(entries.get("emr/instance-controller/emr-encryption/privateKey.pem"),
                                StandardCharsets.UTF_8),
                        new String(entries.get("emr/instance-controller/emr-encryption/certificateChain.pem"),
                                StandardCharsets.UTF_8)));
        Properties history = new Properties();
        history.load(new StringReader(new String(entries.get("usr/share/aws/emr/security/conf/spark-history-ssl.conf"),
                StandardCharsets.UTF_8)));
        assertEquals(EmrTlsCertificates.sparkHistory(stores.sslServer()), history);
        assertArrayEquals(EmrTlsCertificates.siteFile(EmrTlsCertificates.hive(stores)),
                entries.get("usr/share/aws/emr/security/conf/hive-ssl.xml"));
        assertArrayEquals(stores.keyStore(), entries.get("usr/share/aws/emr/security/conf/keystore.jks"));
        // The metastore's copy, the file the Release Guide has Spark trust.
        assertArrayEquals(stores.keyStore(), entries.get("usr/share/aws/emr/security/conf/keystore-thrift.jks"));
        String server = new String(entries.get("usr/share/aws/emr/security/conf/ssl-server.xml"),
                StandardCharsets.UTF_8);
        assertTrue(server.contains("<property>\n  <name>ssl.server.keystore.location</name>\n"
                + "  <value>/usr/share/aws/emr/security/conf/keystore.jks</value>\n</property>\n"), server);
        assertTrue(server.startsWith("<?xml version=\"1.0\"?>\n<configuration>\n"), server);
        assertFalse(new String(entries.get("usr/share/aws/emr/security/conf/ssl-client.xml"), StandardCharsets.UTF_8)
                .contains("ssl.server."));
    }

    @Test
    void aNodesSparkHistoryServerServesTlsWithTheKeyStoresItsSslServerXmlNamesTheClustersOwnAmongThem() {
        byte[] zip = certificatesZip();
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, zip,
                Map.of("ssl.server.keystore.type", "PKCS12", "ssl.server.exclude.cipher.list", "TLS_RSA"), Map.of());

        Map<String, String> history = EmrTlsCertificates.sparkHistory(stores.sslServer());

        Map<String, String> server = stores.sslServer();
        assertEquals(Map.of("spark.ssl.historyServer.enabled", "true",
                "spark.ssl.historyServer.keyStore", EmrTlsCertificates.KEY_STORE,
                "spark.ssl.historyServer.keyStorePassword", server.get("ssl.server.keystore.password"),
                "spark.ssl.historyServer.keyPassword", server.get("ssl.server.keystore.keypassword"),
                "spark.ssl.historyServer.keyStoreType", "PKCS12",
                "spark.ssl.historyServer.trustStore", EmrTlsCertificates.TRUST_STORE,
                "spark.ssl.historyServer.trustStorePassword", server.get("ssl.server.truststore.password"),
                "spark.ssl.historyServer.trustStoreType", "jks"), history);
        // Without trusted certificates, no trust store, as the node's Hadoop has none.
        Map<String, String> files = certificateFiles();
        files.remove(EmrTlsCertificates.TRUSTED_CERTIFICATES);
        Map<String, String> untrusting = EmrTlsCertificates.sparkHistory(EmrTlsCertificates.stores(LOCATION,
                ZipFixtures.zipOf(files), Map.of(), Map.of()).sslServer());
        assertFalse(untrusting.containsKey("spark.ssl.historyServer.trustStore"), untrusting.toString());
    }

    @Test
    void aClustersHiveServesTlsWithTheKeyStoreItsSslServerXmlNamesAndItsMetastoreWithTheThriftCopyItsClientsTrust()
            throws Exception {
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, certificatesZip(),
                Map.of("ssl.server.keystore.location", "/etc/own/keystore.jks"), Map.of());
        String password = stores.sslServer().get("ssl.server.keystore.password");

        Map<String, String> hive = EmrTlsCertificates.hive(stores);

        // HiveServer2's from the cluster's own store, its hadoop-ssl-server's; the metastore's from Floci's copy, which
        // its clients trust, opened with the password the cluster's settings may not name.
        assertEquals(List.of("hive.server2.keystore.path", "hive.server2.keystore.password",
                "hive.server2.webui.keystore.path", "hive.server2.webui.keystore.password",
                "hive.metastore.keystore.path", "hive.metastore.keystore.password",
                "hive.metastore.truststore.path", "hive.metastore.truststore.password"),
                new ArrayList<>(hive.keySet()));
        assertEquals(List.of("/etc/own/keystore.jks", password, "/etc/own/keystore.jks", password,
                EmrTlsCertificates.THRIFT_KEY_STORE, stores.keyPassword(), EmrTlsCertificates.THRIFT_KEY_STORE,
                stores.keyPassword()), new ArrayList<>(hive.values()));
        // Hive opens a store and its key with that one password, and a client trusts the key entry's certificate.
        assertNotNull(load(stores.keyStore(), stores.keyPassword()).getKey("emr",
                stores.keyPassword().toCharArray()));
        assertNotNull(load(stores.keyStore(), stores.keyPassword()).getCertificate("emr"));
    }

    @Test
    void aRunsCertificateFilesAreItsNodesWithTheSslFilesInItsImagesHadoopConfigurationToo() throws Exception {
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, certificatesZip(), Map.of(), Map.of());
        ByteArrayOutputStream node = new ByteArrayOutputStream();
        EmrTlsCertificates.write(stores, node);
        ByteArrayOutputStream run = new ByteArrayOutputStream();

        EmrTlsCertificates.writeOnRun(stores, run);

        Map<String, byte[]> entries = entries(run.toByteArray());
        List<String> names = new ArrayList<>(entries(node.toByteArray()).keySet());
        names.addAll(List.of("etc/hadoop/conf/ssl-server.xml", "etc/hadoop/conf/ssl-client.xml"));
        assertEquals(names, new ArrayList<>(entries.keySet()));
        assertArrayEquals(entries.get("usr/share/aws/emr/security/conf/ssl-server.xml"),
                entries.get("etc/hadoop/conf/ssl-server.xml"));
        assertArrayEquals(entries.get("usr/share/aws/emr/security/conf/ssl-client.xml"),
                entries.get("etc/hadoop/conf/ssl-client.xml"));
    }

    @Test
    void awsCommandsReadTheTrustStoreAndItsPasswordOutOfTheSslServerXml() throws Exception {
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, certificatesZip(), Map.of(), Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        EmrTlsCertificates.writeOnRun(stores, out);
        String server = new String(entries(out.toByteArray()).get("etc/hadoop/conf/ssl-server.xml"),
                StandardCharsets.UTF_8);

        String path = valueAfter(server, "ssl.server.truststore.location");
        String password = valueAfter(server, "ssl.server.truststore.password");

        assertEquals(EmrTlsCertificates.TRUST_STORE, path);
        KeyStore trust = load(stores.trustStore(), password);
        assertEquals(Pem.parseCertificate(CERTIFICATE.certificatePem()), trust.getCertificate("trusted-0"));
    }

    // What the Release Guide's commands give, in "In-transit encryption in HiveServer2": sed -n '/name/,+2p' file |
    // awk -F "[><]" '/value/{print $3}', the line naming it and the two after, the third field of each that says
    // "value", as $(...) keeps them, its last line ends dropped.
    private static String valueAfter(String file, String name) {
        List<String> lines = file.lines().toList();
        StringBuilder printed = new StringBuilder();
        for (int i = 0; i < lines.size(); i++) {
            if (lines.get(i).contains(name)) {
                for (String line : lines.subList(i, Math.min(i + 3, lines.size()))) {
                    if (line.contains("value")) {
                        String[] fields = line.split("[><]", -1);
                        printed.append(fields.length > 2 ? fields[2] : "").append('\n');
                    }
                }
                i += 2;
            }
        }
        return printed.toString().replaceAll("\n+$", "");
    }

    // A tar archive's entries by name, each entry's mode the one a node's files have: the private key for the user the
    // node makes its owner alone.
    private static Map<String, byte[]> entries(byte[] archive) throws Exception {
        Map<String, byte[]> entries = new LinkedHashMap<>();
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new ByteArrayInputStream(archive))) {
            for (TarArchiveEntry entry = tar.getNextEntry(); entry != null; entry = tar.getNextEntry()) {
                entries.put(entry.getName(), tar.readAllBytes());
                int mode = entry.isDirectory() ? 0755 : entry.getName().endsWith("privateKey.pem") ? 0600 : 0644;
                assertEquals(mode, entry.getMode() & 0777, entry.getName());
            }
        }
        return entries;
    }

    @Test
    void aServerBesideANodeGetsTheZipsPemFilesAloneInEmrsFolderOfThemItsKeyReadableByItsOwnerAlone() throws Exception {
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, certificatesZip(), Map.of(), Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        EmrTlsCertificates.writePem(stores, out);

        Map<String, byte[]> entries = entries(out.toByteArray());
        assertEquals(List.of("emr/", "emr/instance-controller/", "emr/instance-controller/emr-encryption/",
                "emr/instance-controller/emr-encryption/privateKey.pem",
                "emr/instance-controller/emr-encryption/certificateChain.pem"), new ArrayList<>(entries.keySet()));
        Map<String, String> files = certificateFiles();
        assertEquals(files.get(EmrTlsCertificates.PRIVATE_KEY), new String(
                entries.get("emr/instance-controller/emr-encryption/privateKey.pem"), StandardCharsets.UTF_8));
        assertEquals(files.get(EmrTlsCertificates.CERTIFICATE_CHAIN), new String(
                entries.get("emr/instance-controller/emr-encryption/certificateChain.pem"), StandardCharsets.UTF_8));
    }

    @Test
    void aQueryEnginesContainerGetsTheNodesKeyStoreAndTrustStoreAloneInEmrsFolder() throws Exception {
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, certificatesZip(), Map.of(), Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        EmrTlsCertificates.writeOnEngine(stores, out);

        Map<String, byte[]> entries = entries(out.toByteArray());
        assertEquals(List.of("usr/share/aws/emr/security/", "usr/share/aws/emr/security/conf/",
                "usr/share/aws/emr/security/conf/keystore.jks", "usr/share/aws/emr/security/conf/truststore.jks"),
                new ArrayList<>(entries.keySet()));
        assertArrayEquals(stores.keyStore(), entries.get("usr/share/aws/emr/security/conf/keystore.jks"));
        assertArrayEquals(stores.trustStore(), entries.get("usr/share/aws/emr/security/conf/truststore.jks"));
    }

    @Test
    void aQueryEnginesContainerGetsTheKeyStoreAloneWhereTheCertificatesGiveNoTrustStore() throws Exception {
        Map<String, String> files = certificateFiles();
        files.remove(EmrTlsCertificates.TRUSTED_CERTIFICATES);
        EmrTlsCertificates.Stores stores = EmrTlsCertificates.stores(LOCATION, ZipFixtures.zipOf(files), Map.of(),
                Map.of());
        ByteArrayOutputStream out = new ByteArrayOutputStream();

        EmrTlsCertificates.writeOnEngine(stores, out);

        assertEquals(List.of("usr/share/aws/emr/security/", "usr/share/aws/emr/security/conf/",
                "usr/share/aws/emr/security/conf/keystore.jks"), new ArrayList<>(entries(out.toByteArray()).keySet()));
    }

    private static String refused(byte[] zip) {
        return assertThrows(IllegalArgumentException.class,
                () -> EmrTlsCertificates.stores(LOCATION, zip, Map.of(), Map.of())).getMessage();
    }

    private static KeyStore load(byte[] store, String password) throws Exception {
        KeyStore keyStore = KeyStore.getInstance("JKS");
        keyStore.load(new ByteArrayInputStream(store), password.toCharArray());
        return keyStore;
    }
}
