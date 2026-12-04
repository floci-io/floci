package io.floci.aws.config;

import io.floci.aws.core.common.Pem;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.ParallelLocks;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x509.AuthorityKeyIdentifier;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo;
import org.bouncycastle.asn1.x9.X962Parameters;
import org.bouncycastle.cert.jcajce.JcaX509CertificateHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Pins the shape of every certificate Floci's TLS layer and ACM generate: subject, issuer,
 * signature algorithm, key type and size, validity, each extension with its criticality and value,
 * and the server certificate's SAN list in order. Serial numbers and key identifiers are random, so
 * only their presence is recorded.
 *
 * <p>The expected descriptions live in {@code src/test/resources/tls-snapshots/}. A missing one is
 * written to {@code target/tls-snapshots/} and the test fails, so a new scenario is recorded by
 * running it once and copying the file over after reviewing it.
 */
@ResourceLock(ParallelLocks.TLS_CONFIG)
class TlsCertificateSnapshotTest {

    private static final List<String> PROPERTIES = List.of("floci.tls.enabled", "floci.tls.self-signed",
            "floci.storage.persistent-path", "floci.hostname", "floci.base-url", "floci.dns.spoof-aws-endpoints",
            "floci.services.iot.endpoint-address", "floci.default-region");

    @TempDir
    Path tempDir;

    @BeforeEach
    void enableTls() {
        System.setProperty("floci.tls.enabled", "true");
        System.setProperty("floci.tls.self-signed", "true");
        System.setProperty("floci.storage.persistent-path", tempDir.toString());
    }

    @AfterEach
    void clearProperties() {
        PROPERTIES.forEach(System::clearProperty);
    }

    @Test
    void serverCertificate_defaults() throws Exception {
        new TlsConfigSource();
        assertSnapshot("server-defaults", describe(serverCertificate(), false));
    }

    @Test
    void serverCertificate_customHostnamesAndIotEndpoint() throws Exception {
        System.setProperty("floci.hostname", "floci");
        System.setProperty("floci.base-url", "https://myhost:4566");
        System.setProperty("floci.services.iot.endpoint-address", "iot.example.localhost.floci.io:8883");
        new TlsConfigSource();
        assertSnapshot("server-custom-hostnames-iot", describe(serverCertificate(), false));
    }

    @Test
    void serverCertificate_iotEndpointMatchingTheHostname_isNamedOnce() throws Exception {
        System.setProperty("floci.hostname", "floci");
        System.setProperty("floci.services.iot.endpoint-address", "floci:8883");
        new TlsConfigSource();
        assertSnapshot("server-iot-same-as-hostname", describe(serverCertificate(), false));
    }

    @Test
    void serverCertificate_spoofAwsEndpoints() throws Exception {
        System.setProperty("floci.dns.spoof-aws-endpoints", "true");
        new TlsConfigSource();
        assertSnapshot("server-spoof", describe(serverCertificate(), false));
    }

    @Test
    void serverCertificate_spoofAwsEndpointsWithCustomHostnamesAndIotEndpoint() throws Exception {
        System.setProperty("floci.hostname", "floci");
        System.setProperty("floci.base-url", "https://10.0.0.5:4566");
        System.setProperty("floci.services.iot.endpoint-address", "[fd00::10]:8883");
        System.setProperty("floci.dns.spoof-aws-endpoints", "true");
        new TlsConfigSource();
        assertSnapshot("server-spoof-custom-hostnames-iot", describe(serverCertificate(), false));
    }

    @Test
    void localCa() throws Exception {
        new TlsConfigSource();
        assertSnapshot("local-ca", describe(read(tempDir.resolve("tls").resolve(FlociCertificateAuthority.CA_CERT_NAME)), true));
    }

