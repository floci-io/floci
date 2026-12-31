package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.Utf8;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationTokenScope;
import io.vertx.core.Context;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.file.AsyncFile;
import io.vertx.core.file.OpenOptions;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.streams.ReadStream;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntConsumer;
import java.util.regex.Pattern;

/**
 * Proxies the real npm registry protocol through Floci to the per-repository Verdaccio container
 * backing {@code GetRepositoryEndpoint}'s {@code npm} format
 * ({@code /codeartifact/npm/<domain>/<repository>/}). A raw streaming proxy, not a JAX-RS
 * controller, since npm's wire protocol has no fixed path shape (package metadata, scoped
 * packages with an encoded slash, tarball downloads, publish) the way Maven's GAV layout does;
 * Verdaccio already speaks that protocol correctly, so this only needs to authenticate the
 * request and forward it.
 *
 * <p>Real CodeArtifact npm auth is {@code Authorization: Bearer <token>} (npm's own
 * {@code _authToken} config always sends Bearer, unlike Maven's HTTP wagon), so unlike
 * {@code CodeArtifactMavenController} there is no Basic-auth form to also accept here.
 */
@ApplicationScoped
public class CodeArtifactNpmDataPlane {

    private static final Logger LOG = Logger.getLogger(CodeArtifactNpmDataPlane.class);
    private static final String PREFIX = "/codeartifact/npm/";
    private static final String SERVICE_KEY = "codeartifact";
    private static final String BEARER_PREFIX = "Bearer ";
    private static final int MAX_CONCURRENT_PREFLIGHTS = 4;
    private static final int MAX_QUEUED_PREFLIGHTS = 64;
    /** The {@code /%40} Verdaccio's {@code encodeScopePackage} turns into {@code /@} before routing a request. */
    private static final Pattern ENCODED_SCOPE_MARK = Pattern.compile("/%40");
    /** The slash after a scope, which {@code encodeScopePackage} then turns into {@code %2F}. */
    private static final Pattern SCOPE_SEPARATOR = Pattern.compile("(/@[^/%]+)/(?!$)");
    private static final Set<String> HOP_BY_HOP_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailers", "transfer-encoding", "upgrade", "authorization", "host");

    private final CodeArtifactService service;
    private final VerdaccioSidecarClient verdaccioClient;
    private final CodeArtifactNpmExternalConnectionImporter externalConnectionImporter;
    private final CodeArtifactNpmUpstreamRepositoryImporter upstreamRepositoryImporter;
    private final ServiceConfigAccess serviceConfigAccess;
    private final Vertx vertx;
    private final HttpClient proxyClient;
    private final ObjectMapper mapper;
    private final CodeArtifactPackageAuthorizer packageAuthorizer;
    /** Bounds concurrent spooled publishes, which each hold a temp file and a scan in progress. */
    private final PreflightGate preflights = new PreflightGate(MAX_CONCURRENT_PREFLIGHTS, MAX_QUEUED_PREFLIGHTS);

    @Inject
    public CodeArtifactNpmDataPlane(CodeArtifactService service, VerdaccioSidecarClient verdaccioClient,
                                     CodeArtifactNpmExternalConnectionImporter externalConnectionImporter,
                                     CodeArtifactNpmUpstreamRepositoryImporter upstreamRepositoryImporter,
                                     ServiceConfigAccess serviceConfigAccess, Vertx vertx, ObjectMapper mapper,
                                     CodeArtifactPackageAuthorizer packageAuthorizer) {
        this.service = service;
        this.verdaccioClient = verdaccioClient;
        this.externalConnectionImporter = externalConnectionImporter;
        this.upstreamRepositoryImporter = upstreamRepositoryImporter;
        this.serviceConfigAccess = serviceConfigAccess;
        this.vertx = vertx;
        this.proxyClient = vertx.createHttpClient(new HttpClientOptions()
                .setConnectTimeout(5_000)
                .setKeepAlive(true));
        this.mapper = mapper;
        this.packageAuthorizer = packageAuthorizer;
    }

    void register(@Observes Router router) {
        router.route(PREFIX + "*").handler(this::handle);
    }

    /**
     * A raw Vert.x route, unlike {@code CodeArtifactMavenController}, never passes through
     * {@code ServiceEnabledFilter} (a JAX-RS {@code ContainerRequestFilter}), so a disabled
     * {@code codeartifact} service has to be checked here explicitly or this route would keep
     * serving npm reads and publishes regardless.
     */
    private void handle(RoutingContext context) {
        if (!serviceConfigAccess.isEnabled(SERVICE_KEY)) {
            context.next();
            return;
        }
        Optional<NpmRequest> request = requestFor(context.request().path());
        if (request.isEmpty()) {
            context.next();
            return;
        }
        NpmRequest npmRequest = request.get();

        String token = extractToken(context);
        Optional<AuthorizationTokenScope> scope =
                token == null ? Optional.empty() : service.resolveAuthorizationToken(token, npmRequest.domain());
        if (scope.isEmpty()) {
            context.response().putHeader("WWW-Authenticate", "Bearer").setStatusCode(401).end();
            return;
        }
        Optional<Callable<Optional<String>>> refusal = packageAuthorizer.checksPackageRequests()
                ? refusalOf(context.request().method(), npmRequest, scope.get(),
                        RequestConnection.of(context.request()))
                : Optional.empty();
        if (refusal.isPresent()) {
            // Decided off the event loop: the check reads the token's caller's policies from IAM's storage.
            context.request().pause();
            vertx.executeBlocking(refusal.get(), false).onComplete(decided -> {
                        context.request().resume();
                        if (decided.failed()) {
                            context.fail(decided.cause());
                        } else if (decided.result().isPresent()) {
                            context.response().putHeader("Content-Type", "text/plain").setStatusCode(403)
                                    .end(decided.result().get());
                        } else {
                            serve(context, npmRequest, scope.get());
                        }
                    });
            return;
        }
        serve(context, npmRequest, scope.get());
    }

    /**
     * What a request is checked as under IAM enforcement: a GET or HEAD as a read, and a request that writes to a
     * package ({@link #packageWrite}) as a publish or a tag change of that package; nothing for another request, which
     * no page of the user guide names a permission for.
     */
    private Optional<Callable<Optional<String>>> refusalOf(HttpMethod method, NpmRequest npmRequest,
            AuthorizationTokenScope scope, RequestConnection connection) {
        if (method == HttpMethod.GET || method == HttpMethod.HEAD) {
            return Optional.of(() -> packageAuthorizer.readRefusal(scope, npmRequest.domain(),
                    npmRequest.repository(), connection));
        }
        return packageWrite(method, npmRequest.rest()).map(write -> write.tagChange()
                ? () -> packageAuthorizer.tagChangeRefusal(scope, npmRequest.domain(), npmRequest.repository(), "npm",
                        write.named(), connection)
                : () -> packageAuthorizer.publishRefusal(scope, npmRequest.domain(), npmRequest.repository(), "npm",
                        write.named(), connection));
    }

    /** What a request that writes to a package does to it, as the pinned Verdaccio routes it. */
    enum WriteKind {
        /** A package document, which publishes the version whose tarball it attaches, if it attaches one. */
        DOCUMENT,
        /** A package document at a revision, which also rewrites the package as it says, removing what it omits. */
        REVISION,
        /** A tarball sent on its own, which Verdaccio stores under the package without adding a version. */
        TARBALL,
        /** A change of the package's dist-tags. */
        TAG_CHANGE
    }

    /**
     * A request that writes to a package: what it does, and the package it names, null when its name does not
     * decode. A document, at a revision or not, or a tarball is checked as a publish.
     */
    record PackageWrite(WriteKind kind, CodeArtifactPackageAuthorizer.PackageName named) {
        boolean tagChange() {
            return kind == WriteKind.TAG_CHANGE;
        }
    }

