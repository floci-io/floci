package io.floci.aws.core.common;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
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
}
