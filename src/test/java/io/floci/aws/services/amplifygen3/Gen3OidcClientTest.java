package io.floci.aws.services.amplifygen3;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.amplifygen3.Gen3OidcClient.Discovery;
import io.floci.aws.services.amplifygen3.Gen3OidcClient.ProviderException;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Oidc;
import io.floci.aws.services.cognito.CognitoService;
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
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Gen3OidcClientTest {

    private static final String FLOCI = "http://floci.test:4566";
    private static final String DOCUMENT =
            "{\"issuer\":\"i\",\"authorization_endpoint\":\"a\",\"token_endpoint\":\"t\"%s}";

    private final CountDownLatch never = new CountDownLatch(1);
    private final CognitoService cognito = mock(CognitoService.class);
    private HttpServer provider;
    private Gen3OidcClient client;
    private volatile String asked;
    private volatile String authorization;
    private volatile int status = 200;
    private volatile String answer = DOCUMENT.formatted("");

    @BeforeEach
    void start() throws IOException {
        provider = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        provider.setExecutor(task -> Thread.ofVirtual().start(task));
        provider.createContext("/", exchange -> {
            asked = exchange.getRequestURI() + " " + new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8);
            authorization = exchange.getRequestHeaders().getFirst("Authorization");
            if (answer == null) {
                try {
                    never.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return;
            }
            byte[] body = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        provider.start();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.effectiveBaseUrl()).thenReturn(FLOCI);
        when(config.tls().enabled()).thenReturn(false);
        when(config.tls().extraCaPath()).thenReturn(Optional.empty());
        client = new Gen3OidcClient(cognito, config, () -> provider.getAddress().getPort(),
                JacksonConfig.jsonMapper());
    }

    @AfterEach
    void stop() throws IOException {
        never.countDown();
        client.close();
        provider.stop(0);
    }

    @Test
    void discoversAProvider() throws ProviderException {
        assertEquals(new Discovery("i", "a", "t", null, false), client.discover(FLOCI + "/pool/"));
        assertEquals("/pool/.well-known/openid-configuration ", asked);

        answer = DOCUMENT.formatted(",\"claims_supported\":[\"sub\"],"
                + "\"token_endpoint_auth_methods_supported\":[\"client_secret_post\"]");
        assertEquals(new Discovery("i", "a", "t", List.of("sub"), true), client.discover(FLOCI + "/pool"));
    }

    @Test
    void anotherProviderNeedsEndpointsAtHttps() throws ProviderException {
        String endpoints = "{\"issuer\":\"i\",\"authorization_endpoint\":\"%s\",\"token_endpoint\":\"%s\"}";
        answer = endpoints.formatted("https://a.test", "https://t.test");
        assertEquals("https://t.test", client.discover(url()).tokenEndpoint());

        for (String insecure : List.of(endpoints.formatted("https://a.test", "http://t.test"),
                endpoints.formatted("http://a.test", "https://t.test"))) {
            answer = insecure;
            assertThrows(ProviderException.class, () -> client.discover(url()), insecure);
        }
    }

    @Test
    void aUserPoolIsFlocisByItsIssuerOnAws() throws ProviderException {
        when(cognito.getIssuer("us-east-1_abc")).thenReturn(FLOCI + "/us-east-1_abc");

        client.discover("https://cognito-idp.us-east-1.amazonaws.com/us-east-1_abc");

        assertEquals("/us-east-1_abc/.well-known/openid-configuration ", asked);
    }

    @Test
    void anAnswerThatIsNoDocumentIsRefused() {
        for (String text : List.of("{\"issuer\":\"i\"}", "[]", "<html>", "")) {
            answer = text;
            assertThrows(ProviderException.class, () -> client.discover(url()), text);
        }
        answer = DOCUMENT.formatted("");
        status = 302;
        assertThrows(ProviderException.class, () -> client.discover(FLOCI + "/pool"));
        assertThrows(ProviderException.class, () -> client.discover("https://a b"));
    }

    @Test
    void aProviderThatDoesNotAnswerIsGivenUp() {
        answer = null;

        String message = assertThrows(ProviderException.class, () -> client.discover(url())).getMessage();

        assertTrue(message.contains("in time"), message);
    }

    @Test
    void theSecretGoesWhereTheProviderTakesIt() throws ProviderException {
        client.tokens(oidc(false), Map.of("code", "c 1"));
        assertEquals("/token audience=x&code=c+1&client_id=id", asked);
        assertEquals("Basic aWQ6cyUyQnQ=", authorization);

        client.tokens(oidc(true), Map.of("code", "c"));
        assertEquals("/token audience=x&code=c&client_id=id&client_secret=s%2Bt", asked);
        assertNull(authorization);
    }

    @Test
    void flocisOwnPoolsTakeTheSecretAsItIs() throws ProviderException {
        client.tokens(new Oidc("i", "i", "id", "s+t", "ID", List.of(), "a", FLOCI + "/token", "CODE", "NO_SCOPE",
                Map.of(), Map.of(), null, false), Map.of("code", "c"));

        assertEquals("/token code=c&client_id=id", asked);
        assertEquals("Basic aWQ6cyt0", authorization);
    }

    private Oidc oidc(boolean secretInForm) {
        return new Oidc("i", "i", "id", "s+t", "ID", List.of(), "a", url() + "/token", "CODE", "NO_SCOPE", Map.of(),
                Map.of("audience", "x"), null, secretInForm);
    }

    private String url() {
        return "http://127.0.0.1:" + provider.getAddress().getPort();
    }
}