    /**
     * The write a request makes to a package, as the pinned Verdaccio routes it, since this proxy forwards it there
     * whole. Verdaccio first rewrites the path ({@code encodeScopePackage}): a {@code /%40} becomes {@code /@}, and the
     * slash after a scope becomes {@code %2F}, so a scoped package is one segment. Its routes then take a {@code PUT},
     * {@code POST} or {@code DELETE} to {@code /-/package/:package/dist-tags/:tag}, a {@code POST} to
     * {@code /-/package/:package/dist-tags} and a {@code PUT} to {@code /:package/:tag} as a tag change, and a
     * {@code PUT} to {@code /:package/:_rev?/:revision?}, where {@code _rev} is {@code -rev}, or to
     * {@code /:package/-/:filename/*} as a publish (a {@code _rev} of {@code -rev} in any case, though Verdaccio's
     * {@code match(/^-rev$/)} takes the lowercase alone, since another case writes nothing and costs only a 403): the
     * first carries a version's tarball in {@code _attachments} whether or not it names a revision, the second a
     * tarball itself. Express matches the literal segments as sent, ignoring case and one trailing slash, and decodes
     * each parameter before using it. A whole package's or a tarball's {@code DELETE} is an unpublish, which the user
     * guide says npm's client cannot make to CodeArtifact and names no permission for, so it is no write here. Empty
     * for a request that is no write.
     */
    static Optional<PackageWrite> packageWrite(HttpMethod method, String rest) {
        if (method != HttpMethod.PUT && method != HttpMethod.POST && method != HttpMethod.DELETE) {
            return Optional.empty();
        }
        Optional<List<String>> routedSegments = routedSegments(rest);
        if (routedSegments.isEmpty()) {
            return Optional.empty();
        }
        List<String> segments = routedSegments.get();
        int size = segments.size();
        if ((size == 4 || size == 5) && segments.get(0).equals("-") && segments.get(1).equalsIgnoreCase("package")
                && segments.get(3).equalsIgnoreCase("dist-tags")) {
            return size == 5 || method == HttpMethod.POST
                    ? Optional.of(new PackageWrite(WriteKind.TAG_CHANGE, packageNamed(segments.get(2))))
                    : Optional.empty();
        }
        if (method != HttpMethod.PUT) {
            return Optional.empty();
        }
        if (size == 2) {
            return Optional.of(new PackageWrite(WriteKind.TAG_CHANGE, packageNamed(segments.get(0))));
        }
        boolean revision = size == 3 && decoded(segments.get(1)).filter("-rev"::equalsIgnoreCase).isPresent();
        if (size == 1 || revision) {
            return Optional.of(new PackageWrite(revision ? WriteKind.REVISION : WriteKind.DOCUMENT,
                    packageNamed(segments.get(0))));
        }
        if (size >= 3 && segments.get(1).equals("-")) {
            return Optional.of(new PackageWrite(WriteKind.TARBALL, packageNamed(segments.get(0))));
        }
        return Optional.empty();
    }

    /**
     * The path as the pinned Verdaccio routes it ({@code encodeScopePackage}): a {@code /%40} becomes {@code /@}, and
     * the slash after a scope becomes {@code %2F}, so a scoped package is one segment.
     */
    private static String routedPath(String rest) {
        return SCOPE_SEPARATOR.matcher(ENCODED_SCOPE_MARK.matcher(rest).replaceFirst("/@")).replaceFirst("$1%2F");
    }

    /**
     * {@link #routedPath}'s segments, still encoded, without the one trailing slash Express ignores. Empty when a
     * segment is empty, since no route Floci reads takes one.
     */
    private static Optional<List<String>> routedSegments(String rest) {
        List<String> segments = new ArrayList<>(Arrays.asList(routedPath(rest).substring(1).split("/", -1)));
        if (segments.size() > 1 && segments.getLast().isEmpty()) {
            segments.removeLast();
        }
        return segments.contains("") ? Optional.empty() : Optional.of(segments);
    }

    /** The package a decoded {@code :package} parameter names, with its scope as the namespace; null for none. */
    private static CodeArtifactPackageAuthorizer.PackageName packageNamed(String segment) {
        return decoded(segment).map(CodeArtifactNpmDataPlane::packageIdentity)
                .map(identity -> new CodeArtifactPackageAuthorizer.PackageName(identity.namespace(),
                        identity.packageName()))
                .orElse(null);
    }

    /**
     * A path segment decoded as Express decodes a route parameter ({@code decodeURIComponent}): a {@code +} kept, and
     * empty where an escape is malformed or the bytes it gives are not UTF-8, which Express answers with 400.
     */
    static Optional<String> decoded(String segment) {
        if (segment.indexOf('%') < 0) {
            return Optional.of(segment);
        }
        byte[] raw = segment.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(raw.length);
        for (int i = 0; i < raw.length; i++) {
            if (raw[i] != '%') {
                bytes.write(raw[i]);
                continue;
            }
            int high = i + 2 < raw.length ? Character.digit((char) raw[i + 1], 16) : -1;
            int low = i + 2 < raw.length ? Character.digit((char) raw[i + 2], 16) : -1;
            if (high < 0 || low < 0) {
                return Optional.empty();
            }
            bytes.write(high << 4 | low);
            i += 2;
        }
        return Utf8.decodeStrictly(bytes.toByteArray());
    }

    /** Serves a request whose token is live for its domain and whose read, where it is one, is allowed. */
    private void serve(RoutingContext context, NpmRequest npmRequest, AuthorizationTokenScope tokenScope) {
        String npmRepositoryId;
        try {
            npmRepositoryId = service.resolveContainerIdAndBeginUse("npm", tokenScope.region(),
                    npmRequest.domain(), tokenScope.owner(), npmRequest.repository(), verdaccioClient);
        } catch (AwsException | IllegalStateException e) {
            context.response().setStatusCode(404).end();
            return;
        }
        NpmUse use = new NpmUse(npmRepositoryId);
        AtomicReference<Runnable> cleanupOnClose = new AtomicReference<>(() -> { });
        // Through the routing context, never response().endHandler/closeHandler: the first
        // addEndHandler (the publish path adds one) replaces the response's own handlers, which
        // would lose this release and pin the repository's Verdaccio container for good.
        context.addEndHandler(ended -> {
            use.responseDone();
            if (ended.failed()) {
                cleanupOnClose.get().run();
            }
        });

        // A write whose package does not decode is passed on as it is: Express answers 400 for a parameter it cannot
        // decode, so Verdaccio stores nothing from it.
        Optional<PackageWrite> publish = packageWrite(context.request().method(), npmRequest.rest())
                .filter(write -> !write.tagChange() && write.named() != null);
        if (publish.isPresent() && publish.get().kind() == WriteKind.TARBALL) {
            streamTarball(context, npmRequest, packageIdentity(publish.get().named()), npmRepositoryId, tokenScope,
                    use);
            return;
        }
        if (publish.isPresent()) {
            PackageIdentity identity = packageIdentity(publish.get().named());
            boolean revision = publish.get().kind() == WriteKind.REVISION;
            context.request().pause();
            Context eventLoop = vertx.getOrCreateContext();
            AtomicReference<PreflightGate.Waiter> queued = new AtomicReference<>();
            use.retain();
            cleanupOnClose.set(() -> {
                if (preflights.abandon(queued.get())) {
                    use.done();
                }
            });
            PreflightGate.Waiter waiter = preflights.acquire(() -> eventLoop.runOnContext(ignored ->
                    handlePublish(context, npmRequest, identity, revision, npmRepositoryId, tokenScope, use,
                            cleanupOnClose)));
            if (waiter == null) {
                context.request().resume();
                context.response().putHeader("Retry-After", "1").setStatusCode(429).end();
                use.done();
                return;
            }
            queued.set(waiter);
            return;
        }

        context.request().pause();
        String repoId = npmRepositoryId;

        Optional<PackageIdentity> packumentTarget = nativePackumentRequestTarget(context.request().method(),
                npmRequest.rest());
        if (packumentTarget.isPresent()) {
            PackageIdentity identity = packumentTarget.get();
            boolean fullMetadata = !acceptsCorgi(context.request().getHeader("Accept"));
            // npm unpublish and npm deprecate read with write=true and send back a delete or a whole revision built
            // from the versions they read, so that read lists every version, or the hidden ones would be removed.
            boolean writeRead = "true".equals(context.request().getParam("write"));
            use.retain();
            vertx.<PackumentSource>executeBlocking(() -> new PackumentSource(
                    writeRead ? Set.of() : service.containerBackedVersionsLeftOffPackageLists(tokenScope.owner(),
                            tokenScope.region(), npmRequest.domain(), npmRequest.repository(), "npm",
                            identity.namespace(), identity.packageName()),
                    mergedPackumentOrNull(tokenScope, npmRequest, repoId, identity, fullMetadata)), false)
                    .onComplete(source -> {
                        if (source.failed()) {
                            context.request().resume();
                            respondUnlessGone(context, 500);
                        } else if (source.result().merged() != null) {
                            context.request().resume();
                            respondWithMergedPackument(context,
                                    withoutVersions(source.result().merged(), source.result().leftOut()));
                        } else {
                            proceedToProxy(context, npmRequest, repoId, tokenScope, use, source.result().leftOut());
                        }
                        use.done();
                    });
            return;
        }
        proceedToProxy(context, npmRequest, repoId, tokenScope, use, Set.of());
    }

    /**
     * What a bare packument GET is answered from: {@code merged} when an external connection or upstream gave one
     * (null otherwise, the request then proxied to Verdaccio), and {@code leftOut}, the versions either answer
     * leaves out of its {@code versions} map ({@link CodeArtifactService#containerBackedVersionsLeftOffPackageLists}).
     */
    private record PackumentSource(Set<String> leftOut, ObjectNode merged) {}

