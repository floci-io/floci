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
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Floci fetches an identity provider's endpoints itself, so the address it connects to is checked: metadata and
 * link-local addresses are refused, a redirect is never followed, and the connection goes to the address that was
 * checked. Loopback and private addresses stay reachable for a local identity provider.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoOidcClientAddressPolicyTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String METADATA_REFUSAL = " endpoint resolves to a link-local or metadata address";

    private HttpServer server;
    private int port;
    private final AtomicInteger otherHits = new AtomicInteger();
    private final AtomicReference<String> hostHeader = new AtomicReference<>();
    private final List<CognitoOidcClient> clients = new ArrayList<>();

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/token", exchange -> {
            hostHeader.set(exchange.getRequestHeaders().getFirst("Host"));
            respond(exchange, 200, "{\"access_token\":\"provider-access-token\"}");
        });
        server.createContext("/redirect-token", exchange -> redirect(exchange, "http://127.0.0.1:" + port + "/other"));
        server.createContext("/redirect-metadata", exchange -> redirect(exchange, "http://169.254.169.254/"));
        server.createContext("/other", exchange -> {
            otherHits.incrementAndGet();
            respond(exchange, 200, "{\"access_token\":\"from-the-redirect\",\"sub\":\"redirected\"}");
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        clients.forEach(CognitoOidcClient::close);
        server.stop(0);
    }

    @Test
    void aTokenEndpointResolvingToMetadataIsRefused() {
        CognitoOidcClient client = client(resolver(host -> new InetAddress[] {InetAddress.getByName("169.254.169.254")}));

        AwsException failure = assertThrows(AwsException.class,
                () -> client.exchangeCode(provider("http://idp.test/token", "http://idp.test/userinfo"), "code",
                        "https://app.example.test/callback"));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals("Identity provider Idp token" + METADATA_REFUSAL, failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://169.254.169.254/latest/meta-data/",
            "http://169.254.170.2/v2/credentials",
            "http://[fd00:ec2::254]/",
            "http://[::ffff:169.254.169.254]/",
            "http://[fe80::1]/"})
    void aLiteralMetadataEndpointIsRefused(String endpoint) {
        CognitoOidcClient client = client(SystemDefaultDnsResolver.INSTANCE);

        AwsException failure = assertThrows(AwsException.class,
                () -> client.fetchClaims(provider("http://idp.test/token", endpoint), "provider-access-token"));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals("Identity provider Idp claims" + METADATA_REFUSAL, failure.getMessage());
    }

    @Test
    void anAnswerMixingLoopbackAndMetadataIsRefused() {
        CognitoOidcClient client = client(resolver(host -> new InetAddress[] {
                InetAddress.getLoopbackAddress(), InetAddress.getByName("169.254.169.254")}));

        AwsException failure = assertThrows(AwsException.class,
                () -> client.exchangeCode(provider("http://idp.test:" + port + "/token", "http://idp.test/userinfo"),
                        "code", "https://app.example.test/callback"));

        assertEquals("InvalidParameterException", failure.getErrorCode());
    }

    @Test
    void privateAndLoopbackAnswersAreAllowed() throws UnknownHostException {
        InetAddress[] answer = {InetAddress.getByName("10.0.0.5"), InetAddress.getByName("192.168.1.7"),
                InetAddress.getByName("172.17.0.2"), InetAddress.getLoopbackAddress()};

        InetAddress[] resolved = CognitoOidcClient.checkedResolver(resolver(host -> answer)).resolve("idp.test");

        assertArrayEquals(answer, resolved);
    }

    @Test
    void aLocalIdentityProviderOnLoopbackStillAnswers() {
        CognitoOidcClient client = client(SystemDefaultDnsResolver.INSTANCE);

        JsonNode token = client.exchangeCode(provider("http://127.0.0.1:" + port + "/token",
                "http://127.0.0.1/userinfo"), "code", "https://app.example.test/callback");

        assertEquals("provider-access-token", JsonNodes.asText(token.path("access_token")));
    }

    @Test
    void aTokenEndpointRedirectIsNotFollowed() {
        CognitoOidcClient client = client(SystemDefaultDnsResolver.INSTANCE);

        AwsException failure = assertThrows(AwsException.class, () -> client.exchangeCode(
                provider("http://127.0.0.1:" + port + "/redirect-token", "http://127.0.0.1/userinfo"), "code",
                "https://app.example.test/callback"));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals(0, otherHits.get());
    }

    @Test
    void aClaimsEndpointRedirectToMetadataIsNotFollowed() {
        CognitoOidcClient client = client(SystemDefaultDnsResolver.INSTANCE);

        AwsException failure = assertThrows(AwsException.class, () -> client.fetchClaims(
                provider("http://127.0.0.1/token", "http://127.0.0.1:" + port + "/redirect-metadata"),
                "provider-access-token"));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals("Identity provider claims request failed", failure.getMessage());
    }

    // Catches: a client that resolves the name again when it connects, so a name answering with a loopback
    // address for the check and a metadata address afterwards reaches the metadata address.
    @Test
    void theConnectionGoesToTheAddressThatWasChecked() {
        AtomicInteger lookups = new AtomicInteger();
        CognitoOidcClient client = client(resolver(host -> lookups.getAndIncrement() == 0
                ? new InetAddress[] {InetAddress.getLoopbackAddress()}
                : new InetAddress[] {InetAddress.getByName("169.254.169.254")}));

        client.exchangeCode(provider("http://rebind.test:" + port + "/token", "http://rebind.test/userinfo"), "code",
                "https://app.example.test/callback");

        assertEquals("rebind.test:" + port, hostHeader.get());
        assertEquals(1, lookups.get());
    }

    @Test
    void anEndpointWithUserInfoIsRefused() {
        CognitoOidcClient client = client(SystemDefaultDnsResolver.INSTANCE);

        AwsException failure = assertThrows(AwsException.class, () -> client.exchangeCode(
                provider("http://user:secret@127.0.0.1:" + port + "/token", "http://127.0.0.1/userinfo"), "code",
                "https://app.example.test/callback"));

        assertEquals("InvalidParameterException", failure.getErrorCode());
        assertEquals("Identity provider Idp has an invalid token endpoint", failure.getMessage());
    }

    private CognitoOidcClient client(DnsResolver resolver) {
        CognitoOidcClient client = new CognitoOidcClient(resolver, MAPPER, "https://accounts.google.com");
        clients.add(client);
        return client;
    }

    @FunctionalInterface
    private interface Lookup {
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    private static DnsResolver resolver(Lookup lookup) {
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                return lookup.resolve(host);
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
    }

    private static IdentityProvider provider(String tokenUrl, String attributesUrl) {
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId("us-east-1_pool");
        provider.setProviderName("Idp");
        provider.setProviderType("OIDC");
        provider.setProviderDetails(Map.of("client_id", "idp-client", "token_url", tokenUrl,
                "attributes_url", attributesUrl, "authorize_url", "https://idp.example.test/authorize"));
        provider.setIdpIdentifiers(List.of());
        return provider;
    }

    private static void redirect(HttpExchange exchange, String location) throws IOException {
        exchange.getResponseHeaders().set("Location", location);
        exchange.sendResponseHeaders(302, -1);
        exchange.close();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