    @Test
    void deviceCertificate() throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls"));
        assertSnapshot("device", describe(Pem.parseCertificate(ca.issueClientCertificate("device").certificatePem()), true));
    }

    @Test
    void acmSelfSignedRsa() throws Exception {
        CertificateGenerator.GeneratedCertificate generated = new CertificateGenerator().generateSelfSignedCertificate(
                "app.example.test", List.of("*.app.example.test", "10.1.2.3", "[::1]"), KeyAlgorithm.RSA_2048);
        assertSnapshot("acm-self-signed-rsa", describe(Pem.parseCertificate(generated.certificatePem()), false)
                + metadata(generated));
    }

    @Test
    void acmSelfSignedEc() throws Exception {
        CertificateGenerator.GeneratedCertificate generated = new CertificateGenerator().generateSelfSignedCertificate(
                "ec.example.test", List.of("www.ec.example.test"), KeyAlgorithm.EC_prime256v1);
        assertSnapshot("acm-self-signed-ec", describe(Pem.parseCertificate(generated.certificatePem()), false)
                + metadata(generated));
    }

    @Test
    void acmCa() throws Exception {
        CertificateGenerator.GeneratedCertificate generated = new CertificateGenerator().generateCaCertificate("Some CA");
        assertSnapshot("acm-ca", describe(Pem.parseCertificate(generated.certificatePem()), false) + metadata(generated));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RSA_2048", "RSA_4096", "EC_prime256v1", "EC_secp384r1"})
    void acmServerCertificateIssuedByTheLocalCa(String keyAlgorithm) throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls"));
        CertificateGenerator generator = new CertificateGenerator();
        CertificateGenerator.GeneratedCertificate server = generator.generateIssuedCertificate("svc.example.test",
                List.of("svc.example.test", "*.svc.example.test", "192.0.2.1"), KeyAlgorithm.valueOf(keyAlgorithm),
                null, ca.issuer(), CertificateGenerator.LeafUsage.SERVER);
        X509Certificate cert = Pem.parseCertificate(server.certificatePem());
        assertSnapshot("acm-issued-server-" + keyAlgorithm, describe(cert, false) + metadata(server)
                + "detected=" + generator.detectKeyAlgorithm(cert.getPublicKey()) + "\n");
    }

    @Test
    void acmClientCertificateIssuedByTheLocalCa() throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls"));
        CertificateGenerator.GeneratedCertificate client = new CertificateGenerator().generateIssuedCertificate("client",
                List.of(), KeyAlgorithm.RSA_2048, null, ca.issuer(), CertificateGenerator.LeafUsage.CLIENT);
        assertSnapshot("acm-issued-client", describe(Pem.parseCertificate(client.certificatePem()), false) + metadata(client));
    }

    private X509Certificate serverCertificate() throws Exception {
        return read(tempDir.resolve("tls/floci-server.crt"));
    }

    private static X509Certificate read(Path file) throws IOException {
        return Pem.parseCertificate(Files.readString(file));
    }

    /** The parts of {@code GeneratedCertificate} that are not random or time-dependent. */
    private static String metadata(CertificateGenerator.GeneratedCertificate generated) {
        return "meta.subject=" + generated.subject() + "\n"
                + "meta.issuer=" + generated.issuer() + "\n"
                + "meta.signatureAlgorithm=" + generated.signatureAlgorithm() + "\n"
                + "meta.serialFormat=" + generated.serial().matches("([0-9a-f]{2}:)*[0-9a-f]{2}") + "\n"
                + "meta.privateKeyPem=" + generated.privateKeyPem().lines().findFirst().orElse("") + "\n";
    }

    /**
     * A stable description of {@code cert}. {@code absoluteEnd} records the end of validity as an
     * instant (certificates that end on a fixed date); otherwise the validity period's length.
     */
    static String describe(X509Certificate cert, boolean absoluteEnd) throws Exception {
        StringBuilder out = new StringBuilder();
        out.append("version=").append(cert.getVersion()).append('\n');
        out.append("subject=").append(cert.getSubjectX500Principal().getName()).append('\n');
        out.append("issuer=").append(cert.getIssuerX500Principal().getName()).append('\n');
        out.append("signatureAlgorithm=").append(cert.getSigAlgName()).append(' ').append(cert.getSigAlgOID()).append('\n');
        out.append("key=").append(key(cert)).append('\n');
        if (absoluteEnd) {
            out.append("notAfter=").append(cert.getNotAfter().toInstant()).append('\n');
        } else {
            // Generators compute the end before the start is stamped, so the length can fall a second
            // short of the period asked for; to the minute it is exact.
            long seconds = Duration.between(cert.getNotBefore().toInstant(), cert.getNotAfter().toInstant()).toSeconds();
            out.append("validity=").append(Duration.ofMinutes(Math.round(seconds / 60.0))).append('\n');
        }
        Extensions extensions = new JcaX509CertificateHolder(cert).getExtensions();
        for (ASN1ObjectIdentifier oid : extensions.getExtensionOIDs()) {
            out.append("extension=").append(oid.getId())
                    .append(extensions.getExtension(oid).isCritical() ? " critical" : "").append('\n');
        }
        boolean[] keyUsage = cert.getKeyUsage();
        if (keyUsage != null) {
            StringBuilder bits = new StringBuilder();
            for (int i = 0; i < keyUsage.length; i++) {
                if (keyUsage[i]) {
                    bits.append(i).append(' ');
                }
            }
            out.append("keyUsage=").append(bits.toString().strip()).append('\n');
        }
        out.append("basicConstraints=").append(cert.getBasicConstraints()).append('\n');
        out.append("extendedKeyUsage=").append(cert.getExtendedKeyUsage()).append('\n');
        AuthorityKeyIdentifier aki = AuthorityKeyIdentifier.fromExtensions(extensions);
        if (aki != null) {
            out.append("aki.keyIdentifier=").append(aki.getKeyIdentifierOctets() != null)
                    .append(" issuer=").append(aki.getAuthorityCertIssuer() != null)
                    .append(" serial=").append(aki.getAuthorityCertSerialNumber() != null).append('\n');
        }
        if (cert.getSubjectAlternativeNames() != null) {
            for (List<?> san : cert.getSubjectAlternativeNames()) {
                out.append("san=").append(san.get(0)).append(':').append(san.get(1)).append('\n');
            }
        }
        return out.toString();
    }

    private static String key(X509Certificate cert) {
        if (cert.getPublicKey() instanceof RSAPublicKey rsa) {
            return "RSA " + rsa.getModulus().bitLength() + " e=" + rsa.getPublicExponent();
        }
        X962Parameters parameters = X962Parameters.getInstance(
                SubjectPublicKeyInfo.getInstance(cert.getPublicKey().getEncoded()).getAlgorithm().getParameters());
        return cert.getPublicKey().getAlgorithm() + " " + parameters.getParameters();
    }

    private static void assertSnapshot(String name, String actual) throws IOException {
        String expected;
        try (InputStream in = TlsCertificateSnapshotTest.class.getResourceAsStream("/tls-snapshots/" + name + ".txt")) {
            if (in == null) {
                Path recorded = Path.of("target", "tls-snapshots", name + ".txt");
                Files.createDirectories(recorded.getParent());
                Files.writeString(recorded, actual);
                fail("No snapshot " + name + "; recorded the current output at " + recorded.toAbsolutePath()
                        + ". Review it and copy it to src/test/resources/tls-snapshots/.");
                return;
            }
            expected = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertEquals(expected, actual, name);
    }
}
