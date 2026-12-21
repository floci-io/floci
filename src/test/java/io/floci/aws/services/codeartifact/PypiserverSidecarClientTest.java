package io.floci.aws.services.codeartifact;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.PerKeyContainerPool;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * Wire-contract tests for {@link PypiserverSidecarClient} against a JDK {@code HttpServer} standing
 * in for a running pypiserver container. The container is registered in the manager's pool
 * directly, so readiness resolves to the fake server without any Docker daemon.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class PypiserverSidecarClientTest {

    private final ContainerBuilder containerBuilder = mock(ContainerBuilder.class);
    private final ContainerLifecycleManager lifecycleManager = mock(ContainerLifecycleManager.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class);

    private HttpServer backend;
    private String backendUrl;

    @BeforeEach
    void setUpBackend() throws Exception {
        backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        backend.createContext("/health", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        backend.start();
        backendUrl = "http://127.0.0.1:" + backend.getAddress().getPort();
    }

    @AfterEach
    void tearDownBackend() {
        backend.stop(0);
    }

    @Test
    void defaultTransportDoesNotRequestAnH2cUpgrade() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        AtomicReference<String> upgrade = new AtomicReference<>("request not received");
        backend.createContext("/simple/demo-pkg/", exchange -> {
            upgrade.set(exchange.getRequestHeaders().getFirst("Upgrade"));
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        PypiserverSidecarClient defaultClient = new PypiserverSidecarClient(manager, JacksonConfig.jsonMapper());

        assertTrue(defaultClient.fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null,
                "demo-pkg", "1.0.0", "demo_pkg-1.0.0.tar.gz").isEmpty());
        assertNull(upgrade.get(), "the pinned pypiserver accepts HTTP/1.1 without an h2c upgrade");
    }

    @Test
    void fetchPackageVersionAssetGetsTheFlatPackagesPath() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithSimpleIndex("demo-pkg", "demo_pkg-1.0.0.tar.gz");
        backend.createContext("/packages/demo_pkg-1.0.0.tar.gz", exchange -> {
            byte[] body = "sdist bytes".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "1.0.0", "demo_pkg-1.0.0.tar.gz");

        assertTrue(result.isPresent());
        assertEquals("sdist bytes", new String(result.get(), StandardCharsets.UTF_8));
    }

    /**
     * {@link #fetchPackageVersionAssetGetsTheFlatPackagesPath}'s own streamed sibling: same wire
     * behavior, but the caller gets an open {@link InputStream} plus the real {@code
     * Content-Length} instead of an already-resident {@code byte[]}.
     */
    @Test
    void fetchPackageVersionAssetStreamedGetsTheFlatPackagesPath() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithSimpleIndex("demo-pkg", "demo_pkg-1.0.0.tar.gz");
        backend.createContext("/packages/demo_pkg-1.0.0.tar.gz", exchange -> {
            byte[] body = "sdist bytes".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<RepositorySidecarManager.StreamedAsset> result = client(manager).fetchPackageVersionAssetStreamed(
                "pypi-repo-1", "dom", "repo", null, "demo-pkg", "1.0.0", "demo_pkg-1.0.0.tar.gz");

        assertTrue(result.isPresent());
        try (InputStream in = result.get().content()) {
            assertEquals("sdist bytes", new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
        assertEquals(11, result.get().contentLength());
    }

    /**
     * {@link PypiserverSidecarClient#storePackageVersionAsset(String, String, String, String,
     * String, String, String, Path, long)}'s own wire contract: the staged file's real content
     * ends up in the multipart body's {@code content} part, not just some bytes of the right
     * length, built via {@code BodyPublishers.concat} rather than one combined array.
     */
    @Test
    void storePackageVersionAssetStreamedSendsTheStagedFilesRealContent() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        Path staged = Files.createTempFile("pypiserver-client-test-", ".tmp");
        Files.writeString(staged, "staged sdist bytes");
        AtomicReference<byte[]> received = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            received.set(exchange.getRequestBody().readAllBytes());
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        try {
            client(manager).storePackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg", "1.0.0",
                    "demo_pkg-1.0.0.tar.gz", staged, Files.size(staged));
        } finally {
            Files.deleteIfExists(staged);
        }

        String body = new String(received.get(), StandardCharsets.UTF_8);
        assertTrue(body.contains("staged sdist bytes"));
    }

    /**
     * The fix for a real finding: the filename alone was trusted as proof of version, so a caller
     * could request a different (even nonexistent) version and still get back a real file that
     * actually belongs to a version it never named.
     */
    @Test
    void fetchPackageVersionAssetReturnsEmptyWhenTheRequestedVersionDoesNotMatchTheFilename() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithSimpleIndex("demo-pkg", "demo_pkg-1.0.0.tar.gz");
        backend.createContext("/packages/demo_pkg-1.0.0.tar.gz", exchange -> {
            byte[] body = "should never be served".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "9.9.9", "demo_pkg-1.0.0.tar.gz");

        assertTrue(result.isEmpty());
    }

    /**
     * The fix for a real finding: a plain substring check on {@code "-" + version} would wrongly
     * accept this, since {@code pkg-1.0.1-...} literally contains the text {@code -1.0.} even
     * though the file's real version is {@code 1.0.1}, not {@code 1.0}.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfTheFilenamesRealVersion() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithSimpleIndex("demo-pkg", "demo_pkg-1.0.1-py3-none-any.whl");
        backend.createContext("/packages/demo_pkg-1.0.1-py3-none-any.whl", exchange -> {
            byte[] body = "should never be served".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "1.0", "demo_pkg-1.0.1-py3-none-any.whl");

        assertTrue(result.isEmpty());
    }

    /**
     * The fix for a real finding on top of the previous one: a PEP 440 pre/post/dev-release
     * suffix also starts right after the matched version text with a letter, not a digit, so the
     * first boundary fix (reject only when followed by another digit) still wrongly accepted
     * {@code 1.0.post1}, {@code 1.0.dev1}, and {@code 1.0.rc1} as if they were plain {@code 1.0}.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAPostReleaseSuffix() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.post1");
    }

    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfADevReleaseSuffix() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.dev1");
    }

    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAReleaseCandidateSuffix() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.rc1");
    }

    /**
     * The fix for a real finding: {@code +} introduces a PEP 440 local-version segment, so
     * whatever follows it is always part of a longer, different version. {@code 1.0+linux} is
     * not {@code 1.0}, but a {@code +} used to be treated the same as a wheel tag's {@code -} and
     * accepted as ending the version field right there.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfALocalVersionSegment() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0+linux");
    }

    /**
     * The fix for a real finding: PEP 440 allows a bare {@code -<digits>} right after a release
     * segment, with no keyword at all, as a legacy, implicit way of writing a post-release
     * ({@code 1.0-1} means {@code 1.0.post1}). The old check treated every {@code -} right after
     * a matched version as an unconditional boundary, so this legacy form wasn't recognized as a
     * continuation.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAnImplicitPostRelease() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0-1");
    }

    /**
     * Same finding, the explicit-keyword form of a legacy post-release separator: PEP 440 also
     * allows {@code -} (not just {@code .}) directly before {@code post}/{@code dev}/{@code rc}.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAHyphenSeparatedPostRelease() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0-post1");
    }

    /**
     * The fix for a real finding: {@code pre}, {@code preview}, and {@code c} are all PEP 440
     * aliases for {@code rc}, and weren't in the continuation list, so a filename using one of
     * them could sail through as if it were the plain requested version.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAPreReleaseAlias() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.pre1");
    }

    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAPreviewReleaseAlias() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.preview1");
    }

    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAShorthandReleaseCandidateAlias() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.c1");
    }

    /**
     * Same finding, the post-release side: {@code r} is a PEP 440 alias for {@code post}/{@code
     * rev}, wasn't recognized either, and sits one character shorter than {@code rev} so it needs
     * its own coverage.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAShorthandPostReleaseAlias() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0-r1");
    }

    /**
     * PEP 440 reads a version's letters without regard to case ("All ascii letters should be interpreted case
     * insensitively within a version"), so an uppercase keyword or alias continues the version as a lowercase one
     * does: {@code 1.0.RC1} is not {@code 1.0}.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAnUppercaseReleaseCandidate() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.RC1");
    }

    @Test
    void fetchPackageVersionAssetRejectsAVersionThatIsOnlyAPrefixOfAnUppercaseShorthandBetaAlias() throws Exception {
        assertRequestedVersionRejectedAgainstRealVersion("1.0.B2");
    }

    /**
     * The fix for a real finding on the opposite side of the same area: a PEP 427 wheel build tag
     * ({@code digit+ letter*}, placed between the version and the python/abi/platform tags) looks
     * exactly like PEP 440's implicit post-release numeral at the point this check inspects, but
     * actually ends the version right there rather than continuing it. {@code demo_pkg-1.0-1-py3-
     * none-any.whl} is version {@code 1.0} with build tag {@code 1}, not version {@code 1.0.post1}.
     */
    @Test
    void fetchPackageVersionAssetAcceptsAWheelBuildTagRatherThanTreatingItAsAPostRelease() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithSimpleIndex("demo-pkg", "demo_pkg-1.0-1-py3-none-any.whl");
        backend.createContext("/packages/demo_pkg-1.0-1-py3-none-any.whl", exchange -> {
            byte[] body = "wheel bytes".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "1.0", "demo_pkg-1.0-1-py3-none-any.whl");

        assertTrue(result.isPresent());
        assertEquals("wheel bytes", new String(result.get(), StandardCharsets.UTF_8));
    }

    /**
     * The fix for a real finding: a package name can itself contain a run of digits that looks
     * like a version, and a legacy sdist filename (pre-dating the PEP 625 escaping modern
     * {@code demo_pkg-1.0.0.tar.gz}-style filenames in this test class use) keeps the project
     * name's own hyphens literal rather than underscoring them. A package literally named {@code
     * foo-1.0-bar} at version {@code 2.0} then produces the filename {@code
     * foo-1.0-bar-2.0.tar.gz}; the old check only looked at what followed a {@code -<version>}
     * match, so the {@code -1.0-} inside the name portion looked like a complete, valid version
     * {@code 1.0} on its own, serving the version-2.0 asset for a request asking for 1.0. Fixed
     * by also requiring that what precedes the match is exactly the requested package name,
     * normalized the same way the simple-index lookup normalizes it; this filenameEmbedsVersion
     * check now fails before any request is even sent.
     */
    @Test
    void fetchPackageVersionAssetRejectsAVersionThatOnlyMatchesInsideThePackageNamePortion() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "foo-1.0-bar",
                "1.0", "foo-1.0-bar-2.0.tar.gz");

        assertTrue(result.isEmpty());
    }

    private void assertRequestedVersionRejectedAgainstRealVersion(String realVersion) throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        String filename = "demo_pkg-" + realVersion + ".tar.gz";
        respondWithSimpleIndex("demo-pkg", filename);
        backend.createContext("/packages/" + filename, exchange -> {
            byte[] body = "should never be served".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "1.0", filename);

        assertTrue(result.isEmpty(), "version 1.0 must not match " + filename);
    }

    /**
     * The fix for a real finding: the package-index check used to be a plain substring search,
     * which a shorter real filename that happens to be a substring of a different, longer real
     * filename could pass incorrectly.
     */
    @Test
    void fetchPackageVersionAssetRequiresAnExactIndexEntryNotASubstringMatch() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        // The index genuinely lists a longer filename that contains the requested, shorter one as
        // a substring; the shorter one was never actually published on its own.
        respondWithSimpleIndex("demo-pkg", "demo_pkg-1.0.0.tar.gz.asc");
        backend.createContext("/packages/demo_pkg-1.0.0.tar.gz", exchange -> {
            byte[] body = "should never be served".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "1.0.0", "demo_pkg-1.0.0.tar.gz");

        assertTrue(result.isEmpty());
    }

    @Test
    void fetchPackageVersionAssetReturnsEmptyWhenThePackageWasNeverUploaded() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        backend.createContext("/simple/demo-pkg/", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "1.0.0", "missing.whl");

        assertTrue(result.isEmpty());
    }

    /**
     * The fix for a real finding: pypiserver serves every file it holds flatly, regardless of
     * which package it belongs to, so without checking the named package's own simple index first,
     * a caller could name a real file that belongs to a different package in the same repository
     * and get it back under the wrong package's name.
     */
    @Test
    void fetchPackageVersionAssetReturnsEmptyWhenTheFileBelongsToADifferentPackage() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithSimpleIndex("demo-pkg", "demo_pkg-1.0.0.tar.gz");
        backend.createContext("/packages/other_pkg-1.0.0.tar.gz", exchange -> {
            byte[] body = "should never be served".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "demo-pkg",
                "1.0.0", "other_pkg-1.0.0.tar.gz");

        assertTrue(result.isEmpty());
    }

    @Test
    void fetchPackageVersionAssetThrowsRatherThanReportingNotFoundOnASidecarServerError() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        backend.createContext("/simple/demo-pkg/", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });

        assertThrows(IllegalStateException.class, () -> client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom",
                "repo", null, "demo-pkg", "1.0.0", "demo_pkg-1.0.0.tar.gz"));
    }

    /**
     * The fix for a real finding: the normalized package name used to be spliced straight into
     * {@code /simple/<normalized>/}. A {@code /} inside {@code packageName} would then be
     * indistinguishable from the real separators around it and could splice in extra path
     * segments. Fixed by percent-encoding the normalized name via {@code encodeSegment} before
     * it's placed in the path, so a {@code /} inside it survives only as a literal {@code %2F}
     * within that one segment. {@code packageName} is {@code a/../b}, not a cleaner {@code ../..}:
     * the PEP 503 normalization this method already applies collapses runs of {@code -_.} to a
     * single {@code -} first, which would otherwise quietly absorb a pure dot-segment attempt
     * before it ever reached the encoding this test is checking.
     */
    @Test
    void fetchPackageVersionAssetTreatsASlashInThePackageNameAsLiteralNotAStructuralSeparator() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        AtomicReference<String> observedRawPath = new AtomicReference<>();
        backend.createContext("/", exchange -> {
            observedRawPath.set(exchange.getRequestURI().getRawPath());
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        Optional<byte[]> result = client(manager).fetchPackageVersionAsset("pypi-repo-1", "dom", "repo", null, "a/../b",
                "1.0.0", "a/-/b-1.0.0.tar.gz");

        assertTrue(result.isEmpty());
        assertEquals("/simple/a%2F-%2Fb/", observedRawPath.get());
    }

    /**
     * Confirmed live: pypiserver's own management endpoint ({@code POST /} with
     * {@code :action=remove_pkg}) only deletes one exact name/version pair per call, matched
     * against the literal, unnormalized name it derived from the uploaded filename, not the PEP 503
     * normalized form the simple index uses. An sdist and a wheel of the very same release can
     * legitimately differ there ({@code demo-pkg} versus {@code demo_pkg}), so this proves
     * {@code deletePackage} recovers each file's own name from the JSON listing and removes both,
     * rather than deleting by one shared name and silently leaving the other file behind.
     */
    @Test
    void deletePackageRemovesEveryFileUnderItsOwnRecoveredNameNotOneSharedName() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithJsonReleases("demo-pkg",
                Map.of("1.0.0", List.of("demo-pkg-1.0.0.tar.gz", "demo_pkg-1.0.0-py3-none-any.whl")));
        List<String> removeBodies = new CopyOnWriteArrayList<>();
        backend.createContext("/", exchange -> {
            removeBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        client(manager).deletePackage("pypi-repo-1", "dom", "repo", null, "demo-pkg");

        assertEquals(2, removeBodies.size());
        assertTrue(removeBodies.stream().anyMatch(b -> b.contains("name=demo-pkg") && b.contains("version=1.0.0")),
                "expected a remove_pkg call for the sdist's own name: " + removeBodies);
        assertTrue(removeBodies.stream().anyMatch(b -> b.contains("name=demo_pkg") && b.contains("version=1.0.0")),
                "expected a remove_pkg call for the wheel's own name: " + removeBodies);
    }

    /**
     * A 404 from {@code remove_pkg} means it matched nothing for that exact name/version, which
     * happens for real when an earlier call in the same {@code deletePackage} loop already removed
     * every file sharing it; {@code deletePackage} must treat that as already done, not a failure.
     */
    @Test
    void deletePackageToleratesANotFoundResponseFromRemovePkgAsAlreadyRemoved() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithJsonReleases("demo-pkg", Map.of("1.0.0", List.of("demo-pkg-1.0.0.tar.gz")));
        backend.createContext("/", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        client(manager).deletePackage("pypi-repo-1", "dom", "repo", null, "demo-pkg");
    }

    /** A package with no releases at all deletes nothing and does not fail. */
    @Test
    void deletePackageIsANoOpForAPackageThatWasNeverUploaded() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        backend.createContext("/demo-pkg/json", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        backend.createContext("/", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });

        client(manager).deletePackage("pypi-repo-1", "dom", "repo", null, "demo-pkg");
    }

    @Test
    void deletePackageThrowsRatherThanReportingNotFoundWhenListingVersionsFails() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        backend.createContext("/demo-pkg/json", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });

        assertThrows(IllegalStateException.class,
                () -> client(manager).deletePackage("pypi-repo-1", "dom", "repo", null, "demo-pkg"));
    }

    @Test
    void deletePackageThrowsRatherThanReportingNotFoundOnARemovePkgServerError() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithJsonReleases("demo-pkg", Map.of("1.0.0", List.of("demo-pkg-1.0.0.tar.gz")));
        backend.createContext("/", exchange -> {
            exchange.sendResponseHeaders(500, -1);
            exchange.close();
        });

        assertThrows(IllegalStateException.class,
                () -> client(manager).deletePackage("pypi-repo-1", "dom", "repo", null, "demo-pkg"));
    }

    @Test
    void listPackageVersionDependenciesParsesRequiresDistFromARealWheel() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        String filename = "demo_pkg-1.0.0-py3-none-any.whl";
        respondWithJsonReleases("demo-pkg", Map.of("1.0.0", List.of(filename)));
        respondWithSimpleIndex("demo-pkg", filename);
        byte[] wheel = buildWheel("demo_pkg-1.0.0.dist-info/METADATA",
                "Metadata-Version: 2.1\nName: demo-pkg\nRequires-Dist: requests (>=2.0.0)\n");
        backend.createContext("/packages/" + filename, exchange -> {
            exchange.sendResponseHeaders(200, wheel.length);
            exchange.getResponseBody().write(wheel);
            exchange.close();
        });

        List<CodeArtifactService.PackageDependency> dependencies = client(manager).listPackageVersionDependencies(
                "pypi-repo-1", "dom", "repo", null, "demo-pkg", "1.0.0");

        assertEquals(List.of(new CodeArtifactService.PackageDependency(null, "requests", "Requires-Dist",
                "(>=2.0.0)")), dependencies);
    }

    /**
     * {@code .tar.bz2}/{@code .tar.xz} are real, {@code ARCHIVE_SUFFIX}-recognized sdist formats
     * this reader deliberately never attempts to decompress (bzip2/xz would need a new runtime
     * dependency) — a version available only in one of those must come back empty, not throw.
     */
    @Test
    void listPackageVersionDependenciesIsEmptyWhenTheVersionHasNoWheelOrSupportedSdist() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        respondWithJsonReleases("demo-pkg", Map.of("1.0.0", List.of("demo_pkg-1.0.0.tar.bz2")));

        List<CodeArtifactService.PackageDependency> dependencies = client(manager).listPackageVersionDependencies(
                "pypi-repo-1", "dom", "repo", null, "demo-pkg", "1.0.0");

        assertTrue(dependencies.isEmpty());
    }

    /** {@code .tgz} is the same real gzip+tar format as {@code .tar.gz}, just a shorter suffix. */
    @Test
    void listPackageVersionDependenciesParsesRequiresDistFromARealTgzSdist() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        String filename = "demo_pkg-1.0.0.tgz";
        respondWithJsonReleases("demo-pkg", Map.of("1.0.0", List.of(filename)));
        respondWithSimpleIndex("demo-pkg", filename);
        byte[] sdist = buildTarGzSdist("demo_pkg-1.0.0/PKG-INFO",
                "Metadata-Version: 2.1\nName: demo-pkg\nRequires-Dist: requests (>=2.0.0)\n");
        backend.createContext("/packages/" + filename, exchange -> {
            exchange.sendResponseHeaders(200, sdist.length);
            exchange.getResponseBody().write(sdist);
            exchange.close();
        });

        List<CodeArtifactService.PackageDependency> dependencies = client(manager).listPackageVersionDependencies(
                "pypi-repo-1", "dom", "repo", null, "demo-pkg", "1.0.0");

        assertEquals(List.of(new CodeArtifactService.PackageDependency(null, "requests", "Requires-Dist",
                "(>=2.0.0)")), dependencies);
    }

    /** {@code .zip} is a real, pypiserver-recognized sdist format alongside {@code .tar.gz}. */
    @Test
    void listPackageVersionDependenciesParsesRequiresDistFromARealZipSdist() throws Exception {
        PypiserverSidecarManager manager = manager();
        seedPooledContainer(manager, "pypi-repo-1", "tracked-pypiserver-1", backendUrl);
        String filename = "demo_pkg-1.0.0.zip";
        respondWithJsonReleases("demo-pkg", Map.of("1.0.0", List.of(filename)));
        respondWithSimpleIndex("demo-pkg", filename);
        byte[] sdist = buildWheel("demo_pkg-1.0.0/PKG-INFO",
                "Metadata-Version: 2.1\nName: demo-pkg\nRequires-Dist: requests (>=2.0.0)\n");
        backend.createContext("/packages/" + filename, exchange -> {
            exchange.sendResponseHeaders(200, sdist.length);
            exchange.getResponseBody().write(sdist);
            exchange.close();
        });

        List<CodeArtifactService.PackageDependency> dependencies = client(manager).listPackageVersionDependencies(
                "pypi-repo-1", "dom", "repo", null, "demo-pkg", "1.0.0");

        assertEquals(List.of(new CodeArtifactService.PackageDependency(null, "requests", "Requires-Dist",
                "(>=2.0.0)")), dependencies);
    }

    private static byte[] buildTarGzSdist(String entryName, String content) throws Exception {
        byte[] contentBytes = content.getBytes(StandardCharsets.UTF_8);
        byte[] header = new byte[512];
        byte[] nameBytes = entryName.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(nameBytes, 0, header, 0, nameBytes.length);
        byte[] sizeOctal = String.format("%011o", contentBytes.length).getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(sizeOctal, 0, header, 124, sizeOctal.length);
        header[156] = '0';
        ByteArrayOutputStream tar = new ByteArrayOutputStream();
        tar.write(header);
        tar.write(contentBytes);
        tar.write(new byte[(512 - contentBytes.length % 512) % 512]);
        tar.write(new byte[1024]);
        ByteArrayOutputStream gzipped = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(gzipped)) {
            gzip.write(tar.toByteArray());
        }
        return gzipped.toByteArray();
    }

    private static byte[] buildWheel(String entryName, String metadataText) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(out)) {
            zip.putNextEntry(new ZipEntry(entryName));
            zip.write(metadataText.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return out.toByteArray();
    }

    private void respondWithJsonReleases(String packageName, Map<String, List<String>> releases) {
        StringBuilder json = new StringBuilder("{\"info\":{\"version\":\"\"},\"releases\":{");
        boolean firstVersion = true;
        for (Map.Entry<String, List<String>> release : releases.entrySet()) {
            if (!firstVersion) {
                json.append(',');
            }
            firstVersion = false;
            json.append('"').append(release.getKey()).append("\":[");
            boolean firstFile = true;
            for (String filename : release.getValue()) {
                if (!firstFile) {
                    json.append(',');
                }
                firstFile = false;
                json.append("{\"url\":\"/packages/").append(filename).append("\"}");
            }
            json.append(']');
        }
        json.append("}}");
        byte[] bytes = json.toString().getBytes(StandardCharsets.UTF_8);
        backend.createContext("/" + packageName + "/json", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    private void respondWithSimpleIndex(String packageName, String filename) {
        String html = "<a href=\"/packages/" + filename + "\">" + filename + "</a>";
        backend.createContext("/simple/" + packageName + "/", exchange -> {
            byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
    }

    /**
     * Raised by hectorvent's review: every CodeArtifact repository gets a pypi sidecar id at
     * creation regardless of whether it is ever actually used through pypi, so {@code
     * ListPackages} with no format filter must not start this repository's own pypiserver
     * container just to find out it was never used. No context is registered on {@code backend}
     * at all here: a real container start would have nothing to connect to and throw.
     */
    @Test
    void listPackagesReturnsEmptyWithoutStartingAContainerThatWasNeverUsed() {
        PypiserverSidecarManager manager = manager();

        List<RepositorySidecarManager.PackageIdentifier> packages = client(manager).listPackages("pypi-repo-1",
                "dom", "repo");

        assertTrue(packages.isEmpty());
    }

    private PypiserverSidecarManager manager() {
        return new PypiserverSidecarManager(containerBuilder, lifecycleManager, config,
                new CodeArtifactContainerRuns(lifecycleManager, config).containers());
    }

    private PypiserverSidecarClient client(PypiserverSidecarManager manager) {
        return new PypiserverSidecarClient(manager, JacksonConfig.jsonMapper(), HttpClient.newHttpClient());
    }

    @SuppressWarnings("unchecked")
    private static void seedPooledContainer(PypiserverSidecarManager manager, String key, String containerId,
                                              String url) throws Exception {
        Field poolField = PypiserverSidecarManager.class.getDeclaredField("pool");
        poolField.setAccessible(true);
        PerKeyContainerPool pool = (PerKeyContainerPool) poolField.get(manager);

        Field containersField = PerKeyContainerPool.class.getDeclaredField("containers");
        containersField.setAccessible(true);
        ConcurrentHashMap<String, PerKeyContainerPool.StartedContainer> containers =
                (ConcurrentHashMap<String, PerKeyContainerPool.StartedContainer>) containersField.get(pool);
        containers.put(key, new PerKeyContainerPool.StartedContainer(containerId, url));
    }

    /**
     * Each expected name is what pypiserver 2.4.2's own guess_pkgname_and_version returns for the
     * same filename, run inside the pinned image: the port must file an upload under exactly the
     * package pypiserver does, build-tagged wheels and names with a {@code -<digit>} run included.
     */
    @Test
    void guessPackageNameMatchesPypiserversOwnFilenameParser() {
        assertEquals(Optional.of("my_pkg"), PypiserverSidecarClient.guessPackageName("my_pkg-1.0.tar.gz"));
        assertEquals(Optional.of("foo"), PypiserverSidecarClient.guessPackageName("foo-1.0-bar-2.0.tar.gz"));
        assertEquals(Optional.of("mypkg"), PypiserverSidecarClient.guessPackageName("mypkg-dev.tar.gz"));
        assertEquals(Optional.of("demo"), PypiserverSidecarClient.guessPackageName("demo-1.0-1-py3-none-any.whl"));
        assertEquals(Optional.of("demo"), PypiserverSidecarClient.guessPackageName("demo-1.0-py3-none-any.whl"));
        assertEquals(Optional.of("My.Pkg"), PypiserverSidecarClient.guessPackageName("My.Pkg-2.0b1.zip"));
        assertEquals(Optional.of("pkg"), PypiserverSidecarClient.guessPackageName("pkg-1.0-py3.11-linux.egg"));
        assertEquals(Optional.of("pkg"), PypiserverSidecarClient.guessPackageName("pkg-1.0.win-amd64-py3.9.exe"));
        assertEquals(Optional.of("pkg"), PypiserverSidecarClient.guessPackageName("pkg.tar.gz"));
        assertEquals(Optional.of("pkg"), PypiserverSidecarClient.guessPackageName("pkg-1.0.tar.gz.asc"));
        assertEquals(Optional.of("a-b"), PypiserverSidecarClient.guessPackageName("a-b-c.tgz"));
        assertEquals(Optional.empty(), PypiserverSidecarClient.guessPackageName("notapackage.txt"));
        assertEquals(Optional.empty(), PypiserverSidecarClient.guessPackageName("pkg-1.0.whl"));
    }
}
