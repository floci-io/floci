package io.floci.aws.services.codeartifact;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationTokenScope;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static io.floci.aws.testing.CodeArtifactRequests.npmIntegrity;
import static io.floci.aws.testing.CodeArtifactRequests.npmPublishEnvelope;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Unit tests for routing npm registry traffic through Floci's data plane to the per-repository
 * Verdaccio container. {@link VerdaccioSidecarClient} is mocked throughout, so no container ever
 * actually starts; the round-trip proxy tests point it at a fake upstream HTTP server instead. The
 * real container-creation path (config injection, {@code VERDACCIO_PUBLIC_URL}) is covered by the
 * Docker-gated npm client integration test.
 */
@ResourceLock(ParallelLocks.PORTS)
class CodeArtifactNpmDataPlaneTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String DOMAIN = "dom";
    private static final String REPOSITORY = "repo";
    private static final String NPM_REPOSITORY_ID = "npm-repo-id-1";
    private static final String LISTED_PACKUMENT = "{\"name\":\"my-pkg\",\"dist-tags\":{\"latest\":\"2.0.0\","
            + "\"legacy\":\"1.0.0\"},\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\"},"
            + "\"2.0.0\":{\"version\":\"2.0.0\"}},"
            + "\"time\":{\"1.0.0\":\"2026-01-01T00:00:00.000Z\",\"2.0.0\":\"2026-02-01T00:00:00.000Z\"}}";
    private static final String PACKUMENT_WITHOUT_1_0_0 = "{\"name\":\"my-pkg\",\"dist-tags\":{\"latest\":"
            + "\"2.0.0\",\"legacy\":\"1.0.0\"},\"versions\":{\"2.0.0\":{\"version\":\"2.0.0\"}},"
            + "\"time\":{\"1.0.0\":\"2026-01-01T00:00:00.000Z\",\"2.0.0\":\"2026-02-01T00:00:00.000Z\"}}";
    private static final Map<String, String> CONDITIONAL_GZIP_HEADERS = Map.of("Accept-Encoding", "gzip",
            "If-None-Match", "\"before\"", "If-Modified-Since", "Thu, 01 Jan 2026 00:00:00 GMT");

    private Vertx vertx;
    private HttpServer upstream;
    private HttpServer dataPlane;
    private HttpClient client;

    @BeforeEach
    void setUp() {
        vertx = Vertx.vertx();
        client = vertx.createHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (dataPlane != null) {
            dataPlane.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
        if (upstream != null) {
            upstream.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        }
        vertx.close().toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void requestForParsesDomainRepositoryAndRest() {
        CodeArtifactNpmDataPlane.NpmRequest request =
                CodeArtifactNpmDataPlane.requestFor("/codeartifact/npm/dom/repo/lodash").orElseThrow();
        assertEquals("dom", request.domain());
        assertEquals("repo", request.repository());
        assertEquals("/lodash", request.rest());
    }

    @Test
    void requestForDefaultsToRootForTheBareRepositoryPath() {
        CodeArtifactNpmDataPlane.NpmRequest request =
                CodeArtifactNpmDataPlane.requestFor("/codeartifact/npm/dom/repo").orElseThrow();
        assertEquals("/", request.rest());
    }

    @Test
    void requestForRejectsAPathOutsideTheNpmPrefix() {
        assertTrue(CodeArtifactNpmDataPlane.requestFor("/codeartifact/maven/dom/repo/x").isEmpty());
    }

    /**
     * A request the pinned Verdaccio takes as a publish or a tag change is checked as one, on the package it files
     * the write under: after {@code encodeScopePackage} has turned a {@code /%40} into {@code /@} and a scope's slash
     * into {@code %2F}, and Express has decoded the parameter, so an encoding cannot name another package.
     */
    @ParameterizedTest
    @CsvSource(textBlock = """
            PUT,    /react,                                      document,   ,      react
            PUT,    /react/,                                     document,   ,      react
            PUT,    /@scope%2Fui,                                document,   scope, ui
            PUT,    /@scope%2fui,                                document,   scope, ui
            PUT,    /@scope/ui,                                  document,   scope, ui
            PUT,    /%40scope%2Fui,                              document,   scope, ui
            PUT,    /%40scope/ui,                                document,   scope, ui
            PUT,    /re%61ct,                                    document,   ,      react
            PUT,    /react/-rev/3-abc,                           revision,   ,      react
            PUT,    /react/%2Drev/3-abc,                         revision,   ,      react
            PUT,    /react/-REV/3-abc,                           revision,   ,      react
            PUT,    /@scope/ui/-Rev/3-abc,                       revision,   scope, ui
            PUT,    /@scope/ui/-rev/3-abc,                       revision,   scope, ui
            PUT,    /react/-/react-1.0.0.tgz/-rev/3-abc,         tarball,    ,      react
            PUT,    /react/beta,                                 tag_change, ,      react
            PUT,    /react/-rev,                                 tag_change, ,      react
            PUT,    /@scope%2Fui/beta,                           tag_change, scope, ui
            PUT,    /-/package/react/dist-tags/beta,             tag_change, ,      react
            POST,   /-/package/react/dist-tags/beta,             tag_change, ,      react
            DELETE, /-/package/react/dist-tags/beta,             tag_change, ,      react
            POST,   /-/package/react/dist-tags,                  tag_change, ,      react
            DELETE, /-/package/@scope%2fui/dist-tags/beta,       tag_change, scope, ui
            PUT,    /-/package/%40scope%2Fui/dist-tags/beta,     tag_change, scope, ui
            PUT,    /-/PACKAGE/react/DIST-TAGS/beta/,            tag_change, ,      react
            """)
    void aWriteIsCheckedOnThePackageVerdaccioFilesItUnder(String method, String rest, String kind, String namespace,
                                                          String name) {
        assertEquals(Optional.of(new CodeArtifactNpmDataPlane.PackageWrite(
                        CodeArtifactNpmDataPlane.WriteKind.valueOf(kind.toUpperCase(Locale.ROOT)),
                        new CodeArtifactPackageAuthorizer.PackageName(namespace, name))),
                CodeArtifactNpmDataPlane.packageWrite(HttpMethod.valueOf(method), rest), method + " " + rest);
    }

    /**
     * A request Verdaccio routes to no publish or tag change is none: a read, an unpublish, which the user guide says
     * npm's client cannot make to CodeArtifact, a login, an audit, and a path no route takes.
     */
    @ParameterizedTest
    @CsvSource(textBlock = """
            GET,    /react
            HEAD,   /-/package/react/dist-tags
            GET,    /-/package/react/dist-tags
            PUT,    /-/package/react/dist-tags
            DELETE, /-/package/react/dist-tags
            DELETE, /react/-rev/3-abc
            DELETE, /react/-/react-1.0.0.tgz/-rev/3-abc
            PUT,    /-/user/org.couchdb.user:bob
            POST,   /-/npm/v1/security/advisories/bulk
            POST,   /react
            PATCH,  /react
            PUT,    //react
            PUT,    /react/latest/extra
            PUT,    /
            """)
    void aRequestThatWritesToNoPackageIsNoWrite(String method, String rest) {
        assertEquals(Optional.empty(), CodeArtifactNpmDataPlane.packageWrite(HttpMethod.valueOf(method), rest),
                method + " " + rest);
    }

    /**
     * A write whose package does not decode names none, and is refused rather than passed on unchecked: a malformed
     * escape, a truncated one, and escapes whose bytes are not UTF-8 (an overlong {@code /} and an encoded surrogate),
     * all of which Express's {@code decodeURIComponent} rejects.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/re%ZZact", "/react%", "/react%2", "/%C0%AF", "/re%ED%A0%80act"})
    void aWriteWhosePackageDoesNotDecodeNamesNone(String rest) {
        assertEquals(Optional.of(new CodeArtifactNpmDataPlane.PackageWrite(
                        CodeArtifactNpmDataPlane.WriteKind.DOCUMENT, null)),
                CodeArtifactNpmDataPlane.packageWrite(HttpMethod.PUT, rest), rest);
        assertEquals(Optional.of(new CodeArtifactNpmDataPlane.PackageWrite(
                        CodeArtifactNpmDataPlane.WriteKind.TAG_CHANGE, null)),
                CodeArtifactNpmDataPlane.packageWrite(HttpMethod.DELETE, "/-/package/re%Zact/dist-tags/beta"));
    }

    @Test
    void missingTokenIsRejectedWithoutStartingAContainer() throws Exception {
        CodeArtifactService service = mock(CodeArtifactService.class);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/lodash", null);

        assertEquals(401, response.statusCode());
        assertEquals("Bearer", response.headers().get("www-authenticate"));
    }

    @Test
    void disabledCodeArtifactServiceIsNotServedByThisRoute() throws Exception {
        CodeArtifactService service = mock(CodeArtifactService.class);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        startDataPlane(service, verdaccioClient, false);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/lodash", "good-token");

        assertEquals(404, response.statusCode());
        verifyNoInteractions(service, verdaccioClient);
    }

    @Test
    void invalidTokenIsRejected() throws Exception {
        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken(anyString(), anyString())).thenReturn(Optional.empty());
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/lodash", "not-a-real-token");

        assertEquals(401, response.statusCode());
    }

    @Test
    void unknownRepositoryIsNotFound() throws Exception {
        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenThrow(new AwsException("ResourceNotFoundException", "no such repository", 404));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/lodash", "good-token");

        assertEquals(404, response.statusCode());
    }

    @Test
    void aValidRequestIsProxiedToTheRepositorysContainerWithTheClientAuthorizationStripped() throws Exception {
        AtomicReference<String> upstreamPath = new AtomicReference<>();
        AtomicReference<String> upstreamAuthHeader = new AtomicReference<>();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    upstreamPath.set(request.path() + (request.query() != null ? "?" + request.query() : ""));
                    upstreamAuthHeader.set(request.getHeader("Authorization"));
                    request.response().putHeader("Content-Type", "application/json")
                            .setStatusCode(200).end("{\"name\":\"lodash\"}");
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/lodash", "good-token");

        assertEquals(200, response.statusCode());
        assertEquals("{\"name\":\"lodash\"}", response.body());
        assertEquals("/lodash", upstreamPath.get());
        assertNull(upstreamAuthHeader.get());
    }

    @Test
    void aPublishPutStreamsTheBodyThrough() throws Exception {
        AtomicReference<String> upstreamBody = new AtomicReference<>();
        AtomicReference<HttpMethod> upstreamMethod = new AtomicReference<>();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    upstreamMethod.set(request.method());
                    request.bodyHandler(body -> {
                        upstreamBody.set(body.toString());
                        request.response().setStatusCode(201).end();
                    });
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                "{\"name\":\"my-pkg\"}");

        assertEquals(201, response.statusCode());
        assertEquals(HttpMethod.PUT, upstreamMethod.get());
        assertEquals("{\"name\":\"my-pkg\"}", upstreamBody.get());
    }

    /**
     * Confirmed against the exact pinned Verdaccio image that
     * republishing a just-published, byte-identical tarball comes back {@code 409}, never a
     * success, unlike real AWS CodeArtifact's own documented idempotent-republish contract (same
     * rule Maven and PyPI already implement). Verdaccio must never see this PUT at all: the
     * preflight has to confirm the match and respond itself before ever reaching the backend.
     */
    @Test
    void aRepublishOfByteIdenticalContentShortCircuitsWithoutReachingTheBackend() throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(500).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        givenStoredVersion(verdaccioClient, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, Map.of());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content));

        assertEquals(200, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * Same finding, the other required half: a version that already exists but with genuinely
     * different content must still reach the backend and fail the way Verdaccio's own (correctly
     * strict) check says it should, not be silently treated the same as the identical-content case.
     */
    @Test
    void aRepublishOfDifferentContentStillForwardsToTheBackendAndItsConflictResponseWins() throws Exception {
        byte[] existingContent = "old tarball bytes".getBytes(StandardCharsets.UTF_8);
        byte[] newContent = "new tarball bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(409).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        givenStoredVersion(verdaccioClient, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", existingContent, Map.of());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", newContent));

        assertEquals(409, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * The non-republish baseline: a version Verdaccio has never seen before must always reach the
     * backend, same as today, since there is nothing yet to compare against.
     */
    @Test
    void aPublishOfAGenuinelyNewVersionStillForwardsToTheBackend() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(201, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * The forwarded publish adds a routing-context end handler, which replaces any handler set on
     * the response itself. The request's own release must survive that, or the repository keeps an
     * active sidecar use forever and its Verdaccio container outlives DeleteRepository, reset and
     * shutdown.
     */
    @Test
    void aForwardedPublishEndsItsSidecarUse() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(201).end())
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(201, response.statusCode());
        verify(verdaccioClient).beginUse(NPM_REPOSITORY_ID);
        verify(verdaccioClient, timeout(2000)).endUse(NPM_REPOSITORY_ID);
    }

    /**
     * Qodo review finding: a real npm publish that republishes a coordinate an earlier
     * updatePackageVersionsStatus/disposePackageVersions call left Archived or Disposed must not
     * leave that override standing over the fresh content this publish just forwarded.
     */
    @Test
    void aPublishOfANewVersionClearsAnyStaleStatusOverrideForThatVersion() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(201).end())
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(201, response.statusCode());
        verify(service).forgetContainerBackedStatusOverrideIfUnchanged(eq("us-east-1"), eq(DOMAIN),
                eq("000000000000"), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"), isNull());
    }

    /**
     * hectorvent's review of this PR: the fix above only cleared a stale Archived/Disposed
     * override after Verdaccio had already accepted the republished content, which the User
     * Guide rules out unconditionally for both statuses. The publish must now be refused before it
     * ever reaches Verdaccio.
     */
    @Test
    void aPublishToAnArchivedOrDisposedVersionIsRejectedWithoutForwarding() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Archived "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(eq("us-east-1"), eq(DOMAIN),
                        eq("000000000000"), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
        verify(service, never()).forgetContainerBackedStatusOverrideIfUnchanged(any(), any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    /**
     * A {@code versions} key sent twice is the second one to Verdaccio's {@code JSON.parse}, so the version it stores
     * is the one the Archived check runs on, not a document Floci declines to scan and forwards unchecked.
     */
    @Test
    void aPublishWhoseDuplicatedVersionsKeyNamesAnArchivedVersionIsRefused() throws Exception {
        AtomicBoolean upstreamReceivedPut = new AtomicBoolean();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CodeArtifactService service = resolvingService();
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Archived "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(eq("us-east-1"), eq(DOMAIN),
                        eq("000000000000"), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);
        String envelope = npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                "fresh bytes".getBytes(StandardCharsets.UTF_8))
                .replaceFirst("\\{\"name\":\"my-pkg\",", "{\"name\":\"my-pkg\",\"versions\":{\"0.0.1\":{}},");

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                envelope);

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * JSON Verdaccio parses but in a shape the scan cannot read, such as a duplicated key whose earlier value is of
     * another type, could still store a version, so it is refused rather than forwarded without any check.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"versions\":null,",
            "{\"dist-tags\":{\"latest\":[\"1.0.0\"]},",
            "{\"_attachments\":5,\"name\":5,"})
    void aPublishInAShapeTheScanCannotReadIsRefusedRatherThanForwarded(String prefix) throws Exception {
        AtomicBoolean upstreamReceivedPut = new AtomicBoolean();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CodeArtifactService service = resolvingService();
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);
        String envelope = prefix + npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                "fresh bytes".getBytes(StandardCharsets.UTF_8)).substring(1);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                envelope);

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * Issue #7116: a package whose origin configuration sets publish:BLOCK refuses an npm publish
     * the way PublishPackageVersion already refuses it for the generic format, ahead of the
     * byte-identical shortcut: Verdaccio already holds this exact tarball, which would otherwise
     * answer 200 without forwarding.
     */
    @Test
    void aByteIdenticalRepublishToAPackageWhoseOriginConfigurationBlocksPublishIsRefused() throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = blockedPublishService(null, "my-pkg");
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        givenStoredVersion(verdaccioClient, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, Map.of());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content));

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * The restriction needs nothing from the envelope, so a body too malformed to scan (which is
     * otherwise forwarded unchanged for Verdaccio to reject) is refused too, scoped package
     * included.
     */
    @Test
    void anUnscannablePublishToAScopedPackageWhoseOriginConfigurationBlocksPublishIsRefused() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = blockedPublishService("scope", "my-pkg");
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/@scope%2fmy-pkg",
                "good-token", "{not json");

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * Issue #7439: a scoped publish may name its package with a literal slash ({@code PUT
     * /@scope/name}, the shape VerdaccioSidecarClient itself publishes with) instead of {@code
     * %2F}. It is the same publish, so a blocked package refuses it the same way.
     */
    @Test
    void aLiteralSlashScopedPublishToABlockedPackageIsRefused() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = blockedPublishService("scope", "my-pkg");
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/@scope/my-pkg", "good-token",
                npmPublishEnvelope("@scope/my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * Issue #7439: the literal slash form reaches the Archived/Disposed guard too.
     */
    @Test
    void aLiteralSlashScopedPublishToAnArchivedVersionIsRefused() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Archived "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(eq("us-east-1"), eq(DOMAIN),
                        eq("000000000000"), eq(REPOSITORY), eq("npm"), eq("scope"), eq("my-pkg"), eq("1.0.0"));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/@scope/my-pkg", "good-token",
                npmPublishEnvelope("@scope/my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * An allowed literal slash publish still reaches Verdaccio at the path the client sent, and
     * its bytes are counted under the scope and name that path carries.
     */
    @Test
    void aLiteralSlashScopedPublishIsForwardedAsSentAndAccountedUnderItsScope() throws Exception {
        AtomicReference<String> upstreamPutPath = new AtomicReference<>();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamPutPath.set(request.path());
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/@scope/my-pkg", "good-token",
                npmPublishEnvelope("@scope/my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(201, response.statusCode());
        assertEquals("/@scope/my-pkg", upstreamPutPath.get());
        verify(service, timeout(2000)).recordContainerBackedAssetBytes(eq("us-east-1"), eq(DOMAIN),
                eq("000000000000"), eq(REPOSITORY), eq("npm"), eq("scope"), eq("my-pkg"), anyLong(), anyLong());
    }

    /**
     * Only the bare scoped package path is a publish: a dist-tag update to a blocked package is a
     * multi-segment {@code /-/package/...} PUT and is still proxied as before.
     */
    @Test
    void aDistTagPutToABlockedPackageIsStillProxied() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = blockedPublishService("scope", "my-pkg");
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY
                + "/-/package/@scope%2fmy-pkg/dist-tags/latest", "good-token", "\"1.0.0\"");

        assertEquals(201, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * Each write Verdaccio stores a publish from is refused for a blocked package, under the package Verdaccio files
     * it under: a document at its revision, a tarball sent on its own, and a name with an encoded scope mark or an
     * encoded character, which the refusal carries as JSON.
     */
    @ParameterizedTest
    @CsvSource(textBlock = """
            /my-pkg/-rev/3-abc,                       ,      my-pkg
            /my-pkg/-/my-pkg-1.0.0.tgz/-rev/3-abc,    ,      my-pkg
            /%40scope/my-pkg,                         scope, my-pkg
            /my%2Dpkg,                                ,      my-pkg
            /my%22pkg,                                ,      my"pkg
            """)
    void aPublishToABlockedPackageIsRefusedOnEachPathVerdaccioStoresOneFrom(String rest, String namespace,
                                                                          String name) throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = blockedPublishService(namespace, name);
        startDataPlane(service, verdaccioClientFor(upstream));

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + rest, "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(409, response.statusCode(), rest);
        assertEquals(false, upstreamReceivedPut.get(), rest);
        assertTrue(JSON.readTree(response.body()).path("reason").asString().contains("'" + name + "'"), rest);
    }

    /** A document at its revision that attaches a tarball publishes that version, so it is counted as one. */
    @Test
    void aPublishAtItsRevisionIsCountedAndClearsTheVersionsStaleStatus() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = resolvingService();
        startDataPlane(service, verdaccioClientFor(upstream));

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg/-rev/3-abc",
                "good-token", npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(201, response.statusCode());
        verify(service).recordContainerBackedAssetBytes(eq("us-east-1"), eq(DOMAIN), eq("000000000000"),
                eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq(11L), anyLong());
        verify(service).forgetContainerBackedStatusOverrideIfUnchanged(eq("us-east-1"), eq(DOMAIN),
                eq("000000000000"), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"), isNull());
    }

    /**
     * A document that attaches no tarball publishes no version ({@code npm deprecate}, or a version's removal at its
     * revision), so a version it lists is neither refused for its status nor has that status or its readme changed,
     * a readme too long for the strict scan included.
     */
    @ParameterizedTest
    @CsvSource({"/my-pkg, 5", "/my-pkg/-rev/3-abc, 5", "/my-pkg, 1000001"})
    void aDocumentWithoutATarballLeavesTheVersionsItListsAlone(String rest, int readmeLength) throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = resolvingService();
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Archived "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(any(), any(), any(), any(), any(),
                        any(), any(), any());
        startDataPlane(service, verdaccioClientFor(upstream));

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + rest, "good-token",
                "{\"name\":\"my-pkg\",\"versions\":{\"1.0.0\":{\"name\":\"my-pkg\",\"version\":\"1.0.0\","
                        + "\"deprecated\":\"use 2.0.0\",\"readme\":\"" + "x".repeat(readmeLength)
                        + "\"}},\"_attachments\":{}}");

        assertEquals(201, response.statusCode(), rest);
        assertEquals(true, upstreamReceivedPut.get(), rest);
        verify(service, never()).forgetContainerBackedStatusOverrideIfUnchanged(any(), any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(service, never()).recordPublishedPackageVersionReadme(any(), any(), any(), any(), any(), any(), any(),
                any(), any(), anyLong());
    }

    /**
     * A tarball sent on its own adds no version, so its body is not read as a package document, even one shaped
     * like a publish: nothing is counted and no version's status is checked or cleared.
     */
    @Test
    void aTarballSentOnItsOwnIsForwardedWithoutBookingAVersion() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        CodeArtifactService service = resolvingService();
        startDataPlane(service, verdaccioClientFor(upstream));

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY
                + "/my-pkg/-/my-pkg-1.0.0.tgz/-rev/3-abc", "good-token", npmPublishEnvelope("my-pkg", "1.0.0",
                        "my-pkg-1.0.0.tgz", "fresh bytes".getBytes(StandardCharsets.UTF_8)));

        assertEquals(201, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
        verify(service).requireContainerBackedPackagePublishAllowed(eq("us-east-1"), eq(DOMAIN), eq("000000000000"),
                eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"));
        verify(service, never()).requireContainerBackedVersionNotArchivedOrDisposed(any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(service, never()).recordContainerBackedAssetBytes(any(), any(), any(), any(), any(), any(), any(),
                anyLong(), anyLong());
        verify(service, never()).forgetContainerBackedStatusOverrideIfUnchanged(any(), any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    /**
     * A document at its revision is never answered as a byte-identical republish: Verdaccio rewrites the package as it
     * says, removing the versions it omits, which a stored copy of its one attachment does not show was done.
     */
    @Test
    void aByteIdenticalDocumentAtItsRevisionStillReachesVerdaccio() throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = startUpstreamRecordingPuts(upstreamReceivedPut);
        VerdaccioSidecarClient verdaccioClient = verdaccioClientFor(upstream);
        givenStoredVersion(verdaccioClient, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, Map.of());
        startDataPlane(resolvingService(), verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg/-rev/3-abc",
                "good-token", npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content));

        assertEquals(201, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * A tarball sent on its own is streamed, not spooled, so it takes no publish slot: it reaches Verdaccio whole while
     * every slot is held by a document still being checked.
     */
    @Test
    void aTarballSentOnItsOwnIsStreamedWithoutWaitingForAPublishSlot() throws Exception {
        String envelope = npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                "fresh bytes".getBytes(StandardCharsets.UTF_8));
        AtomicReference<String> tarballBody = new AtomicReference<>();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.bodyHandler(body -> {
                    if (request.path().contains("/-/")) {
                        tarballBody.set(body.toString());
                    }
                    request.response().setStatusCode(201).end();
                }))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        VerdaccioSidecarClient verdaccioClient = verdaccioClientFor(upstream);
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        when(verdaccioClient.fetchPackageDocument(anyString(), isNull(), eq("my-pkg"))).thenAnswer(invocation -> {
            entered.countDown();
            release.await(30, TimeUnit.SECONDS);
            return Optional.empty();
        });
        startDataPlane(resolvingService(), verdaccioClient);

        String path = "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg";
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<CompletableFuture<HttpResponse>> held = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                held.add(CompletableFuture.supplyAsync(() -> putUnchecked(path, envelope), pool));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));

            HttpResponse response = put(path + "/-/my-pkg-1.0.0.tgz/-rev/3-abc", "good-token", "tarball bytes");

            assertEquals(201, response.statusCode());
            assertEquals("tarball bytes", tarballBody.get());
            release.countDown();
            for (CompletableFuture<HttpResponse> document : held) {
                assertEquals(201, document.get(10, TimeUnit.SECONDS).statusCode());
            }
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    /** A service that resolves the test's token and repository, and refuses nothing. */
    private static CodeArtifactService resolvingService() {
        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        return service;
    }

    private static VerdaccioSidecarClient verdaccioClientFor(HttpServer backend) {
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + backend.actualPort());
        return verdaccioClient;
    }

    private HttpServer startUpstreamRecordingPuts(AtomicReference<Boolean> receivedPut) throws Exception {
        return vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        receivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    private static CodeArtifactService blockedPublishService(String namespace, String packageName) {
        CodeArtifactService service = resolvingService();
        doThrow(new AwsException("ConflictException", "Package '" + packageName + "' cannot be published because "
                + "its origin configuration blocks direct publish.", 409))
                .when(service).requireContainerBackedPackagePublishAllowed(eq("us-east-1"), eq(DOMAIN),
                        eq("000000000000"), eq(REPOSITORY), eq("npm"), eq(namespace), eq(packageName));
        return service;
    }

    /**
     * Raised by Greptile's review: a real publish whose per-version {@code readme} exceeds
     * {@code NpmPublishEnvelopeScanner}'s own stricter 1,000,000-character limit makes {@code
     * checkRepublish}'s primary scan throw, the one case that used to forward unconditionally
     * with no guard having run at all (nothing before this fix recovered the version names any
     * other way). The lenient fallback scan must still let the guard see this exact version and
     * refuse it, the same as a normal publish envelope already does.
     */
    @Test
    void aPublishWhoseReadmeOverflowsTheStrictScanStillRunsTheGuard() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Disposed "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(eq("us-east-1"), eq(DOMAIN),
                        eq("000000000000"), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        byte[] content = "fresh bytes".getBytes(StandardCharsets.UTF_8);
        String oversizedReadme = "x".repeat(1_000_001);
        String envelope = npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, null,
                "\"readme\":\"" + oversizedReadme + "\"");

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                envelope);

        assertEquals(409, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * Raised by Greptile's review of the fix above: the guard passing is not the whole story.
     * {@link CodeArtifactNpmDataPlane#forwardSpooled}'s own post-write bookkeeping, including the
     * override-clearing call that undoes a concurrent dispose racing this exact write (see
     * {@code CodeArtifactService#forgetContainerBackedStatusOverrideIfUnchanged}'s own javadoc),
     * keys entirely off {@code readmeByVersion}. An earlier version of this fix left that map
     * empty for the oversized-readme fallback, which let the guard run but then skipped every one
     * of those for whichever version it let through, the exact gap a concurrent dispose could
     * still exploit afterward. This version's own forward must still reach that bookkeeping.
     */
    @Test
    void aPublishWhoseReadmeOverflowsTheStrictScanStillRunsPostWriteBookkeeping() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(201).end())
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        byte[] content = "fresh bytes".getBytes(StandardCharsets.UTF_8);
        String oversizedReadme = "x".repeat(1_000_001);
        String envelope = npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, null,
                "\"readme\":\"" + oversizedReadme + "\"");

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                envelope);

        assertEquals(201, response.statusCode());
        verify(service).forgetContainerBackedStatusOverrideIfUnchanged(eq("us-east-1"), eq(DOMAIN),
                eq("000000000000"), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"), isNull());
    }

    /**
     * The identity used to look up an existing match comes from the URL the publish was sent to,
     * not the envelope's own {@code name} field. A mismatched body must not be checked against
     * another package's stored copy; the stub here holds a match for that other package, and the
     * PUT must still reach the backend.
     */
    @Test
    void aPublishEnvelopeNameThatDisagreesWithTheUrlIsNotTreatedAsAConfirmableRepublish() throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        // A match exists for "other-pkg", the envelope's own (wrong) name, but the URL is
        // publishing to "my-pkg": this must never be consulted for this request at all.
        givenStoredVersion(verdaccioClient, null, "other-pkg", "1.0.0", "other-pkg-1.0.0.tgz", content, Map.of());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("other-pkg", "1.0.0", "other-pkg-1.0.0.tgz", content));

        assertEquals(201, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * Confirms the URL-derived identity {@link #aPublishEnvelopeNameThatDisagreesWithTheUrlIsNotTreatedAsAConfirmableRepublish}
     * relies on actually decodes a scoped package's {@code %2F} correctly: the scope separator
     * arrives percent-encoded in the URL (Netty leaves it that way specifically so it is never
     * confused with a real path separator), so this exercises the one, targeted decode that
     * undoes it.
     */
    @Test
    void aRepublishOfAScopedPackageWithByteIdenticalContentShortCircuitsWithoutReachingTheBackend() throws Exception {
        byte[] content = "scoped tarball bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(500).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        givenStoredVersion(verdaccioClient, "myscope", "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, Map.of());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/@myscope%2Fmy-pkg",
                "good-token", npmPublishEnvelope("@myscope/my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content));

        assertEquals(200, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    /**
     * The metadata can claim an integrity the stored bytes do not have, for instance a tarball that
     * was damaged or lost behind an intact packument. The retry must not be acknowledged on that claim.
     */
    @Test
    void aRepublishWhoseStoredTarballDoesNotHashToItsIntegrityFallsThroughToTheBackend() throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(409).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        givenStoredVersion(verdaccioClient, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, Map.of());
        when(verdaccioClient.storedTarballIntegrity(anyString(), isNull(), eq("my-pkg"), eq("my-pkg-1.0.0.tgz")))
                .thenReturn(Optional.of("sha512-" + Base64.getEncoder().encodeToString(new byte[64])));
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content));

        assertEquals(409, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * Every "can't confirm an identical republish" path must fall through to the real backend
     * rather than short-circuit: malformed JSON, a version whose tarball has no matching attachment,
     * and a sidecar lookup that fails outright.
     */
    @Test
    void aPublishThatCannotBeConfirmedAsARepublishFallsThroughToTheBackend() throws Exception {
        assertForwardedWhenNotConfirmable("not json at all", verdaccioClient -> { });
    }

    @Test
    void aPublishWhoseVersionHasNoMatchingAttachmentFallsThroughToTheBackend() throws Exception {
        String envelopeWithoutAttachment = "{\"name\":\"my-pkg\",\"versions\":{\"1.0.0\":{\"name\":\"my-pkg\","
                + "\"version\":\"1.0.0\",\"dist\":{\"tarball\":\"http://ignored/my-pkg-1.0.0.tgz\"}}},"
                + "\"_attachments\":{}}";
        assertForwardedWhenNotConfirmable(envelopeWithoutAttachment, verdaccioClient ->
                givenStoredVersion(verdaccioClient, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", new byte[0],
                        Map.of()));
    }

    @Test
    void aPublishWhoseSidecarLookupFailsFallsThroughToTheBackend() throws Exception {
        assertForwardedWhenNotConfirmable(
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz",
                        "tarball bytes".getBytes(StandardCharsets.UTF_8)),
                verdaccioClient -> when(verdaccioClient.fetchPackageDocument(anyString(), isNull(), eq("my-pkg")))
                        .thenThrow(new IllegalStateException("sidecar unreachable")));
    }

    private void assertForwardedWhenNotConfirmable(String body, Consumer<VerdaccioSidecarClient> arrange)
            throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(201).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        arrange.accept(verdaccioClient);
        startDataPlane(service, verdaccioClient);

        HttpResponse response = put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token", body);

        assertEquals(201, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * Arranges a package that already exists on the backend: its metadata document (with
     * {@code storedTags} and one version whose tarball is {@code filename}) and that tarball's bytes.
     */
    private static void givenStoredVersion(VerdaccioSidecarClient verdaccioClient, String namespace, String name,
            String version, String filename, byte[] storedContent, Map<String, String> storedTags) {
        when(verdaccioClient.fetchPackageDocument(anyString(), eq(namespace), eq(name)))
                .thenReturn(Optional.of(storedDocument(name, version, filename, storedContent, storedTags)));
        when(verdaccioClient.storedTarballIntegrity(anyString(), eq(namespace), eq(name), eq(filename)))
                .thenReturn(Optional.of(npmIntegrity(storedContent)));
    }

    /**
     * A publish far beyond any in-memory size still gets the idempotent answer: the envelope is
     * spooled and hashed as a stream, so its size never has to fit on heap.
     */
    @Test
    void aLargeIdenticalRepublishIsStillConfirmedAsIdempotent() throws Exception {
        byte[] content = new byte[70 * 1024 * 1024];
        new Random(11).nextBytes(content);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(409).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        givenStoredVersion(verdaccioClient, null, "big-pkg", "1.0.0", "big-pkg-1.0.0.tgz", content, Map.of());
        startDataPlane(service, verdaccioClient);

        // This streams roughly 94 MiB through HTTP and disk before hashing it. Its correctness
        // assertion needs a separate deadline from the small routing requests on a busy runner.
        HttpResponse response = request(HttpMethod.PUT,
                "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/big-pkg", "good-token",
                npmPublishEnvelope("big-pkg", "1.0.0", "big-pkg-1.0.0.tgz", content), null, 30);

        assertEquals(200, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    private static ObjectNode storedDocument(String name, String version, String filename, byte[] content,
            Map<String, String> storedTags) {
        ObjectNode document = JSON.createObjectNode();
        document.put("name", name);
        ObjectNode tags = document.putObject("dist-tags");
        storedTags.forEach(tags::put);
        ObjectNode dist = document.putObject("versions").putObject(version).putObject("dist");
        dist.put("tarball", "http://ignored/" + filename);
        dist.put("integrity", npmIntegrity(content));
        return document;
    }

    private HttpResponse putUnchecked(String path, String body) {
        try {
            return put(path, "good-token", body);
        } catch (Exception e) {
            throw new CompletionException(e);
        }
    }

    /**
     * Four publishes hold their preflight permits while blocked in the sidecar lookup. A fifth
     * identical publish must wait for one rather than bypass the check: bypassing would send it
     * straight to Verdaccio, which answers 409 for an existing version, so the same republish would
     * succeed or fail depending on load. The upstream answers 409 so that a bypass would show up.
     */
    @Test
    void aPublishArrivingWhilePreflightsAreFullWaitsForAPermitInsteadOfBypassingTheCheck() throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        String envelope = npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content);
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(409).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        ObjectNode document = storedDocument("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, Map.of());
        when(verdaccioClient.storedTarballIntegrity(anyString(), isNull(), eq("my-pkg"), eq("my-pkg-1.0.0.tgz")))
                .thenReturn(Optional.of(npmIntegrity(content)));
        when(verdaccioClient.fetchPackageDocument(anyString(), isNull(), eq("my-pkg"))).thenAnswer(invocation -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            return Optional.of(document);
        });
        startDataPlane(service, verdaccioClient);

        String path = "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg";
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            List<CompletableFuture<HttpResponse>> held = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                held.add(CompletableFuture.supplyAsync(() -> putUnchecked(path, envelope), pool));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            CompletableFuture<HttpResponse> overflow = CompletableFuture.supplyAsync(
                    () -> putUnchecked(path, envelope), pool);

            assertThrows(TimeoutException.class, () -> overflow.get(300, TimeUnit.MILLISECONDS));
            release.countDown();

            for (CompletableFuture<HttpResponse> response : held) {
                assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode());
            }
            assertEquals(200, overflow.get(10, TimeUnit.SECONDS).statusCode());
            assertEquals(false, upstreamReceivedPut.get());
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    void aQueuedPublishReleasesItsUseWhenTheClientDisconnects() throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        String envelope = npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content);
        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:1");
        CountDownLatch entered = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        ObjectNode document = storedDocument("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, Map.of());
        when(verdaccioClient.fetchPackageDocument(anyString(), isNull(), eq("my-pkg"))).thenAnswer(call -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return Optional.of(document);
        });
        when(verdaccioClient.storedTarballIntegrity(anyString(), isNull(), eq("my-pkg"),
                eq("my-pkg-1.0.0.tgz"))).thenReturn(Optional.of(npmIntegrity(content)));
        startDataPlane(service, verdaccioClient);

        String path = "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg";
        ExecutorService executor = Executors.newFixedThreadPool(4);
        try {
            List<CompletableFuture<HttpResponse>> held = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                held.add(CompletableFuture.supplyAsync(() -> putUnchecked(path, envelope), executor));
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            RequestOptions options = new RequestOptions().setHost("127.0.0.1").setPort(dataPlane.actualPort())
                    .setMethod(HttpMethod.PUT).setURI(path);
            HttpClientRequest queued = client.request(options).toCompletionStage().toCompletableFuture()
                    .get(2, TimeUnit.SECONDS);
            queued.putHeader("Authorization", "Bearer good-token");
            queued.send(envelope);
            verify(verdaccioClient, timeout(5_000).times(5)).beginUse(NPM_REPOSITORY_ID);
            queued.reset();
            verify(verdaccioClient, timeout(5_000)).endUse(NPM_REPOSITORY_ID);

            release.countDown();
            for (CompletableFuture<HttpResponse> response : held) {
                assertEquals(200, response.get(10, TimeUnit.SECONDS).statusCode());
            }
            verify(verdaccioClient, timeout(5_000).times(5)).endUse(NPM_REPOSITORY_ID);
        } finally {
            release.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Republishes byte-identical content whose envelope sends {@code distTagsJson}, against a
     * package whose tags Verdaccio already has as {@code storedTags}. The backend always answers 409
     * so a fall-through is visible as that response, and a short-circuit as no PUT reaching it.
     */
    private HttpResponse republishWithDistTags(String distTagsJson, Map<String, String> storedTags,
            AtomicReference<Boolean> upstreamReceivedPut) throws Exception {
        byte[] content = "tarball bytes".getBytes(StandardCharsets.UTF_8);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.PUT) {
                        upstreamReceivedPut.set(true);
                    }
                    request.response().setStatusCode(409).end();
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        givenStoredVersion(verdaccioClient, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, storedTags);
        startDataPlane(service, verdaccioClient);

        return put("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                npmPublishEnvelope("my-pkg", "1.0.0", "my-pkg-1.0.0.tgz", content, distTagsJson));
    }

    @Test
    void aRepublishWhoseTagsAlreadyPointWhereItSendsThemStillShortCircuits() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        HttpResponse response = republishWithDistTags("{\"latest\":\"1.0.0\"}", Map.of("latest", "1.0.0"),
                upstreamReceivedPut);

        assertEquals(200, response.statusCode());
        assertEquals(false, upstreamReceivedPut.get());
    }

    @Test
    void aRepublishThatWouldMoveATagToAnotherVersionFallsThroughToTheBackend() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        HttpResponse response = republishWithDistTags("{\"latest\":\"1.0.0\"}", Map.of("latest", "0.9.0"),
                upstreamReceivedPut);

        assertEquals(409, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    @Test
    void aRepublishThatAddsATagTheServerDoesNotHaveYetFallsThroughToTheBackend() throws Exception {
        AtomicReference<Boolean> upstreamReceivedPut = new AtomicReference<>(false);
        HttpResponse response = republishWithDistTags("{\"beta\":\"1.0.0\"}", Map.of("latest", "1.0.0"),
                upstreamReceivedPut);

        assertEquals(409, response.statusCode());
        assertEquals(true, upstreamReceivedPut.get());
    }

    /**
     * Closes 10-NATIVE-STATUS for npm: a plain {@code npm install} download of a tarball whose
     * version this service has Archived must 404 without ever reaching Verdaccio, the same way a
     * publish to that coordinate is already refused above.
     */
    @Test
    void aTarballDownloadOfAnArchivedVersionIsBlockedWithoutForwarding() throws Exception {
        AtomicReference<Boolean> upstreamReceivedGet = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.GET) {
                        upstreamReceivedGet.set(true);
                    }
                    request.response().setStatusCode(200).end("tarball bytes");
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        doReturn(Map.of("1.0.0", new Object())).when(service).containerBackedOverridesForPackage(
                eq("000000000000"), eq("us-east-1"), eq(DOMAIN), eq(REPOSITORY), eq("npm"), isNull(),
                eq("my-pkg"));
        doThrow(new AwsException("ResourceNotFoundException", "Package version '1.0.0' was not found.", 404))
                .when(service).requireContainerBackedVersionDownloadable(eq("000000000000"), eq("us-east-1"),
                        eq(DOMAIN), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"),
                        eq(NPM_REPOSITORY_ID));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        when(verdaccioClient.versionForTarballFilename(eq(NPM_REPOSITORY_ID), eq(DOMAIN), eq(REPOSITORY), isNull(),
                eq("my-pkg"), eq("my-pkg-1.0.0.tgz"))).thenReturn(Optional.of("1.0.0"));
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg/-/my-pkg-1.0.0.tgz",
                "good-token");

        assertEquals(404, response.statusCode());
        assertEquals(false, upstreamReceivedGet.get());
    }

    /**
     * Raised by Greptile's review: a real npm {@code dist.tarball} filename is not required to
     * embed its version at all, so this must resolve the real coordinate against Verdaccio's own
     * packument, not by stripping a {@code <packageName>-<version>.tgz} shape out of the filename
     * text. A tarball literally named {@code bundle.tgz} for version {@code 1.0.0} must still be
     * blocked once that version is Archived.
     */
    @Test
    void aTarballDownloadWhoseFilenameDoesNotEmbedItsVersionIsStillBlockedWhenArchived() throws Exception {
        AtomicReference<Boolean> upstreamReceivedGet = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    if (request.method() == HttpMethod.GET) {
                        upstreamReceivedGet.set(true);
                    }
                    request.response().setStatusCode(200).end("tarball bytes");
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        doReturn(Map.of("1.0.0", new Object())).when(service).containerBackedOverridesForPackage(
                eq("000000000000"), eq("us-east-1"), eq(DOMAIN), eq(REPOSITORY), eq("npm"), isNull(),
                eq("my-pkg"));
        doThrow(new AwsException("ResourceNotFoundException", "Package version '1.0.0' was not found.", 404))
                .when(service).requireContainerBackedVersionDownloadable(eq("000000000000"), eq("us-east-1"),
                        eq(DOMAIN), eq(REPOSITORY), eq("npm"), isNull(), eq("my-pkg"), eq("1.0.0"),
                        eq(NPM_REPOSITORY_ID));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        when(verdaccioClient.versionForTarballFilename(eq(NPM_REPOSITORY_ID), eq(DOMAIN), eq(REPOSITORY), isNull(),
                eq("my-pkg"), eq("bundle.tgz"))).thenReturn(Optional.of("1.0.0"));
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg/-/bundle.tgz",
                "good-token");

        assertEquals(404, response.statusCode());
        assertEquals(false, upstreamReceivedGet.get());
    }

    /**
     * The scope has to be decoded off the path and passed through as the namespace before the
     * check even runs, the same decoding {@link CodeArtifactNpmDataPlane#packageWrite} applies to
     * a publish; an unarchived version still proxies through once the check passes.
     */
    @Test
    void aTarballDownloadOfAScopedPackageParsesTheNamespaceBeforeCheckingTheOverride() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("tarball bytes"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        doReturn(Map.of("1.0.0", new Object())).when(service).containerBackedOverridesForPackage(
                eq("000000000000"), eq("us-east-1"), eq(DOMAIN), eq(REPOSITORY), eq("npm"), eq("myscope"),
                eq("my-pkg"));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        when(verdaccioClient.versionForTarballFilename(eq(NPM_REPOSITORY_ID), eq(DOMAIN), eq(REPOSITORY),
                eq("myscope"), eq("my-pkg"), eq("my-pkg-1.0.0.tgz"))).thenReturn(Optional.of("1.0.0"));
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY
                + "/@myscope%2fmy-pkg/-/my-pkg-1.0.0.tgz", "good-token");

        assertEquals(200, response.statusCode());
        verify(service).requireContainerBackedVersionDownloadable(eq("000000000000"), eq("us-east-1"), eq(DOMAIN),
                eq(REPOSITORY), eq("npm"), eq("myscope"), eq("my-pkg"), eq("1.0.0"), eq(NPM_REPOSITORY_ID));
    }

    /**
     * Verdaccio rewrites a {@code /%40} to {@code /@}, takes a scoped package's literal slash, decodes the package and
     * the filename, and ignores one trailing slash, so each of these paths serves the Archived version's tarball and
     * each is refused the same way.
     */
    @ParameterizedTest
    @CsvSource(textBlock = """
            /my%2Dpkg/-/my-pkg-1.0.0.tgz,                 ,
            /my-pkg/-/my-pkg-1.0.0%2Etgz,                 ,
            /my-pkg/-/my-pkg-1.0.0.tgz/,                  ,
            /%40myscope/my-pkg/-/my-pkg-1.0.0.tgz,        myscope
            /@myscope/my-pkg/-/my-pkg-1.0.0.tgz,          myscope
            /@myscope%2Fmy-pkg/-/my-pkg-1.0.0.tgz,        myscope
            """)
    void aTarballDownloadOfAnArchivedVersionIsBlockedOnEachPathVerdaccioServesItFrom(String rest, String namespace)
            throws Exception {
        AtomicBoolean upstreamReceivedGet = new AtomicBoolean();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    upstreamReceivedGet.set(true);
                    request.response().setStatusCode(200).end("tarball bytes");
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = resolvingService();
        doReturn(Map.of("1.0.0", new Object())).when(service).containerBackedOverridesForPackage(
                eq("000000000000"), eq("us-east-1"), eq(DOMAIN), eq(REPOSITORY), eq("npm"), eq(namespace),
                eq("my-pkg"));
        doThrow(new AwsException("ResourceNotFoundException", "Package version '1.0.0' was not found.", 404))
                .when(service).requireContainerBackedVersionDownloadable(eq("000000000000"), eq("us-east-1"),
                        eq(DOMAIN), eq(REPOSITORY), eq("npm"), eq(namespace), eq("my-pkg"), eq("1.0.0"),
                        eq(NPM_REPOSITORY_ID));
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        when(verdaccioClient.packageVersionExists(eq(NPM_REPOSITORY_ID), eq(DOMAIN), eq(REPOSITORY), eq(namespace),
                eq("my-pkg"), eq("1.0.0"))).thenReturn(true);
        when(verdaccioClient.versionForTarballFilename(eq(NPM_REPOSITORY_ID), eq(DOMAIN), eq(REPOSITORY),
                eq(namespace), eq("my-pkg"), eq("my-pkg-1.0.0.tgz"))).thenReturn(Optional.of("1.0.0"));
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + rest, "good-token");

        assertEquals(404, response.statusCode());
        assertEquals(false, upstreamReceivedGet.get());
    }

    /**
     * Guards against the marker detection over-triggering: a plain packument fetch (no {@code /-/}
     * in the path at all) must never reach the download guard, the same way {@link
     * CodeArtifactNpmDataPlane#nativeUnpublishTarget} only matches its own {@code /-rev/} marker
     * and leaves every other shape alone.
     */
    @Test
    void aPlainPackageMetadataGetNeverConsultsTheDownloadGuard() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("{}"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token");

        assertEquals(200, response.statusCode());
        verify(service, never()).requireContainerBackedVersionDownloadable(any(), any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    /**
     * {@link CodeArtifactNpmExternalConnectionImporter#mergedPackument} is only ever reached for
     * the exact bare-packument shape {@link #aPlainPackageMetadataGetNeverConsultsTheDownloadGuard}
     * already exercises against the download guard; here it actually has something to merge, and
     * the merged document is served directly, never reaching Verdaccio at all.
     */
    @Test
    void aBarePackumentGetServesTheExternalConnectionImportersMergedDocumentWithoutProxying() throws Exception {
        AtomicReference<Boolean> upstreamReceivedRequest = new AtomicReference<>(false);
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    upstreamReceivedRequest.set(true);
                    request.response().setStatusCode(200).end("{}");
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        ObjectNode merged = JSON.createObjectNode().put("name", "my-pkg");
        when(externalConnectionImporter.mergedPackument("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, null, "my-pkg", true)).thenReturn(Optional.of(merged));
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token");

        assertEquals(200, response.statusCode());
        assertEquals("application/json", response.headers().get("content-type"));
        assertEquals(merged, JSON.readTree(response.body()));
        assertEquals(false, upstreamReceivedRequest.get());
    }

    /**
     * The user guide's packages overview: an Unlisted or Archived version "is not included in the list of versions
     * returned to package managers", for npm the output of {@code npm view <package-name> versions}. A merged
     * packument leaves such a version out as Verdaccio's own does.
     */
    @Test
    void aMergedPackumentLeavesOutAVersionKeptOffPackageManagerLists() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("{}"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CodeArtifactService service = keepingVersion100OffTheLists(resolvingService());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        ObjectNode merged = (ObjectNode) JSON.readTree(LISTED_PACKUMENT);
        when(externalConnectionImporter.mergedPackument("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, null, "my-pkg", true)).thenReturn(Optional.of(merged));
        startDataPlane(service, verdaccioClientFor(upstream), externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token");

        assertEquals(200, response.statusCode());
        assertEquals(JSON.readTree(PACKUMENT_WITHOUT_1_0_0), JSON.readTree(response.body()));
    }

    /**
     * Verdaccio's packument leaves out a version kept off package manager lists the same way. Verdaccio is asked
     * for it whole and unencoded, and never for a not-modified answer, since the client's cached copy may predate
     * the status change; the validators of the document before are not passed on.
     */
    @Test
    void aProxiedPackumentLeavesOutAVersionKeptOffPackageManagerLists() throws Exception {
        AtomicReference<Map<String, String>> upstreamHeaders = new AtomicReference<>();
        upstream = packumentUpstream(upstreamHeaders, 200, LISTED_PACKUMENT);
        CodeArtifactService service = keepingVersion100OffTheLists(resolvingService());
        startDataPlane(service, verdaccioClientFor(upstream));

        HttpResponse response = requestWithHeaders(HttpMethod.GET,
                "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token", null,
                CONDITIONAL_GZIP_HEADERS, 6);

        assertEquals(200, response.statusCode());
        assertEquals(JSON.readTree(PACKUMENT_WITHOUT_1_0_0), JSON.readTree(response.body()));
        assertNull(response.headers().get("etag"));
        assertNull(response.headers().get("last-modified"));
        assertNull(upstreamHeaders.get().get("accept-encoding"));
        assertNull(upstreamHeaders.get().get("if-none-match"));
        assertNull(upstreamHeaders.get().get("if-modified-since"));
    }

    /**
     * npm unpublish and npm deprecate read the packument with {@code write=true} and send back a delete or a whole
     * revision built from the versions they read, so that read lists every version: left out, a hidden version
     * would be deleted with the package or dropped from the revision.
     */
    @Test
    void aWriteReadOfThePackumentListsEveryVersion() throws Exception {
        upstream = packumentUpstream(new AtomicReference<>(), 200, LISTED_PACKUMENT);
        startDataPlane(keepingVersion100OffTheLists(resolvingService()), verdaccioClientFor(upstream));

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg?write=true",
                "good-token");

        assertEquals(200, response.statusCode());
        assertEquals(LISTED_PACKUMENT, response.body());
    }

    /** A merge that fails falls back to Verdaccio's packument as it always did, the version still left out. */
    @Test
    void aFailedMergeStillLeavesTheVersionOutOfVerdacciosPackument() throws Exception {
        upstream = packumentUpstream(new AtomicReference<>(), 200, LISTED_PACKUMENT);
        CodeArtifactService service = keepingVersion100OffTheLists(resolvingService());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        when(externalConnectionImporter.mergedPackument("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, null, "my-pkg", true)).thenThrow(new IllegalStateException("registry down"));
        startDataPlane(service, verdaccioClientFor(upstream), externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token");

        assertEquals(200, response.statusCode());
        assertEquals(JSON.readTree(PACKUMENT_WITHOUT_1_0_0), JSON.readTree(response.body()));
    }

    /** A package with no version kept off the lists is streamed from Verdaccio as it always was, headers and all. */
    @Test
    void aPackumentWithNoVersionKeptOffTheListsIsProxiedUnchanged() throws Exception {
        AtomicReference<Map<String, String>> upstreamHeaders = new AtomicReference<>();
        upstream = packumentUpstream(upstreamHeaders, 200, LISTED_PACKUMENT);
        startDataPlane(resolvingService(), verdaccioClientFor(upstream));

        HttpResponse response = requestWithHeaders(HttpMethod.GET,
                "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token", null,
                CONDITIONAL_GZIP_HEADERS, 6);

        assertEquals(200, response.statusCode());
        assertEquals(LISTED_PACKUMENT, response.body());
        assertEquals("\"before\"", response.headers().get("etag"));
        assertEquals("\"before\"", upstreamHeaders.get().get("if-none-match"));
        assertEquals("gzip", upstreamHeaders.get().get("accept-encoding"));
    }

    /**
     * Only a {@code 200} packument is rewritten: any other answer is passed on as Verdaccio gave it, and a {@code
     * 200} body that is not a JSON object is refused with {@code 502}, as it cannot be shown to leave the version
     * out.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "503|busy|503|busy",
            "200|not json|502|",
            "200|[]|502|"})
    void aPackumentAnswerThatCannotLeaveTheVersionOutIsPassedOnOrRefused(int upstreamStatus, String upstreamBody,
            int expectedStatus, String expectedBody) throws Exception {
        upstream = packumentUpstream(new AtomicReference<>(), upstreamStatus, upstreamBody);
        CodeArtifactService service = keepingVersion100OffTheLists(resolvingService());
        startDataPlane(service, verdaccioClientFor(upstream));

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token");

        assertEquals(expectedStatus, response.statusCode());
        assertEquals(expectedBody == null ? "" : expectedBody, response.body());
    }

    /** Makes my-pkg's 1.0.0 a version kept off package manager lists. */
    private static CodeArtifactService keepingVersion100OffTheLists(CodeArtifactService service) {
        when(service.containerBackedVersionsLeftOffPackageLists("000000000000", "us-east-1", DOMAIN, REPOSITORY,
                "npm", null, "my-pkg")).thenReturn(Set.of("1.0.0"));
        return service;
    }

    /** A Verdaccio stand-in answering every request with {@code body}, a packument's validators, and noting the
     * headers it was asked with. */
    private HttpServer packumentUpstream(AtomicReference<Map<String, String>> requestHeaders, int status, String body)
            throws Exception {
        return vertx.createHttpServer()
                .requestHandler(request -> {
                    Map<String, String> headers = new HashMap<>();
                    request.headers().forEach(h -> headers.put(h.getKey().toLowerCase(Locale.ROOT), h.getValue()));
                    requestHeaders.set(headers);
                    request.response().putHeader("ETag", "\"before\"")
                            .putHeader("Last-Modified", "Thu, 01 Jan 2026 00:00:00 GMT")
                            .setStatusCode(status).end(body);
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    @Test
    void repositoryDeleteDuringExternalFetchClosesAdmissionAfterTheFetchCompletes() throws Exception {
        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarManager leases = new VerdaccioSidecarManager(mock(ContainerBuilder.class),
                mock(ContainerLifecycleManager.class), mock(EmulatorConfig.class),
                new CodeArtifactContainerRuns(mock(ContainerLifecycleManager.class), mock(EmulatorConfig.class)).containers());
        leases.registerRepository(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        doAnswer(call -> {
            leases.beginUse(call.getArgument(0));
            return null;
        }).when(verdaccioClient).beginUse(NPM_REPOSITORY_ID);
        doAnswer(call -> {
            leases.endUse(call.getArgument(0));
            return null;
        }).when(verdaccioClient).endUse(NPM_REPOSITORY_ID);
        CountDownLatch fetching = new CountDownLatch(1);
        CountDownLatch allowFetch = new CountDownLatch(1);
        CodeArtifactNpmExternalConnectionImporter importer = mock(CodeArtifactNpmExternalConnectionImporter.class);
        ObjectNode merged = JSON.createObjectNode().put("name", "my-pkg");
        when(importer.mergedPackument("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, null, "my-pkg", true)).thenAnswer(call -> {
                    fetching.countDown();
                    assertTrue(allowFetch.await(5, TimeUnit.SECONDS));
                    return Optional.of(merged);
                });
        startDataPlane(service, verdaccioClient, importer, true);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            // Vert.x Future is imported for HTTP calls; this is the JDK executor's Future.
            java.util.concurrent.Future<HttpResponse> response = executor.submit(() ->
                    get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token"));
            assertTrue(fetching.await(5, TimeUnit.SECONDS));
            leases.release(NPM_REPOSITORY_ID);
            assertThrows(IllegalStateException.class, () -> leases.beginUse(NPM_REPOSITORY_ID));
            verify(verdaccioClient, never()).endUse(NPM_REPOSITORY_ID);

            allowFetch.countDown();
            assertEquals(200, response.get(5, TimeUnit.SECONDS).statusCode());
            verify(verdaccioClient, timeout(5_000)).endUse(NPM_REPOSITORY_ID);
        } finally {
            allowFetch.countDown();
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    /**
     * Raised by Greptile's review: a real {@code npm install} sends {@code pacote}'s own corgi-
     * preferring {@code Accept}, confirmed against its source, and must keep resolving the real
     * registry's cheaper abbreviated form; a bare GET with no {@code Accept} header at all (what
     * the sibling test above sends, and what a bare {@code curl} sends) is treated as wanting the
     * full form instead, confirmed live against the real registry's own default.
     */
    @Test
    void aBarePackumentGetWithACorgiAcceptHeaderAsksForTheAbbreviatedForm() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("{}"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        getWithAccept("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg", "good-token",
                "application/vnd.npm.install-v1+json; q=1.0, application/json; q=0.8, */*");

        verify(externalConnectionImporter).mergedPackument("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, null, "my-pkg", false);
    }

    /**
     * The same bare-packument shape, scoped: the namespace has to reach {@code mergedPackument}
     * decoded, the same {@code %2F}/{@code %2f} handling every other native route here already
     * applies before calling into {@code CodeArtifactService}.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/@myscope%2fmy-pkg", "/%40myscope/my-pkg", "/@myscope/my-pkg", "/@myscope%2fmy-pkg/"})
    void aBarePackumentGetOfAScopedPackageDecodesTheNamespaceBeforeMerging(String rest) throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("{}"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + rest, "good-token");

        assertEquals(200, response.statusCode());
        verify(externalConnectionImporter).mergedPackument("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, "myscope", "my-pkg", true);
    }

    /**
     * A registry meta route ({@code /-/all}, a dist-tags update, and so on) must never be mistaken
     * for a one-segment package name: the registry itself reserves the whole {@code -} prefix, so
     * nothing here ever merges or imports for it.
     */
    @Test
    void aRegistryMetaRouteIsNeverTreatedAsABarePackumentGet() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("[]"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/-/all", "good-token");

        assertEquals(200, response.statusCode());
        verify(externalConnectionImporter, never()).mergedPackument(any(), any(), any(), any(), any(), any(), any(),
                anyBoolean());
    }

    /**
     * A whole package's unpublish is Verdaccio's {@code DELETE /:package/-rev/*}, its literal matched in any case and
     * its package rewritten and decoded as for any route, so the package it deletes is the one whose accounting goes.
     */
    @ParameterizedTest
    @CsvSource(textBlock = """
            /my-pkg/-rev/3-abc,                ,
            /my%2Dpkg/-rev/3-abc,              ,
            /my-pkg/-REV/3-abc,                ,
            /%40myscope/my-pkg/-rev/3-abc,     myscope
            /@myscope/my-pkg/-rev/3-abc,       myscope
            """)
    void aWholePackageUnpublishForgetsThePackageVerdaccioDeleted(String rest, String namespace) throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("{\"ok\":true}"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CodeArtifactService service = resolvingService();
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = request(HttpMethod.DELETE, "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + rest,
                "good-token", null);

        assertEquals(200, response.statusCode());
        verify(service).forgetContainerBackedPackage("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, "npm", namespace, "my-pkg");
    }

    /**
     * A read whose package or filename is not UTF-8 once decoded is one Express answers with 400, so Floci leaves it
     * to Verdaccio whole: no merge and no Archived check under a name nothing serves.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/%C0%AF", "/%C0%AF/-/x-1.0.0.tgz", "/my-pkg/-/my-pkg-1.0.0%ED%A0%80.tgz"})
    void aReadWhosePathIsNotUtf8IsLeftToVerdaccio(String rest) throws Exception {
        AtomicBoolean upstreamReceived = new AtomicBoolean();
        upstream = vertx.createHttpServer()
                .requestHandler(request -> {
                    upstreamReceived.set(true);
                    request.response().setStatusCode(400).end("{\"error\":\"bad request\"}");
                })
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CodeArtifactService service = resolvingService();
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + rest, "good-token");

        assertEquals(400, response.statusCode());
        assertTrue(upstreamReceived.get());
        verifyNoInteractions(externalConnectionImporter);
        verify(service, never()).containerBackedOverridesForPackage(any(), any(), any(), any(), any(), any(), any());
    }

    /** Removing one tarball ({@code DELETE /:package/-/:filename/-rev/:revision}) leaves the package's accounting. */
    @Test
    void aTarballRemovalNeverForgetsItsPackage() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("{\"ok\":true}"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
        CodeArtifactService service = resolvingService();
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        startDataPlane(service, verdaccioClient);

        HttpResponse response = request(HttpMethod.DELETE, "/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY
                + "/my-pkg/-/my-pkg-1.0.0.tgz/-rev/3-abc", "good-token", null);

        assertEquals(200, response.statusCode());
        verify(service, never()).forgetContainerBackedPackage(any(), any(), any(), any(), any(), any(), any(), any());
    }

    /**
     * A tarball download missing from Verdaccio attempts an external-connection import first, the
     * same cache-miss trigger {@code CodeArtifactNuGetController} already uses, before proxying:
     * the version is read back out of the one {@code <bareName>-<version>.tgz} shape {@link
     * CodeArtifactNpmExternalConnectionImporter#mergedPackument} itself always synthesizes.
     */
    @Test
    void aTarballDownloadMissingLocallyAttemptsAnExternalConnectionImportBeforeProxying() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("tarball bytes"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        when(verdaccioClient.packageVersionExists(NPM_REPOSITORY_ID, DOMAIN, REPOSITORY, null, "my-pkg", "1.0.0"))
                .thenReturn(false);
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg/-/my-pkg-1.0.0.tgz",
                "good-token");

        assertEquals(200, response.statusCode());
        verify(externalConnectionImporter).tryImportAsset("us-east-1", DOMAIN, "000000000000", REPOSITORY,
                NPM_REPOSITORY_ID, null, "my-pkg", "1.0.0", "my-pkg-1.0.0.tgz");
    }

    @Test
    void aTarballDownloadAlreadyPresentLocallyNeverAttemptsAnExternalConnectionImport() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("tarball bytes"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        when(verdaccioClient.packageVersionExists(NPM_REPOSITORY_ID, DOMAIN, REPOSITORY, null, "my-pkg", "1.0.0"))
                .thenReturn(true);
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg/-/my-pkg-1.0.0.tgz",
                "good-token");

        assertEquals(200, response.statusCode());
        verify(externalConnectionImporter, never()).tryImportAsset(any(), any(), any(), any(), any(), any(), any(),
                any(), any());
    }

    /**
     * A tarball filename that does not fit the {@code <bareName>-<version>.tgz} shape this
     * importer itself always synthesizes (a real local publish's own, differently-named tarball)
     * is left alone entirely: there is no version to read back out of it for an import attempt,
     * the same reasoning {@link CodeArtifactNpmExternalConnectionImporter}'s own javadoc gives for
     * never guessing one.
     */
    @Test
    void aTarballFilenameNotMatchingTheSynthesizedShapeNeverAttemptsAnExternalConnectionImport() throws Exception {
        upstream = vertx.createHttpServer()
                .requestHandler(request -> request.response().setStatusCode(200).end("tarball bytes"))
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);

        CodeArtifactService service = mock(CodeArtifactService.class);
        when(service.resolveAuthorizationToken("good-token", DOMAIN))
                .thenReturn(Optional.of(new AuthorizationTokenScope("000000000000", "us-east-1")));
        when(service.ensureFormatContainerId("npm", "us-east-1", DOMAIN, "000000000000", REPOSITORY))
                .thenReturn(NPM_REPOSITORY_ID);
        VerdaccioSidecarClient verdaccioClient = mock(VerdaccioSidecarClient.class);
        when(verdaccioClient.ensureReady(eq(NPM_REPOSITORY_ID), anyString()))
                .thenReturn("http://127.0.0.1:" + upstream.actualPort());
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, true);

        HttpResponse response = get("/codeartifact/npm/" + DOMAIN + "/" + REPOSITORY + "/my-pkg/-/bundle.tgz",
                "good-token");

        assertEquals(200, response.statusCode());
        verify(externalConnectionImporter, never()).tryImportAsset(any(), any(), any(), any(), any(), any(), any(),
                any(), any());
        verify(verdaccioClient, never()).packageVersionExists(any(), any(), any(), any(), any(), any());
    }

    private void startDataPlane(CodeArtifactService service, VerdaccioSidecarClient verdaccioClient)
            throws Exception {
        startDataPlane(service, verdaccioClient, true);
    }

    private void startDataPlane(CodeArtifactService service, VerdaccioSidecarClient verdaccioClient,
                                 boolean codeArtifactEnabled) throws Exception {
        // A fresh, unstubbed mock: Mockito's own default answer for an unstubbed Optional-returning
        // method is Optional.empty(), which every test here that never configures it relies on to
        // mean "nothing to merge, proceed with the ordinary proxy" exactly as if this importer did
        // not exist.
        CodeArtifactNpmExternalConnectionImporter externalConnectionImporter =
                mock(CodeArtifactNpmExternalConnectionImporter.class);
        startDataPlane(service, verdaccioClient, externalConnectionImporter, codeArtifactEnabled);
    }

    private void startDataPlane(CodeArtifactService service, VerdaccioSidecarClient verdaccioClient,
                                 CodeArtifactNpmExternalConnectionImporter externalConnectionImporter,
                                 boolean codeArtifactEnabled) throws Exception {
        doAnswer(call -> {
            String id = service.ensureFormatContainerId(call.getArgument(0), call.getArgument(1),
                    call.getArgument(2), call.getArgument(3), call.getArgument(4));
            verdaccioClient.beginUse(id);
            return id;
        }).when(service).resolveContainerIdAndBeginUse(eq("npm"), anyString(), anyString(), anyString(),
                anyString(), eq(verdaccioClient));
        when(verdaccioClient.publicUrl(DOMAIN, REPOSITORY)).thenReturn("http://localhost:4566/codeartifact/npm/"
                + DOMAIN + "/" + REPOSITORY + "/");
        ServiceConfigAccess serviceConfigAccess = mock(ServiceConfigAccess.class);
        when(serviceConfigAccess.isEnabled("codeartifact")).thenReturn(codeArtifactEnabled);
        Router router = Router.router(vertx);
        // A fresh, unstubbed mock, the same convention the overload above already documents for
        // externalConnectionImporter: every test here that never configures it relies on
        // Mockito's own default (Optional.empty()/false) to mean "no upstreams configured,
        // proceed with the ordinary proxy" exactly as if this importer did not exist.
        CodeArtifactNpmUpstreamRepositoryImporter upstreamRepositoryImporter =
                mock(CodeArtifactNpmUpstreamRepositoryImporter.class);
        new CodeArtifactNpmDataPlane(service, verdaccioClient, externalConnectionImporter, upstreamRepositoryImporter,
                serviceConfigAccess, vertx, JacksonConfig.jsonMapper(), mock(CodeArtifactPackageAuthorizer.class))
                .register(router);
        dataPlane = vertx.createHttpServer().requestHandler(router)
                .listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(2, TimeUnit.SECONDS);
    }

    private HttpResponse get(String path, String bearerToken) throws Exception {
        return request(HttpMethod.GET, path, bearerToken, null);
    }

    private HttpResponse getWithAccept(String path, String bearerToken, String accept) throws Exception {
        return request(HttpMethod.GET, path, bearerToken, null, accept);
    }

    private HttpResponse put(String path, String bearerToken, String body) throws Exception {
        return request(HttpMethod.PUT, path, bearerToken, body);
    }

    /**
     * Composes request, send and body-read into one Vert.x future chain rather than blocking with
     * {@code .get()} between each step: blocking to obtain the response and only then calling
     * {@link HttpClientResponse#body()} leaves a window, between the response arriving on the
     * event loop and this JUnit thread waking back up and attaching to it, where a small, fast
     * local response (this fake upstream's whole body arrives in one write) can finish delivering
     * before anything is listening for it, so {@code body()} sees an already-ended stream with
     * nothing left to replay. Chaining with {@code compose} attaches the body read from inside the
     * same event-loop callback that receives the response, before that window can ever open, and
     * leaves exactly one blocking {@code .get()} at the very end.
     */
    private HttpResponse request(HttpMethod method, String path, String bearerToken, String body) throws Exception {
        return request(method, path, bearerToken, body, null);
    }

    private HttpResponse request(HttpMethod method, String path, String bearerToken, String body, String accept)
            throws Exception {
        return request(method, path, bearerToken, body, accept, 6);
    }

    private HttpResponse request(HttpMethod method, String path, String bearerToken, String body, String accept,
            int timeoutSeconds) throws Exception {
        return requestWithHeaders(method, path, bearerToken, body,
                accept == null ? Map.of() : Map.of("Accept", accept), timeoutSeconds);
    }

    private HttpResponse requestWithHeaders(HttpMethod method, String path, String bearerToken, String body,
            Map<String, String> requestHeaders, int timeoutSeconds) throws Exception {
        RequestOptions options = new RequestOptions()
                .setHost("127.0.0.1")
                .setPort(dataPlane.actualPort())
                .setMethod(method)
                .setURI(path);
        Future<HttpResponse> responseFuture = client.request(options)
                .compose(req -> {
                    if (bearerToken != null) {
                        req.putHeader("Authorization", "Bearer " + bearerToken);
                    }
                    requestHeaders.forEach(req::putHeader);
                    return (body != null ? req.send(body) : req.send()).compose(resp -> resp.body().map(buffer -> {
                        Map<String, String> headers = new HashMap<>();
                        resp.headers().forEach(h -> headers.put(h.getKey().toLowerCase(), h.getValue()));
                        return new HttpResponse(resp.statusCode(), buffer.toString(StandardCharsets.UTF_8), headers);
                    }));
                });
        // Bound the complete request chain, including sending and reading the response body.
        return responseFuture.toCompletionStage().toCompletableFuture().get(timeoutSeconds, TimeUnit.SECONDS);
    }

    private record HttpResponse(int statusCode, String body, Map<String, String> headers) {}
}