    /** {@link #mergedPackumentFromEitherSource}, a failure read as no merged document, as it always was. */
    private ObjectNode mergedPackumentOrNull(AuthorizationTokenScope tokenScope, NpmRequest npmRequest,
            String repoId, PackageIdentity identity, boolean fullMetadata) {
        try {
            return mergedPackumentFromEitherSource(tokenScope, npmRequest, repoId, identity, fullMetadata);
        } catch (RuntimeException e) {
            LOG.warnv(e, "No merged packument for {0}/{1} package ''{2}'': {3}", npmRequest.domain(),
                    npmRequest.repository(), identity.packageName(), e.getMessage());
            return null;
        }
    }

    /**
     * Takes {@code leftOut}'s versions out of a packument's {@code versions} map, the list {@code npm view <name>
     * versions} prints and npm resolves a range against: the user guide's packages overview gives that command as
     * the one whose output leaves an Unlisted version out. Its {@code dist-tags} and {@code time} stay as they are,
     * since the guide speaks only of the version list. Throws for a document that is not a JSON object.
     */
    static ObjectNode withoutVersions(JsonNode packument, Set<String> leftOut) {
        if (!(packument instanceof ObjectNode document)) {
            throw new IllegalArgumentException("A packument is a JSON object");
        }
        if (document.get("versions") instanceof ObjectNode versions) {
            versions.remove(leftOut);
        }
        return document;
    }

    /**
     * Tries {@code externalConnectionImporter}'s own merge first, then {@code
     * upstreamRepositoryImporter}'s: a repository has either an external connection or upstreams,
     * never both, so at most one of these two ever finds anything, and the other's own no-op is a
     * single cheap in-memory check (see {@code CodeArtifactNpmUpstreamRepositoryImporter}'s own
     * javadoc). Runs on the blocking worker thread {@link #handle}'s own {@code executeBlocking}
     * call already dispatched to; the upstream one makes a real external network call only through
     * an upstream's own external connection.
     */
    private ObjectNode mergedPackumentFromEitherSource(AuthorizationTokenScope tokenScope, NpmRequest npmRequest,
            String repoId, PackageIdentity identity, boolean fullMetadata) {
        return externalConnectionImporter.mergedPackument(tokenScope.region(), npmRequest.domain(),
                tokenScope.owner(), npmRequest.repository(), repoId, identity.namespace(), identity.packageName(),
                fullMetadata).or(() -> upstreamRepositoryImporter.mergedPackument(tokenScope.region(),
                        npmRequest.domain(), tokenScope.owner(), npmRequest.repository(), repoId,
                        identity.namespace(), identity.packageName(), fullMetadata)).orElse(null);
    }

    /**
     * A tarball sent on its own adds no version, so it needs only the package's origin configuration, which needs
     * nothing from the body: it is checked off the event loop, and an allowed tarball is streamed to Verdaccio as
     * any other request is, neither spooled nor counted.
     */
    private void streamTarball(RoutingContext context, NpmRequest npmRequest, PackageIdentity identity,
            String npmRepositoryId, AuthorizationTokenScope tokenScope, NpmUse use) {
        context.request().pause();
        use.retain();
        vertx.<Void>executeBlocking(() -> {
            service.requireContainerBackedPackagePublishAllowed(tokenScope.region(), npmRequest.domain(),
                    tokenScope.owner(), npmRequest.repository(), "npm", identity.namespace(), identity.packageName());
            return null;
        }, false).onComplete(checked -> {
            if (checked.failed()) {
                context.request().resume();
                if (checked.cause() instanceof AwsException refused) {
                    refusePublish(context, refused.getMessage());
                } else {
                    respondUnlessGone(context, 500);
                }
            } else {
                proceedToProxy(context, npmRequest, npmRepositoryId, tokenScope, use, Set.of());
            }
            use.done();
        });
    }

    /** Refuses a publish the way Verdaccio refuses one it may not store. */
    private void refusePublish(RoutingContext context, String reason) {
        if (!context.response().ended() && !context.response().closed()) {
            context.response().putHeader("Content-Type", "application/json").setStatusCode(409)
                    .end(mapper.createObjectNode().put("error", "forbidden").put("reason", reason).toString());
        }
    }

    /**
     * {@code packumentTarget}'s own fallback, and the only path for every request that isn't a
     * bare packument GET to begin with: proxies straight to Verdaccio, importing a missing
     * tarball from this repository's own npm external connection first (see {@link
     * #tryImportMissingTarball}) when the requested download is one. {@code leftOut} is empty except for a bare
     * packument GET, whose answer then leaves those versions out (see {@link #proxy}).
     */
    private void proceedToProxy(RoutingContext context, NpmRequest npmRequest, String repoId,
            AuthorizationTokenScope tokenScope, NpmUse use, Set<String> leftOut) {
        Optional<TarballDownloadRequest> tarballTarget = nativeTarballDownloadTarget(context.request().method(),
                npmRequest.rest());
        Optional<PackageIdentity> unpublishTarget = nativeUnpublishTarget(context.request().method(),
                npmRequest.rest());
        use.retain();
        vertx.<String>executeBlocking(() -> {
            tarballTarget.ifPresent(target -> {
                tryImportMissingTarball(tokenScope, npmRequest, repoId, target);
                blockIfArchived(tokenScope, npmRequest, repoId, target);
            });
            return ensureBackendReady(repoId, npmRequest);
        }).onComplete(result -> {
            if (result.failed()) {
                context.request().resume();
                context.response().setStatusCode(result.cause() instanceof AwsException ? 404 : 503).end();
                use.done();
                return;
            }
            proxy(context, result.result(), npmRequest.rest() + querySuffix(context), leftOut, status ->
                    unpublishTarget.ifPresent(identity -> {
                        if (status == 200 || status == 201) {
                            service.forgetContainerBackedPackage(tokenScope.region(), npmRequest.domain(),
                                    tokenScope.owner(), npmRequest.repository(), repoId, "npm", identity.namespace(),
                                    identity.packageName());
                        }
                    }), use::done);
        });
    }

    private final class NpmUse {
        private final String repoId;
        private final AtomicInteger references = new AtomicInteger(1);
        private final AtomicBoolean responseFinished = new AtomicBoolean();

        NpmUse(String repoId) {
            this.repoId = repoId;
        }

        void retain() {
            references.incrementAndGet();
        }

        void responseDone() {
            if (responseFinished.compareAndSet(false, true)) {
                done();
            }
        }

        void done() {
            if (references.decrementAndGet() == 0) {
                vertx.<Void>executeBlocking(() -> {
                    verdaccioClient.endUse(repoId);
                    return null;
                }, false).onFailure(error -> LOG.warnv(error, "Could not end npm sidecar use for {0}", repoId));
            }
        }
    }

    /**
     * Serves {@code merged} directly as this request's own response: the content {@link
     * CodeArtifactNpmExternalConnectionImporter#mergedPackument} computed is never written to
     * Verdaccio (it only promises versions whose real tarball has not been fetched yet, which
     * Verdaccio's own publish protocol has no way to record without that tarball's real bytes in
     * the same call), so it has to be answered from here rather than by proxying to the sidecar
     * the way every other request already is.
     */
    private void respondWithMergedPackument(RoutingContext context, ObjectNode merged) {
        if (context.response().ended() || context.response().closed()) {
            return;
        }
        byte[] body;
        try {
            body = mapper.writeValueAsBytes(merged);
        } catch (Exception e) {
            context.response().setStatusCode(500).end();
            return;
        }
        context.response().putHeader("Content-Type", "application/json").setStatusCode(200).end(Buffer.buffer(body));
    }

    /**
     * {@code target}'s own filename is checked against the {@code <bareName>-<version>.tgz} shape
     * {@link CodeArtifactNpmExternalConnectionImporter#mergedPackument} always synthesizes for a
     * version it has not yet fetched the real asset for: unlike {@link #blockIfArchived}'s own
     * {@link VerdaccioSidecarClient#versionForTarballFilename}, which resolves a filename against
     * whatever Verdaccio's own packument already has (and must never assume this shape for a real
     * client's own arbitrarily-named publish), there is nothing stored locally to resolve against
     * yet on a genuine miss, so the version has to be read back out of the one filename shape this
     * importer itself ever hands out. A filename that doesn't fit (a real local publish's own,
     * differently-named tarball that happens to 404 for an unrelated reason) is left alone: {@link
     * VerdaccioSidecarClient#packageVersionExists} already found nothing to import, and {@link
     * #proxy} below still answers with whatever Verdaccio itself says.
     */
    private void tryImportMissingTarball(AuthorizationTokenScope tokenScope, NpmRequest npmRequest, String repoId,
            TarballDownloadRequest target) {
        String bareName = target.identity().packageName();
        String filename = target.filename();
        String prefix = bareName + "-";
        String suffix = ".tgz";
        if (!filename.startsWith(prefix) || !filename.endsWith(suffix)
                || filename.length() <= prefix.length() + suffix.length()) {
            return;
        }
        String version = filename.substring(prefix.length(), filename.length() - suffix.length());
        if (verdaccioClient.packageVersionExists(repoId, npmRequest.domain(), npmRequest.repository(),
                target.identity().namespace(), bareName, version)) {
            return;
        }
        // A repository has either an external connection or upstreams, never both: at most one
        // of these two ever does real work (see mergedPackumentFromEitherSource's own javadoc).
        if (!externalConnectionImporter.tryImportAsset(tokenScope.region(), npmRequest.domain(), tokenScope.owner(),
                npmRequest.repository(), repoId, target.identity().namespace(), bareName, version, filename)) {
            upstreamRepositoryImporter.tryImportAsset(tokenScope.region(), npmRequest.domain(), tokenScope.owner(),
                    npmRequest.repository(), repoId, target.identity().namespace(), bareName, version, filename);
        }
    }

