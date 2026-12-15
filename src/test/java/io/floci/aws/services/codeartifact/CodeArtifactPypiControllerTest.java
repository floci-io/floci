package io.floci.aws.services.codeartifact;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MultipartFormParser;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationTokenScope;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.ForbiddenException;
import jakarta.ws.rs.NotAuthorizedException;
import jakarta.ws.rs.NotFoundException;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Exercises {@link CodeArtifactPypiController} against a fake pypiserver backend (a real
 * {@link HttpServer}, not a mock of the JDK {@link HttpClient}, since that client's request/response
 * types are effectively unmockable) so the proxy-passthrough, auth-resolution, and pre-upload
 * overwrite-rejection logic all run for real. {@link CodeArtifactService} and
 * {@link PypiserverSidecarClient} are mocked: what they do is already covered by
 * {@code CodeArtifactServiceTest} and {@code PypiserverSidecarManagerTest}, what matters here is how
 * this controller uses their results.
 */
@ResourceLock(ParallelLocks.PORTS)
class CodeArtifactPypiControllerTest {

    private static final String DOMAIN = "dom";
    private static final String REPOSITORY = "repo";
    private static final String REGION = "us-east-1";
    private static final String OWNER = "000000000000";

    private HttpServer backend;
    private String backendUrl;
    private CodeArtifactService service;
    private PypiserverSidecarClient pypiserver;
    private CodeArtifactPypiExternalConnectionImporter externalConnectionImporter;
    private CodeArtifactPypiUpstreamRepositoryImporter upstreamRepositoryImporter;
    private CodeArtifactPypiController controller;
    private CodeArtifactPackageAuthorizer packageAuthorizer;
    private final AtomicReference<Path> lastStagedWholeBody = new AtomicReference<>();

    @BeforeEach
    void setUp() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.start();
        backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();

        service = mock(CodeArtifactService.class);
        pypiserver = mock(PypiserverSidecarClient.class);
        when(service.resolveAuthorizationToken(anyString(), eq(DOMAIN)))
                .thenReturn(Optional.of(new AuthorizationTokenScope(OWNER, REGION)));
        when(service.resolveContainerIdAndBeginUse(eq("pypi"), eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq(pypiserver)))
                .thenReturn("pypi-repo-id");
        // Matches a real repository with no UpdatePackageVersionsStatus/DisposePackageVersions
        // call ever made against it: archivedOrDisposedVersionFromFilename's own scan has nothing
        // to check, so downloadFile proxies straight through unless a test below overrides this.
        when(service.containerBackedOverriddenVersionStatusesByRepository(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi"))).thenReturn(Map.of());
        when(pypiserver.ensureReady(eq("pypi-repo-id"), any())).thenReturn(backendUrl);
        // Mockito's own default answer already returns an empty List/false for every unstubbed
        // method here, matching a repository with no pypi external connection configured at all;
        // individual tests below override specific calls to exercise the merge/retention paths.
        externalConnectionImporter = mock(CodeArtifactPypiExternalConnectionImporter.class);
        upstreamRepositoryImporter = mock(CodeArtifactPypiUpstreamRepositoryImporter.class);
        // service is a mock, so its own real stageAssetBody (which the controller now calls to
        // stage the whole raw multipart body before scanning it) never runs; stubbed here to
        // actually stage to a real temp file, the same real behavior the controller depends on to
        // parse/size/forward real content, rather than a null Path the controller's own file-path
        // manipulation (MultipartFormParser.extractFilePart) would otherwise crash on.
        when(service.stageAssetBody(any())).thenAnswer(invocation -> {
            InputStream in = invocation.getArgument(0);
            Path staged = Files.createTempFile("pypi-controller-test-", ".bin");
            Files.copy(in, staged, StandardCopyOption.REPLACE_EXISTING);
            lastStagedWholeBody.set(staged);
            return staged;
        });
        doAnswer(invocation -> {
            Files.deleteIfExists(invocation.getArgument(0));
            return null;
        }).when(service).deleteStagedAssetBody(any());

        HttpClient httpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
        packageAuthorizer = mock(CodeArtifactPackageAuthorizer.class);
        controller = new CodeArtifactPypiController(service, pypiserver, externalConnectionImporter,
                upstreamRepositoryImporter, httpClient, packageAuthorizer);
    }

    @AfterEach
    void tearDown() {
        backend.stop(0);
    }

    @Test
    void defaultTransportDoesNotRequestAnH2cUpgrade() {
        AtomicReference<String> upgrade = new AtomicReference<>("request not received");
        backend.createContext("/simple/demo/", exchange -> {
            upgrade.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        CodeArtifactPypiController defaultController = new CodeArtifactPypiController(
                service, pypiserver, externalConnectionImporter, upstreamRepositoryImporter,
                mock(CodeArtifactPackageAuthorizer.class));

        try (Response response = defaultController.packageIndex(
                headers("Bearer token"), DOMAIN, REPOSITORY, "demo")) {
            assertEquals(404, response.getStatus());
        }
        assertNull(upgrade.get(), "the pinned pypiserver accepts HTTP/1.1 without an h2c upgrade");
    }

    @Test
    void requireBaseUrlRejectsAMissingOrUnresolvableToken() {
        when(service.resolveAuthorizationToken(anyString(), eq(DOMAIN))).thenReturn(Optional.empty());

        assertThrows(NotAuthorizedException.class,
                () -> controller.packageIndex(headers("Bearer bogus"), DOMAIN, REPOSITORY, "my-pkg"));
    }

    @Test
    void requireBaseUrlTranslatesAMissingRepositoryIntoNotFound() {
        when(service.resolveContainerIdAndBeginUse(eq("pypi"), eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq(pypiserver)))
                .thenThrow(new AwsException("ResourceNotFoundException", "no such repository", 404));

        assertThrows(NotFoundException.class,
                () -> controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg"));
        verify(pypiserver, never()).endUse(anyString());
    }

    @Test
    void sidecarStartupFailureReleasesTheRepositoryLease() {
        when(pypiserver.ensureReady(eq("pypi-repo-id"), any()))
                .thenThrow(new IllegalStateException("Docker unavailable"));

        assertThrows(IllegalStateException.class,
                () -> controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg"));
        verify(pypiserver).endUse("pypi-repo-id");
    }

    @Test
    void packageIndexRewritesRootRelativePackageLinksToThisRepositorysPathPrefix() {
        // Real pypiserver response shape, confirmed against a live container: a root-relative
        // href, not the bare filename a naive fixture might use.
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 200, "text/html",
                "<a href=\"/packages/my-pkg-1.0.tar.gz#sha256=abc\">my-pkg-1.0.tar.gz</a>"));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg");

        assertEquals(200, response.getStatus());
        String body = new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
        assertTrue(body.contains("href=\"/codeartifact/pypi/" + DOMAIN + "/" + REPOSITORY
                + "/packages/my-pkg-1.0.tar.gz#sha256=abc\""), body);
        verify(pypiserver).endUse("pypi-repo-id");
    }

    @Test
    void downloadFileProxiesRawBytesFromTheBackend() {
        byte[] content = "package bytes".getBytes(StandardCharsets.UTF_8);
        backend.createContext("/packages/my-pkg-1.0.tar.gz",
                exchange -> respond(exchange, 200, "application/octet-stream", content));

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg-1.0.tar.gz");

        // The lease must still be held once downloadFile itself has returned: a concurrent
        // DeleteRepository must not be able to tear down the pypiserver container before the
        // entity stream below is actually drained.
        verify(pypiserver, never()).endUse("pypi-repo-id");
        assertEquals(200, response.getStatus());
        assertEquals("package bytes", new String(readEntity(response), StandardCharsets.UTF_8));
        verify(pypiserver).endUse("pypi-repo-id");
    }

    @Test
    void downloadFileReturns404WhenTheBackendHasNoSuchFile() {
        backend.createContext("/packages/missing.tar.gz", exchange -> respond(exchange, 404, "text/plain", ""));

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY, "missing.tar.gz");

        assertEquals(404, response.getStatus());
    }

    /**
     * AWS's own documented trigger for a pypi external connection: a real local miss. The fake
     * backend answers 404 first (nothing retained yet) and 200 once the importer reports a
     * successful retention, standing in for pypiserver actually having the file by the time this
     * controller retries.
     */
    @Test
    void downloadFileRetainsFromTheExternalConnectionOnALocalMissThenServesTheRealBytes() {
        AtomicInteger requestCount = new AtomicInteger();
        backend.createContext("/packages/ext-pkg-1.0.0.tar.gz", exchange -> {
            if (requestCount.getAndIncrement() == 0) {
                respond(exchange, 404, "text/plain", "");
            } else {
                respond(exchange, 200, "application/octet-stream", "real-upstream-bytes");
            }
        });
        when(externalConnectionImporter.tryImportAsset(REGION, DOMAIN, OWNER, REPOSITORY, "pypi-repo-id",
                "ext-pkg-1.0.0.tar.gz")).thenReturn(true);

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY,
                "ext-pkg-1.0.0.tar.gz");

        // The lease must survive the first 404, the external-connection import, and the retry: it
        // is only released once the real 200's entity stream is actually drained below, not as
        // soon as downloadFile itself returns.
        verify(pypiserver, never()).endUse("pypi-repo-id");
        assertEquals(200, response.getStatus());
        assertEquals("real-upstream-bytes", new String(readEntity(response), StandardCharsets.UTF_8));
        assertEquals(2, requestCount.get());
        verify(pypiserver).endUse("pypi-repo-id");
    }

    @Test
    void downloadFileStaysA404WhenTheExternalConnectionDoesNotHaveItEither() {
        backend.createContext("/packages/unknown-everywhere.tar.gz",
                exchange -> respond(exchange, 404, "text/plain", ""));

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY,
                "unknown-everywhere.tar.gz");

        assertEquals(404, response.getStatus());
        verify(externalConnectionImporter).tryImportAsset(REGION, DOMAIN, OWNER, REPOSITORY, "pypi-repo-id",
                "unknown-everywhere.tar.gz");
    }

