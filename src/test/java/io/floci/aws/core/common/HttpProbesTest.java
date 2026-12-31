package io.floci.aws.core.common;

import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SelfSignedHttpsServers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.security.GeneralSecurityException;
import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

// It dials a port it has closed, which must refuse.
@ResourceLock(ParallelLocks.PORTS)
class HttpProbesTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    @Test
    void aServerAnswersWithAnyStatusAndNoneOnceItHasStopped() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
        URI uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/version");
        try {
            assertNull(HttpProbes.unanswered(client, uri, TIMEOUT));
        } finally {
            server.stop(0);
        }

        assertNotNull(HttpProbes.unanswered(client, uri, TIMEOUT));
    }

    @Test
    void aProbesClientTakesTheCertificateOfAServerAnsweringHttpsAsItIs() throws IOException, GeneralSecurityException {
        // Self-signed, naming another host than the address the probe reaches it at.
        HttpsServer server = SelfSignedHttpsServers.started("ip-10-0-0-1.ec2.internal", 404);
        URI uri = URI.create("https://" + server.getAddress().getHostString() + ":" + server.getAddress().getPort()
                + "/version");
        try {
            assertNull(HttpProbes.unanswered(HttpProbes.client(TIMEOUT), uri, TIMEOUT));
            // A client that checks the certificate refuses it.
            assertNotNull(HttpProbes.unanswered(client, uri, TIMEOUT));
        } finally {
            server.stop(0);
        }
    }
}
