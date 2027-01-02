package io.floci.aws.services.elbv2;

import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.HostAndPort;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Sends requests to the targets of a target group whose protocol version is {@code HTTP2} or {@code GRPC}: over
 * HTTP/2 from the first byte to an HTTP target, or negotiated with ALPN to an HTTPS one. Both bodies stream as they
 * arrive, so all four kinds of gRPC call work, and the response's trailers, which hold a call's status, are relayed.
 */
final class ElbV2Http2Targets {

    private static final Logger LOG = Logger.getLogger(ElbV2Http2Targets.class);

    /** RFC 9113 section 7. */
    static final long INTERNAL_ERROR = 0x2;
    private static final long CANCEL = 0x8;
    private static final int MAX_CONNECTIONS_PER_TARGET = 100;
    private static final String GRPC_STATUS = "grpc-status";

    private final HttpClient client;

    ElbV2Http2Targets(Vertx vertx, int keepAliveTimeoutSeconds) {
        HttpClientOptions options = clientOptions().setConnectTimeout(10_000)
                .setHttp2KeepAliveTimeout(keepAliveTimeoutSeconds);
        options.getInitialSettings().setMaxHeaderListSize(ElbV2DataPlane.MAX_RESPONSE_HEADER_SIZE);
        client = vertx.createHttpClient(options, new PoolOptions().setHttp2MaxSize(MAX_CONNECTIONS_PER_TARGET));
    }

    /** A client that speaks only HTTP/2 and, as an Application Load Balancer, does not validate target certificates. */
    static HttpClientOptions clientOptions() {
        return new HttpClientOptions()
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setHttp2ClearTextUpgrade(false)
                .setUseAlpn(true)
                .setAlpnVersions(List.of(HttpVersion.HTTP_2))
                .setTrustAll(true)
                .setVerifyHost(false)
                .setSslHandshakeTimeout(10)
                .setSslHandshakeTimeoutUnit(TimeUnit.SECONDS);
    }

    void close() {
        client.close();
    }

    /**
     * @param req              the client's request, paused
     * @param target           the target's address, and the request's method and URI
     * @param authority        the host the target is told the client asked for
     * @param cookies          the {@code Set-Cookie} headers the load balancer adds to the response
     * @param connectionFailed takes the failure when no HTTP/2 connection to the target could be opened
     */
    void forward(HttpServerRequest req, RequestOptions target, String authority, ElbV2ForwardedHeaders forwarded,
                 List<String> cookies, ElbV2AccessLogEntry accessLog, Consumer<Throwable> connectionFailed,
                 ElbV2TargetDrains.Connection connection) {
        client.request(target)
                .onSuccess(upstream -> {
                    if (connection.closeWith(() -> {
                        upstream.reset(CANCEL);
                        connection.done();
                    })) {
                        failed(req, accessLog, new AtomicBoolean(req.response().closed()), connection);
                        return;
                    }
                    exchange(req, upstream, authority, forwarded, cookies, accessLog, connection);
                })
                .onFailure(error -> {
                    connection.done();
                    connectionFailed.accept(error);
                });
    }

    /** A client that cancels its request, or goes away, takes the request to the target with it. */
    private static void exchange(HttpServerRequest req, HttpClientRequest upstream, String authority,
                                 ElbV2ForwardedHeaders forwarded, List<String> cookies,
                                 ElbV2AccessLogEntry accessLog, ElbV2TargetDrains.Connection connection) {
        HttpServerResponse response = req.response();
        AtomicBoolean clientGone = new AtomicBoolean(response.closed());
        if (clientGone.get()) {
            upstream.reset(CANCEL);
            connection.done();
            return;
        }
        copyRequestHeaders(req, upstream, authority, forwarded);
        upstream.exceptionHandler(error -> {
            LOG.debugv("ELBv2 HTTP/2 target request ended early: {0}", error.getMessage());
            connection.done();
        });
        response.exceptionHandler(error -> {
            clientGone.set(true);
            upstream.reset(CANCEL);
            connection.done();
        });
        upstream.response()
                .onSuccess(answer -> relay(req, upstream, answer, cookies, accessLog, clientGone, connection))
                .onFailure(error -> failed(req, accessLog, clientGone, connection));
        accessLog.dispatched(false);
        if (streams(req)) {
            upstream.writeHead();
        }
        req.pipe().endOnFailure(false).to(upstream).onFailure(error -> {
            upstream.reset(CANCEL);
            connection.done();
        });
    }

