package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.HttpRelay;
import io.floci.aws.core.common.auth.SigV4HttpRequestAuthenticator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import org.jboss.logging.Logger;

import java.net.BindException;
import java.net.URI;
import java.time.Clock;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The HTTP front of a domain whose Security plugin takes the tokens it signs, which the domain's {@code Endpoint}
 * names. A request signed with SigV4 for {@code es} in the domain's Region, by a key Floci issued, reaches the plugin
 * as the IAM identity that signed it, by a token in place of its signature. Any other request reaches the plugin as
 * sent, for the plugin's own authentication to answer: HTTP basic for an internal user, and 401 for a signature that
 * doesn't hold. A bearer token a client sends doesn't reach the plugin, which takes only the front's.
 */
final class OpenSearchSecurityFront {

    private static final Logger LOG = Logger.getLogger(OpenSearchSecurityFront.class);

    /** The largest body a request can carry, as the node's own {@code http.max_content_length} defaults to. */
    static final int MAX_BODY_BYTES = 100 * 1024 * 1024;

    private static final String SERVICE = "es";
    private static final int BIND_TIMEOUT_SECONDS = 10;
    private static final int REBIND_RETRIES = 6;
    private static final long FIRST_REBIND_WAIT_MILLIS = 10;

    private final Vertx vertx;
    private final SigV4HttpRequestAuthenticator authenticator;
    private final IamService iamService;
    private final Clock clock;
    private final String domainName;
    private final String region;
    private final String signingKey;
    private final String backendHost;
    private final int backendPort;
    private final int maxBodyBytes;
    private HttpServer server;
    private HttpClient client;
    private int port;

    /**
     * @param region          the Region the domain is in, which a signature's scope names
     * @param signingKey      the key, base64, the domain's plugin verifies the front's tokens with
     * @param backendEndpoint the domain's node, as {@code http://host:port}
     */
    OpenSearchSecurityFront(Vertx vertx, IamService iamService, Clock clock, String domainName, String region,
                            String signingKey, String backendEndpoint, int maxBodyBytes) {
        this.vertx = vertx;
        this.authenticator = new SigV4HttpRequestAuthenticator(iamService);
        this.iamService = iamService;
        this.clock = clock;
        this.domainName = domainName;
        this.region = region;
        this.signingKey = signingKey;
        URI backend = URI.create(backendEndpoint);
        this.backendHost = backend.getHost();
        this.backendPort = backend.getPort();
        this.maxBodyBytes = maxBodyBytes;
    }

