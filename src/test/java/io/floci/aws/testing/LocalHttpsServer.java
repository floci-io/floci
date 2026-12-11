package io.floci.aws.testing;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;
import io.floci.aws.services.acm.CertificateGenerator;

import java.net.InetSocketAddress;
import java.util.List;
import java.util.function.Consumer;

/** An HTTPS server on a free localhost port, so a test sees a client verify a certificate a given CA issued. */
public final class LocalHttpsServer {

    private LocalHttpsServer() {
    }

    /** Bound and serving a localhost certificate {@code ca} issued; not started, so the caller adds its contexts. */
    public static HttpsServer issuedBy(FlociCertificateAuthority ca) throws Exception {
        CertificateGenerator.GeneratedCertificate issued = ca.issueServerCertificate(
                "localhost", List.of("localhost"), TlsKeyAlgorithm.RSA_2048, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ca.serverSslContext(
                Pem.parseCertificate(issued.certificatePem()), Pem.parsePrivateKey(issued.privateKeyPem()))));
        return server;
    }

    /** Started, passing each request to {@code /hook} to {@code onRequest} and answering it with 200. */
    public static HttpsServer hook(FlociCertificateAuthority ca, Consumer<HttpExchange> onRequest) throws Exception {
        HttpsServer server = issuedBy(ca);
        server.createContext("/hook", exchange -> {
            exchange.getRequestBody().readAllBytes();
            onRequest.accept(exchange);
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    /** The URL of {@code server}'s {@code /hook}, by the name its certificate is issued for. */
    public static String hookUrl(HttpsServer server) {
        return "https://localhost:" + server.getAddress().getPort() + "/hook";
    }
}
