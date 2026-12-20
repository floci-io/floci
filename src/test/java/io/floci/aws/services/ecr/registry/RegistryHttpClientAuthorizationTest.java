package io.floci.aws.services.ecr.registry;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Every request a registry client makes carries the registry's credential when it has one, and none otherwise. */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RegistryHttpClientAuthorizationTest {

    private HttpServer registry;
    private final List<String> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startRegistry() throws IOException {
        registry = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        registry.createContext("/", exchange -> {
            String authorization = exchange.getRequestHeaders().getFirst("Authorization");
            received.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath() + " "
                    + (authorization == null ? "-" : authorization));
            byte[] body = exchange.getRequestURI().getPath().endsWith("/_catalog")
                    ? "{\"repositories\":[]}".getBytes(StandardCharsets.UTF_8)
                    : "{}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        registry.start();
    }

    @AfterEach
    void stopRegistry() {
        registry.stop(0);
    }

    @Test
    void everyRequestCarriesTheRegistrysCredential() throws Exception {
        RegistryHttpClient client = new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6YmFja2luZw==");

        assertTrue(client.ping());
        client.catalogStrict();

        assertEquals(List.of("GET /v2/ Basic ZmxvY2k6YmFja2luZw==", "GET /v2/_catalog Basic ZmxvY2k6YmFja2luZw=="),
                received);
    }

    @Test
    void aClientWithoutACredentialSendsNone() throws Exception {
        RegistryHttpClient client = new RegistryHttpClient(baseUrl());

        assertTrue(client.ping());
        client.catalogStrict();

        assertEquals(List.of("GET /v2/ -", "GET /v2/_catalog -"), received);
        assertTrue(client.authorization().isEmpty());
    }

    /** A registry that refuses the credential, as one holding an earlier run's would, is never taken as ready. */
    @Test
    void aRegistryThatRefusesTheCredentialIsNotReady() throws Exception {
        registry.removeContext("/");
        registry.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"registry\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });

        assertFalse(new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6c3RhbGU=").ping());
        assertTrue(new RegistryHttpClient(baseUrl()).ping(), "a registry that answers is ready to a client without one");
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + registry.getAddress().getPort();
    }
}
