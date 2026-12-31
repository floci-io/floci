package io.floci.aws.services.ecr.registry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.testing.ClientAnswers;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/** Unit tests for routing AWS-shaped ECR repository URIs through Floci's data plane. */
@ResourceLock(ParallelLocks.PORTS)
class EcrRegistryDataPlaneTest {

    private Vertx vertx;
    // A field, not inline: since Vert.x 5 a Cleaner can close a client nothing references mid-request.
    private HttpClient httpClient;
    private EcrService ecrService;
    private Semaphore repositoryWriteLock;
    private CountDownLatch repositoryWriteLockRefused;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        httpClient = vertx.createHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void hostnameStyleManifestWriteUsesInternalRegistryNamespace() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "000000000000.dkr.ecr.us-east-1.localhost:4566",
                "/v2/platform/api/manifests/v1", null, "hostname", false).orElseThrow();

        assertEquals("000000000000", request.accountId());
        assertEquals("us-east-1", request.region());
        assertEquals("platform/api", request.repositoryName());
        assertEquals("000000000000/us-east-1/platform/api", request.storageRepositoryName());
        assertEquals("v1", request.tag());
        assertEquals("/v2/000000000000/us-east-1/platform/api/manifests/v1", request.backendUri());
    }

    @Test
    void hostnameStyleHostKeepsItsNamespaceWhenPathStyleIsConfigured() {
        // Docker Desktop pulls the ECS, Lambda and EMR Serverless images Floci rewrites from this host in either URI style.
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "000000000000.dkr.ecr.us-east-1.localhost:54321",
                "/v2/platform/api/manifests/v1", null, "path", false).orElseThrow();

        assertEquals("000000000000/us-east-1/platform/api", request.storageRepositoryName());
        assertEquals("/v2/000000000000/us-east-1/platform/api/manifests/v1", request.backendUri());
    }

    @Test
    void hostnameStyleWithTlsDomainMatchesAndCapturesAccountAndRegion() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "123456789012.dkr.ecr.eu-west-1.localhost.floci.io:4566",
                "/v2/team/app/manifests/v2", null, "hostname", false).orElseThrow();

        assertEquals("123456789012", request.accountId());
        assertEquals("eu-west-1", request.region());
        assertEquals("team/app", request.repositoryName());
        assertEquals("123456789012/eu-west-1/team/app", request.storageRepositoryName());
        assertEquals("v2", request.tag());
        assertEquals("/v2/123456789012/eu-west-1/team/app/manifests/v2", request.backendUri());

        EcrRegistryDataPlane.RegistryRequest requestNoPort = EcrRegistryDataPlane.requestFor(
                "123456789012.dkr.ecr.eu-west-1.localhost.floci.io",
                "/v2/team/app/tags/list", null, "hostname", false).orElseThrow();

        assertEquals("123456789012", requestNoPort.accountId());
        assertEquals("eu-west-1", requestNoPort.region());
        assertEquals("/v2/123456789012/eu-west-1/team/app/tags/list", requestNoPort.backendUri());
    }

    @Test
    void aMirrorRequestForAnAccountsAwsRegistryHostIsServedFromThatAccountsRepository() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor("172.17.0.1:4566",
                "/v2/team/app/manifests/v1", "ns=111122223333.dkr.ecr.eu-west-1.amazonaws.com", "hostname", false).orElseThrow();

        assertEquals("111122223333", request.accountId());
        assertEquals("eu-west-1", request.region());
        assertEquals("team/app", request.repositoryName());
        assertEquals("111122223333/eu-west-1/team/app", request.storageRepositoryName());
        assertEquals("v1", request.tag());
        assertEquals("/v2/111122223333/eu-west-1/team/app/manifests/v1", request.backendUri());

        EcrRegistryDataPlane.RegistryRequest china = EcrRegistryDataPlane.requestFor("172.17.0.1:4566",
                "/v2/app/blobs/sha256:abc", "ns=111122223333.dkr.ecr.cn-north-1.amazonaws.com.cn", "hostname", false).orElseThrow();
        assertEquals("cn-north-1", china.region());
        assertEquals("/v2/111122223333/cn-north-1/app/blobs/sha256:abc", china.backendUri());
    }

    @Test
    void anAwsRegistryHostIsServedOnlyAsAMirrorRequestsNamespaceInItsRegionsPartition() {
        // A region under another partition's suffix names no registry.
        assertFalse(EcrRegistryDataPlane.requestFor("172.17.0.1:4566", "/v2/app/manifests/v1",
                "ns=111122223333.dkr.ecr.cn-north-1.amazonaws.com", "hostname", false).isPresent());
        assertFalse(EcrRegistryDataPlane.requestFor("172.17.0.1:4566", "/v2/app/manifests/v1",
                "ns=111122223333.dkr.ecr.us-east-1.amazonaws.com.cn", "hostname", false).isPresent());
        // Another registry's namespace, such as a public registry's, is not Floci's.
        assertFalse(EcrRegistryDataPlane.requestFor("172.17.0.1:4566", "/v2/library/nginx/manifests/1",
                "ns=docker.io", "hostname", false).isPresent());
        // A request sent to the AWS host itself is not a mirror request, and AWS names are not spoofed here.
        assertFalse(EcrRegistryDataPlane.requestFor("111122223333.dkr.ecr.us-east-1.amazonaws.com",
                "/v2/app/manifests/v1", null, "hostname", false).isPresent());
    }

    @Test
    void anAwsRegistryHostIsServedAsTheHostWhileAwsEndpointsAreSpoofed() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "111122223333.dkr.ecr.eu-west-1.amazonaws.com", "/v2/team/app/manifests/v1", null, "hostname", true)
                .orElseThrow();

        assertEquals("111122223333", request.accountId());
        assertEquals("eu-west-1", request.region());
        assertEquals("team/app", request.repositoryName());
        assertEquals("v1", request.tag());
        assertEquals("/v2/111122223333/eu-west-1/team/app/manifests/v1", request.backendUri());

        assertTrue(EcrRegistryDataPlane.requestFor("111122223333.dkr.ecr.eu-west-1.amazonaws.com",
                "/v2/", null, "hostname", true).isPresent(), "a client's version check");
        assertTrue(EcrRegistryDataPlane.requestFor("111122223333.dkr.ecr.cn-north-1.amazonaws.com.cn",
                "/v2/app/manifests/v1", null, "hostname", true).isPresent());
        // A region under another partition's suffix names no registry, and another AWS host is not a registry.
        assertFalse(EcrRegistryDataPlane.requestFor("111122223333.dkr.ecr.cn-north-1.amazonaws.com",
                "/v2/app/manifests/v1", null, "hostname", true).isPresent());
        assertFalse(EcrRegistryDataPlane.requestFor("s3.eu-west-1.amazonaws.com",
                "/v2/app/manifests/v1", null, "hostname", true).isPresent());
    }

    @Test
    void malformedAccountOrNonEcrHostIsRejected() {
        // Less than 12 digits
        assertFalse(EcrRegistryDataPlane.requestFor(
                "12345.dkr.ecr.us-east-1.localhost.floci.io:4566",
                "/v2/repo/manifests/latest", null, "hostname", false).isPresent());
        // Non-numeric account
        assertFalse(EcrRegistryDataPlane.requestFor(
                "abcdefghijkl.dkr.ecr.us-east-1.localhost.floci.io:4566",
                "/v2/repo/manifests/latest", null, "hostname", false).isPresent());
        // Non-ECR subdomain
        assertFalse(EcrRegistryDataPlane.requestFor(
                "s3.localhost.floci.io:4566",
                "/v2/repo/manifests/latest", null, "hostname", false).isPresent());
        // Default host
        assertFalse(EcrRegistryDataPlane.requestFor(
                "localhost.floci.io:4566",
                "/v2/repo/manifests/latest", null, "hostname", false).isPresent());
    }

    @Test
    void digestManifestWriteDoesNotAcquireAnImmutableTagLock() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "000000000000.dkr.ecr.us-east-1.localhost:4566",
                "/v2/platform/api/manifests/sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                null, "hostname", false).orElseThrow();

        assertNull(request.tag());
    }

    @Test
    void pathStyleRequestRetainsItsExistingInternalNamespace() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor("localhost:4566",
                "/v2/000000000000/us-east-1/platform/api/blobs/uploads/", "mount=sha256:abc", "path", false).orElseThrow();

        assertEquals("platform/api", request.repositoryName());
        assertEquals("/v2/000000000000/us-east-1/platform/api/blobs/uploads/?mount=sha256:abc",
                request.backendUri());
    }

    @Test
    void mirrorNamespaceRoutesAnInNetworkK3sPullThroughTheSameDataPlane() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor("floci:4566", "/v2/platform/api/manifests/v1",
                "ns=000000000000.dkr.ecr.us-east-1.localhost%3A4566", "hostname", false).orElseThrow();

        assertEquals("000000000000", request.accountId());
        assertEquals("us-east-1", request.region());
        assertEquals("platform/api", request.repositoryName());
        assertEquals("/v2/000000000000/us-east-1/platform/api/manifests/v1", request.backendUri());
    }

    /**
     * The address Floci hands the Docker daemon for the ECS and Lambda images it pulls is path
     * style on localhost in either URI style: a daemon with the containerd image store reaches
     * only localhost and 127.0.0.1 over plain HTTP, and takes {@code *.localhost} for HTTPS.
     */
    @Test
    void pathStyleOnALoopbackHostIsClaimedInHostnameStyle() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor("localhost:4566",
                "/v2/000000000000/us-east-1/platform/api/manifests/v1", null, "hostname", false).orElseThrow();

        assertEquals("000000000000", request.accountId());
        assertEquals("us-east-1", request.region());
        assertEquals("platform/api", request.repositoryName());
        assertEquals("v1", request.tag());
        assertEquals("/v2/000000000000/us-east-1/platform/api/manifests/v1", request.backendUri());
        assertTrue(EcrRegistryDataPlane.requestFor("127.0.0.1:443",
                "/v2/000000000000/us-east-1/platform/api/blobs/sha256:abc", null, "hostname", false).isPresent());
        assertTrue(EcrRegistryDataPlane.requestFor("[::1]:4566", "/v2/", null, "hostname", false).isPresent());
        assertTrue(EcrRegistryDataPlane.requestFor("localhost:4566", "/v2/", null, "hostname", false).isPresent());
    }

    @Test
    void pathStyleOnAnotherHostIsNotClaimedInHostnameStyle() {
        assertFalse(EcrRegistryDataPlane.requestFor("floci:4566",
                "/v2/000000000000/us-east-1/platform/api/manifests/v1", null, "hostname", false).isPresent());
        assertFalse(EcrRegistryDataPlane.requestFor("localhost.floci.io:4566",
                "/v2/000000000000/us-east-1/platform/api/manifests/v1", null, "hostname", false).isPresent());
        assertFalse(EcrRegistryDataPlane.requestFor("localhost:4566", "/v2/apis", null, "hostname", false).isPresent());
    }

    @Test
    void unrelatedV2RouteDoesNotClaimTheRequest() {
        assertFalse(EcrRegistryDataPlane.requestFor("localhost:4566", "/v2/apis", null, "hostname", false).isPresent());
        assertTrue(EcrRegistryDataPlane.requestFor("000000000000.dkr.ecr.us-east-1.localhost:4566", "/v2/", null,
                "hostname", false).isPresent());
    }

    @Test
    void tlsMirrorNamespacePreservesTheAccountAndRegion() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "floci:4566", "/v2/team/app/manifests/v1",
                "ns=123456789012.dkr.ecr.eu-west-1.localhost.floci.io%3A4566", "hostname", false).orElseThrow();

        assertEquals("123456789012", request.accountId());
        assertEquals("eu-west-1", request.region());
        assertEquals("/v2/123456789012/eu-west-1/team/app/manifests/v1", request.backendUri());
    }

    @Test
    void tlsPathStyleMirrorPreservesTheRepositoryNamespace() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "floci:4566", "/v2/123456789012/eu-west-1/team/app/manifests/v1",
                "ns=localhost.floci.io%3A4566", "path", false).orElseThrow();

        assertEquals("123456789012", request.accountId());
        assertEquals("eu-west-1", request.region());
        assertEquals("team/app", request.repositoryName());
        assertEquals("/v2/123456789012/eu-west-1/team/app/manifests/v1", request.backendUri());
    }

    @Test
    void registryPingDoesNotAcquireARepositoryNamespace() {
        EcrRegistryDataPlane.RegistryRequest hostnameRequest = EcrRegistryDataPlane.requestFor(
                "000000000000.dkr.ecr.us-east-1.localhost:4566", "/v2/", null, "hostname", false).orElseThrow();
        EcrRegistryDataPlane.RegistryRequest pathRequest = EcrRegistryDataPlane.requestFor("localhost:4566", "/v2/", null, "path", false).orElseThrow();

        assertEquals("/v2/", hostnameRequest.backendUri());
        assertEquals("/v2/", pathRequest.backendUri());
    }

    @Test
    void uploadContinuationRetainsTheClientRepositoryNamespace() {
        EcrRegistryDataPlane.RegistryRequest request = EcrRegistryDataPlane.requestFor(
                "000000000000.dkr.ecr.us-east-1.localhost:4566",
                "/v2/platform/api/blobs/uploads/", null, "hostname", false).orElseThrow();

        assertEquals("/v2/platform/api/blobs/uploads/upload-id",
                EcrRegistryDataPlane.externalLocation(
                        "/v2/000000000000/us-east-1/platform/api/blobs/uploads/upload-id", request));
    }

    @Test
    void recordsOnlyAcceptedManifestWritesBeforeResponding() throws Exception {
        String digest = "sha256:" + "a".repeat(64);
        AtomicBoolean accept = new AtomicBoolean();
        HttpServer registry = vertx.createHttpServer()
                .requestHandler(request -> request.bodyHandler(body -> {
                    int successStatus = request.method() == HttpMethod.DELETE ? 202 : 201;
                    request.response().putHeader("Docker-Content-Digest", digest)
                            .setStatusCode(accept.get() ? successStatus : 400).end();
                }))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        try {
            dataPlane = dataPlane(registry, false);
            assertEquals(400, putManifest(dataPlane.actualPort()).statusCode());
            Mockito.verify(ecrService, Mockito.never()).recordImagePush(anyString(), anyString(),
                    anyString(), anyString(), any());
            String manifestPath = "/v2/platform/api/manifests/" + digest;
            assertEquals(400, request(dataPlane.actualPort(), HttpMethod.DELETE, manifestPath).status());
            Mockito.verify(ecrService, Mockito.never()).removeImagePush(anyString(), anyString(), anyString(), anyString());

            Mockito.doAnswer(call -> {
                assertEquals(0, repositoryWriteLock.availablePermits());
                return null;
            }).when(ecrService).recordImagePush(eq("000000000000"), eq("us-east-1"),
                    eq("platform/api"), eq(digest), any());
            accept.set(true);
            assertEquals(201, putManifest(dataPlane.actualPort()).statusCode());
            Mockito.verify(ecrService).recordImagePush(eq("000000000000"), eq("us-east-1"),
                    eq("platform/api"), eq(digest), any());

            Mockito.doAnswer(call -> {
                assertEquals(0, repositoryWriteLock.availablePermits());
                return null;
            }).when(ecrService).removeImagePush("000000000000", "us-east-1", "platform/api", digest);
            assertEquals(202, request(dataPlane.actualPort(), HttpMethod.DELETE, manifestPath).status());
            Mockito.verify(ecrService).removeImagePush("000000000000", "us-east-1", "platform/api", digest);

            Mockito.doThrow(new IllegalStateException("metadata store unavailable"))
                    .when(ecrService).recordImagePush(eq("000000000000"), eq("us-east-1"),
                            eq("platform/api"), eq(digest), any());
            assertEquals(201, putManifest(dataPlane.actualPort()).statusCode());
        } finally {
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void immutableTagRejectsReplacementBeforeItReachesTheRegistry() throws Exception {
        String digest = "sha256:" + "b".repeat(64);
        AtomicBoolean tagExists = new AtomicBoolean();
        AtomicInteger manifestWrites = new AtomicInteger();
        AtomicReference<String> headPath = new AtomicReference<>();
        AtomicReference<String> manifestBody = new AtomicReference<>();
        AtomicReference<String> manifestPath = new AtomicReference<>();
        HttpServer registry = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.HEAD) {
                        headPath.set(request.path());
                        request.response().setStatusCode(tagExists.get() ? 200 : 404)
                                .putHeader("Docker-Content-Digest", "sha256:existing")
                                .end();
                    } else if (request.method() == HttpMethod.PUT) {
                        request.bodyHandler(body -> {
                            manifestPath.set(request.path());
                            manifestBody.set(body.toString());
                            manifestWrites.incrementAndGet();
                            tagExists.set(true);
                            request.response().setStatusCode(201).putHeader("Docker-Content-Digest", digest).end();
                        });
                    } else {
                        request.response().setStatusCode(405).end();
                    }
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        try {
            dataPlane = dataPlane(registry, true);
            Mockito.doThrow(new IllegalStateException("transient metadata store failure")).doReturn(null)
                    .when(ecrService).recordImagePush(eq("000000000000"), eq("us-east-1"),
                            eq("platform/api"), eq(digest), any());

            assertEquals(201, putManifest(dataPlane.actualPort()).statusCode());

            ManifestResponse rejected = putManifest(dataPlane.actualPort());
            assertEquals(400, rejected.statusCode());
            JsonObject json = new JsonObject(rejected.body());
            JsonArray errors = json.getJsonArray("errors");
            assertNotNull(errors);
            assertEquals(1, errors.size());
            JsonObject error = errors.getJsonObject(0);
            assertEquals("TAG_INVALID", error.getString("code"));
            assertEquals("The image tag v1 already exists in the platform/api repository and cannot be overwritten because the tag is immutable.",
                    error.getString("message"));

            assertEquals(1, manifestWrites.get());
            Mockito.verify(ecrService, Mockito.times(2)).recordImagePush(eq("000000000000"), eq("us-east-1"),
                    eq("platform/api"), eq(digest), any());
            assertEquals("/v2/legacy/platform-api/manifests/v1", headPath.get());
            assertEquals("/v2/legacy/platform-api/manifests/v1", manifestPath.get());
            assertEquals("{}", manifestBody.get());
        } finally {
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void immutableTagRejectsReplacementOverTlsDataPlane() throws Exception {
        AtomicBoolean tagExists = new AtomicBoolean();
        HttpServer registry = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.HEAD) {
                        request.response().setStatusCode(tagExists.get() ? 200 : 404)
                                .putHeader("Docker-Content-Digest", "sha256:existing")
                                .end();
                    } else if (request.method() == HttpMethod.PUT) {
                        tagExists.set(true);
                        request.response().setStatusCode(201).end();
                    } else {
                        request.response().setStatusCode(200).end();
                    }
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        try {
            dataPlane = dataPlane(registry, true);

            String tlsHost = "000000000000.dkr.ecr.us-east-1.localhost.floci.io:4566";
            assertEquals(201, putManifest(dataPlane.actualPort(), tlsHost).statusCode());

            ManifestResponse rejected = putManifest(dataPlane.actualPort(), tlsHost);
            assertEquals(400, rejected.statusCode());
            JsonObject json = new JsonObject(rejected.body());
            JsonArray errors = json.getJsonArray("errors");
            assertNotNull(errors);
            assertEquals(1, errors.size());
            JsonObject error = errors.getJsonObject(0);
            assertEquals("TAG_INVALID", error.getString("code"));
        } finally {
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void repeatedAcceptHeadersAllReachTheRegistry() throws Exception {
        AtomicReference<List<String>> received = new AtomicReference<>();
        HttpServer registry = vertx.createHttpServer()
                .requestHandler(request -> {
                    received.set(request.headers().getAll("Accept"));
                    request.response().setStatusCode(200).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        try {
            dataPlane = dataPlane(registry, false);

            List<String> sent = List.of(
                    "application/vnd.docker.distribution.manifest.v2+json",
                    "application/vnd.docker.distribution.manifest.list.v2+json",
                    "application/vnd.oci.image.manifest.v1+json",
                    "application/vnd.oci.image.index.v1+json");
            int status = httpClient.request(new RequestOptions()
                            .setHost("127.0.0.1")
                            .setPort(dataPlane.actualPort())
                            .setMethod(HttpMethod.GET)
                            .setURI("/v2/platform/api/manifests/v1"))
                    .compose(request -> {
                        request.putHeader("Host", "000000000000.dkr.ecr.us-east-1.localhost:4566");
                        sent.forEach(mediaType -> request.headers().add("Accept", mediaType));
                        return request.send();
                    })
                    .map(response -> response.statusCode())
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

            assertEquals(200, status);
            assertEquals(sent, received.get());
        } finally {
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /**
     * A manifest push takes its repository's write lock before anything of it reaches the
     * registry, the same lock a BatchDeleteImage holds while it drops a shared manifest and
     * writes it back under its surviving tags: a push that arrives during such a delete waits
     * for it instead of landing between the drop and the write-back, where the restore would
     * overwrite it. Reads take no lock and answer while the push waits.
     */
    @Test
    void aManifestPushWaitsForTheRepositoryWriteLockAndCompletesAfterIt() throws Exception {
        AtomicInteger manifestWrites = new AtomicInteger();
        HttpServer registry = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        request.bodyHandler(body -> {
                            manifestWrites.incrementAndGet();
                            request.response().setStatusCode(201).end();
                        });
                    } else if (request.method() == HttpMethod.HEAD) {
                        request.response().setStatusCode(404).end();
                    } else {
                        request.response().setStatusCode(200).end();
                    }
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        HttpClient client = null;
        try {
            dataPlane = dataPlane(registry, false);
            client = vertx.createHttpClient();
            assertTrue(repositoryWriteLock.tryAcquire(), "the test takes the lock a delete would hold");

            Future<HttpClientResponse> push = client.request(new RequestOptions()
                            .setHost("127.0.0.1")
                            .setPort(dataPlane.actualPort())
                            .setMethod(HttpMethod.PUT)
                            .setURI("/v2/platform/api/manifests/v1"))
                    .compose(request -> {
                        request.putHeader("Host", "000000000000.dkr.ecr.us-east-1.localhost:4566");
                        request.setChunked(true);
                        return request.send(Buffer.buffer("{}"));
                    });

            Integer readStatus = client.request(new RequestOptions()
                            .setHost("127.0.0.1")
                            .setPort(dataPlane.actualPort())
                            .setMethod(HttpMethod.GET)
                            .setURI("/v2/platform/api/manifests/v1"))
                    .compose(request -> {
                        request.putHeader("Host", "000000000000.dkr.ecr.us-east-1.localhost:4566");
                        return request.send().map(HttpClientResponse::statusCode);
                    })
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(200, readStatus, "a read answers while a write waits for the lock");

            assertTrue(repositoryWriteLockRefused.await(5, TimeUnit.SECONDS),
                    "the push is parked waiting for the repository's write lock");
            assertEquals(0, manifestWrites.get(),
                    "the push must not reach the registry while the repository's delete holds the lock");

            repositoryWriteLock.release();
            HttpClientResponse response = push.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals(201, response.statusCode());
            assertEquals(1, manifestWrites.get());
            assertTrue(acquiredWithin(repositoryWriteLock, 5_000),
                    "the exchange returns the write lock with its answer");
        } finally {
            if (client != null) {
                client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /**
     * Two manifest PUTs to one repository on one HTTP/2 connection. The first holds the
     * repository's write lock and is parked at the registry, which has read its body and holds
     * the answer. The second waits for the lock. The second push's body must not sit unread in
     * the connection's flow-control window, where it would keep a first push still sending its
     * body from ever finishing: it would never release the lock, and both would wait forever.
     * The data plane drains a waiting manifest body, so the second push's whole body reaches
     * the data plane while the first is still parked, and both pushes then complete, in order,
     * once the registry answers. The registry reads the parked body rather than pausing it,
     * because a paused body's unread bytes would hold the window themselves, and how many of
     * them the loopback socket buffers absorb depends on the OS.
     */
    @Test
    void concurrentManifestPushesOnOneConnectionDoNotDeadlock() throws Exception {
        int parkedBodyBytes = 4 * 1024 * 1024;
        int waitingBodyBytes = 2 * 1024 * 1024;
        CountDownLatch parkedArrived = new CountDownLatch(1);
        AtomicReference<HttpServerRequest> parkedRequest = new AtomicReference<>();
        AtomicReference<Context> parkedContext = new AtomicReference<>();
        AtomicInteger order = new AtomicInteger();
        AtomicInteger parkedAnsweredAt = new AtomicInteger(-1);
        AtomicInteger waitingArrivedAt = new AtomicInteger(-1);
        AtomicInteger registryParkedBodyBytes = new AtomicInteger();
        AtomicInteger registryWaitingBodyBytes = new AtomicInteger();
        HttpServer registry = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.path().endsWith("/manifests/first")) {
                        request.bodyHandler(body -> {
                            registryParkedBodyBytes.set(body.length());
                            parkedRequest.set(request);
                            parkedContext.set(Vertx.currentContext());
                            parkedArrived.countDown();
                        });
                        return;
                    }
                    if (!request.path().endsWith("/manifests/second")) {
                        request.response().setStatusCode(405).end();
                        return;
                    }
                    waitingArrivedAt.set(order.incrementAndGet());
                    request.bodyHandler(body -> {
                        registryWaitingBodyBytes.set(body.length());
                        request.response().setStatusCode(201).end();
                    });
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        HttpClient client = null;
        try {
            dataPlane = dataPlane(registry, false);
            // HTTP/2 with prior knowledge: both pushes are streams on one connection, as
            // crane's are.
            client = vertx.createHttpClient(new HttpClientOptions()
                    .setProtocolVersion(HttpVersion.HTTP_2)
                    .setHttp2ClearTextUpgrade(false));
            SocketAddress server = SocketAddress.inetSocketAddress(dataPlane.actualPort(), "127.0.0.1");

            Future<HttpClientResponse> first = client.request(new RequestOptions()
                            .setServer(server)
                            .setHost("000000000000.dkr.ecr.us-east-1.localhost")
                            .setPort(4566)
                            .setMethod(HttpMethod.PUT)
                            .setURI("/v2/platform/api/manifests/first"))
                    .compose(request -> request.send(Buffer.buffer(new byte[parkedBodyBytes])));
            assertTrue(parkedArrived.await(5, TimeUnit.SECONDS),
                    "the push that holds the lock reached the registry");

            HttpClientRequest waiting = client.request(new RequestOptions()
                            .setServer(server)
                            .setHost("000000000000.dkr.ecr.us-east-1.localhost")
                            .setPort(4566)
                            .setMethod(HttpMethod.PUT)
                            .setURI("/v2/platform/api/manifests/second"))
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            waiting.setChunked(true);
            Future<HttpClientResponse> second = waiting.response();
            List<Future<Void>> writes = new ArrayList<>();
            for (int written = 0; written < waitingBodyBytes; written += 64 * 1024) {
                writes.add(waiting.write(Buffer.buffer(new byte[64 * 1024])));
            }

            // The waiting push's whole body reaches the data plane while the push holding the
            // lock is still parked.
            Future.join(writes).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            waiting.end();

            HttpServerRequest parked = parkedRequest.get();
            parkedContext.get().runOnContext(ignored -> {
                parkedAnsweredAt.set(order.incrementAndGet());
                parked.response().setStatusCode(201).end();
            });

            assertEquals(201, first.toCompletionStage().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(201, second.toCompletionStage().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(parkedBodyBytes, registryParkedBodyBytes.get());
            assertEquals(waitingBodyBytes, registryWaitingBodyBytes.get());
            assertTrue(waitingArrivedAt.get() > parkedAnsweredAt.get(),
                    "the waiting push reaches the registry only after the push holding the"
                            + " lock is answered");
            assertTrue(acquiredWithin(repositoryWriteLock, 5_000),
                    "both exchanges return the write lock with their answers");
        } finally {
            if (client != null) {
                client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /**
     * An HTTP/2 client such as crane sends every upload of a push as a stream on one
     * connection, and the data plane needs a registry connection for each. An upload left
     * waiting for one stays paused, and its unread bytes hold the client connection's
     * flow-control window: the uploads that do have a registry connection stall and never
     * give it back.
     */
    @Test
    void concurrentHttp2UploadsOnOneConnectionAllReachTheRegistry() throws Exception {
        int uploads = 8;
        Buffer layer = Buffer.buffer(new byte[1024 * 1024]);
        AtomicInteger bytesReceived = new AtomicInteger();
        CountDownLatch registryConnectionsClosed = new CountDownLatch(uploads);
        HttpServer registry = vertx.createHttpServer()
                .connectionHandler(connection -> connection.closeHandler(closed -> registryConnectionsClosed.countDown()))
                .requestHandler(request -> request.body().onSuccess(body -> {
                    bytesReceived.addAndGet(body.length());
                    request.response().setStatusCode(202).end();
                }))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        HttpClient client = null;
        try {
            dataPlane = dataPlane(registry, false);

            // HTTP/2 with prior knowledge. The client pools a single HTTP/2 connection by
            // default, so every upload is a stream on the same connection, as crane's are.
            client = vertx.createHttpClient(new HttpClientOptions()
                    .setProtocolVersion(HttpVersion.HTTP_2)
                    .setHttp2ClearTextUpgrade(false));
            SocketAddress server = SocketAddress.inetSocketAddress(dataPlane.actualPort(), "127.0.0.1");
            List<Future<HttpClientResponse>> responses = new ArrayList<>();
            for (int i = 0; i < uploads; i++) {
                responses.add(client.request(new RequestOptions()
                                .setServer(server)
                                .setHost("000000000000.dkr.ecr.us-east-1.localhost")
                                .setPort(4566)
                                .setMethod(HttpMethod.PATCH)
                                .setURI("/v2/platform/api/blobs/uploads/upload-" + i))
                        .compose(request -> request.send(layer)));
            }

            Future.all(responses).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            for (Future<HttpClientResponse> response : responses) {
                assertEquals(HttpVersion.HTTP_2, response.result().version());
                assertEquals(202, response.result().statusCode());
            }
            assertEquals(uploads * layer.length(), bytesReceived.get());
            assertTrue(registryConnectionsClosed.await(5, TimeUnit.SECONDS),
                    "every exchange closes the registry connection it opened");
        } finally {
            if (client != null) {
                client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /**
     * An HTTP/2 client that resets an upload's stream mid-body ends the exchange: the data plane
     * closes the registry connection it opened for it, which would otherwise wait for the rest of
     * the declared Content-Length.
     */
    @Test
    void anUploadResetMidBodyClosesItsRegistryConnection() throws Exception {
        CountDownLatch registryConnectionClosed = new CountDownLatch(1);
        CountDownLatch uploadStarted = new CountDownLatch(1);
        HttpServer registry = vertx.createHttpServer()
                .connectionHandler(connection -> connection.closeHandler(closed -> registryConnectionClosed.countDown()))
                .requestHandler(request -> request.handler(chunk -> uploadStarted.countDown()))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        HttpClient client = null;
        try {
            dataPlane = dataPlane(registry, false);
            client = vertx.createHttpClient(new HttpClientOptions()
                    .setProtocolVersion(HttpVersion.HTTP_2)
                    .setHttp2ClearTextUpgrade(false));
            HttpClientRequest upload = client.request(new RequestOptions()
                            .setServer(SocketAddress.inetSocketAddress(dataPlane.actualPort(), "127.0.0.1"))
                            .setHost("000000000000.dkr.ecr.us-east-1.localhost")
                            .setPort(4566)
                            .setMethod(HttpMethod.PATCH)
                            .setURI("/v2/platform/api/blobs/uploads/abandoned"))
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(HttpVersion.HTTP_2, upload.version());
            upload.putHeader("Content-Length", String.valueOf(1024 * 1024));
            upload.write(Buffer.buffer(new byte[64 * 1024]));
            assertTrue(uploadStarted.await(5, TimeUnit.SECONDS), "the upload reached the registry");

            upload.reset();

            assertTrue(registryConnectionClosed.await(5, TimeUnit.SECONDS),
                    "the abandoned exchange closes its registry connection");
        } finally {
            if (client != null) {
                client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /**
     * A client that resets its stream while the data plane is still checking an immutable tag ends
     * the exchange there: nothing of it reaches the registry, and the tag is free for the next
     * write.
     */
    @Test
    void aWriteResetDuringTheTagCheckNeverReachesTheRegistryAndFreesTheTag() throws Exception {
        AtomicReference<HttpServerRequest> heldCheck = new AtomicReference<>();
        CountDownLatch checkArrived = new CountDownLatch(1);
        CountDownLatch tagReleased = new CountDownLatch(1);
        AtomicInteger manifestWrites = new AtomicInteger();
        AtomicReference<String> manifestBody = new AtomicReference<>();
        HttpServer registry = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.HEAD) {
                        // The first check waits until the test answers it; later ones find no tag.
                        if (heldCheck.compareAndSet(null, request)) {
                            checkArrived.countDown();
                        } else {
                            request.response().setStatusCode(404).end();
                        }
                    } else if (request.method() == HttpMethod.PUT) {
                        manifestWrites.incrementAndGet();
                        request.body().onSuccess(body -> {
                            manifestBody.set(body.toString());
                            request.response().setStatusCode(201).end();
                        });
                    } else {
                        request.response().setStatusCode(405).end();
                    }
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        HttpServer dataPlane = null;
        HttpClient client = null;
        try {
            dataPlane = dataPlane(registry, true, tagReleased);
            client = vertx.createHttpClient(new HttpClientOptions()
                    .setProtocolVersion(HttpVersion.HTTP_2)
                    .setHttp2ClearTextUpgrade(false));
            HttpClientRequest write = client.request(new RequestOptions()
                            .setServer(SocketAddress.inetSocketAddress(dataPlane.actualPort(), "127.0.0.1"))
                            .setHost("000000000000.dkr.ecr.us-east-1.localhost")
                            .setPort(4566)
                            .setMethod(HttpMethod.PUT)
                            .setURI("/v2/platform/api/manifests/v1"))
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            assertEquals(HttpVersion.HTTP_2, write.version());
            write.putHeader("Content-Length", "64");
            write.write(Buffer.buffer("{\"abandoned\""));
            assertTrue(checkArrived.await(5, TimeUnit.SECONDS), "the data plane checks the tag first");

            write.reset();
            assertTrue(tagReleased.await(2, TimeUnit.SECONDS),
                    "the reset releases the tag while its registry check is still blocked");
            heldCheck.get().response().setStatusCode(404).end();

            assertEquals(201, putManifest(dataPlane.actualPort()).statusCode());
            assertEquals(1, manifestWrites.get());
            assertEquals("{}", manifestBody.get());
        } finally {
            if (client != null) {
                client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            if (dataPlane != null) {
                dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            }
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @CsvSource({"true,GET,/v2/", "false,GET,/v2/",
            "true,PUT,/v2/platform/api/manifests/latest", "false,PUT,/v2/platform/api/manifests/latest"})
    void unavailableRegistryExplainsTheNetworkRequirement(boolean startupFailure, String method, String path)
            throws Exception {
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential(
                "http://127.0.0.1:" + FreePorts.loopbackIpv4Port()));
        if (startupFailure) {
            Mockito.doThrow(new IllegalStateException("internal-startup-detail")).when(manager).ensureStarted();
        }
        RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.valueOf(method), path);
        assertEquals(503, response.status());
        assertEquals("application/json", response.contentType());
        assertEquals("registry/2.0", response.apiVersion());
        assertFalse(response.body().isBlank());
        JsonArray errors = new JsonObject(response.body()).getJsonArray("errors");
        assertNotNull(errors);
        assertEquals(1, errors.size());
        JsonObject error = errors.getJsonObject(0);
        assertEquals("UNAVAILABLE", error.getString("code"));
        String message = error.getString("message");
        assertTrue(message.contains("registry"));
        assertTrue(message.contains("user-defined network"));
        assertTrue(message.contains("FLOCI_SERVICES_ECR_DOCKER_NETWORK"));
        assertFalse(response.body().contains("internal-startup-detail"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void headFailuresKeepRegistryHeadersWithoutSendingABody(boolean startupFailure) throws Exception {
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential(
                "http://127.0.0.1:" + FreePorts.loopbackIpv4Port()));
        if (startupFailure) {
            Mockito.doThrow(new IllegalStateException("internal-startup-detail")).when(manager).ensureStarted();
        }
        RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.HEAD, "/v2/platform/api/manifests/latest");
        assertEquals(503, response.status());
        assertEquals("application/json", response.contentType());
        assertEquals("registry/2.0", response.apiVersion());
        assertTrue(response.body().isEmpty());
    }

    @ParameterizedTest
    @CsvSource({
            "GET, /v2/never-created/manifests/1",
            "HEAD, /v2/never-created/manifests/1",
            "PUT, /v2/never-created/manifests/1",
            "POST, /v2/never-created/blobs/uploads/"
    })
    void aRepositoryNobodyCreatedIsUnknownBeforeAnyByteReachesTheRegistry(String method, String path)
            throws Exception {
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(ecrService.registryRepositoryName("never-created", "000000000000", "us-east-1"))
                .thenThrow(new AwsException("RepositoryNotFoundException",
                        "The repository with name 'never-created' does not exist in the registry with id '000000000000'",
                        400));

        RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.valueOf(method), path);

        // The name is refused only once the registry running now has had its catalog read.
        InOrder order = Mockito.inOrder(manager);
        order.verify(manager).ensureStarted();
        order.verify(manager).ensureCatalogReconciled();
        assertEquals(404, response.status());
        assertEquals("application/json", response.contentType());
        assertEquals("registry/2.0", response.apiVersion());
        if (!"HEAD".equals(method)) {
            JsonObject error = new JsonObject(response.body()).getJsonArray("errors").getJsonObject(0);
            assertEquals("NAME_UNKNOWN", error.getString("code"));
            assertEquals("The repository with name 'never-created' does not exist in the registry with id "
                    + "'000000000000'", error.getString("message"));
        }
        Mockito.verify(manager, Mockito.never()).httpClient();
        if ("PUT".equals(method) || "POST".equals(method)) {
            Mockito.verify(manager).releaseWriteAdmission();
        }
    }

    @Test
    void aRequestBeforeTheCatalogIsReadStartsTheRegistryAndReadsItFirst() throws Exception {
        HttpServer registry = vertx.createHttpServer().requestHandler(request -> request.response()
                        .setStatusCode(200).putHeader("Content-Type", "application/json").end("{}"))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + registry.actualPort()));
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(manager.isCatalogReconciled()).thenReturn(false);
        try {
            RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.GET,
                    "/v2/platform/api/manifests/latest");

            assertEquals(200, response.status());
            InOrder order = Mockito.inOrder(manager, ecrService);
            order.verify(manager).ensureStarted();
            order.verify(manager).ensureCatalogReconciled();
            order.verify(ecrService).registryRepositoryName("platform/api", "000000000000", "us-east-1");
        } finally {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /**
     * The registry takes Floci's own credential on every request it is sent; the client's own Authorization, checked
     * in front of it, never goes on.
     */
    @Test
    void aProxiedRequestCarriesTheRegistrysCredentialNeverTheClients() throws Exception {
        AtomicReference<String> received = new AtomicReference<>();
        HttpServer registry = vertx.createHttpServer().requestHandler(request -> {
                    received.set(request.getHeader("Authorization"));
                    request.response().setStatusCode(200).putHeader("Content-Type", "application/json").end("{}");
                })
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        when(manager.httpClient()).thenReturn(new RegistryHttpClient("http://127.0.0.1:" + registry.actualPort(),
                "Basic ZmxvY2k6YmFja2luZw=="));
        HttpServer dataPlane = dataPlane(manager, false, null);
        try {
            RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.GET,
                    "/v2/platform/api/manifests/latest", "Basic Y2xpZW50OmtleQ==");

            assertEquals(200, response.status());
            assertEquals("Basic ZmxvY2k6YmFja2luZw==", received.get());
        } finally {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /** Without a registry credential, the client's own Authorization still never reaches the registry. */
    @Test
    void theClientsAuthorizationNeverReachesTheRegistry() throws Exception {
        AtomicReference<String> received = new AtomicReference<>("unset");
        HttpServer registry = vertx.createHttpServer().requestHandler(request -> {
                    received.set(request.getHeader("Authorization"));
                    request.response().setStatusCode(200).putHeader("Content-Type", "application/json").end("{}");
                })
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + registry.actualPort()));
        HttpServer dataPlane = dataPlane(manager, false, null);
        try {
            RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.GET,
                    "/v2/platform/api/manifests/latest", "Basic Y2xpZW50OmtleQ==");

            assertEquals(200, response.status());
            assertNull(received.get());
        } finally {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    /**
     * A registry that refuses Floci's credential is unavailable: the client gets 503, never the registry's 401, its
     * challenge or its body.
     */
    @Test
    void aRegistryThatRefusesFlocisCredentialIsUnavailable() throws Exception {
        HttpServer registry = vertx.createHttpServer().requestHandler(request -> request.response()
                        .setStatusCode(401).putHeader("WWW-Authenticate", "Basic realm=\"floci-ecr-backing-registry\"")
                        .putHeader("Content-Type", "application/json")
                        .end("{\"errors\":[{\"code\":\"UNAUTHORIZED\",\"message\":\"backing-registry-detail\"}]}"))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        when(manager.httpClient()).thenReturn(new RegistryHttpClient("http://127.0.0.1:" + registry.actualPort(),
                "Basic ZmxvY2k6YmFja2luZw=="));
        HttpServer dataPlane = dataPlane(manager, false, null);
        try {
            // Status, challenge and body read in one chain, so the body is never sent before its handler is set.
            String[] answer = httpClient.request(new RequestOptions().setHost("127.0.0.1")
                            .setPort(dataPlane.actualPort()).setMethod(HttpMethod.GET)
                            .setURI("/v2/platform/api/manifests/latest"))
                    .compose(request -> request.putHeader("Host", "000000000000.dkr.ecr.us-east-1.localhost:4566")
                            .send()
                            .compose(response -> response.body().map(content -> new String[] {
                                    String.valueOf(response.statusCode()), response.getHeader("WWW-Authenticate"),
                                    content.toString()})))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            String body = answer[2];

            assertEquals("503", answer[0]);
            assertNull(answer[1]);
            assertFalse(body.contains("backing-registry-detail"), body);
            assertFalse(body.contains("Basic"), body);
            assertEquals("UNAVAILABLE",
                    new JsonObject(body).getJsonArray("errors").getJsonObject(0).getString("code"));
        } finally {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"GET", "PUT"})
    void aNameTheUnreadCatalogCannotPlaceIsUnavailableRatherThanUnknown(String method) throws Exception {
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(manager.isCatalogReconciled()).thenReturn(false);
        when(ecrService.registryRepositoryName("held", "000000000000", "us-east-1"))
                .thenThrow(new IllegalStateException("The ECR registry catalog has not been read yet"));

        RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.valueOf(method),
                "/v2/held/manifests/1");

        assertEquals(503, response.status());
        assertEquals("registry/2.0", response.apiVersion());
        assertEquals("UNAVAILABLE",
                new JsonObject(response.body()).getJsonArray("errors").getJsonObject(0).getString("code"));
        Mockito.verify(manager, Mockito.never()).httpClient();
        if ("PUT".equals(method)) {
            Mockito.verify(manager).releaseWriteAdmission();
        }
    }

    @Test
    void aNameTheEarlierCatalogMissedIsPlacedByTheRecoveredRegistrysCatalog() throws Exception {
        HttpServer registry = vertx.createHttpServer().requestHandler(request -> request.response()
                        .setStatusCode(200).putHeader("Content-Type", "application/json").end("{}"))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + registry.actualPort()));
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(ecrService.registryRepositoryName("restored", "000000000000", "us-east-1"))
                .thenThrow(new AwsException("RepositoryNotFoundException",
                        "The repository with name 'restored' does not exist in the registry with id '000000000000'",
                        400))
                .thenReturn("restored");
        try {
            RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.GET, "/v2/restored/manifests/1");

            assertEquals(200, response.status());
            InOrder order = Mockito.inOrder(manager, ecrService);
            order.verify(ecrService).registryRepositoryName("restored", "000000000000", "us-east-1");
            order.verify(manager).ensureStarted();
            order.verify(manager).ensureCatalogReconciled();
            order.verify(ecrService).registryRepositoryName("restored", "000000000000", "us-east-1");
        } finally {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            registry.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void aClientLeavingWhileTheCatalogIsReadGivesItsWriteAdmissionBackAtOnce() throws Exception {
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(manager.isCatalogReconciled()).thenReturn(false);
        CountDownLatch readStarted = new CountDownLatch(1);
        CountDownLatch finishRead = new CountDownLatch(1);
        Mockito.doAnswer(call -> {
            readStarted.countDown();
            finishRead.await(5, TimeUnit.SECONDS);
            return null;
        }).when(manager).ensureCatalogReconciled();
        CountDownLatch released = new CountDownLatch(1);
        Mockito.doAnswer(call -> {
            released.countDown();
            return null;
        }).when(manager).releaseWriteAdmission();
        HttpClient client = vertx.createHttpClient();
        try {
            HttpClientRequest upload = client.request(new RequestOptions().setHost("127.0.0.1")
                            .setPort(dataPlane.actualPort()).setMethod(HttpMethod.POST)
                            .setURI("/v2/platform/api/blobs/uploads/"))
                    .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            upload.putHeader("Host", "000000000000.dkr.ecr.us-east-1.localhost:4566");
            upload.setChunked(true);
            upload.write("partial");
            assertTrue(readStarted.await(5, TimeUnit.SECONDS), "the upload waits for the catalog read");

            upload.connection().close();

            assertTrue(released.await(2, TimeUnit.SECONDS),
                    "the admission comes back while the catalog read is still blocked");
        } finally {
            finishRead.countDown();
            client.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void aLookupFailingAfterTheCatalogReadIsAnsweredRatherThanLeftWaiting() throws Exception {
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        HttpServer dataPlane = dataPlane(manager, false, null);
        when(manager.isCatalogReconciled()).thenReturn(false);
        when(ecrService.isImageTagImmutable(eq("platform/api"), eq("000000000000"), eq("us-east-1"), anyString()))
                .thenThrow(new IllegalStateException("metadata store unavailable"));

        RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.PUT, "/v2/platform/api/manifests/v1");

        assertEquals(500, response.status());
        Mockito.verify(manager).releaseWriteAdmission();
        Mockito.verify(manager, Mockito.never()).httpClient();
    }

    @Test
    void upstreamErrorResponsesPassThroughUnchanged() throws Exception {
        HttpServer registry = vertx.createHttpServer().requestHandler(request -> request.response()
                        .setStatusCode(503).putHeader("Content-Type", "text/plain").end("registry temporarily busy"))
                .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + registry.actualPort()));
        HttpServer dataPlane = dataPlane(manager, false, null);
        RegistryResponse response = request(dataPlane.actualPort(), HttpMethod.GET, "/v2/");
        assertEquals(503, response.status());
        assertEquals("text/plain", response.contentType());
        assertEquals("registry temporarily busy", response.body());
        assertNull(response.apiVersion());
    }

    @Test
    void garbageCollectionAllowsReadsAndRefusesWrites() throws Exception {
        StubRegistry stub = stubRegistry();
        when(stub.manager().isGarbageCollecting()).thenReturn(true);

        HttpServer dataPlane = dataPlane(stub.manager(), false, null);
        try {
            RegistryResponse readResponse = request(dataPlane.actualPort(), HttpMethod.GET, "/v2/");
            assertEquals(200, readResponse.status());
            assertEquals("{\"status\":\"ok\"}", readResponse.body());

            RegistryResponse putResponse = request(dataPlane.actualPort(), HttpMethod.PUT, "/v2/platform/api/manifests/v1");
            assertEquals(503, putResponse.status());
            assertEquals("registry/2.0", putResponse.apiVersion());
            JsonObject json = new JsonObject(putResponse.body());
            JsonArray errors = json.getJsonArray("errors");
            assertNotNull(errors);
            assertEquals("UNAVAILABLE", errors.getJsonObject(0).getString("code"));
            assertTrue(errors.getJsonObject(0).getString("message").contains("garbage collection"));

            RegistryResponse postResponse = request(dataPlane.actualPort(), HttpMethod.POST, "/v2/platform/api/blobs/uploads/");
            assertEquals(503, postResponse.status());
            assertEquals("registry/2.0", postResponse.apiVersion());
        } finally {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            stub.registry().close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void garbageCollectionDuringStartupRefusesWritesAndPreservesReads() throws Exception {
        StubRegistry stub = stubRegistry();
        AtomicBoolean gcActive = new AtomicBoolean(false);
        when(stub.manager().isGarbageCollecting()).thenAnswer(inv -> gcActive.get());
        Mockito.doAnswer(inv -> { gcActive.set(true); return null; }).when(stub.manager()).ensureStarted();

        HttpServer dataPlane = dataPlane(stub.manager(), false, null);
        try {
            RegistryResponse postResponse = request(dataPlane.actualPort(), HttpMethod.POST, "/v2/platform/api/blobs/uploads/");
            assertEquals(503, postResponse.status());
            assertEquals("registry/2.0", postResponse.apiVersion());

            RegistryResponse readResponse = request(dataPlane.actualPort(), HttpMethod.GET, "/v2/");
            assertEquals(200, readResponse.status());

            RegistryResponse headResponse = request(dataPlane.actualPort(), HttpMethod.HEAD, "/v2/");
            assertEquals(200, headResponse.status());
        } finally {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
            stub.registry().close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
    }

    // Issue #6150 / PR #7437: Shared helper to build stub registry and mock manager wiring
    private StubRegistry stubRegistry() throws Exception {
        HttpServer registry = vertx.createHttpServer().requestHandler(request -> {
            if (request.method() == HttpMethod.GET || request.method() == HttpMethod.HEAD) {
                request.response().setStatusCode(200).end("{\"status\":\"ok\"}");
            } else {
                request.response().setStatusCode(201).end();
            }
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

        EcrRegistryManager manager = Mockito.mock(EcrRegistryManager.class);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + registry.actualPort()));
        when(manager.isStarted()).thenReturn(true);
        return new StubRegistry(registry, manager);
    }

    private record StubRegistry(HttpServer registry, EcrRegistryManager manager) {}

    /**
     * A data plane in front of {@code registry}, on plain HTTP that a client can speak HTTP/1.1 or,
     * with prior knowledge, HTTP/2 to. Repository {@code platform/api} of account 000000000000 in
     * us-east-1 is stored as {@code legacy/platform-api}, with immutable tags when asked.
     */
    private HttpServer dataPlane(HttpServer registry, boolean immutableTags) throws Exception {
        return dataPlane(registry, immutableTags, null);
    }

    private HttpServer dataPlane(HttpServer registry, boolean immutableTags, CountDownLatch tagReleased) throws Exception {
        EcrRegistryManager registryManager = Mockito.mock(EcrRegistryManager.class);
        when(registryManager.httpClient())
                .thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + registry.actualPort()));
        return dataPlane(registryManager, immutableTags, tagReleased);
    }

    private HttpServer dataPlane(EcrRegistryManager registryManager, boolean immutableTags,
                                 CountDownLatch tagReleased) throws Exception {
        ecrService = Mockito.mock(EcrService.class);
        EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
        when(config.services().ecr().enabled()).thenReturn(true);
        when(config.services().ecr().uriStyle()).thenReturn("hostname");
        when(registryManager.tryAcquireWriteAdmission())
                .thenAnswer(inv -> !registryManager.isGarbageCollecting());
        when(ecrService.isImageTagImmutable(eq("platform/api"), eq("000000000000"), eq("us-east-1"), anyString()))
                .thenReturn(immutableTags);
        // The tag lock lives in EcrService, so the mock holds a real one.
        Set<String> heldTags = ConcurrentHashMap.newKeySet();
        when(ecrService.claimImmutableTag(anyString())).thenAnswer(call -> heldTags.add(call.getArgument(0)));
        Mockito.doAnswer(call -> {
            boolean removed = heldTags.remove(call.getArgument(0));
            if (removed && tagReleased != null) {
                tagReleased.countDown();
            }
            return null;
        })
                .when(ecrService).releaseImmutableTag(anyString());
        // The repository write lock lives in EcrService too, so the mock holds a real one,
        // and counts a latch each time it refuses a writer.
        repositoryWriteLock = new Semaphore(1);
        repositoryWriteLockRefused = new CountDownLatch(1);
        when(ecrService.tryLockRepositoryWrites(anyString()))
                .thenAnswer(call -> {
                    if (repositoryWriteLock.tryAcquire()) {
                        return true;
                    }
                    repositoryWriteLockRefused.countDown();
                    return false;
                });
        Mockito.doAnswer(call -> {
            repositoryWriteLock.release();
            return null;
        }).when(ecrService).unlockRepositoryWrites(anyString());
        when(ecrService.registryRepositoryName("platform/api", "000000000000", "us-east-1"))
                .thenReturn("legacy/platform-api");
        // The steady state: the registry's catalog has been read since it started.
        when(registryManager.isCatalogReconciled()).thenReturn(true);

        Router router = Router.router(vertx);
        new EcrRegistryDataPlane(registryManager, ecrService, config, vertx).register(router);
        return vertx.createHttpServer().requestHandler(router)
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    private record ManifestResponse(int statusCode, String body) {
    }

    /**
     * Takes the semaphore within {@code millis}, for assertions that follow an exchange whose
     * end, and with it its lock release, runs on the event loop after its answer is seen.
     */
    private static boolean acquiredWithin(Semaphore semaphore, long millis) throws InterruptedException {
        long deadline = System.currentTimeMillis() + millis;
        while (!semaphore.tryAcquire()) {
            if (System.currentTimeMillis() >= deadline) {
                return false;
            }
            Thread.sleep(10);
        }
        return true;
    }

    private ManifestResponse putManifest(int port) throws Exception {
        return putManifest(port, "000000000000.dkr.ecr.us-east-1.localhost:4566");
    }

    private ManifestResponse putManifest(int port, String host) throws Exception {
        return httpClient.request(new RequestOptions()
                        .setHost("127.0.0.1")
                        .setPort(port)
                        .setMethod(HttpMethod.PUT)
                        .setURI("/v2/platform/api/manifests/v1"))
                .compose(request -> {
                    request.putHeader("Host", host);
                    request.setChunked(true);
                    return ClientAnswers.answer(request, "{}", response -> response.body()
                            .map(body -> new ManifestResponse(response.statusCode(), body.toString())));
                })
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    private RegistryResponse request(int port, HttpMethod method, String path) throws Exception {
        return request(port, method, path, null);
    }

    /** As above, carrying {@code authorization} as the client's own when it is not null. */
    private RegistryResponse request(int port, HttpMethod method, String path, String authorization)
            throws Exception {
        return httpClient.request(new RequestOptions().setHost("127.0.0.1").setPort(port)
                        .setMethod(method).setURI(path))
                .compose(request -> {
                    if (authorization != null) {
                        request.putHeader("Authorization", authorization);
                    }
                    request.putHeader("Host", "000000000000.dkr.ecr.us-east-1.localhost:4566");
                    return ClientAnswers.answer(request, response -> response.body()
                            .map(body -> new RegistryResponse(response.statusCode(),
                                    response.getHeader("Content-Type"),
                                    response.getHeader("Docker-Distribution-API-Version"), body.toString())));
                })
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private record RegistryResponse(int status, String contentType, String apiVersion, String body) {}
}
