package io.floci.aws.core.common;

import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.interceptor.Interceptor;
import org.jboss.logging.Logger;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The application UIs Floci opens for real, those of an EMR cluster's primary node and of an EMR Serverless run's
 * driver among them: a request to an interface's own host, {@link AppUiHost}, goes on to where the service whose label
 * the host holds finds that interface ({@link AppUiRoutes}), and its answer comes back with each link to one of its
 * sibling interfaces, which their daemons write by their own address, made a link to that interface's own host. A
 * WebSocket one of its pages opens goes on to the interface too, as a byte tunnel once the interface takes the upgrade.
 * The secret in the host is the link's authority, as no request to the interface carries AWS credentials; one that is
 * not this process's, or whose hour has passed, is answered with a page saying so.
 */
@ApplicationScoped
public class AppUiProxy {

    private static final Logger LOG = Logger.getLogger(AppUiProxy.class);

    // What does not go on: the connection's own headers, the host, which the interface is asked for under the
    // browser's, and the encodings the browser takes, as only an answer that is not compressed can have its links made
    // the browser's.
    private static final Set<String> NOT_FORWARDED = Set.of("host", "connection", "keep-alive", "proxy-connection",
            "transfer-encoding", "upgrade", "te", "trailer", "proxy-authorization", "proxy-authenticate",
            "accept-encoding");
    // The answers whose links are made the browser's: the interfaces' pages, scripts and REST answers.
    private static final List<String> TEXT_TYPES = List.of("text/", "application/json", "application/javascript",
            "application/xml");
    // The most of an answer held to make its links the browser's; a larger one, a long log for one, goes on as it is.
    private static final int MAX_REWRITTEN = 8 * 1024 * 1024;
    // How long the interface may send nothing, its answer or the rest of it, before the request is given up, where
    // its route gives no bound of its own.
    private static final Duration IDLE_TIMEOUT = Duration.ofMinutes(1);
    // How a route's interface that serves HTTPS is reached: its certificate taken as it is, one of its own making that
    // nothing could check, or its cluster's own, which need not name the address Floci reaches it at, as the interfaces
    // are in containers Floci started, at addresses Floci gives (AppUiRoute#tls).
    private static final ClientSSLOptions INTERFACE_TLS = new ClientSSLOptions().setTrustAll(true)
            .setHostnameVerificationAlgorithm("");

    private final List<AppUiRoutes> services;
    private final ServiceConfigAccess serviceConfigAccess;
    private final Vertx vertx;
    private final HttpClient client;
    // The WebSockets' handshakes: kept alive, since a request without it sends Connection: close in place of
    // Connection: Upgrade.
    private final HttpClient upgrades;
    private final Duration idleTimeout;

    @Inject
    public AppUiProxy(Instance<AppUiRoutes> services, ServiceConfigAccess serviceConfigAccess, Vertx vertx) {
        this(services.stream().toList(), serviceConfigAccess, vertx, IDLE_TIMEOUT);
    }

    AppUiProxy(List<AppUiRoutes> services, ServiceConfigAccess serviceConfigAccess, Vertx vertx, Duration idleTimeout) {
        this.services = services;
        this.serviceConfigAccess = serviceConfigAccess;
        this.vertx = vertx;
        this.idleTimeout = idleTimeout;
        this.client = vertx.createHttpClient(new HttpClientOptions().setConnectTimeout(5_000));
        this.upgrades = vertx.createHttpClient(new HttpClientOptions().setKeepAlive(true).setConnectTimeout(5_000));
    }

    @PreDestroy
    void close() {
        client.close();
        upgrades.close();
    }

    // Ahead of the routes the other observers add, whose paths an interface's own may be: the ResourceManager's REST
    // answers are under /ws/, where API Gateway's WebSocket route takes every request. A request to any other host goes
    // on to them.
    void register(@Observes @Priority(Interceptor.Priority.APPLICATION) Router router) {
        router.route().handler(this::handle);
    }

    void handle(RoutingContext context) {
        HttpServerRequest request = context.request();
        String hostHeader = request.getHeader("host");
        AppUiRoutes service = hostHeader != null ? serviceOf(hostHeader) : null;
        // This route runs ahead of the filter that refuses a disabled service, so it checks for itself.
        if (service == null || !serviceConfigAccess.isEnabled(service.service())) {
            context.next();
            return;
        }
        request.pause();
        // Finding the interface may ask Docker where it is, so off the event loop.
        vertx.<AppUiRoute>executeBlocking(() -> service.route(hostHeader, request.scheme()), false)
                .onComplete(routed -> {
                    if (routed.failed()) {
                        LOG.warnv(routed.cause(), "Application UI request to {0} could not be routed", hostHeader);
                        refuse(request, 502, "The interface could not be reached.");
                    } else if (routed.result() == null) {
                        request.resume();
                        context.next();
                    } else if (routed.result().refusal() != null) {
                        refuse(request, routed.result().status(), routed.result().refusal());
                    } else {
                        forward(request, hostHeader, routed.result());
                    }
                });
    }

