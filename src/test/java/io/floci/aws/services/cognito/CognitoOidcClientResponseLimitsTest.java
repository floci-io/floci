package io.floci.aws.services.cognito;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.testing.ParallelLocks;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

/**
 * An identity provider's answer is bounded: the whole exchange has a wall-clock deadline, a body is read up to
 * 1 MiB and refused, not truncated, when larger, and an answer that is not read in full drops its connection
 * instead of waiting for the provider to finish sending it.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoOidcClientResponseLimitsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int LIMIT = 1024 * 1024;
    // Well under the client's 15-second timeouts: a test that has to wait for one of them fails instead.
    private static final Duration PROMPTLY = Duration.ofSeconds(5);
    private static final String TOKEN = "{\"access_token\":\"provider-access-token\"}";

    private final CountDownLatch release = new CountDownLatch(1);
    private final ExecutorService handlers = Executors.newCachedThreadPool();
    private final List<CognitoOidcClient> clients = new ArrayList<>();
    private HttpServer server;
    private int port;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(handlers);
        server.createContext("/silent", exchange -> stall(exchange));
        server.createContext("/declared-too-long", exchange -> {
            exchange.sendResponseHeaders(200, LIMIT + 1);
            exchange.getResponseBody().write("{\"access_token\":\"".getBytes(StandardCharsets.UTF_8));
            exchange.getResponseBody().flush();
            stall(exchange);
        });
        server.createContext("/streamed-too-long", exchange -> {
            exchange.sendResponseHeaders(200, 0);
            exchange.getResponseBody().write(padded(LIMIT + 1));
            exchange.getResponseBody().flush();
            stall(exchange);
        });
        server.createContext("/error-without-end", exchange -> {
            exchange.sendResponseHeaders(500, 0);
            exchange.getResponseBody().write(new byte[64 * 1024]);
            exchange.getResponseBody().flush();
            stall(exchange);
        });
        server.createContext("/valid-then-padding", exchange -> respond(exchange, padded(LIMIT + 1)));
        server.createContext("/at-the-limit", exchange -> respond(exchange, padded(LIMIT)));
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        release.countDown();
        clients.forEach(CognitoOidcClient::close);
        server.stop(0);
        handlers.shutdownNow();
    }

    // Catches: only the client's per-read timeouts bounding the exchange, so a provider that keeps the request
    // open holds the sign-in for as long as it likes.
    @Test
    void aProviderThatDoesNotAnswerFailsAtTheDeadline() {
        CognitoOidcClient client = track(new CognitoOidcClient(SystemDefaultDnsResolver.INSTANCE, MAPPER,
                "https://accounts.google.com", Duration.ofMillis(300)));

        AwsException failure = assertTimeoutPreemptively(PROMPTLY, () -> assertThrows(AwsException.class,
                () -> exchange(client, "/silent")));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals("Identity provider token exchange failed", failure.getMessage());
    }

    // Catches: the deadline enforced by cancelling the request, which cannot stop a system DNS lookup that hangs.
    @Test
    void aLookupThatDoesNotReturnFailsAtTheDeadline() {
        CognitoOidcClient client = track(new CognitoOidcClient(new StalledResolver(), MAPPER,
                "https://accounts.google.com", Duration.ofMillis(300)));

        AwsException failure = assertTimeoutPreemptively(PROMPTLY, () -> assertThrows(AwsException.class,
                () -> client.exchangeCode(provider("http://slow-dns.test/token"), "code",
                        "https://app.example.test/callback")));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals("Identity provider token exchange failed", failure.getMessage());
    }

    @Test
    void aDeclaredLengthOverTheLimitIsRefusedWithoutReadingTheBody() {
        AwsException failure = assertTimeoutPreemptively(PROMPTLY, () -> assertThrows(AwsException.class,
                () -> exchange(client(), "/declared-too-long")));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals("Identity provider token exchange returned an invalid response", failure.getMessage());
    }

    // Catches: closing an oversized response, which drains the rest of it, instead of dropping the connection.
    @Test
    void aStreamedBodyOverTheLimitIsRefusedWithoutWaitingForTheRest() {
        AwsException failure = assertTimeoutPreemptively(PROMPTLY, () -> assertThrows(AwsException.class,
                () -> exchange(client(), "/streamed-too-long")));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals("Identity provider token exchange returned an invalid response", failure.getMessage());
    }

    @Test
    void anErrorAnswerIsRefusedWithoutWaitingForItsBody() {
        AwsException failure = assertTimeoutPreemptively(PROMPTLY, () -> assertThrows(AwsException.class,
                () -> exchange(client(), "/error-without-end")));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals("Identity provider token exchange failed", failure.getMessage());
    }

    // Catches: a body cut at the limit and parsed, which accepts a valid object followed by padding.
    @Test
    void aBodyOverTheLimitIsRefusedEvenWhenItsStartIsAValidAnswer() {
        AwsException failure = assertThrows(AwsException.class, () -> exchange(client(), "/valid-then-padding"));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals("Identity provider token exchange returned an invalid response", failure.getMessage());
    }

    @Test
    void aBodyOfExactlyTheLimitIsAccepted() {
        JsonNode token = exchange(client(), "/at-the-limit");

        assertEquals("provider-access-token", JsonNodes.asText(token.path("access_token")));
    }

    private JsonNode exchange(CognitoOidcClient client, String path) {
        return client.exchangeCode(provider("http://127.0.0.1:" + port + path), "code",
                "https://app.example.test/callback");
    }

    private CognitoOidcClient client() {
        return track(new CognitoOidcClient(SystemDefaultDnsResolver.INSTANCE, MAPPER, "https://accounts.google.com"));
    }

    private CognitoOidcClient track(CognitoOidcClient client) {
        clients.add(client);
        return client;
    }

    private static IdentityProvider provider(String tokenUrl) {
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId("us-east-1_pool");
        provider.setProviderName("Idp");
        provider.setProviderType("OIDC");
        provider.setProviderDetails(Map.of("client_id", "idp-client", "token_url", tokenUrl,
                "attributes_url", "http://127.0.0.1/userinfo", "authorize_url", "https://idp.example.test/authorize"));
        provider.setIdpIdentifiers(List.of());
        return provider;
    }

    /** A resolver whose lookup does not return until the test ends, as a system lookup can ignore interruption. */
    private final class StalledResolver implements DnsResolver {

        @Override
        public InetAddress[] resolve(String host) throws UnknownHostException {
            boolean interrupted = false;
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
            throw new UnknownHostException(host);
        }

        @Override
        public String resolveCanonicalHostname(String host) {
            return host;
        }
    }

    /** A valid token answer padded with trailing whitespace to {@code length} bytes. */
    private static byte[] padded(int length) {
        byte[] body = new byte[length];
        Arrays.fill(body, (byte) ' ');
        byte[] token = TOKEN.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(token, 0, body, 0, token.length);
        return body;
    }

    private void stall(HttpExchange exchange) {
        try {
            release.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            exchange.close();
        }
    }

    private static void respond(HttpExchange exchange, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, 0);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }
}
