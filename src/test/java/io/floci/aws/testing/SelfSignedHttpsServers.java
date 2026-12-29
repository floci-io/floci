package io.floci.aws.testing;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.Duration;
import java.time.Instant;

/** HTTPS servers for tests, each with a self-signed certificate of its own, which no client trusts unless told to. */
public final class SelfSignedHttpsServers {

    private SelfSignedHttpsServers() {
    }

    /**
     * A started HTTPS server on the loopback address, at a port of its own, whose certificate names {@code name}, not
     * the address it listens on, answering every request with {@code status} and no body. The caller stops it.
     */
    public static HttpsServer started(String name, int status) throws IOException, GeneralSecurityException {
        TlsCertificateGenerator.GeneratedCertificate generated = new TlsCertificateGenerator()
                .generateCaCertificate(name, Instant.now().plus(Duration.ofDays(1)));
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        keyStore.setKeyEntry("server", Pem.parsePrivateKey(generated.privateKeyPem()), new char[0],
                new Certificate[]{Pem.parseCertificate(generated.certificatePem())});
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(keyStore, new char[0]);
        SSLContext tls = SSLContext.getInstance("TLS");
        tls.init(keys.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(tls));
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(status, -1);
            exchange.close();
        });
        server.start();
        return server;
    }
}