    // The service whose label the host holds, or null where it holds none.
    private AppUiRoutes serviceOf(String hostHeader) {
        String host = hostHeader.toLowerCase(Locale.ROOT);
        for (AppUiRoutes service : services) {
            if (host.contains("." + service.hostLabel() + ".")) {
                return service;
            }
        }
        return null;
    }

    private void forward(HttpServerRequest request, String hostHeader, AppUiRoute route) {
        URI authority = URI.create("http://" + hostHeader);
        boolean handshake = WebSocketUpgrades.isHandshake(request);
        RequestOptions options = new RequestOptions().setMethod(request.method())
                .setServer(SocketAddress.inetSocketAddress(route.port(), route.host()))
                .setHost(authority.getHost())
                .setPort(authority.getPort() > 0 ? authority.getPort() : "https".equals(request.scheme()) ? 443 : 80)
                .setURI(request.uri());
        if (route.tls()) {
            options.setSsl(true).setSslOptions(INTERFACE_TLS);
        }
        // A WebSocket may rightly send nothing for longer than any answer would, so its handshake has a deadline of its
        // own (upgrade).
        if (!handshake) {
            options.setIdleTimeout(idleTimeout(route).toMillis());
        }
        for (Map.Entry<String, String> header : request.headers()) {
            if (!NOT_FORWARDED.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                options.addHeader(header.getKey(), header.getValue());
            }
        }
        options.putHeader("accept-encoding", "identity");
        route.headers().forEach(options::putHeader);
        HttpServerResponse response = request.response();
        (handshake ? upgrades : client).request(options).onComplete(opened -> {
            if (opened.failed()) {
                route.unreachable().run();
                refuse(request, route.unansweredStatus(), route.unanswered() != null ? route.unanswered()
                        : "The interface did not answer: " + opened.cause().getMessage());
                return;
            }
            HttpClientRequest upstream = opened.result();
            if (handshake) {
                upgrade(request, upstream, route);
                return;
            }
            // A body sent in chunks goes on in chunks.
            if (request.getHeader("content-length") == null && request.getHeader("transfer-encoding") != null) {
                upstream.setChunked(true);
            }
            // A browser that goes away takes its request with it.
            response.closeHandler(closed -> upstream.reset());
            // The answer is held as it arrives, its body read once the relay is ready for it.
            upstream.response().map(HttpClientResponse::pause).onComplete(answered -> {
                if (answered.failed()) {
                    route.unreachable().run();
                    if (response.headWritten()) {
                        response.reset();
                    } else {
                        refuse(request, 502, "The interface did not answer: "
                                + answered.cause().getMessage());
                    }
                    return;
                }
                relay(answered.result(), response, request.method(),
                        request.method() == HttpMethod.HEAD ? Map.of() : route.rewrites());
            });
            // The request's body goes on as it arrives, held back while the interface takes it more slowly, so none
            // is held whole.
            request.pipeTo(upstream).onFailure(failure -> {
                upstream.reset();
                if (!response.ended()) {
                    response.reset();
                }
            });
        });
    }

    // How long the route's interface may send nothing: its own bound, else the proxy's.
    private Duration idleTimeout(AppUiRoute route) {
        return route.idleTimeout() != null ? route.idleTimeout() : idleTimeout;
    }

