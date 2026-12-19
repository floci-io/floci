package io.floci.aws.services.kms;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.auth.CredentialScope;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.tls.TlsCertificateGenerator;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;
import io.floci.aws.testing.ParallelLocks;
import org.apache.hc.client5.http.DnsResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class XksProxyClientTest {

    private static final String HOST = "xks.test";
    private static final String SLOW_HOST = "slow.xks.test";
    private static final String PATH = "/kms/xks/v1";
    private static final String REGION = "us-east-1";
    private static final XksProxyClient.Credential CREDENTIAL = XksTestFixtures.CREDENTIAL;
    private static final String HEALTHY = """
            {"xksProxyFleetSize":2,"xksProxyVendor":"Example","xksProxyModel":"Proxy 1","ekmVendor":"Example",
             "ekmFleetDetails":[{"id":"hsm-1","model":"HSM 1","healthStatus":"ACTIVE"}]}""";

    @TempDir
    Path tlsDir;

    private HttpsServer server;
    private SSLContext trusting;
    private String endpoint;
    private final AtomicReference<HttpHandler> answer = new AtomicReference<>();
    private final List<Received> received = new ArrayList<>();
    private final List<XksProxyClient> clients = new ArrayList<>();
    /** Held by a lookup of {@link #SLOW_HOST} until the test ends, as a resolver that never answers would hold it. */
    private final CountDownLatch slowLookup = new CountDownLatch(1);

    private record Received(String method, String path, Map<String, String> headers, byte[] body) {
    }

    @BeforeEach
    void startProxy() throws Exception {
        FlociCertificateAuthority ca = FlociCertificateAuthority.loadOrCreate(tlsDir);
        TlsCertificateGenerator.GeneratedCertificate issued = ca.issueServerCertificate(HOST, List.of(HOST),
                TlsKeyAlgorithm.RSA_2048, null);
        server = HttpsServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(ca.serverSslContext(
                Pem.parseCertificate(issued.certificatePem()), Pem.parsePrivateKey(issued.privateKeyPem()))));
        server.createContext("/", exchange -> {
            byte[] body = exchange.getRequestBody().readAllBytes();
            Map<String, String> headers = new TreeMap<>();
            exchange.getRequestHeaders().forEach((name, values) ->
                    headers.put(name.toLowerCase(), String.join(",", values)));
            synchronized (received) {
                received.add(new Received(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                        headers, body));
            }
            answer.get().handle(exchange);
        });
        server.start();
        endpoint = "https://" + HOST + ":" + server.getAddress().getPort();

        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("floci-ca", ca.certificate());
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(trust);
        trusting = SSLContext.getInstance("TLS");
        trusting.init(null, factory.getTrustManagers(), null);
    }

    @AfterEach
    void stopProxy() {
        slowLookup.countDown();
        clients.forEach(XksProxyClient::close);
        server.stop(0);
    }

    private XksProxyClient client(List<String> allowed, SSLContext sslContext, Duration deadline) {
        DnsResolver resolver = new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                if (HOST.equals(host)) {
                    return new InetAddress[]{InetAddress.getLoopbackAddress()};
                }
                if (SLOW_HOST.equals(host)) {
                    try {
                        slowLookup.await(30, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    return new InetAddress[]{InetAddress.getLoopbackAddress()};
                }
                throw new UnknownHostException(host);
            }

            @Override
            public String resolveCanonicalHostname(String host) {
                return host;
            }
        };
        XksProxyClient client = new XksProxyClient(resolver, allowed, sslContext, deadline);
        clients.add(client);
        return client;
    }

    private XksProxyClient client() {
        return client(List.of(HOST), trusting, Duration.ofSeconds(5));
    }

    private void answer(int status, String body) {
        answer.set(exchange -> respond(exchange, status, body.getBytes(StandardCharsets.UTF_8)));
    }

    private static void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }

    private String check(XksProxyClient client) {
        return client.checkHealth(endpoint, PATH, REGION, CREDENTIAL, "request-1", "ConnectCustomKeyStore");
    }

    @Test
    void aHealthyProxyAnswersNoErrorCode() {
        answer(200, HEALTHY);

        assertNull(check(client()));
    }

    @Test
    void theHealthRequestIsSignedForTheProxyService() throws Exception {
        answer(200, HEALTHY);

        check(client());

        Received request = received.getFirst();
        assertEquals("POST", request.method());
        assertEquals(PATH + "/health", request.path());
        JsonNode body = JacksonConfig.jsonMapper().readTree(request.body());
        assertEquals("request-1", body.path("requestMetadata").path("kmsRequestId").asString());
        assertEquals("ConnectCustomKeyStore", body.path("requestMetadata").path("kmsOperation").asString());

        String authorization = request.headers().get("authorization");
        String credential = between(authorization, "Credential=", ",");
        String signedHeaders = between(authorization, "SignedHeaders=", ",");
        String signature = authorization.substring(authorization.indexOf("Signature=") + "Signature=".length());
        String[] scope = credential.split("/");
        assertEquals(CREDENTIAL.accessKeyId(), scope[0]);
        assertEquals(REGION, scope[2]);
        assertEquals("kms-xks-proxy", scope[3]);
        StringBuilder canonicalHeaders = new StringBuilder();
        for (String name : signedHeaders.split(";")) {
            canonicalHeaders.append(name).append(':').append(request.headers().get(name).trim()).append('\n');
        }
        assertTrue(SigV4Canonicalization.signatureMatches("POST", request.path(), "", canonicalHeaders.toString(),
                signedHeaders, Digests.sha256Hex(request.body()), request.headers().get("x-amz-date"),
                new CredentialScope(scope[0], scope[1], scope[2], scope[3]), CREDENTIAL.secretAccessKey(),
                signature));
    }

    private static String between(String text, String start, String end) {
        int from = text.indexOf(start) + start.length();
        return text.substring(from, text.indexOf(end, from));
    }

    @Test
    void anUnauthenticatedRequestIsInvalidCredentials() {
        answer(401, "{\"errorName\":\"AuthenticationFailedException\"}");

        assertEquals("INVALID_CREDENTIALS", check(client()));
    }

    @Test
    void aForbiddenRequestIsAccessDenied() {
        answer(403, "{\"errorName\":\"AccessDeniedException\"}");

        assertEquals("XKS_PROXY_ACCESS_DENIED", check(client()));
    }

    @Test
    void anInvalidUriPathIsAnInvalidConfiguration() {
        answer(404, "{\"errorName\":\"InvalidUriPathException\",\"errorMessage\":\"no such path\"}");

        assertEquals("XKS_PROXY_INVALID_CONFIGURATION", check(client()));
    }

    @Test
    void aThrottledProxyIsNotReachable() {
        answer(429, "{\"errorName\":\"ThrottlingException\"}");

        assertEquals("XKS_PROXY_NOT_REACHABLE", check(client()));
    }

    @Test
    void aProxyWhoseEveryKeyManagerIsUnavailableIsNotReachable() {
        answer(200, """
                {"xksProxyFleetSize":1,"xksProxyVendor":"Example","xksProxyModel":"Proxy 1","ekmVendor":"Example",
                 "ekmFleetDetails":[{"id":"hsm-1","model":"HSM 1","healthStatus":"UNAVAILABLE"},
                 {"id":"hsm-2","model":"HSM 1","healthStatus":"UNAVAILABLE"}]}""");
        assertEquals("XKS_PROXY_NOT_REACHABLE", check(client()));

        answer(200, """
                {"xksProxyFleetSize":1,"xksProxyVendor":"Example","xksProxyModel":"Proxy 1","ekmVendor":"Example",
                 "ekmFleetDetails":[{"id":"hsm-1","model":"HSM 1","healthStatus":"UNAVAILABLE"},
                 {"id":"hsm-2","model":"HSM 1","healthStatus":"DEGRADED"}]}""");
        assertNull(check(client()));
    }

    @Test
    void anUnknownErrorIsAnInvalidResponse() {
        answer(500, "{\"errorName\":\"InternalException\"}");

        assertEquals("XKS_PROXY_INVALID_RESPONSE", check(client()));
    }

    @Test
    void aHealthStatusMissingAMemberIsAnInvalidResponse() {
        answer(200, "{\"xksProxyFleetSize\":1,\"xksProxyVendor\":\"Example\"}");
        assertEquals("XKS_PROXY_INVALID_RESPONSE", check(client()));

        answer(200, HEALTHY.replace("ACTIVE", "SLEEPING"));
        assertEquals("XKS_PROXY_INVALID_RESPONSE", check(client()));

        answer(200, "not json");
        assertEquals("XKS_PROXY_INVALID_RESPONSE", check(client()));
    }

    @Test
    void anOversizedAnswerIsAnInvalidResponse() {
        answer.set(exchange -> respond(exchange, 200, new byte[XksProxyClient.MAX_RESPONSE_BYTES + 1]));

        assertEquals("XKS_PROXY_INVALID_RESPONSE", check(client()));
    }

    @Test
    void anAuthenticationRefusalIsReadFromItsStatusWhateverItsBody() {
        byte[] oversized = new byte[XksProxyClient.MAX_RESPONSE_BYTES + 1];
        answer.set(exchange -> respond(exchange, 401, oversized));
        assertEquals("INVALID_CREDENTIALS", check(client()));

        answer.set(exchange -> respond(exchange, 403, oversized));
        assertEquals("XKS_PROXY_ACCESS_DENIED", check(client()));
    }

    @Test
    void aHostThatDoesNotResolveInTimeTimesOutWithoutHoldingTheCaller() {
        XksProxyClient client = client(List.of(SLOW_HOST), trusting, Duration.ofMillis(200));
        long started = System.nanoTime();

        String code = client.checkHealth("https://" + SLOW_HOST + ":" + server.getAddress().getPort(), PATH,
                REGION, CREDENTIAL, "request-1", "ConnectCustomKeyStore");

        assertEquals("XKS_PROXY_TIMED_OUT", code);
        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0);
        assertTrue(received.isEmpty());
    }

    @Test
    void aProxyThatDoesNotAnswerInTimeTimesOut() {
        CountDownLatch release = new CountDownLatch(1);
        answer.set(exchange -> {
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            exchange.close();
        });

        try {
            assertEquals("XKS_PROXY_TIMED_OUT", check(client(List.of(HOST), trusting, Duration.ofMillis(300))));
        } finally {
            release.countDown();
        }
    }

    @Test
    void anUntrustedCertificateIsAnInvalidTlsConfiguration() {
        answer(200, HEALTHY);

        assertEquals("XKS_PROXY_INVALID_TLS_CONFIGURATION",
                check(client(List.of(HOST), null, Duration.ofSeconds(5))));
    }

    @Test
    void aPrivateAddressIsNotCalledUnlessItsHostIsAllowed() {
        answer(200, HEALTHY);

        assertEquals("XKS_PROXY_NOT_REACHABLE", check(client(List.of(), trusting, Duration.ofSeconds(5))));
        assertTrue(received.isEmpty());
        assertNull(check(client(List.of("XKS.test."), trusting, Duration.ofSeconds(5))));
    }

    @Test
    void anAddressLiteralOrUnknownHostIsNotReachable() {
        assertEquals("XKS_PROXY_NOT_REACHABLE", client().checkHealth("https://127.0.0.1", PATH, REGION, CREDENTIAL,
                "request-1", "ConnectCustomKeyStore"));
        assertEquals("XKS_PROXY_NOT_REACHABLE", client().checkHealth("https://nowhere.test", PATH, REGION,
                CREDENTIAL, "request-1", "ConnectCustomKeyStore"));
        assertTrue(received.isEmpty());
    }
}