    /**
     * Whether either side may wait for the other's headers before it sends any of its body, as in a bidirectional
     * gRPC call: those headers are then sent at once, not with the first bytes of the body.
     */
    private static boolean streams(HttpServerRequest req) {
        return HttpMethod.POST.equals(req.method());
    }

    /**
     * {@code TE: trailers} is the one connection header HTTP/2 keeps (RFC 9113 section 8.2.2), and gRPC servers may
     * require it.
     */
    private static void copyRequestHeaders(HttpServerRequest req, HttpClientRequest upstream, String authority,
                                           ElbV2ForwardedHeaders forwarded) {
        MultiMap headers = upstream.headers();
        ElbV2DataPlane.copyRequestHeaders(req, headers, forwarded);
        headers.remove("Host");
        if (req.headers().contains("TE", "trailers", true)) {
            headers.set("TE", "trailers");
        }
        HostAndPort requested = authority == null ? null : HostAndPort.parseAuthority(authority, -1);
        if (requested != null) {
            upstream.authority(requested);
        }
    }

    /**
     * A gRPC status in the headers ends the call there, so those headers wait for the end of the response: clients
     * would not find the status in headers sent apart from it.
     */
    private static void relay(HttpServerRequest req, HttpClientRequest upstream, HttpClientResponse answer,
                              List<String> cookies, ElbV2AccessLogEntry accessLog, AtomicBoolean clientGone,
                              ElbV2TargetDrains.Connection connection) {
        if (clientGone.get()) {
            connection.done();
            return;
        }
        HttpServerResponse response = req.response();
        accessLog.targetResponded(answer.statusCode());
        response.setStatusCode(answer.statusCode());
        ElbV2DataPlane.copyTargetResponseHeaders(answer.headers(), response);
        cookies.forEach(cookie -> response.headers().add("Set-Cookie", cookie));
        if (!answer.headers().contains(GRPC_STATUS)) {
            response.writeHead();
        }
        answer.pipe().endOnComplete(false).to(response)
                .onSuccess(ignored -> {
                    if (!answer.trailers().isEmpty()) {
                        response.trailers().addAll(answer.trailers());
                    }
                    response.end().onComplete(ignoredEnd -> connection.done());
                })
                .onFailure(error -> {
                    upstream.reset(CANCEL);
                    failed(req, accessLog, clientGone, connection);
                });
    }

    /**
     * The target ended the request with an error: the client gets a 502, which hides the target's error code, or, once
     * its response has started, the end of that response.
     */
    private static void failed(HttpServerRequest req, ElbV2AccessLogEntry accessLog, AtomicBoolean clientGone,
                               ElbV2TargetDrains.Connection connection) {
        connection.done();
        if (clientGone.get()) {
            return;
        }
        if (!req.response().headWritten()) {
            req.response().headers().clear();
        }
        ElbV2DataPlane.targetFailed(req, accessLog, "Bad gateway");
    }

    /**
     * Sends an HTTP/1.1 target the body of an HTTP/2 request, which has a length only when the client gave one. A
     * request the client cancels is cut at the target too, which would otherwise take the part it got for all of it.
     */
    static void sendFromHttp2(HttpServerRequest req, HttpClientRequest upstream) {
        if (!upstream.headers().contains("Content-Length")) {
            upstream.setChunked(true);
        }
        req.response().exceptionHandler(error -> upstream.reset(CANCEL));
        req.pipe().endOnFailure(false).to(upstream).onFailure(error -> upstream.reset(CANCEL));
    }
}