    /**
     * A real npm packument read, bare ({@code GET /<name>}) only: this excludes the registry's
     * reserved {@code -}-prefixed meta routes ({@code /-/all}, {@code /-/package/...}), which npm
     * package names can never collide with (the registry reserves that prefix outright). The
     * documented single-version read ({@code GET /<name>/<version>}) is deliberately not matched
     * here: real {@code npm install}, even for one pinned version, never sends it (confirmed
     * against {@code pacote}'s own source,
     * {@code RegistryFetcher#packumentUrl}, always the bare package path), so nothing exercises it
     * on this emulator's own critical path either.
     */
    private static Optional<PackageIdentity> nativePackumentRequestTarget(HttpMethod method, String rest) {
        if (method != HttpMethod.GET) {
            return Optional.empty();
        }
        // Verdaccio's GET /:package/:version? with no version, the package decoded as Express decodes the parameter.
        return routedSegments(rest).filter(segments -> segments.size() == 1 && !segments.get(0).startsWith("-"))
                .flatMap(segments -> decoded(segments.get(0))).map(CodeArtifactNpmDataPlane::packageIdentity);
    }

    /**
     * Whether {@code accept} is {@code pacote}'s own corgi-preferring value ({@code
     * application/vnd.npm.install-v1+json}, confirmed against its own source as what a real
     * {@code npm install} sends) rather than a plain {@code application/json} ({@code npm view
     * <pkg> <field>}-style commands, confirmed the same way): decides whether {@link
     * CodeArtifactNpmExternalConnectionImporter#mergedPackument} fetches the real registry's
     * cheaper abbreviated form or its full one (found by Greptile's review: the abbreviated form
     * never carries a package's {@code readme}, so always using it regardless of what was asked
     * silently dropped that field even for a request that explicitly wanted it). {@code null} (no
     * header at all) is treated as wanting the full form, confirmed live against the real
     * registry: with no {@code Accept} header at all (what a bare {@code curl} sends), it answers
     * with the full document, corgi being a deliberately-requested trim, never the default.
     */
    private static boolean acceptsCorgi(String accept) {
        return accept != null && accept.contains("vnd.npm.install-v1+json");
    }

    /**
     * A real {@code npm unpublish <pkg> --force} (whole package, not one version) is a
     * {@code DELETE} straight to {@code <packagePath>/-rev/<revision>}, the exact mechanism
     * {@code VerdaccioSidecarClient.deletePackage} itself uses internally. The pinned Verdaccio
     * image is configured with {@code unpublish: $all}, so it honors this natively; this proxy
     * only ever forwards it (see {@link #handle}'s own fallback to {@link #proxy}), with no path
     * through {@link CodeArtifactService#deletePackage} at all. Detected here purely so that same
     * fallback can still clean up this service's own accounting afterward, via
     * {@link CodeArtifactService#forgetContainerBackedPackage}, once Verdaccio's response
     * confirms the delete actually happened.
     *
     * <p>Unpublishing a single version of a multi-version package is a different shape, not
     * handled here or anywhere else in this proxy: confirmed directly against npm/cli's own
     * {@code libnpmpublish/lib/unpublish.js} source (not assumed, and not what an earlier version
     * of this comment claimed) that it is a {@code PUT} to this exact same {@code /-rev/<revision>}
     * path this method already matches, carrying the packument with that one version's entry, its
     * now-dangling dist-tags, and {@code _attachments}/{@code _revisions} removed — a metadata-only
     * rewrite of an existing package, not a publish, and a different operation from the real
     * {@code npm deprecate}, which PUTs to the bare package path instead (confirmed the same way).
     * Left unhandled deliberately for this method's whole-package cleanup — {@link
     * CodeArtifactService#forgetContainerBackedPackage} would incorrectly wipe every surviving
     * version's own accounting and readme for a PUT that only ever removes one of several — and
     * for {@code GetPackageVersionReadme}: a real fix needs its own narrower, per-version cleanup
     * fed by this PUT's own request body (the resulting version set), not this DELETE-shaped
     * signal, and is scoped out of this change rather than hand-built without that plumbing. This
     * service's own byte accounting is per-package, not per-version, so there is no narrower count
     * a single version's removal could subtract from there either way.
     */
    private static Optional<PackageIdentity> nativeUnpublishTarget(HttpMethod method, String rest) {
        if (method != HttpMethod.DELETE) {
            return Optional.empty();
        }
        // Verdaccio's DELETE /:package/-rev/*, whose * takes any rest, slashes included; a tarball's
        // /:package/-/:filename/-rev/:revision removes that one file and is not this.
        String routed = routedPath(rest);
        int slash = routed.indexOf('/', 1);
        if (slash < 2 || !routed.regionMatches(true, slash, "/-rev/", 0, "/-rev/".length())) {
            return Optional.empty();
        }
        return decoded(routed.substring(1, slash)).map(CodeArtifactNpmDataPlane::packageIdentity);
    }

