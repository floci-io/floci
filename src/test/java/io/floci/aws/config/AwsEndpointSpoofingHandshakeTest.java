package io.floci.aws.config;

import io.floci.aws.core.common.Pem;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TlsTrust;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Hostname verification against the server certificate {@link TlsConfigSource} generates, for the EKS issuer and ECR hosts
 * {@code floci.dns.spoof-aws-endpoints} sends to Floci: a client that checks the name, as Terraform's
 * {@code tls_certificate} does, must complete the handshake only when the certificate covers it.
 */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AwsEndpointSpoofingHandshakeTest {

    private static final List<String> PROPERTIES = List.of("floci.tls.enabled", "floci.tls.self-signed",
            "floci.storage.persistent-path", "floci.dns.spoof-aws-endpoints", "floci.default-region");
    private static final char[] KEY_PASSWORD = "changeit".toCharArray();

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
    void theEksIssuerHostPassesHostnameVerificationUnderEachRegionsSuffix() throws Exception {
        System.setProperty("floci.dns.spoof-aws-endpoints", "true");
        new TlsConfigSource();

        for (String issuerHost : List.of("oidc.eks.eu-west-1.amazonaws.com", "oidc.eks.us-gov-west-1.amazonaws.com",
                "oidc.eks.cn-north-1.amazonaws.com.cn")) {
            assertDoesNotThrow(() -> handshake(issuerHost), issuerHost);
        }
        assertThrows(SSLHandshakeException.class, () -> handshake("oidc.eks.cn-north-1.amazonaws.com"));
    }

    @Test
    void theEcrRegistryAndTheDefaultRegionsEcrApiPassHostnameVerification() throws Exception {
        System.setProperty("floci.dns.spoof-aws-endpoints", "true");
        System.setProperty("floci.default-region", "ap-southeast-1");
        new TlsConfigSource();

        for (String ecrHost : List.of("api.ecr.ap-southeast-1.amazonaws.com",
                "111122223333.dkr.ecr.ap-southeast-1.amazonaws.com", "111122223333.dkr.ecr.eu-west-1.amazonaws.com")) {
            assertDoesNotThrow(() -> handshake(ecrHost), ecrHost);
        }
    }

    @Test
    void withoutSpoofingTheEksIssuerHostFailsHostnameVerification() throws Exception {
        new TlsConfigSource();

        assertThrows(SSLHandshakeException.class, () -> handshake("oidc.eks.eu-west-1.amazonaws.com"));
    }

    /**
     * Serves the generated leaf on a loopback port and connects to it as {@code host}: the TLS socket is layered
     * over a plain connection with that name, so the client verifies the certificate against the name alone and
     * the loopback address the certificate also carries cannot stand in for it.
     */
    private void handshake(String host) throws Exception {
        Path tlsDir = tempDir.resolve("tls");
        X509Certificate leaf = Pem.parseCertificate(Files.readString(tlsDir.resolve("floci-server.crt")));
        PrivateKey key = Pem.parsePrivateKey(Files.readString(tlsDir.resolve("floci-server.key")));
        X509Certificate ca = FlociCertificateAuthority.loadOrCreate(tlsDir).certificate();

        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("server", key, KEY_PASSWORD, new Certificate[]{leaf, ca});
        KeyManagerFactory keyManagers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManagers.init(keyStore, KEY_PASSWORD);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(keyManagers.getKeyManagers(), null, null);

        InetAddress loopback = InetAddress.getLoopbackAddress();
        try (SSLServerSocket server = (SSLServerSocket) serverContext.getServerSocketFactory()
                .createServerSocket(0, 1, loopback)) {
            CompletableFuture<Void> served = CompletableFuture.runAsync(() -> {
                try (SSLSocket accepted = (SSLSocket) server.accept()) {
                    accepted.startHandshake();
                } catch (IOException expected) {
                    // The client refused the certificate; the client's side of the handshake is what is asserted.
                }
            });
            try (Socket plain = new Socket()) {
                plain.connect(new InetSocketAddress(loopback, server.getLocalPort()), 5000);
                try (SSLSocket client = (SSLSocket) TlsTrust.trusting(ca).getSocketFactory()
                        .createSocket(plain, host, server.getLocalPort(), false)) {
                    SSLParameters parameters = client.getSSLParameters();
                    parameters.setEndpointIdentificationAlgorithm("HTTPS");
                    client.setSSLParameters(parameters);
                    client.startHandshake();
                }
            } finally {
                served.get(10, TimeUnit.SECONDS);
            }
        }
    }
}
