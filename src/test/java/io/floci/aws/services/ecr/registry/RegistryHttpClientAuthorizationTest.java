package io.floci.aws.services.ecr.registry;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every request a registry client makes carries the registry's credential when it has one, and none otherwise; it
 * never sends one to a host other than its registry's; and a registry is ready only once it takes the credential and
 * refuses a request without it.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RegistryHttpClientAuthorizationTest {

    private static final String CREDENTIAL = "Basic ZmxvY2k6YmFja2luZw==";
    private static final String DIGEST =
            "sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final List<String> MANIFEST_TYPES = List.of("application/vnd.oci.image.manifest.v1+json");

    private HttpServer registry;
    private final List<String> received = new CopyOnWriteArrayList<>();
    /** Where the stand-in registry sends the next catalog page and upload session; relative unless a test says. */
    private volatile String elsewhere;
    /** Where the stand-in registry redirects a tag listing, with a 307; it answers it itself unless a test says. */
    private volatile String redirect;

    @BeforeEach
    void startRegistry() throws IOException {
        registry = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        registry.createContext("/", this::answer);
        registry.start();
    }

    @AfterEach
    void stopRegistry() {
        registry.stop(0);
    }

    /** Every call that reaches the registry carries the credential: each page, manifest call and upload step. */
    @Test
    void everyRequestCarriesTheRegistrysCredential() throws Exception {
        RegistryHttpClient client = new RegistryHttpClient(baseUrl(), CREDENTIAL);

        assertTrue(client.ping());
        assertEquals(List.of("repo-a", "repo-b"), client.catalogStrict());
        client.listTagsStrict("repo");
        assertEquals(DIGEST, client.headManifestDigestStrict("repo", "latest", MANIFEST_TYPES));
        assertEquals(DIGEST, client.getManifest("repo", "latest", MANIFEST_TYPES).digest());
        assertEquals(DIGEST, client.putManifest("repo", "latest", MANIFEST_TYPES.getFirst(), "{}"));
        assertTrue(client.deleteManifestStrict("repo", DIGEST));
        assertTrue(client.deleteManifest("repo", DIGEST));
        assertEquals(2L, client.headBlob("repo", DIGEST));
        String location = client.startUpload("repo");
        location = client.patchUpload(location, new byte[] {1, 2}, 0);
        client.finishUpload(location, DIGEST);
        client.cancelUpload(location);

        assertEquals(List.of("GET /v2/", "GET /v2/_catalog", "GET /v2/_catalog", "GET /v2/repo/tags/list",
                "HEAD /v2/repo/manifests/latest", "GET /v2/repo/manifests/latest", "PUT /v2/repo/manifests/latest",
                "DELETE /v2/repo/manifests/" + DIGEST, "DELETE /v2/repo/manifests/" + DIGEST,
                "HEAD /v2/repo/blobs/" + DIGEST, "POST /v2/repo/blobs/uploads/", "PATCH /v2/repo/blobs/uploads/s1",
                "PUT /v2/repo/blobs/uploads/s2", "DELETE /v2/repo/blobs/uploads/s2"),
                received.stream().map(request -> request.replace(" " + CREDENTIAL, "")).toList());
        assertTrue(received.stream().allMatch(request -> request.endsWith(" " + CREDENTIAL)), received.toString());
    }

    @Test
    void aClientWithoutACredentialSendsNone() throws Exception {
        RegistryHttpClient client = RegistryHttpClient.withoutCredential(baseUrl());

        assertTrue(client.ping());
        client.catalogStrict();

        assertEquals(List.of("GET /v2/ -", "GET /v2/_catalog -", "GET /v2/_catalog -"), received);
        assertTrue(client.authorization().isEmpty());
    }

    /** A client for the backing registry always carries its credential: one without it is the named factory's. */
    @Test
    void aClientOfTheBackingRegistryNeedsItsCredential() {
        assertThrows(NullPointerException.class, () -> new RegistryHttpClient(baseUrl(), null));
        assertThrows(IllegalStateException.class, () -> RegistryHttpClient.withoutCredential(baseUrl()).ready(),
                "a client without the credential cannot tell the registry is ready");
    }

    /**
     * An upload session or catalog page the registry names on another host is refused, not asked with the
     * credential, and a redirect there is not followed: the other host hears nothing.
     */
    @Test
    @EnabledOnOs(OS.LINUX)
    void theCredentialNeverGoesToAnotherHostARegistryReplyNames() throws Exception {
        HttpServer other = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.2"), 0), 0);
        List<String> heard = new CopyOnWriteArrayList<>();
        other.createContext("/", exchange -> {
            heard.add(exchange.getRequestMethod() + " " + exchange.getRequestURI().getPath());
            exchange.sendResponseHeaders(202, -1);
            exchange.close();
        });
        other.start();
        try {
            elsewhere = "http://127.0.0.2:" + other.getAddress().getPort();
            RegistryHttpClient client = new RegistryHttpClient(baseUrl(), CREDENTIAL);

            String location = client.startUpload("repo");
            assertTrue(location.startsWith(elsewhere), location);
            assertThrows(IOException.class, () -> client.patchUpload(location, new byte[] {1}, 0));
            assertThrows(IOException.class, () -> client.finishUpload(location, DIGEST));
            client.cancelUpload(location);
            assertThrows(IOException.class, client::catalogStrict);
            // A redirect to the other host is not followed either.
            redirect = elsewhere + "/v2/repo/tags/list";
            assertThrows(IOException.class, () -> client.listTagsStrict("repo"));

            assertEquals(List.of(), heard);
        } finally {
            other.stop(0);
        }
    }

    /** A registry that takes the credential and refuses a request without it is ready. */
    @Test
    void aRegistryThatRefusesARequestWithoutTheCredentialIsReady() {
        assertTrue(new RegistryHttpClient(baseUrl(), CREDENTIAL).ready());
    }

    /**
     * One that answers a request without the credential, as an image that ignores the authentication settings would,
     * is never ready: the wait for it ends at once, rather than serving its storage to anyone on its network.
     */
    @Test
    void aRegistryThatAnswersWithoutTheCredentialIsNeverReady() {
        registry.removeContext("/");
        registry.createContext("/", exchange -> respond(exchange, 200, "{}"));

        RegistryHttpClient client = new RegistryHttpClient(baseUrl(), CREDENTIAL);

        assertTrue(client.ping(), "it does take the credential");
        assertThrows(IllegalStateException.class, client::ready);
    }

    /** A registry that refuses the credential, as one holding an earlier run's would, is never taken as ready. */
    @Test
    void aRegistryThatRefusesTheCredentialIsNotReady() {
        registry.removeContext("/");
        registry.createContext("/", exchange -> {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"registry\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });

        RegistryHttpClient stale = new RegistryHttpClient(baseUrl(), "Basic ZmxvY2k6c3RhbGU=");
        assertFalse(stale.ping());
        assertFalse(stale.ready());
        assertTrue(RegistryHttpClient.withoutCredential(baseUrl()).ping(),
                "a registry that answers is ready to a client without one");
    }

    /**
     * A stand-in for {@code registry:2} with its authentication on, as far as readiness asks: {@code GET /v2/} without
     * a credential is refused. The other calls answer either way, so they also show what a client without one sends.
     */
    private void answer(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        received.add(method + " " + path + " " + (authorization == null ? "-" : authorization));
        if (path.equals("/v2/") && authorization == null) {
            exchange.getResponseHeaders().add("WWW-Authenticate", "Basic realm=\"registry\"");
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
            return;
        }
        String base = elsewhere != null ? elsewhere : "";
        switch (method + " " + path) {
            case "GET /v2/_catalog" -> {
                if (exchange.getRequestURI().getQuery() == null) {
                    exchange.getResponseHeaders().add("Link", "<" + base + "/v2/_catalog?last=repo-a&n=1>; rel=\"next\"");
                    respond(exchange, 200, "{\"repositories\":[\"repo-a\"]}");
                } else {
                    respond(exchange, 200, "{\"repositories\":[\"repo-b\"]}");
                }
            }
            case "GET /v2/repo/tags/list" -> {
                if (redirect != null) {
                    exchange.getResponseHeaders().add("Location", redirect);
                    respond(exchange, 307, null);
                } else {
                    respond(exchange, 200, "{\"name\":\"repo\",\"tags\":[\"latest\"]}");
                }
            }
            case "HEAD /v2/repo/manifests/latest", "GET /v2/repo/manifests/latest", "PUT /v2/repo/manifests/latest" -> {
                exchange.getResponseHeaders().add("Docker-Content-Digest", DIGEST);
                exchange.getResponseHeaders().add("Content-Type", MANIFEST_TYPES.getFirst());
                respond(exchange, method.equals("PUT") ? 201 : 200, method.equals("HEAD") ? null : "{}");
            }
            case "HEAD /v2/repo/blobs/" + DIGEST -> {
                exchange.getResponseHeaders().add("Content-Length", "2");
                exchange.sendResponseHeaders(200, -1);
                exchange.close();
            }
            case "POST /v2/repo/blobs/uploads/" -> {
                exchange.getResponseHeaders().add("Location", base + "/v2/repo/blobs/uploads/s1");
                respond(exchange, 202, null);
            }
            case "PATCH /v2/repo/blobs/uploads/s1" -> {
                exchange.getResponseHeaders().add("Location", base + "/v2/repo/blobs/uploads/s2");
                respond(exchange, 202, null);
            }
            case "PUT /v2/repo/blobs/uploads/s2" -> respond(exchange, 201, null);
            default -> respond(exchange, method.equals("DELETE") ? 202 : 200, "{}");
        }
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        if (body == null) {
            exchange.sendResponseHeaders(status, -1);
        } else {
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
        exchange.close();
    }

    private String baseUrl() {
        return "http://127.0.0.1:" + registry.getAddress().getPort();
    }
}