    /**
     * {@link #packageIndexRewritesRootRelativePackageLinksToThisRepositorysPathPrefix} already
     * covers the plain local-listing path; this one proves the external-connection merge actually
     * runs alongside it, adding an entry pypiserver's own local index never listed.
     */
    @Test
    void packageIndexMergesInAFileTheExternalConnectionNamesThatIsNotKnownLocally() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 200, "text/html",
                "<a href=\"/packages/my-pkg-1.0.tar.gz\">my-pkg-1.0.tar.gz</a>"));
        when(externalConnectionImporter.additionalExternalFilenames(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("my-pkg"), eq(Set.of("my-pkg-1.0.tar.gz"))))
                .thenReturn(List.of(new CodeArtifactPypiExternalConnectionImporter.ExternalIndexFile(
                        "my-pkg-2.0.tar.gz", false, null)));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg");

        assertEquals(200, response.getStatus());
        String body = new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
        assertTrue(body.contains("href=\"/codeartifact/pypi/" + DOMAIN + "/" + REPOSITORY
                + "/packages/my-pkg-1.0.tar.gz\""), body);
        assertTrue(body.contains("href=\"/codeartifact/pypi/" + DOMAIN + "/" + REPOSITORY
                + "/packages/my-pkg-2.0.tar.gz\""), body);
    }

    /**
     * The user guide's packages overview keeps an Unlisted, Archived or Disposed version out of the list of versions
     * returned to package managers, which for pip is this index: every file of such a version is left out, local or
     * merged, while the merge is still told about the hidden local files so it never offers them as missing.
     */
    @Test
    void packageIndexLeavesOutEveryFileOfAVersionKeptOffPackageManagerLists() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 200, "text/html",
                "<!DOCTYPE html><html><body><h1>Links for my-pkg</h1>\n"
                        + "<a href=\"/packages/my-pkg-1.0.tar.gz#sha256=a\">my-pkg-1.0.tar.gz</a><br>\n"
                        + "<a href=\"/packages/my_pkg-1.0-py3-none-any.whl#sha256=b\">"
                        + "my_pkg-1.0-py3-none-any.whl</a><br>\n"
                        + "<a href=\"/packages/my-pkg-2.0.tar.gz#sha256=c\">my-pkg-2.0.tar.gz</a><br>\n"
                        + "</body></html>"));
        when(service.containerBackedVersionsLeftOffPackageLists(OWNER, REGION, DOMAIN, REPOSITORY, "pypi", null,
                "my-pkg")).thenReturn(Set.of("1.0"));
        when(externalConnectionImporter.additionalExternalFilenames(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("my-pkg"),
                eq(Set.of("my-pkg-1.0.tar.gz", "my_pkg-1.0-py3-none-any.whl", "my-pkg-2.0.tar.gz"))))
                .thenReturn(List.of(
                        new CodeArtifactPypiExternalConnectionImporter.ExternalIndexFile("my-pkg-1.0.zip", false, null),
                        new CodeArtifactPypiExternalConnectionImporter.ExternalIndexFile("my-pkg-3.0.tar.gz", false,
                                null)));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg");

        assertEquals(200, response.getStatus());
        String body = new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
        String packages = "/codeartifact/pypi/" + DOMAIN + "/" + REPOSITORY + "/packages/";
        assertEquals("<!DOCTYPE html><html><body><h1>Links for my-pkg</h1>\n\n\n"
                + "<a href=\"" + packages + "my-pkg-2.0.tar.gz#sha256=c\">my-pkg-2.0.tar.gz</a><br>\n"
                + "<a href=\"" + packages + "my-pkg-3.0.tar.gz\">my-pkg-3.0.tar.gz</a><br>\n"
                + "</body></html>", body);
    }

    /**
     * {@code additionalExternalFilenames} ultimately returns whatever a real external connection's
     * own response named: nothing here enforces that it is free of characters HTML would read as
     * markup. The real pypi.org registry's own filenames are strictly validated and could never
     * actually contain any of these, but {@code withAdditionalFilenames}/{@code escapeHtml} are
     * written as though the input is untrusted, and had no test actually proving that, unlike the
     * hash/slash/question-mark literal tests the rest of this proxy already has for other inputs.
     */
    @Test
    void packageIndexEscapesAnExternalFilenameBeforePlacingItInTheMergedHtml() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        String wicked = "wicked\"><script>alert(1)</script>.tar.gz";
        when(externalConnectionImporter.additionalExternalFilenames(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("my-pkg"), eq(Set.of())))
                .thenReturn(List.of(new CodeArtifactPypiExternalConnectionImporter.ExternalIndexFile(wicked, false,
                        null)));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg");

        assertEquals(200, response.getStatus());
        String body = new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
        assertTrue(body.contains("wicked&quot;&gt;&lt;script&gt;alert(1)&lt;/script&gt;.tar.gz"), body);
        assertFalse(body.contains("<script>"), body);
        assertFalse(body.contains("wicked\">"), body);
    }

    /**
     * Mirrors {@link #downloadFileTreatsAHashInTheFilenameAsLiteralNotAUriFragment} for the merge
     * side: HTML-escaping alone would leave a literal {@code #} free to be read as a URI fragment
     * by whatever real client resolves this href, silently truncating the path it actually
     * requests to everything before the {@code #}.
     */
    @Test
    void packageIndexPercentEncodesAHashInAnExternalFilenameInsteadOfLeavingItAsAUriFragment() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        when(externalConnectionImporter.additionalExternalFilenames(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("my-pkg"), eq(Set.of())))
                .thenReturn(List.of(new CodeArtifactPypiExternalConnectionImporter.ExternalIndexFile(
                        "my-pkg-1.0#evil.tar.gz", false, null)));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg");

        assertEquals(200, response.getStatus());
        String body = new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
        assertTrue(body.contains("href=\"/codeartifact/pypi/" + DOMAIN + "/" + REPOSITORY
                + "/packages/my-pkg-1.0%23evil.tar.gz\""), body);
    }

    /**
     * A package pypiserver has never heard of (no local upload, ever) but that the real public
     * registry has must still be listable, the same as real CodeArtifact: without this, a package
     * could only ever be discovered through an external connection after some other request
     * happened to retain one of its files first.
     */
    @Test
    void packageIndexListsAPackageThatOnlyExistsOnTheExternalConnectionSoFar() {
        backend.createContext("/simple/only-external/", exchange -> respond(exchange, 404, "text/plain", ""));
        when(externalConnectionImporter.additionalExternalFilenames(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("only-external"), eq(Set.of())))
                .thenReturn(List.of(new CodeArtifactPypiExternalConnectionImporter.ExternalIndexFile(
                        "only-external-1.0.tar.gz", false, null)));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "only-external");

        assertEquals(200, response.getStatus());
        String body = new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
        assertTrue(body.contains("href=\"/codeartifact/pypi/" + DOMAIN + "/" + REPOSITORY
                + "/packages/only-external-1.0.tar.gz\""), body);
    }

    /**
     * The fix for a real finding: a real pip client filters candidates using exactly these two
     * attributes (PEP 592/PEP 700). Without them, a file this repository has not retained yet
     * would look unconditionally eligible on the very first install even though the registry's
     * own response already named it yanked or Python-incompatible.
     */
    @Test
    void packageIndexEmitsDataYankedAndDataRequiresPythonForAnExternalFile() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        when(externalConnectionImporter.additionalExternalFilenames(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("my-pkg"), eq(Set.of())))
                .thenReturn(List.of(new CodeArtifactPypiExternalConnectionImporter.ExternalIndexFile(
                        "my-pkg-1.0.tar.gz", true, ">=3.9")));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "my-pkg");

        assertEquals(200, response.getStatus());
        String body = new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
        assertTrue(body.contains("data-requires-python=\"&gt;=3.9\""), body);
        assertTrue(body.contains("data-yanked=\"\""), body);
    }

    @Test
    void packageIndexStaysA404WhenNeitherLocalNorTheExternalConnectionHasThePackage() {
        backend.createContext("/simple/nowhere/", exchange -> respond(exchange, 404, "text/plain", ""));

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "nowhere");

        assertEquals(404, response.getStatus());
    }

    /**
     * The fix for a real finding: building the request URI with a plain string concatenation
     * would let a {@code #} in a caller-supplied filename get interpreted as a URI fragment and
     * silently dropped from the actual wire request, fetching a different, shorter real filename
     * instead of the one actually requested. Checks the raw path the backend actually receives,
     * not just the response, via a root fallback context rather than registering the context at
     * the encoded literal path: {@code com.sun.net.httpserver.HttpServer} matches contexts on the
     * decoded path, so registering one at the raw percent-encoded string wouldn't reliably match.
     */
    @Test
    void downloadFileTreatsAHashInTheFilenameAsLiteralNotAUriFragment() {
        AtomicReference<String> observedRawPath = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            observedRawPath.set(exchange.getRequestURI().getRawPath());
            respond(exchange, 404, "text/plain", "");
        });

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY, "pkg-1.0.jar#forged");

        assertEquals(404, response.getStatus());
        assertEquals("/packages/pkg-1.0.jar%23forged", observedRawPath.get());
    }

    /**
     * Same finding, the path-separator half of it: a {@code /} in a caller-supplied filename
     * would be indistinguishable from a real path separator and could splice in extra path
     * segments.
     */
    @Test
    void downloadFileTreatsASlashInTheFilenameAsLiteralNotAStructuralSeparator() {
        AtomicReference<String> observedRawPath = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            observedRawPath.set(exchange.getRequestURI().getRawPath());
            respond(exchange, 404, "text/plain", "");
        });

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY, "../secret.tar.gz");

        assertEquals(404, response.getStatus());
        assertEquals("/packages/..%2Fsecret.tar.gz", observedRawPath.get());
    }

    /**
     * Closes 10-NATIVE-STATUS for pypi: {@code downloadFile}'s own route is a bare filename with
     * no package name or version anywhere in the URL, unlike Maven's GAV path or nuget's content
     * route, so the coordinate {@code requireContainerBackedVersionDownloadable} needs is resolved
     * by matching the filename against this repository's own Archived/Disposed status overrides
     * (see {@code archivedOrDisposedVersionFromFilename}), not a separate map recorded only at
     * upload time: raised by Greptile's review, that earlier mechanism was never populated by a
     * version {@code CopyPackageVersions} wrote straight to the destination sidecar, so archiving
     * a copied version never blocked its download. Resolving against the override records
     * instead works regardless of how the real file got there.
     */
    @Test
    void downloadFileBlocksAFileWhoseVersionIsArchived() {
        // No controller.upload call at all, deliberately: proves this resolves against the
        // override records themselves, not anything an upload would have recorded, the exact
        // case a version CopyPackageVersions wrote straight to the destination sidecar is in.
        when(service.containerBackedOverriddenVersionStatusesByRepository(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi"))).thenReturn(Map.of("my-pkg", Map.of("1.0.0", "Archived")));

        AtomicBoolean downloadReceived = new AtomicBoolean();
        backend.createContext("/packages/my_pkg-1.0.0.tar.gz", exchange -> {
            downloadReceived.set(true);
            respond(exchange, 200, "application/octet-stream", "new content");
        });
        doThrow(new AwsException("ResourceNotFoundException", "Package version '1.0.0' was not found.", 404))
                .when(service).requireContainerBackedVersionDownloadable(eq(OWNER), eq(REGION), eq(DOMAIN),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("my-pkg"), eq("1.0.0"), eq("pypi-repo-id"));

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY,
                "my_pkg-1.0.0.tar.gz");

        assertEquals(404, response.getStatus());
        assertEquals(false, downloadReceived.get());
        verify(pypiserver).endUse("pypi-repo-id");
        // Retention must never resurrect a version this repository already marked Archived.
        verify(externalConnectionImporter, never()).tryImportAsset(any(), any(), any(), any(), any(), any());
    }

    /**
     * The overwhelmingly common case: a repository nothing has ever called {@code
     * UpdatePackageVersionsStatus}/{@code DisposePackageVersions} against has no overrides at all
     * (the default this class's own {@code setUp} already stubs), so {@code
     * archivedOrDisposedVersionFromFilename} finds nothing to match and the download proxies
     * straight through without ever consulting {@code requireContainerBackedVersionDownloadable}.
     */
    @Test
    void downloadFileOfAnUntrackedFilenameSkipsTheCheckAndStillProxies() {
        byte[] content = "package bytes".getBytes(StandardCharsets.UTF_8);
        backend.createContext("/packages/never-uploaded-1.0.tar.gz",
                exchange -> respond(exchange, 200, "application/octet-stream", content));

        Response response = controller.downloadFile(headers("Bearer good"), DOMAIN, REPOSITORY,
                "never-uploaded-1.0.tar.gz");

        assertEquals(200, response.getStatus());
        verify(service, never()).requireContainerBackedVersionDownloadable(any(), any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    /**
     * Same finding again, via the other wire-protocol route that shares the same {@code proxyGet}
     * helper: the package name in {@code GET /simple/{package}/} is just as caller-supplied as
     * the filename in {@code GET /packages/{filename}}.
     */
    @Test
    void packageIndexTreatsASlashInThePackageNameAsLiteralNotAStructuralSeparator() {
        AtomicReference<String> observedRawPath = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            observedRawPath.set(exchange.getRequestURI().getRawPath());
            respond(exchange, 404, "text/plain", "");
        });

        Response response = controller.packageIndex(headers("Bearer good"), DOMAIN, REPOSITORY, "../other-pkg");

        assertEquals(404, response.getStatus());
        assertEquals("/simple/..%2Fother-pkg/", observedRawPath.get());
    }

    @Test
    void uploadRejectsABodyWithNoDeterminableBoundary() {
        Response response = controller.upload(headers("Bearer good", "application/octet-stream"), DOMAIN, REPOSITORY,
                new ByteArrayInputStream("not multipart".getBytes(StandardCharsets.UTF_8)));

        assertEquals(400, response.getStatus());
    }

    @Test
    void uploadDeletesTheExtractedStagedAssetFileEvenWhenTheFilePartIsTruncatedBeforeItsClosingBoundary() throws Exception {
        // No closing "--boundary123--" at all: MultipartFormParser.extractFilePart has already
        // created the destination file and started writing into it by the time this makes
        // copyUntilDelimiter run off the end of the staged body and throw, so this exercises the
        // 400 response's own cleanup path, not the success path's.
        String truncated = "--boundary123\r\n"
                + "Content-Disposition: form-data; name=\"content\"; filename=\"my_pkg-1.0.tar.gz\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n"
                + "partial, never-terminated file content";
        byte[] body = truncated.getBytes(StandardCharsets.UTF_8);

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY,
                new ByteArrayInputStream(body));

        assertEquals(400, response.getStatus());
        Path stagedAsset = lastStagedWholeBody.get().resolveSibling(lastStagedWholeBody.get().getFileName() + ".asset");
        assertFalse(Files.exists(stagedAsset), "a staged asset file from a failed extraction must not leak: " + stagedAsset);
    }

    @Test
    void uploadRejectsAMultipartBodyMissingNameOrContent() {
        byte[] body = multipart("boundary123", "version", "1.0.0");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(400, response.getStatus());
    }

    @Test
    void uploadRejectsAFileAlreadyListedInTheBackendsSimpleIndex() {
        backend.createContext("/simple/my-pkg/",
                exchange -> respond(exchange, 200, "text/html", "<a href=\"my_pkg-1.0.tar.gz\">my_pkg-1.0.tar.gz</a>"));
        AtomicReference<Boolean> uploadReceived = new AtomicReference<>(false);
        backend.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                uploadReceived.set(true);
            }
            respond(exchange, 200, "text/plain", "");
        });
        byte[] body = multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.tar.gz", "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
    }

    /**
     * The fix for a real finding: a plain substring search on the whole index response body
     * would wrongly treat the uploaded filename as already published if it happened to be a
     * substring of a different, longer real entry, e.g. a detached {@code .asc} signature file
     * whose own name contains the base file's name as a prefix.
     */
    @Test
    void uploadDoesNotTreatAShorterFilenameAsAlreadyListedWhenItIsOnlyASubstringOfALongerOne() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 200, "text/html",
                "<a href=\"my_pkg-1.0.0.tar.gz.asc\">my_pkg-1.0.0.tar.gz.asc</a>"));
        AtomicReference<Boolean> uploadReceived = new AtomicReference<>(false);
        backend.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                uploadReceived.set(true);
            }
            respond(exchange, 200, "text/plain", "");
        });
        byte[] body = multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.0.tar.gz", "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(200, response.getStatus());
        assertEquals(true, uploadReceived.get());
    }

    /**
     * The fix for a real finding: the upload preflight's own index-check request (as opposed to
     * {@code packageIndex}'s, already covered above) built its path the same unsafe way, and
     * nothing exercised it with a reserved character.
     */
    @Test
    void uploadExistenceCheckTreatsAHashInThePackageNameAsLiteralNotAUriFragment() {
        AtomicReference<String> observedRawPath = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            if ("GET".equals(exchange.getRequestMethod())) {
                observedRawPath.set(exchange.getRequestURI().getRawPath());
                respond(exchange, 404, "text/plain", "");
            } else {
                respond(exchange, 200, "text/plain", "");
            }
        });
        byte[] body = multipartWithFile("boundary123", "my#pkg", "my#pkg-1.0.0.tar.gz", "content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(200, response.getStatus());
        assertEquals("/simple/my%23pkg/", observedRawPath.get());
    }

    /**
     * Same finding, the preflight's other request: once the simple index confirms a match, it
     * fetches the existing file's bytes for the content comparison, at a path built from the
     * same caller-supplied filename. Uses {@code ?}, not {@code #} or {@code /}: both of those
     * are already meaningful to the index's own href parsing (a root-relative directory prefix
     * and a hash-fragment suffix, both stripped the way a real pypiserver response uses them),
     * so a filename containing either could never round-trip through the exact-match check at
     * all, real bug or not; {@code ?} isn't special to that parsing, only to building the URI.
     */
    @Test
    void uploadExistenceCheckTreatsAQuestionMarkInTheFilenameAsLiteralNotAUriQueryStringWhenFetchingTheExistingFile() {
        String filename = "my_pkg-1.0.0?sig.tar.gz";
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 200, "text/html",
                "<a href=\"" + filename + "\">" + filename + "</a>"));
        AtomicReference<String> observedRawPath = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            observedRawPath.set(exchange.getRequestURI().getRawPath());
            respond(exchange, 200, "application/octet-stream", "different content");
        });
        byte[] body = multipartWithFile("boundary123", "my-pkg", filename, "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals("/packages/my_pkg-1.0.0%3Fsig.tar.gz", observedRawPath.get());
    }

    @Test
    void uploadOfByteIdenticalContentSucceedsIdempotentlyWithoutForwardingToTheBackend() {
        String sameContent = "same content";
        backend.createContext("/simple/my-pkg/",
                exchange -> respond(exchange, 200, "text/html", "<a href=\"my_pkg-1.0.tar.gz\">my_pkg-1.0.tar.gz</a>"));
        backend.createContext("/packages/my_pkg-1.0.tar.gz",
                exchange -> respond(exchange, 200, "application/octet-stream", sameContent));
        AtomicReference<Boolean> uploadReceived = new AtomicReference<>(false);
        backend.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                uploadReceived.set(true);
            }
            respond(exchange, 200, "text/plain", "");
        });
        byte[] body = multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.tar.gz", sameContent);

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(200, response.getStatus());
        assertEquals(false, uploadReceived.get());
    }

    /**
     * Issue #7116: a package whose origin configuration sets publish:BLOCK refuses a twine upload
     * the way PublishPackageVersion already refuses it for the generic format, ahead of the
     * byte-identical shortcut above: the stored file here matches the upload exactly, and it is
     * still a 409 with nothing forwarded.
     */
    @Test
    void uploadToAPackageWhoseOriginConfigurationBlocksPublishIsRefusedEvenForByteIdenticalContent() {
        String sameContent = "same content";
        backend.createContext("/simple/my-pkg/",
                exchange -> respond(exchange, 200, "text/html", "<a href=\"my_pkg-1.0.tar.gz\">my_pkg-1.0.tar.gz</a>"));
        backend.createContext("/packages/my_pkg-1.0.tar.gz",
                exchange -> respond(exchange, 200, "application/octet-stream", sameContent));
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        // The name pypiserver files my_pkg-1.0.tar.gz under; the service normalizes it to my-pkg.
        doThrow(new AwsException("ConflictException", "Package 'my_pkg' cannot be published because its origin "
                + "configuration blocks direct publish.", 409))
                .when(service).requireContainerBackedPackagePublishAllowed(eq(REGION), eq(DOMAIN), eq(OWNER),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("my_pkg"));
        byte[] body = multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.tar.gz", sameContent);

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
        verify(service, never()).completeContainerBackedPublishIfCurrentRepository(any(), any(), any(), any(),
                any(), any(), any(), any(), anyLong(), anyLong(), any(), any(), anyLong());
    }

    /**
     * An upload the token's caller may not publish is refused with 403 on the package its filename names, the one
     * pypiserver files it under, before the package's origin configuration is looked at: nothing reaches pypiserver,
     * and the staged body and the lease are released.
     */
    @Test
    void uploadTheTokensCallerMayNotPublishIsRefusedFirst() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        doThrow(new ForbiddenException()).when(packageAuthorizer).requirePublish(any(), eq(DOMAIN), eq(REPOSITORY),
                eq("pypi"), eq(new CodeArtifactPackageAuthorizer.PackageName(null, "my_pkg")));
        byte[] body = multipartWithFile("boundary123", "other-pkg", "my_pkg-1.0.tar.gz", "content");

        assertThrows(ForbiddenException.class, () -> controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY,
                new ByteArrayInputStream(body)));
        assertEquals(false, uploadReceived.get());
        verify(service, never()).requireContainerBackedPackagePublishAllowed(any(), any(), any(), any(), any(),
                any(), any());
        verify(pypiserver).endUse("pypi-repo-id");
        assertEquals(false, Files.exists(lastStagedWholeBody.get()));
    }

    /**
     * Raised by Greptile and pgermosen's review: without a version field nothing ties the form's
     * name to the filename pypiserver files the upload under, so a block on the package the
     * filename names still refuses it when the form names an unrelated package.
     */
    @Test
    void uploadWithoutAVersionFieldIsCheckedAgainstThePackageItsFilenameNames() {
        backend.createContext("/simple/other-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        doThrow(new AwsException("ConflictException", "Package 'my_pkg' cannot be published because its origin "
                + "configuration blocks direct publish.", 409))
                .when(service).requireContainerBackedPackagePublishAllowed(eq(REGION), eq(DOMAIN), eq(OWNER),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("my_pkg"));
        byte[] body = multipartWithFile("boundary123", "other-pkg", "my_pkg-1.0.tar.gz", "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
    }

    /**
     * Without a version field the stored file is looked up under the package the filename names, not the form's
     * name, so a different file already stored under that name is still refused rather than overwritten.
     */
    @Test
    void uploadWithoutAVersionFieldIsComparedWithTheFileStoredUnderItsFilenamesPackage() {
        backend.createContext("/simple/other-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/simple/my-pkg/",
                exchange -> respond(exchange, 200, "text/html", "<a href=\"my_pkg-1.0.tar.gz\">my_pkg-1.0.tar.gz</a>"));
        backend.createContext("/packages/my_pkg-1.0.tar.gz",
                exchange -> respond(exchange, 200, "application/octet-stream", "stored content"));
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                uploadReceived.set(true);
            }
            respond(exchange, 200, "text/plain", "");
        });
        byte[] body = multipartWithFile("boundary123", "other-pkg", "my_pkg-1.0.tar.gz", "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY,
                new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
    }

    /**
     * pgermosen's review: pypiserver files {@code foo-1.0-bar-2.0.tar.gz} under {@code foo} even
     * when the form names {@code foo-1.0-bar} at {@code 2.0}, so a block on {@code foo} refuses it.
     */
    @Test
    void uploadIsCheckedAgainstThePackagePypiserverFilesItUnderEvenWithAVersionField() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        doThrow(new AwsException("ConflictException", "Package 'foo' cannot be published because its origin "
                + "configuration blocks direct publish.", 409))
                .when(service).requireContainerBackedPackagePublishAllowed(eq(REGION), eq(DOMAIN), eq(OWNER),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("foo"));
        byte[] body = multipartWithFileAndVersion("boundary123", "foo-1.0-bar", "2.0", "foo-1.0-bar-2.0.tar.gz",
                "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
    }

    /**
     * A version field fitting the filename is not enough: pypiserver reads {@code django-2fa-1.0.tar.gz} as a file
     * of {@code django}, so a form naming {@code django-2fa} at {@code 1.0} is refused rather than stored under one
     * package and checked and booked under another.
     */
    @Test
    void uploadRejectsAVersionedNameThePackagePypiserverFilesItUnderDoesNotMatch() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        byte[] body = multipartWithFileAndVersion("boundary123", "django-2fa", "1.0", "django-2fa-1.0.tar.gz",
                "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY,
                new ByteArrayInputStream(body));

        assertEquals(400, response.getStatus());
        assertEquals(false, uploadReceived.get());
        verify(service, never()).completeContainerBackedPublishIfCurrentRepository(any(), any(), any(), any(),
                any(), any(), any(), any(), anyLong(), anyLong(), any(), any(), anyLong());
    }

    /**
     * Greptile's review: {@code demo-1.0-1-py3-none-any.whl} is a wheel of {@code demo} with build
     * tag {@code 1}, so a block on {@code demo-1.0} must not refuse it.
     */
    @Test
    void aBuildTaggedWheelIsNotRefusedByABlockOnALongerName() {
        backend.createContext("/simple/demo/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> respond(exchange, 200, "text/plain", ""));
        doThrow(new AwsException("ConflictException", "Package 'demo-1.0' cannot be published because its origin "
                + "configuration blocks direct publish.", 409))
                .when(service).requireContainerBackedPackagePublishAllowed(eq(REGION), eq(DOMAIN), eq(OWNER),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("demo-1.0"));
        byte[] body = multipartWithFile("boundary123", "demo", "demo-1.0-1-py3-none-any.whl", "wheel bytes");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(200, response.getStatus());
    }

    @Test
    void uploadForwardsANewFileToTheBackendWhenNothingConflicts() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        AtomicReference<String> receivedBody = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                receivedBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            }
            respond(exchange, 200, "text/plain", "");
        });
        byte[] body = multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.tar.gz", "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(200, response.getStatus());
        assertTrue(receivedBody.get().contains("new content"));
    }

    /**
     * Qodo review finding: a real twine upload that republishes a coordinate an earlier
     * updatePackageVersionsStatus/disposePackageVersions call left Archived or Disposed must not
     * leave that override standing over the fresh content this upload just forwarded.
     */
    @Test
    void uploadWithAVersionFieldClearsAnyStaleStatusOverrideAfterForwardingSucceeds() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> respond(exchange, 200, "text/plain", ""));
        byte[] body = multipartWithFileAndVersion("boundary123", "my-pkg", "1.0.0", "my_pkg-1.0.0.tar.gz",
                "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(200, response.getStatus());
        verify(service).completeContainerBackedPublishIfCurrentRepository(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("pypi"), eq("my-pkg"), eq("1.0.0"), eq(11L), anyLong(),
                isNull(), isNull(), anyLong());
        verify(pypiserver).endUse("pypi-repo-id");
    }

    /**
     * Raised by Greptile's review: pypiserver files an upload under the identity its own filename
     * embeds, never under whatever the form's own name/version fields say. A version field naming
     * an unrelated coordinate (one that is not Archived/Disposed) while the real filename embeds
     * a different version must be refused outright, not let the guard check the harmless
     * coordinate while the real upload lands under the mismatched one regardless.
     */
    @Test
    void uploadRejectsAVersionFieldThatDoesNotMatchTheFilename() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        byte[] body = multipartWithFileAndVersion("boundary123", "my-pkg", "9.9.9", "my_pkg-1.0.0.tar.gz",
                "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(400, response.getStatus());
        assertEquals(false, uploadReceived.get());
        verify(service, never()).requireContainerBackedVersionNotArchivedOrDisposed(any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    /**
     * hectorvent's review of this PR: the fix above only cleared a stale Archived/Disposed
     * override after the sidecar had already accepted the republished content, which the User
     * Guide rules out unconditionally for both statuses. The upload must now be refused before it
     * ever reaches pypiserver.
     */
    @Test
    void uploadRejectsAnArchivedOrDisposedVersionWithoutForwarding() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Disposed "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(any(), eq(DOMAIN), any(),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("my-pkg"), eq("1.0.0"));
        byte[] body = multipartWithFileAndVersion("boundary123", "my-pkg", "1.0.0", "my_pkg-1.0.0.tar.gz",
                "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
        verify(service, never()).completeContainerBackedPublishIfCurrentRepository(any(), any(), any(), any(),
                any(), any(), any(), any(), anyLong(), anyLong(), any(), any(), anyLong());
    }

    /**
     * hectorvent's follow-up on this PR: a missing version field must not let an upload of an
     * Archived/Disposed version through just because there is no explicit coordinate to check.
     * The uploaded filename itself names version 1.0.0, which this package's only override marks
     * Disposed, so the guard must still fire even though the form carries no version field at all.
     */
    @Test
    void uploadWithNoVersionFieldStillRejectsAFilenameNamingAnArchivedOrDisposedVersion() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        when(service.containerBackedOverriddenVersionStatusesByRepository(any(), eq(DOMAIN), any(), eq(REPOSITORY),
                eq("pypi"))).thenReturn(Map.of("my-pkg", Map.of("1.0.0", "Disposed")));
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Disposed "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(any(), eq(DOMAIN), any(),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("my-pkg"), eq("1.0.0"));
        byte[] body = multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.0.tar.gz", "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
    }

    /**
     * Greptile's follow-up review of this PR: the form's own {@code name} field is no more
     * trustworthy than its missing {@code version} field, since pypiserver indexes a real upload
     * by the filename, never the form. {@code other-pkg}'s own overrides (there are none) must not
     * be the only ones checked: the filename actually names {@code my-pkg} version {@code 1.0.0},
     * which is Disposed, so the guard must still fire even though the form's {@code name} claims
     * an unrelated package.
     */
    @Test
    void uploadWithNoVersionFieldStillRejectsAFilenameNamingADifferentArchivedOrDisposedPackage() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/simple/other-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        when(service.containerBackedOverriddenVersionStatusesByRepository(any(), eq(DOMAIN), any(), eq(REPOSITORY),
                eq("pypi"))).thenReturn(Map.of("my-pkg", Map.of("1.0.0", "Disposed")));
        doThrow(new AwsException("ConflictException", "Package version '1.0.0' of package 'my-pkg' is Disposed "
                + "and cannot be republished.", 409))
                .when(service).requireContainerBackedVersionNotArchivedOrDisposed(any(), eq(DOMAIN), any(),
                        eq(REPOSITORY), eq("pypi"), isNull(), eq("my-pkg"), eq("1.0.0"));
        byte[] body = multipartWithFile("boundary123", "other-pkg", "my_pkg-1.0.0.tar.gz", "new content");

        Response response = controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body));

        assertEquals(409, response.getStatus());
        assertEquals(false, uploadReceived.get());
    }

    /**
     * A missing version field has no coordinate to clear or readme to capture, and nothing ties the form's name to
     * the file, so the upload is booked under the package its filename names, where pypiserver files it.
     */
    @Test
    void uploadWithNoVersionFieldCompletesWithoutAVersionCoordinate() {
        backend.createContext("/simple/my-pkg/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> respond(exchange, 200, "text/plain", ""));
        byte[] body = multipartWithFile("boundary123", "other-pkg", "my_pkg-1.0.tar.gz", "new content");

        controller.upload(headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY,
                new ByteArrayInputStream(body));

        verify(service).currentContainerBackedPackageFence(REGION, DOMAIN, OWNER, REPOSITORY, "pypi", null, "my_pkg");
        verify(service).completeContainerBackedPublishIfCurrentRepository(eq(REGION), eq(DOMAIN), eq(OWNER),
                eq(REPOSITORY), eq("pypi-repo-id"), eq("pypi"), eq("my_pkg"), isNull(), eq(11L), anyLong(),
                isNull(), isNull(), anyLong());
        verify(service, never()).requireContainerBackedVersionNotArchivedOrDisposed(any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(pypiserver).endUse("pypi-repo-id");
    }

    /**
     * pypiserver keeps the last {@code content} file part, so that is the one checked, a later file part of another
     * field passed over. pypiserver is handed a body written here rather than the client's: a {@code file_upload} of
     * the checked part and the signature beside it, so the other part and the client's other fields never reach it.
     */
    @Test
    void uploadChecksTheContentPartAndPassesOnOnlyIt() throws IOException {
        AtomicReference<String> forwardedType = new AtomicReference<>();
        AtomicReference<byte[]> forwarded = new AtomicReference<>();
        backend.createContext("/simple/victim/", exchange -> respond(exchange, 404, "text/plain", ""));
        backend.createContext("/", exchange -> {
            forwardedType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            forwarded.set(exchange.getRequestBody().readAllBytes());
            respond(exchange, 200, "text/plain", "");
        });
        String body = uploadAction("b")
                + "--b\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\nvictim\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"comment\"\r\n\r\nnot passed on\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"content\"; filename=\"victim-1.0.tar.gz\"\r\n\r\n"
                + "checked bytes\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"gpg_signature\"; filename=\"victim-1.0.tar.gz.asc\""
                + "\r\n\r\nsignature\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"other\"; filename=\"my_pkg-1.0.tar.gz\"\r\n\r\n"
                + "unchecked bytes\r\n"
                + "--b--\r\n";

        Response response = controller.upload(headers("Bearer good", "multipart/form-data; boundary=b"), DOMAIN,
                REPOSITORY, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));

        assertEquals(200, response.getStatus());
        verify(packageAuthorizer).requirePublish(any(), eq(DOMAIN), eq(REPOSITORY), eq("pypi"),
                eq(new CodeArtifactPackageAuthorizer.PackageName(null, "victim")));
        String passedOn = new String(forwarded.get(), StandardCharsets.UTF_8);
        assertFalse(passedOn.contains("unchecked bytes"), passedOn);
        assertFalse(passedOn.contains("not passed on"), passedOn);
        Path passedOnBody = Files.write(Files.createTempFile("pypi-forwarded-", ".bin"), forwarded.get());
        Path passedOnContent = passedOnBody.resolveSibling(passedOnBody.getFileName() + ".content");
        try {
            MultipartFormParser.ExtractedForm read = MultipartFormParser.extractFilePart(passedOnBody,
                    MultipartFormParser.extractBoundary(forwardedType.get()).orElseThrow(), passedOnContent,
                    MultipartFormParser.FileChoice.lastOf("content", Set.of("gpg_signature")));
            assertEquals(Map.of(":action", "file_upload"), read.fields());
            assertEquals("victim-1.0.tar.gz", read.file().orElseThrow().filename());
            assertEquals("checked bytes", Files.readString(passedOnContent, StandardCharsets.UTF_8));
            assertEquals("victim-1.0.tar.gz.asc", read.smallFiles().get("gpg_signature").filename());
        } finally {
            Files.deleteIfExists(passedOnBody);
            Files.deleteIfExists(passedOnContent);
        }
    }

    /**
     * pypiserver acts on a form's {@code :action}, and {@code remove_pkg} removes the version the form names, so a
     * form asking for anything but {@code file_upload} is refused before it is checked or reaches pypiserver.
     */
    @Test
    void uploadRefusesAFormAskingForAnotherAction() {
        AtomicBoolean uploadReceived = new AtomicBoolean();
        backend.createContext("/", exchange -> {
            uploadReceived.set(true);
            respond(exchange, 200, "text/plain", "");
        });
        String body = "--b\r\nContent-Disposition: form-data; name=\":action\"\r\n\r\nremove_pkg\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\nmy-pkg\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"version\"\r\n\r\n1.0\r\n"
                + "--b\r\nContent-Disposition: form-data; name=\"content\"; filename=\"my_pkg-1.0-py3-none-any.whl\""
                + "\r\n\r\nbytes\r\n"
                + "--b--\r\n";

        Response response = controller.upload(headers("Bearer good", "multipart/form-data; boundary=b"), DOMAIN,
                REPOSITORY, new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)));

        assertEquals(400, response.getStatus());
        assertEquals("Unsupported ':action' field: remove_pkg", response.getEntity());
        assertFalse(uploadReceived.get());
        verify(packageAuthorizer, never()).requirePublish(any(), any(), any(), any(),
                any(CodeArtifactPackageAuthorizer.PackageName.class));
    }

    @Test
    void uploadFailsClosedWhenTheExistenceCheckCannotReachTheBackend() {
        // Nothing listens on this port: the existence check's own connect attempt fails, which
        // must reject the upload rather than silently treating the failure as "not published yet."
        when(pypiserver.ensureReady(eq("pypi-repo-id"), any())).thenReturn("http://127.0.0.1:1");
        byte[] body = multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.tar.gz", "content");

        assertThrows(IllegalStateException.class, () -> controller.upload(
                headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY, new ByteArrayInputStream(body)));
        verify(pypiserver).endUse("pypi-repo-id");
    }

    @Test
    void uploadReleasesTheLeaseOnInvalidMultipartInput() {
        Response response = controller.upload(headers("Bearer good", "application/octet-stream"), DOMAIN,
                REPOSITORY, new ByteArrayInputStream(new byte[] {1}));

        assertEquals(400, response.getStatus());
        verify(pypiserver).endUse("pypi-repo-id");
    }

    @Test
    void concurrentUploadsOfDifferentContentForTheSameNewFilenameAreSerialized() throws Exception {
        CountDownLatch holdFirstCheck = new CountDownLatch(1);
        CountDownLatch firstCheckEntered = new CountDownLatch(1);
        AtomicInteger indexHits = new AtomicInteger(0);
        AtomicBoolean published = new AtomicBoolean(false);

        backend.createContext("/simple/my-pkg/", exchange -> {
            if (indexHits.incrementAndGet() == 1) {
                firstCheckEntered.countDown();
                try {
                    assertTrue(holdFirstCheck.await(5, TimeUnit.SECONDS), "test never released the first check");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (published.get()) {
                respond(exchange, 200, "text/html", "<a href=\"/packages/my_pkg-1.0.tar.gz\">my_pkg-1.0.tar.gz</a>");
            } else {
                respond(exchange, 404, "text/plain", "");
            }
        });
        backend.createContext("/packages/my_pkg-1.0.tar.gz",
                exchange -> respond(exchange, 200, "application/octet-stream", "content-A"));
        backend.createContext("/", exchange -> {
            if ("POST".equals(exchange.getRequestMethod())) {
                published.set(true);
            }
            respond(exchange, 200, "text/plain", "");
        });

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Response> first = pool.submit(() -> controller.upload(
                    headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY,
                    new ByteArrayInputStream(multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.tar.gz", "content-A"))));
            assertTrue(firstCheckEntered.await(5, TimeUnit.SECONDS), "first upload never started its check");

            Future<Response> second = pool.submit(() -> controller.upload(
                    headers("Bearer good", "multipart/form-data; boundary=boundary123"), DOMAIN, REPOSITORY,
                    new ByteArrayInputStream(multipartWithFile("boundary123", "my-pkg", "my_pkg-1.0.tar.gz", "content-B"))));

            // The second upload must block on the same repository's lock, held by the first, and
            // so cannot even reach the backend yet: without the lock this would race ahead and
            // both uploads could observe "not published yet" before either one's POST lands.
            assertThrows(TimeoutException.class, () -> second.get(500, TimeUnit.MILLISECONDS));
            assertEquals(1, indexHits.get(), "second upload must not have reached the backend yet");

            holdFirstCheck.countDown();
            assertEquals(200, first.get(5, TimeUnit.SECONDS).getStatus());
            assertEquals(409, second.get(5, TimeUnit.SECONDS).getStatus());
        } finally {
            pool.shutdownNow();
        }
    }

    private static byte[] readEntity(Response response) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            ((StreamingOutput) response.getEntity()).write(out);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return out.toByteArray();
    }

    private static HttpHeaders headers(String authorization) {
        return headers(authorization, "text/plain");
    }

    private static HttpHeaders headers(String authorization, String contentType) {
        HttpHeaders headers = mock(HttpHeaders.class);
        when(headers.getHeaderString("Authorization")).thenReturn(authorization);
        when(headers.getHeaderString(HttpHeaders.CONTENT_TYPE)).thenReturn(contentType);
        return headers;
    }

    private static byte[] multipart(String boundary, String fieldName, String value) {
        String body = uploadAction(boundary) + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"" + fieldName + "\"\r\n\r\n"
                + value + "\r\n"
                + "--" + boundary + "--\r\n";
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] multipartWithFile(String boundary, String packageName, String filename, String content) {
        String body = uploadAction(boundary) + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"name\"\r\n\r\n"
                + packageName + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"content\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n"
                + content + "\r\n"
                + "--" + boundary + "--\r\n";
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] multipartWithFileAndVersion(String boundary, String packageName, String version,
            String filename, String content) {
        String body = uploadAction(boundary) + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"name\"\r\n\r\n"
                + packageName + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"version\"\r\n\r\n"
                + version + "\r\n"
                + "--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"content\"; filename=\"" + filename + "\"\r\n"
                + "Content-Type: application/octet-stream\r\n\r\n"
                + content + "\r\n"
                + "--" + boundary + "--\r\n";
        return body.getBytes(StandardCharsets.UTF_8);
    }

    /** The {@code :action} field twine sends first in every upload. */
    private static String uploadAction(String boundary) {
        return "--" + boundary + "\r\nContent-Disposition: form-data; name=\":action\"\r\n\r\nfile_upload\r\n";
    }

    private static void respond(HttpExchange exchange, int status, String contentType,
                                 String body) throws IOException {
        respond(exchange, status, contentType, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void respond(HttpExchange exchange, int status, String contentType,
                                 byte[] body) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", contentType);
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