    /**
     * A real tarball download ({@code npm install}, or a direct link from Verdaccio's own web UI)
     * is a {@code GET} to {@code <packagePath>/-/<filename>}, the exact shape {@code
     * VerdaccioSidecarClient}'s own tarball requests already use: detected here by the route
     * Verdaccio serves it from, the way {@link #nativeUnpublishTarget} detects its own. The version is not a
     * separate path segment the way Maven's GAV or nuget's content route carry it, only embedded
     * in {@code filename} itself, so {@link #blockIfArchived} resolves it for real against
     * Verdaccio's own packument rather than this method guessing it from the filename's own text.
     *
     * <p>Raised by Greptile's review: an earlier version of this method assumed {@code filename}
     * always has the {@code <packageName>-<version>.tgz} shape this emulator's own publish path
     * happens to write, and stripped that known prefix/suffix to read the version straight out of
     * it. Nothing in the real npm publish protocol requires a client-chosen {@code dist.tarball}
     * name to follow that convention at all (a version {@code 1.0.0} can legitimately name its
     * tarball {@code bundle.tgz}), so a filename that didn't fit the assumed shape skipped the
     * Archived check entirely, and one that happened to fit it by coincidence (a real tarball
     * literally named {@code <packageName>-release.tgz}) could resolve to the wrong, unrelated
     * version {@code release}.
     */
    private static Optional<TarballDownloadRequest> nativeTarballDownloadTarget(HttpMethod method, String rest) {
        if (method != HttpMethod.GET) {
            return Optional.empty();
        }
        // Verdaccio's GET /:package/-/:filename, both parameters decoded as Express decodes them.
        Optional<List<String>> segments = routedSegments(rest)
                .filter(routed -> routed.size() == 3 && routed.get(1).equals("-"));
        if (segments.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> packageName = decoded(segments.get().get(0));
        Optional<String> filename = decoded(segments.get().get(2));
        if (packageName.isEmpty() || filename.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new TarballDownloadRequest(packageIdentity(packageName.get()), filename.get()));
    }

    private record TarballDownloadRequest(PackageIdentity identity, String filename) {}

    /**
     * Blocks (by throwing {@link AwsException}) only when {@code target}'s own filename resolves
     * to a version this repository currently has marked {@code Archived}. Checks whether this
     * package has any status override at all first, a plain in-memory map read, before ever
     * paying for a live Verdaccio packument fetch: the overwhelming common case, a package
     * nothing has ever called {@code UpdatePackageVersionsStatus}/{@code DisposePackageVersions}
     * on, costs nothing beyond that one check. {@link VerdaccioSidecarClient#versionForTarballFilename}
     * resolves the real version, against the packument itself rather than the filename's own
     * text, only once there is actually something in this repository worth checking against.
     */
    private void blockIfArchived(AuthorizationTokenScope tokenScope, NpmRequest npmRequest, String repoId,
            TarballDownloadRequest target) {
        Map<String, ?> overrides = service.containerBackedOverridesForPackage(tokenScope.owner(), tokenScope.region(),
                npmRequest.domain(), npmRequest.repository(), "npm", target.identity().namespace(),
                target.identity().packageName());
        if (overrides.isEmpty()) {
            return;
        }
        Optional<String> version = verdaccioClient.versionForTarballFilename(repoId, npmRequest.domain(),
                npmRequest.repository(), target.identity().namespace(), target.identity().packageName(),
                target.filename());
        if (version.isEmpty()) {
            return;
        }
        service.requireContainerBackedVersionDownloadable(tokenScope.owner(), tokenScope.region(),
                npmRequest.domain(), npmRequest.repository(), "npm", target.identity().namespace(),
                target.identity().packageName(), version.get(), repoId);
    }

    /**
     * Real npm registries and the pinned Verdaccio image both reject a republish of an existing
     * version with 409, even for byte-identical content. The AWS CodeArtifact User Guide states the
     * opposite for package assets in general: republishing an existing asset with identical content
     * succeeds because the operation is idempotent. This applies that rule to npm, which has one
     * tarball asset per version. The envelope is spooled to disk in bounded chunks and scanned as a
     * stream, so its size never costs heap. Only when every version and dist-tag matches does this
     * answer 200 without reaching Verdaccio; anything else forwards the spooled body unchanged.
     *
     * <p>{@code identity} is the package Verdaccio files the write under ({@link #packageWrite}). A
     * {@code revision} document is never answered here: Verdaccio rewrites the package as it says,
     * removing the versions it omits, which a match of its attachment does not show was done.
     */
    private void handlePublish(RoutingContext context, NpmRequest npmRequest, PackageIdentity identity,
            boolean revision, String npmRepositoryId, AuthorizationTokenScope scope, NpmUse use,
            AtomicReference<Runnable> cleanupOnClose) {
        AtomicBoolean finished = new AtomicBoolean();
        AtomicBoolean pipelineFinished = new AtomicBoolean();
        use.retain();
        Runnable pipelineDone = () -> {
            if (pipelineFinished.compareAndSet(false, true)) {
                use.done();
            }
        };
        AtomicReference<String> spool = new AtomicReference<>();
        AtomicReference<AsyncFile> reading = new AtomicReference<>();
        Runnable finish = () -> {
            if (finished.compareAndSet(false, true)) {
                if (reading.get() != null) {
                    reading.get().close();
                }
                if (spool.get() != null) {
                    vertx.fileSystem().delete(spool.get());
                }
                preflights.release();
                use.done();
            }
        };
        cleanupOnClose.set(finish);
        if (context.response().ended() || context.response().closed()) {
            finish.run();
            pipelineDone.run();
            return;
        }
        vertx.fileSystem().createTempFile("npm-publish-", ".json").onComplete(created -> {
            if (created.failed()) {
                finish.run();
                respondUnlessGone(context, 500);
                pipelineDone.run();
                return;
            }
            String path = created.result();
            spool.set(path);
            if (finished.get()) {
                vertx.fileSystem().delete(path);
                pipelineDone.run();
                return;
            }
            vertx.fileSystem().open(path, new OpenOptions().setWrite(true)).onComplete(opened -> {
                if (opened.failed()) {
                    finish.run();
                    respondUnlessGone(context, 500);
                    pipelineDone.run();
                    return;
                }
                context.request().pipeTo(opened.result()).onComplete(piped -> {
                    if (piped.failed()) {
                        finish.run();
                        respondUnlessGone(context, 400);
                        pipelineDone.run();
                        return;
                    }
                    vertx.<String>executeBlocking(() ->
                                    ensureBackendReady(npmRepositoryId, npmRequest), false)
                            .onComplete(readyResult -> {
                                if (readyResult.failed()) {
                                    finish.run();
                                    respondUnlessGone(context, 503);
                                    pipelineDone.run();
                                    return;
                                }
                                String backendBaseUrl = readyResult.result();
                                vertx.<RepublishCheck>executeBlocking(() ->
                                                checkRepublish(backendBaseUrl, npmRequest, identity, revision,
                                                        path, scope), false)
                                        .onComplete(checkResult -> {
                                            if (context.response().closed()) {
                                                finish.run();
                                                pipelineDone.run();
                                                return;
                                            }
                                            RepublishCheck check = checkResult.succeeded() ? checkResult.result()
                                                    : new RepublishCheck(false, 0L, identity, Map.of(), null,
                                                            Map.of());
                                            // Raised by hectorvent's review: a real npm publish to a
                                            // coordinate updatePackageVersionsStatus/
                                            // disposePackageVersions left Archived or Disposed must be
                                            // refused outright, the same way PublishPackageVersion
                                            // already refuses it for the generic format, not accepted
                                            // and then have forgetContainerBackedStatusOverride below
                                            // silently un-block it afterward. Checked ahead of the
                                            // idempotent-republish shortcut too: that shortcut only
                                            // ever matches when Verdaccio's own stored content is
                                            // still byte-identical, which archiving (unlike disposing)
                                            // never changes, and the User Guide draws no
                                            // byte-identical exception for either status.
                                            if (check.blockedMessage() != null) {
                                                refusePublish(context, check.blockedMessage());
                                                finish.run();
                                                pipelineDone.run();
                                                return;
                                            }
                                            if (check.confirmed()) {
                                                // "ok" is a message string in a real Verdaccio response
                                                // (e.g. "created new package"), not a boolean; matching
                                                // that shape in case any client inspects it for display
                                                // rather than just checking truthiness.
                                                context.response().putHeader("Content-Type", "application/json")
                                                        .setStatusCode(200)
                                                        .end("{\"ok\":\"accepted, content already published\","
                                                                + "\"success\":true}");
                                                finish.run();
                                                pipelineDone.run();
                                                return;
                                            }
                                            // Snapshotted before the real write (the forwarded
                                            // request below hasn't even been issued yet), not
                                            // after: see CodeArtifactService#
                                            // currentContainerBackedPackageFence's own javadoc for
                                            // why the order matters, and why npm needs it most of
                                            // all three formats, with this call's own response
                                            // arriving on a delayed callback rather than inline.
                                            long fenceSnapshot = service.currentContainerBackedPackageFence(
                                                    scope.region(), npmRequest.domain(), scope.owner(),
                                                    npmRequest.repository(), "npm", check.identity().namespace(),
                                                    check.identity().packageName());
                                            // One snapshot per version in this envelope, narrower
                                            // than fenceSnapshot above: raised by Greptile's review,
                                            // a version DeletePackageVersions removes while this
                                            // same callback is still in flight for it must not have
                                            // its readme resurrected, something the package-wide
                                            // fenceSnapshot alone (unaffected by a single version's
                                            // own deletion) cannot catch.
                                            Map<String, Long> readmeFenceSnapshots = new HashMap<>();
                                            check.readmeByVersion().keySet().forEach(version ->
                                                    readmeFenceSnapshots.put(version,
                                                            service.currentContainerBackedVersionFence(
                                                                    scope.region(), npmRequest.domain(),
                                                                    scope.owner(), npmRequest.repository(), "npm",
                                                                    check.identity().namespace(),
                                                                    check.identity().packageName(), version)));
                                            vertx.fileSystem().open(path, new OpenOptions().setRead(true))
                                                    .onComplete(reopened -> {
                                                        if (reopened.failed()) {
                                                            finish.run();
                                                            respondUnlessGone(context, 500);
                                                            pipelineDone.run();
                                                            return;
                                                        }
                                                        reading.set(reopened.result());
                                                        context.addEndHandler(ended -> finish.run());
                                                        forwardSpooled(context, backendBaseUrl,
                                                                npmRequest.rest() + querySuffix(context),
                                                                reopened.result(), scope, npmRequest.domain(),
                                                                npmRequest.repository(), check.identity(),
                                                                check.totalAttachmentBytes(), fenceSnapshot,
                                                                check.readmeByVersion(), readmeFenceSnapshots,
                                                         check.beforeRevisionByVersion(), () -> {
                                                             finish.run();
                                                             pipelineDone.run();
                                                         });
                                                    });
                                        });
                            });
                });
            });
        });
    }

    private static void respondUnlessGone(RoutingContext context, int status) {
        if (!context.response().ended() && !context.response().closed()) {
            context.response().setStatusCode(status).end();
        }
    }

    /** Same guard as the status-only overload, for a response whose status/headers are already set. */
    private static void respondUnlessGone(RoutingContext context, Buffer body) {
        if (!context.response().ended() && !context.response().closed()) {
            context.response().end(body);
        }
    }

    /**
     * Admits at most {@code permits} publish preflights at once. Waiters queue here rather than
     * blocking a worker thread, and each one resumes on the event loop it arrived on.
     */
    private static final class PreflightGate {
        private final int maxQueued;
        private final Deque<Waiter> waiting = new ArrayDeque<>();
        private int available;

        PreflightGate(int permits, int maxQueued) {
            this.available = permits;
            this.maxQueued = maxQueued;
        }

        /** The waiter to abandon if the client leaves; {@code null} when the queue is already full. */
        Waiter acquire(Runnable onAcquired) {
            Waiter waiter = new Waiter(onAcquired);
            synchronized (this) {
                if (available > 0) {
                    available--;
                } else if (waiting.size() < maxQueued) {
                    waiting.add(waiter);
                    return waiter;
                } else {
                    return null;
                }
            }
            onAcquired.run();
            return waiter;
        }

        boolean abandon(Waiter waiter) {
            if (waiter == null) {
                return false;
            }
            synchronized (this) {
                return waiting.remove(waiter);
            }
        }

        void release() {
            Waiter next;
            synchronized (this) {
                next = waiting.poll();
                if (next == null) {
                    available++;
                    return;
                }
            }
            next.onAcquired.run();
        }

        private static final class Waiter {
            private final Runnable onAcquired;

            Waiter(Runnable onAcquired) {
                this.onAcquired = onAcquired;
            }
        }
    }

    private String ensureBackendReady(String npmRepositoryId, NpmRequest npmRequest) {
        return verdaccioClient.ensureReady(npmRepositoryId,
                verdaccioClient.publicUrl(npmRequest.domain(), npmRequest.repository()));
    }

    /**
     * {@code confirmed} is {@code true} only when every version in the publish envelope already
     * exists on Verdaccio with the same integrity, every dist-tag the envelope sends already
     * points where it says, and every attachment in the envelope is one of those versions'
     * tarballs. Client bytes are checked against the integrity the client itself claims, so a
     * mismatch between the two falls through too. Anything unreadable or inconsistent is not
     * confirmable and forwards unchanged. {@code totalAttachmentBytes} is the real decoded byte
     * count of every attachment the envelope carries, regardless of {@code confirmed}: the caller
     * only ever uses it when forwarding an unconfirmed publish actually succeeds, since a
     * confirmed republish writes no new bytes at all. {@code readmeByVersion} is populated the
     * same way, regardless of {@code confirmed} (a real envelope's own per-version {@code readme}
     * field, see {@link NpmPublishEnvelopeScanner.Version} for why this, not Verdaccio's own
     * packument response, is the only place it is ever available), and the caller only ever
     * records it on that same successful-forward path: a confirmed republish writes nothing new,
     * so there is nothing to capture a readme change for either. Every version in the envelope
     * gets an entry here, even one whose {@code readme} field came back {@code null} (missing, or
     * of a shape {@link NpmPublishEnvelopeScanner} ignores): {@link
     * CodeArtifactService#recordPublishedPackageVersionReadme} already turns a {@code null} readme
     * into {@code ""}, the same empty-string answer pypi's own upload path already records when
     * twine sends no {@code description} field, so a published version without a readme is never
     * mistaken for one that was never published at all.
     *
     * <p>{@code blockedMessage} is non-null exactly when the package's origin configuration blocks
     * direct publish (see {@link CodeArtifactService#requireContainerBackedPackagePublishAllowed}),
     * or some version in the envelope is Archived or Disposed (see {@link
     * CodeArtifactService#requireContainerBackedVersionNotArchivedOrDisposed}), found while this
     * check already has every version in hand; the caller refuses the whole
     * publish on it rather than reaching {@code confirmed} or forwarding anything, since the User
     * Guide blocks both statuses unconditionally, byte-identical content included.
     *
     * <p>{@code beforeRevisionByVersion} carries what {@link
     * CodeArtifactService#requireContainerBackedVersionNotArchivedOrDisposed} returned for each
     * version while that same guard ran (the same key set as {@code readmeByVersion}, minus any
     * version a {@code blockedMessage} short-circuited before its own turn); the caller passes it
     * straight into {@link CodeArtifactService#forgetContainerBackedStatusOverrideIfUnchanged} once
     * its own forward succeeds, so a status change that lands after this check ran is never erased
     * (Greptile review).
     *
     * <p>Only a package document that attaches a tarball publishes a version: Verdaccio adds one
     * only from {@code _attachments}, so a document without any ({@code npm deprecate}, or a
     * version's removal at {@code -rev}) is checked against the origin configuration alone, and
     * leaves every version's status and readme as they were.
     */
    private record RepublishCheck(boolean confirmed, long totalAttachmentBytes, PackageIdentity identity,
            Map<String, String> readmeByVersion, String blockedMessage, Map<String, String> beforeRevisionByVersion) {}

    private RepublishCheck checkRepublish(String backendBaseUrl, NpmRequest npmRequest, PackageIdentity identity,
            boolean revision, String spoolPath, AuthorizationTokenScope scope) {
        // A package whose origin configuration sets publish:BLOCK refuses every npm publish, the
        // same way PublishPackageVersion refuses it for the generic format. The restriction is per
        // package, so it needs nothing from the envelope and runs ahead of every branch below:
        // the confirmed byte-identical republish, and an envelope too malformed to scan, which is
        // otherwise forwarded unchanged.
        try {
            service.requireContainerBackedPackagePublishAllowed(scope.region(), npmRequest.domain(), scope.owner(),
                    npmRequest.repository(), "npm", identity.namespace(), identity.packageName());
        } catch (AwsException e) {
            return new RepublishCheck(false, 0L, identity, Map.of(), e.getMessage(), Map.of());
        }
        RepublishCheck noVersion = new RepublishCheck(false, 0L, identity, Map.of(), null, Map.of());
        NpmPublishEnvelopeScanner.Envelope envelope;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(Path.of(spoolPath)))) {
            envelope = NpmPublishEnvelopeScanner.scan(in);
        } catch (NpmPublishEnvelopeScanner.LimitExceeded e) {
            LOG.debugv(e, "Publish for {0}/{1} is not a confirmable republish: {2}",
                    npmRequest.domain(), npmRequest.repository(), e.getMessage());
            // Raised by Greptile's review: forwarding unconditionally on any scan failure, as
            // the catch block below still does for anything else, would also skip the
            // Archived/Disposed guard entirely for a publish that failed only
            // NpmPublishEnvelopeScanner#scan's own stricter limit (an oversized readme, see
            // NpmPublishEnvelopeScanner#scanLeniently's own javadoc), not because anything is
            // actually wrong with it; StreamConstraintsException is specifically that case, not
            // genuinely malformed JSON (a plain JsonParseException, handled below exactly as
            // before). That second, far-more-tolerant pass recovers the full envelope (not just
            // the version names) so this can populate readmeByVersion the normal way too: {@link
            // #forwardSpooled}'s own post-write bookkeeping, byte accounting, readme capture, and
            // the override-clearing call that undoes a concurrent dispose racing the write (see
            // CodeArtifactService#forgetContainerBackedStatusOverrideIfUnchanged's own javadoc),
            // all key off readmeByVersion alone; leaving it empty here, as an earlier version of
            // this fix did, would have let the guard below run but then skipped every one of
            // those for whichever version it let through. If even this more tolerant pass fails,
            // there is no safe way left to know what this publish names, so it is refused
            // outright instead of silently forwarded with no guard having run.
            NpmPublishEnvelopeScanner.Envelope lenientEnvelope;
            try (InputStream in = new BufferedInputStream(Files.newInputStream(Path.of(spoolPath)))) {
                lenientEnvelope = NpmPublishEnvelopeScanner.scanLeniently(in);
            } catch (IOException | JacksonException lenientFailure) {
                return new RepublishCheck(false, 0L, identity, Map.of(),
                        "Could not determine which version(s) this publish names.", Map.of());
            }
            if (lenientEnvelope.attachments().isEmpty()) {
                return noVersion;
            }
            long lenientTotalAttachmentBytes = lenientEnvelope.attachments().values().stream()
                    .mapToLong(NpmPublishEnvelopeScanner.Attachment::size)
                    .sum();
            Map<String, String> lenientReadmeByVersion = new HashMap<>();
            lenientEnvelope.versions().forEach((version, v) -> lenientReadmeByVersion.put(version, v.readme()));
            Map<String, String> lenientBeforeRevisionByVersion = new HashMap<>();
            for (String version : lenientReadmeByVersion.keySet()) {
                try {
                    String beforeRevision = service.requireContainerBackedVersionNotArchivedOrDisposed(
                            scope.region(), npmRequest.domain(), scope.owner(), npmRequest.repository(), "npm",
                            identity.namespace(), identity.packageName(), version);
                    lenientBeforeRevisionByVersion.put(version, beforeRevision);
                } catch (AwsException blocked) {
                    return new RepublishCheck(false, lenientTotalAttachmentBytes, identity, lenientReadmeByVersion,
                            blocked.getMessage(), lenientBeforeRevisionByVersion);
                }
            }
            return new RepublishCheck(false, lenientTotalAttachmentBytes, identity, lenientReadmeByVersion, null,
                    lenientBeforeRevisionByVersion);
        } catch (NpmPublishEnvelopeScanner.UnreadableShape e) {
            // JSON Verdaccio parses, in a shape this scan cannot read: which version Verdaccio stores from it is
            // unknown, so it is refused rather than forwarded with no Archived or Disposed check and no accounting.
            LOG.debugv(e, "Publish for {0}/{1} cannot be read: {2}", npmRequest.domain(), npmRequest.repository(),
                    e.getMessage());
            return new RepublishCheck(false, 0L, identity, Map.of(),
                    "Could not determine which version(s) this publish names.", Map.of());
        } catch (IOException | JacksonException e) {
            LOG.debugv(e, "Publish for {0}/{1} is not a confirmable republish: {2}",
                    npmRequest.domain(), npmRequest.repository(), e.getMessage());
            return noVersion;
        }
        if (envelope.attachments().isEmpty()) {
            return noVersion;
        }
        long totalAttachmentBytes = envelope.attachments().values().stream()
                .mapToLong(NpmPublishEnvelopeScanner.Attachment::size)
                .sum();
        Map<String, String> readmeByVersion = new HashMap<>();
        envelope.versions().forEach((version, v) -> readmeByVersion.put(version, v.readme()));
        Map<String, String> beforeRevisionByVersion = new HashMap<>();
        for (String version : readmeByVersion.keySet()) {
            try {
                String beforeRevision = service.requireContainerBackedVersionNotArchivedOrDisposed(scope.region(),
                        npmRequest.domain(), scope.owner(), npmRequest.repository(), "npm", identity.namespace(),
                        identity.packageName(), version);
                beforeRevisionByVersion.put(version, beforeRevision);
            } catch (AwsException e) {
                return new RepublishCheck(false, totalAttachmentBytes, identity, readmeByVersion, e.getMessage(),
                        beforeRevisionByVersion);
            }
        }
        if (revision) {
            return new RepublishCheck(false, totalAttachmentBytes, identity, readmeByVersion, null,
                    beforeRevisionByVersion);
        }
        Optional<JsonNode> storedDocument;
        try {
            storedDocument = verdaccioClient.fetchPackageDocument(backendBaseUrl, identity.namespace(),
                    identity.packageName());
        } catch (IllegalStateException e) {
            LOG.warnv(e, "Could not check {0}/{1} for an existing match before publishing: {2}",
                    npmRequest.domain(), npmRequest.repository(), e.getMessage());
            return new RepublishCheck(false, totalAttachmentBytes, identity, readmeByVersion, null,
                    beforeRevisionByVersion);
        }
        if (storedDocument.isEmpty() || !isConfirmedRepublish(envelope, storedDocument.get(), identity)) {
            return new RepublishCheck(false, totalAttachmentBytes, identity, readmeByVersion, null,
                    beforeRevisionByVersion);
        }
        for (NpmPublishEnvelopeScanner.Version version : envelope.versions().values()) {
            try {
                Optional<String> stored = verdaccioClient.storedTarballIntegrity(backendBaseUrl,
                        identity.namespace(), identity.packageName(), tarballFilename(version.tarball()));
                if (stored.isEmpty() || !stored.get().equals(version.integrity())) {
                    return new RepublishCheck(false, totalAttachmentBytes, identity, readmeByVersion, null,
                            beforeRevisionByVersion);
                }
            } catch (IllegalStateException e) {
                LOG.warnv(e, "Could not verify the stored tarball of {0}/{1} before publishing: {2}",
                        npmRequest.domain(), npmRequest.repository(), e.getMessage());
                return new RepublishCheck(false, totalAttachmentBytes, identity, readmeByVersion, null,
                        beforeRevisionByVersion);
            }
        }
        return new RepublishCheck(true, totalAttachmentBytes, identity, readmeByVersion, null,
                beforeRevisionByVersion);
    }

    private static boolean isConfirmedRepublish(NpmPublishEnvelopeScanner.Envelope envelope, JsonNode stored,
            PackageIdentity identity) {
        if (envelope.name() != null && !envelope.name().equals(identity.fullName())) {
            return false;
        }
        if (envelope.versions().isEmpty()) {
            return false;
        }
        for (Map.Entry<String, String> tag : envelope.distTags().entrySet()) {
            JsonNode storedTag = stored.path("dist-tags").get(tag.getKey());
            if (storedTag == null || !JsonNodes.asText(storedTag, "").equals(tag.getValue())) {
                return false;
            }
        }
        Set<String> tarballs = new HashSet<>();
        for (Map.Entry<String, NpmPublishEnvelopeScanner.Version> entry : envelope.versions().entrySet()) {
            NpmPublishEnvelopeScanner.Version sent = entry.getValue();
            if (sent.tarball() == null || sent.integrity() == null) {
                return false;
            }
            String filename = tarballFilename(sent.tarball());
            JsonNode storedVersion = stored.path("versions").get(entry.getKey());
            if (storedVersion == null
                    || !filename.equals(tarballFilename(JsonNodes.asText(storedVersion.path("dist").path("tarball"), "")))
                    || !sent.integrity().equals(JsonNodes.asText(storedVersion.path("dist").path("integrity"), ""))) {
                return false;
            }
            NpmPublishEnvelopeScanner.Attachment attachment = envelope.attachments().get(filename);
            if (attachment == null || !sent.integrity().equals(attachment.integrity())) {
                return false;
            }
            tarballs.add(filename);
        }
        for (String attachment : envelope.attachments().keySet()) {
            if (!tarballs.contains(attachment)) {
                return false;
            }
        }
        return true;
    }

    private static String tarballFilename(String tarballUrl) {
        return tarballUrl.substring(tarballUrl.lastIndexOf('/') + 1);
    }

    /** The package a write names, as {@link #packageWrite} decoded it. */
    private static PackageIdentity packageIdentity(CodeArtifactPackageAuthorizer.PackageName named) {
        return new PackageIdentity(named.namespace(), named.name());
    }

    /**
     * A decoded npm package name, {@code @scope/name} or {@code name}, split into its scope, without its {@code @},
     * and its name: the shape {@link RepositorySidecarManager#fetchPackageVersionAsset} takes, the scope {@code null}
     * for an unscoped package.
     */
    private static PackageIdentity packageIdentity(String decoded) {
        if (decoded.startsWith("@")) {
            int slash = decoded.indexOf('/');
            if (slash > 0) {
                return new PackageIdentity(decoded.substring(1, slash), decoded.substring(slash + 1));
            }
        }
        return new PackageIdentity(null, decoded);
    }

    private record PackageIdentity(String namespace, String packageName) {
        String fullName() {
            return namespace == null ? packageName : "@" + namespace + "/" + packageName;
        }
    }

    /**
     * {@code identity}/{@code totalAttachmentBytes}/{@code readmeByVersion} are only ever recorded
     * once Verdaccio's own response confirms the publish actually succeeded (200 or 201): a
     * forward that Verdaccio itself rejects (409 on a genuine conflict, or anything else) writes
     * nothing, and must not be counted or recorded as though it had. {@code totalAttachmentBytes}
     * is already 0, and {@code readmeByVersion} already empty,
     * when the envelope couldn't be parsed (see {@link #checkRepublish}), so both become no-ops
     * in that case regardless of what Verdaccio answers. {@code fenceSnapshot} is whatever
     * {@link CodeArtifactService#currentContainerBackedPackageFence} returned at the caller's own
     * earlier snapshot point, before this request was ever forwarded; {@code readmeFenceSnapshots}
     * is the same idea, one entry per version in {@code readmeByVersion}, from {@link
     * CodeArtifactService#currentContainerBackedVersionFence} instead, so a single version's own
     * {@code DeletePackageVersions} in between can invalidate just that version's readme capture
     * without the whole-package {@code fenceSnapshot} needing to change.
     *
     * <p>All of this bookkeeping runs in one {@code executeBlocking} call, and the response is
     * only piped to the client once that call completes, not before: a client that requests this
     * version's readme immediately after seeing its publish succeed must not be able to observe a
     * window where the publish already finished but the readme has not been recorded yet.
     */
    private void forwardSpooled(RoutingContext context, String backendBaseUrl, String backendPath,
            ReadStream<Buffer> body, AuthorizationTokenScope scope, String domain, String repository,
            PackageIdentity identity, long totalAttachmentBytes, long fenceSnapshot,
            Map<String, String> readmeByVersion, Map<String, Long> readmeFenceSnapshots,
            Map<String, String> beforeRevisionByVersion, Runnable onComplete) {
        AtomicBoolean completed = new AtomicBoolean();
        Runnable complete = () -> {
            if (completed.compareAndSet(false, true)) {
                onComplete.run();
            }
        };
        URI backend = URI.create(backendBaseUrl);
        RequestOptions options = new RequestOptions()
                .setHost(backend.getHost())
                .setPort(backend.getPort())
                .setURI(backendPath)
                .setMethod(context.request().method());
        proxyClient.request(options).onComplete(upstreamRequest -> {
            if (upstreamRequest.failed()) {
                respondUnlessGone(context, 503);
                complete.run();
                return;
            }
            HttpClientRequest clientReq = upstreamRequest.result();
            copyRequestHeaders(context, clientReq);
            clientReq.response().onComplete(upstreamResponse -> {
                if (upstreamResponse.failed()) {
                    respondUnlessGone(context, 502);
                    complete.run();
                    return;
                }
                HttpClientResponse response = upstreamResponse.result();
                copyResponseHeaders(context, response);
                // response.body() attaches its handler on this same event-loop tick, same as
                // pipeTo used to: a publish response is always a small JSON acknowledgement, never
                // tarball-sized, so buffering it rather than streaming it costs nothing. Unlike
                // pipeTo, buffering lets the client-visible response wait on the bookkeeping below
                // without risking the response stream auto-ending for having no consumer attached
                // in time (confirmed the hard way: deferring pipeTo itself past this tick threw
                // "Response already ended").
                response.body().onComplete(bodyResult -> {
                    if (bodyResult.failed()) {
                        respondUnlessGone(context, 502);
                        complete.run();
                        return;
                    }
                    Buffer responseBody = bodyResult.result();
                    boolean forwardSucceeded = response.statusCode() == 200 || response.statusCode() == 201;
                    boolean needsBytes = totalAttachmentBytes > 0 && forwardSucceeded;
                    boolean needsReadmeCapture = !readmeByVersion.isEmpty() && forwardSucceeded;
                    if (!needsBytes && !needsReadmeCapture) {
                        respondUnlessGone(context, responseBody);
                        complete.run();
                        return;
                    }
                    // Each still runs off the event loop, in executeBlocking, on principle:
                    // CodeArtifactService is a plain CDI bean Vert.x knows nothing about, so
                    // nothing here can guarantee it stays that way forever, and the cost of
                    // getting this wrong (stalling every request on this event loop, not just this
                    // one) is high enough that "it happens to be cheap today" is not a reason to
                    // call a synchronized service method straight from a response callback.
                    vertx.<Void>executeBlocking(() -> {
                        if (needsBytes) {
                            service.recordContainerBackedAssetBytes(scope.region(), domain, scope.owner(),
                                    repository, "npm", identity.namespace(), identity.packageName(),
                                    totalAttachmentBytes, fenceSnapshot);
                        }
                        if (needsReadmeCapture) {
                            readmeByVersion.forEach((version, readme) ->
                                    service.recordPublishedPackageVersionReadme(scope.region(), domain,
                                            scope.owner(), repository, "npm", identity.namespace(),
                                            identity.packageName(), version, readme,
                                            readmeFenceSnapshots.get(version)));
                            // Found by Qodo review: readmeByVersion's own keys are every version in
                            // this publish envelope, independent of whether any of them actually
                            // carried a readme, so reusing it here clears a stale Archived/Disposed
                            // override for exactly the versions this publish just wrote real content
                            // for, the same way the Maven/pypi native publish paths now do. Cleared
                            // only if still unchanged since checkRepublish's own guard ran (Greptile
                            // review): a status change that landed while the forward was in flight
                            // must not be erased by this.
                            readmeByVersion.keySet().forEach(version ->
                                    service.forgetContainerBackedStatusOverrideIfUnchanged(scope.region(), domain,
                                            scope.owner(), repository, "npm", identity.namespace(),
                                            identity.packageName(), version,
                                            beforeRevisionByVersion.get(version)));
                        }
                        return null;
                    }, false).onComplete(result -> {
                        if (result.failed()) {
                            LOG.warnv(result.cause(), "Could not record npm publish bookkeeping for {0}/{1} "
                                    + "package ''{2}'': {3}", domain, repository, identity.packageName(),
                                    result.cause().getMessage());
                        }
                        respondUnlessGone(context, responseBody);
                        complete.run();
                    });
                });
            });
            clientReq.send(body).onFailure(ignored -> {
                respondUnlessGone(context, 502);
                complete.run();
            });
        });
    }

    /**
     * {@code onSuccessStatus} runs only once Verdaccio's own response is fully known, for a
     * caller that needs to react to what it actually was (a native {@code npm unpublish}
     * cleaning up this service's own accounting only once Verdaccio really did remove the
     * package, not before); every other caller passes a no-op.
     *
     * <p>A non-empty {@code leftOut} names versions a packument answer leaves out ({@link #respondLeavingOut}):
     * Verdaccio is then asked for the document whole and unencoded, and never for a not-modified answer, since a
     * client's cached copy may predate the status change that left a version out.
     */
    private void proxy(RoutingContext context, String backendBaseUrl, String backendPath, Set<String> leftOut,
            IntConsumer onSuccessStatus, Runnable onComplete) {
        AtomicBoolean completed = new AtomicBoolean();
        Runnable complete = () -> {
            if (completed.compareAndSet(false, true)) {
                onComplete.run();
            }
        };
        URI backend = URI.create(backendBaseUrl);
        RequestOptions options = new RequestOptions()
                .setHost(backend.getHost())
                .setPort(backend.getPort())
                .setURI(backendPath)
                .setMethod(context.request().method());
        proxyClient.request(options).onComplete(upstreamRequest -> {
            if (upstreamRequest.failed()) {
                context.request().resume();
                context.response().setStatusCode(503).end();
                complete.run();
                return;
            }
            HttpClientRequest clientReq = upstreamRequest.result();
            copyRequestHeaders(context, clientReq);
            if (!leftOut.isEmpty()) {
                clientReq.headers().remove("Accept-Encoding").remove("If-None-Match").remove("If-Modified-Since");
            }
            clientReq.response().onComplete(upstreamResponse -> {
                if (upstreamResponse.failed()) {
                    if (!context.response().ended()) {
                        context.response().setStatusCode(502).end();
                    }
                    complete.run();
                    return;
                }
                HttpClientResponse response = upstreamResponse.result();
                if (!leftOut.isEmpty() && response.statusCode() == 200) {
                    respondLeavingOut(context, response, leftOut, complete);
                } else {
                    copyResponseHeaders(context, response);
                    response.pipeTo(context.response()).onComplete(ignored -> complete.run());
                }
                onSuccessStatus.accept(response.statusCode());
            });
            clientReq.send(context.request()).onFailure(ignored -> {
                if (!context.response().ended()) {
                    context.response().setStatusCode(502).end();
                }
                complete.run();
            });
            context.request().resume();
        });
    }

    /**
     * Answers Verdaccio's packument with {@link #withoutVersions} applied, its validators ({@code ETag}, {@code
     * Last-Modified}) dropped as they describe the document before. A body that cannot be read, or is not a JSON
     * object, is answered with {@code 502} rather than passed on, as it cannot be shown to leave those versions out.
     */
    private void respondLeavingOut(RoutingContext context, HttpClientResponse response, Set<String> leftOut,
            Runnable complete) {
        response.body().onComplete(read -> {
            try {
                Buffer listed;
                try {
                    listed = Buffer.buffer(mapper.writeValueAsBytes(
                            withoutVersions(mapper.readTree(read.result().getBytes()), leftOut)));
                } catch (RuntimeException e) {
                    respondUnlessGone(context, 502);
                    return;
                }
                copyResponseHeaders(context, response);
                context.response().headers().remove("ETag").remove("Last-Modified");
                respondUnlessGone(context, listed);
            } finally {
                complete.run();
            }
        });
    }

    private static void copyRequestHeaders(RoutingContext context, HttpClientRequest upstream) {
        context.request().headers().forEach(header -> {
            if (!HOP_BY_HOP_HEADERS.contains(header.getKey().toLowerCase())) {
                upstream.putHeader(header.getKey(), header.getValue());
            }
        });
        if (context.request().getHeader("Content-Length") == null
                && ("chunked".equalsIgnoreCase(context.request().getHeader("Transfer-Encoding"))
                || context.request().method() == HttpMethod.POST
                || context.request().method() == HttpMethod.PUT
                || context.request().method() == HttpMethod.PATCH)) {
            upstream.setChunked(true);
        }
    }

    /**
     * Skips {@code Content-Length} and always streams chunked, rather than copying the upstream
     * length through: Quarkus's own response filters can commit this response to chunked framing
     * before this handler ever runs, and a Content-Length header set after that point makes Vert.x
     * throw on the first {@code pipeTo} write instead of silently doing the right thing.
     */
    private static void copyResponseHeaders(RoutingContext context, HttpClientResponse upstream) {
        context.response().setStatusCode(upstream.statusCode());
        upstream.headers().forEach(header -> {
            if (!HOP_BY_HOP_HEADERS.contains(header.getKey().toLowerCase())
                    && !"content-length".equalsIgnoreCase(header.getKey())) {
                context.response().putHeader(header.getKey(), header.getValue());
            }
        });
        context.response().setChunked(true);
    }

    private static String extractToken(RoutingContext context) {
        String authorization = context.request().getHeader("Authorization");
        if (authorization == null || !authorization.startsWith(BEARER_PREFIX)) {
            return null;
        }
        return authorization.substring(BEARER_PREFIX.length());
    }

    private static String querySuffix(RoutingContext context) {
        String query = context.request().query();
        return query == null || query.isEmpty() ? "" : "?" + query;
    }

    static Optional<NpmRequest> requestFor(String path) {
        if (path == null || !path.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String remainder = path.substring(PREFIX.length());
        String[] segments = remainder.split("/", 3);
        if (segments.length < 2 || segments[0].isEmpty() || segments[1].isEmpty()) {
            return Optional.empty();
        }
        String rest = segments.length == 3 ? "/" + segments[2] : "/";
        return Optional.of(new NpmRequest(segments[0], segments[1], rest));
    }

    record NpmRequest(String domain, String repository, String rest) {}
}