    /** Listens on {@code port}, or any free one for 0, and waits for the listener to start. */
    void start(int port) {
        client = vertx.createHttpClient(new HttpClientOptions().setConnectTimeout(5000).setKeepAlive(true));
        try {
            listen(port);
        } catch (ExecutionException | TimeoutException e) {
            stop();
            throw new IllegalStateException("Could not listen on port " + port + " for the SigV4 front of OpenSearch "
                    + "domain " + domainName, e instanceof ExecutionException ? e.getCause() : e);
        } catch (InterruptedException e) {
            stop();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted listening for the SigV4 front of OpenSearch domain "
                    + domainName, e);
        }
        this.port = server.actualPort();
        LOG.infov("SigV4 front of OpenSearch domain {0} listens on port {1}", domainName,
                String.valueOf(this.port));
    }

    /** A domain keeps its port across restarts. The previous socket can briefly hold it after close completes. */
    private void listen(int port) throws ExecutionException, TimeoutException, InterruptedException {
        long waitMillis = FIRST_REBIND_WAIT_MILLIS;
        for (int attempt = 0; ; attempt++) {
            server = vertx.createHttpServer(new HttpServerOptions().setHost("0.0.0.0").setPort(port))
                    .requestHandler(this::handle);
            try {
                server.listen().toCompletionStage().toCompletableFuture().get(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                return;
            } catch (ExecutionException e) {
                if (port == 0 || attempt >= REBIND_RETRIES || !(e.getCause() instanceof BindException busy)) {
                    throw e;
                }
                try {
                    closeServer();
                } catch (ExecutionException | TimeoutException closeFailure) {
                    busy.addSuppressed(closeFailure);
                    throw e;
                }
                Thread.sleep(waitMillis);
                waitMillis *= 2;
            }
        }
    }

    /** The port the front listens on. */
    int port() {
        return port;
    }

    /** Stops listening and waits for the server to close. */
    void stop() {
        try {
            closeServer();
        } catch (ExecutionException | TimeoutException e) {
            LOG.debugv("SigV4 front of OpenSearch domain {0} did not close cleanly: {1}", domainName,
                    e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (client != null) {
            client.close();
            client = null;
        }
    }

    private void closeServer() throws ExecutionException, TimeoutException, InterruptedException {
        if (server != null) {
            server.close().toCompletionStage().toCompletableFuture().get(BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            server = null;
        }
    }

    private void handle(HttpServerRequest request) {
        String declared = request.getHeader(HttpHeaders.CONTENT_LENGTH);
        if (declared != null && tooLarge(declared)) {
            refuseTooLarge(request);
            return;
        }
        Buffer body = Buffer.buffer();
        AtomicBoolean refused = new AtomicBoolean();
        request.handler(chunk -> {
            if (refused.get()) {
                return;
            }
            if (body.length() + chunk.length() > maxBodyBytes) {
                refused.set(true);
                refuseTooLarge(request);
                return;
            }
            body.appendBuffer(chunk);
        });
        request.endHandler(end -> {
            if (!refused.get()) {
                vertx.executeBlocking(() -> identityToken(request, body), false)
                        .onSuccess(token -> relay(request, body, token))
                        .onFailure(e -> {
                            LOG.warnv(e, "SigV4 front of OpenSearch domain {0} could not check a request's signature",
                                    domainName);
                            request.response().setStatusCode(500).end();
                        });
            }
        });
    }

    private boolean tooLarge(String contentLength) {
        try {
            return Long.parseLong(contentLength.trim()) > maxBodyBytes;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    // As the node answers a body over its limit: 413, and the connection closed, the rest of the body unread.
    private static void refuseTooLarge(HttpServerRequest request) {
        request.response().setStatusCode(413).putHeader(HttpHeaders.CONNECTION, "close").end()
                .onComplete(sent -> request.connection().close());
    }

    /**
     * The token naming the IAM identity whose key signed {@code request}, or null when its SigV4 signature doesn't
     * hold for {@code es} in the domain's Region.
     */
    private String identityToken(HttpServerRequest request, Buffer body) {
        String accessKeyId = authenticator.authenticate(new SigV4HttpRequestAuthenticator.Request(
                request.method().name(), request.path(), request.query(), request.headers(), request.params(),
                Digests.sha256Hex(body.getBytes())), SERVICE, region);
        if (accessKeyId == null) {
            return null;
        }
        Optional<CallerArns> caller = iamService.resolveCallerArns(accessKeyId);
        return caller.map(found -> OpenSearchSecurityPlugin.token(signingKey, found, clock.instant())).orElse(null);
    }

    private void relay(HttpServerRequest request, Buffer body, String token) {
        MultiMap headers = HttpRelay.endToEnd(request.headers());
        String uri = request.uri();
        if (token != null) {
            // The signature has done its work here; the node takes the identity it proved, and would refuse the
            // parameters of a presigned one as parameters it doesn't know.
            headers.set(HttpHeaders.AUTHORIZATION, "Bearer " + token);
            headers.remove("X-Amz-Security-Token");
            String query = SigV4HttpRequestAuthenticator.withoutPresignedSignature(request.query());
            uri = query == null ? request.path() : request.path() + "?" + query;
        } else if (isBearer(headers.get(HttpHeaders.AUTHORIZATION))) {
            // The only bearer tokens the node takes are the front's: one a client presents was never its to send.
            headers.remove(HttpHeaders.AUTHORIZATION);
        }
        HttpRelay.forward(client, request, uri, body, backendHost, backendPort, headers);
    }

    private static boolean isBearer(String authorization) {
        return authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, "Bearer ".length());
    }
}