    // A WebSocket one of the interface's pages opens: the handshake goes on with the upgrade headers an ordinary
    // request goes without, and once the interface switches protocols the browser's connection and the interface's are
    // joined; any other answer goes back as it came. Until the interface has switched protocols, or has sent the whole
    // of another answer, the handshake is bound by the idle timeout an ordinary answer is, and a browser that goes away
    // takes it with it; once joined, the two ends send at their own pace.
    private void upgrade(HttpServerRequest request, HttpClientRequest upstream, AppUiRoute route) {
        upstream.putHeader("Connection", "Upgrade");
        upstream.putHeader("Upgrade", request.getHeader("Upgrade"));
        HttpServerResponse response = request.response();
        AtomicBoolean settled = new AtomicBoolean();
        Duration handshakeTimeout = idleTimeout(route);
        long deadline = vertx.setTimer(handshakeTimeout.toMillis(), fired -> {
            if (settled.compareAndSet(false, true)) {
                upstream.reset();
                route.unreachable().run();
                refuse(request, 502, "The interface did not answer the WebSocket's handshake within "
                        + handshakeTimeout.toSeconds() + " seconds.");
            }
        });
        response.closeHandler(closed -> {
            if (settled.compareAndSet(false, true)) {
                vertx.cancelTimer(deadline);
                upstream.reset();
            }
        });
        upstream.connect().onComplete(connected -> {
            if (connected.failed()) {
                if (settled.compareAndSet(false, true)) {
                    vertx.cancelTimer(deadline);
                    route.unreachable().run();
                    refuse(request, route.unansweredStatus(), route.unanswered() != null ? route.unanswered()
                            : "The interface did not answer: " + connected.cause().getMessage());
                }
                return;
            }
            HttpClientResponse answer = connected.result();
            if (answer.statusCode() != 101) {
                answer.body().onComplete(read -> {
                    if (settled.compareAndSet(false, true)) {
                        vertx.cancelTimer(deadline);
                        if (read.succeeded()) {
                            request.resume();
                            copyHeaders(answer, response.setStatusCode(answer.statusCode()));
                            response.end(read.result());
                        } else {
                            // An answer cut short goes back as none, not with a length its body never reaches.
                            refuse(request, 502, "The interface did not answer: " + read.cause().getMessage());
                        }
                    }
                    WebSocketUpgrades.closeRefusedRequest(upstream);
                });
                return;
            }
            NetSocket interfaceSocket = answer.netSocket();
            if (!settled.compareAndSet(false, true)) {
                interfaceSocket.close();
                return;
            }
            vertx.cancelTimer(deadline);
            copyHeaders(answer, response.setStatusCode(101));
            response.putHeader("Connection", "Upgrade");
            response.putHeader("Upgrade", answer.getHeader("Upgrade"));
            request.toNetSocket()
                    .onSuccess(browser -> WebSocketUpgrades.splice(browser, interfaceSocket, () -> { }))
                    .onFailure(failure -> interfaceSocket.close());
        });
    }

    // The headers of the interface's answer to a WebSocket's handshake, those a proxy passes on.
    private static void copyHeaders(HttpClientResponse answer, HttpServerResponse response) {
        for (Map.Entry<String, String> header : answer.headers()) {
            if (!NOT_FORWARDED.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                response.headers().add(header.getKey(), header.getValue());
            }
        }
    }

    // The interface's answer, its links to the node's interfaces made the browser's in the text it sends.
    private static void relay(HttpClientResponse answer, HttpServerResponse response, HttpMethod method,
                              Map<String, String> rewrites) {
        boolean rewritten = rewritable(answer.getHeader("content-type")) && !rewrites.isEmpty();
        response.setStatusCode(answer.statusCode()).setStatusMessage(answer.statusMessage());
        MultiMap headers = answer.headers();
        for (Map.Entry<String, String> header : headers) {
            String name = header.getKey().toLowerCase(Locale.ROOT);
            if (NOT_FORWARDED.contains(name) || rewritten && name.equals("content-length")) {
                continue;
            }
            response.headers().add(header.getKey(), name.equals("location")
                    ? rewrite(header.getValue(), rewrites) : header.getValue());
        }
        if (!rewritten) {
            // One the interface streams, with no length, goes on in chunks as it came.
            int status = answer.statusCode();
            if (answer.getHeader("content-length") == null && method != HttpMethod.HEAD && status != 204
                    && status != 304 && status >= 200) {
                response.setChunked(true);
            }
            answer.pipeTo(response).onFailure(failure -> response.reset());
            return;
        }
        Buffer held = Buffer.buffer();
        boolean[] streaming = {false};
        answer.handler(chunk -> {
            Buffer out = chunk;
            if (!streaming[0]) {
                held.appendBuffer(chunk);
                if (held.length() <= MAX_REWRITTEN) {
                    return;
                }
                streaming[0] = true;
                response.setChunked(true);
                out = held;
            }
            response.write(out);
            if (response.writeQueueFull()) {
                answer.pause();
                response.drainHandler(drained -> answer.resume());
            }
        });
        answer.exceptionHandler(failure -> response.reset());
        answer.endHandler(ended -> {
            if (streaming[0]) {
                response.end();
            } else {
                // Byte for byte: the links are ASCII, and every other byte goes back as it came.
                response.end(Buffer.buffer(rewrite(held.toString(StandardCharsets.ISO_8859_1), rewrites)
                        .getBytes(StandardCharsets.ISO_8859_1)));
            }
        });
        answer.resume();
    }

    static boolean rewritable(String contentType) {
        if (contentType == null) {
            return false;
        }
        String type = contentType.toLowerCase(Locale.ROOT);
        return TEXT_TYPES.stream().anyMatch(type::startsWith);
    }

    static String rewrite(String text, Map<String, String> rewrites) {
        String result = text;
        for (Map.Entry<String, String> rewrite : rewrites.entrySet()) {
            result = result.replace(rewrite.getKey(), rewrite.getValue());
        }
        return result;
    }

    private static void refuse(HttpServerRequest request, int status, String message) {
        request.resume();
        HttpServerResponse response = request.response();
        if (response.ended()) {
            return;
        }
        response.setStatusCode(status).putHeader("content-type", "text/html; charset=utf-8")
                .end(Html.page("Application UI", List.of("<p>" + Html.escape(message) + "</p>")));
    }
}
