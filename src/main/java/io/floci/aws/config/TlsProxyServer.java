package io.floci.aws.config;

import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.dns.DnsSuffixSource;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.common.tls.TlsHostnameContributor;
import io.quarkus.runtime.Startup;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.Config;
import org.jboss.logging.Logger;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;

/**
 * A TCP proxy server that enables HTTP and HTTPS on the same port (LocalStack parity).
 *
 * <p>When TLS is enabled, Quarkus serves HTTP on an internal port (4510) and HTTPS on
 * another internal port (4511). This proxy listens on the public Floci port (4566) and
 * inspects the first byte of each incoming connection:
 * <ul>
 *   <li>{@code 0x16} (TLS ClientHello) → proxy to HTTPS backend (port 4511)</li>
 *   <li>Anything else → proxy to HTTP backend (port 4510)</li>
 * </ul>
 *
 * <p>This achieves true dual-protocol support on a single port, matching LocalStack's
 * behavior where both {@code http://localhost:4566} and {@code https://localhost:4566}
 * work simultaneously.
 *
 * <p>The same protocol-detecting handler is also bound on the configurable
 * {@code floci.tls.https-port} (443 by default). CDK/CloudFormation custom-resource
 * {@code cfn-response} callbacks hardcode {@code https://} and ignore the ResponseURL port,
 * so they PUT to 443 regardless of Floci's configured port; binding 443 lets those callbacks
 * reach Floci. The extra binding is skipped when the port is {@code 0} or equals the public port.
 *
 * <p>While a load balancer HTTPS listener, or an EKS cluster's public endpoint, is served behind that extra port, a
 * ClientHello there whose SNI server name it claims goes to it instead, without terminating TLS: see
 * {@link #routeServerNames}. Floci's endpoint names, no SNI, and unclaimed names keep the Floci route above.
 *
 * <p>Both listen on the configured {@code quarkus.http.host}, not the loopback pin
 * {@link TlsConfigSource} applies to Quarkus itself, and a non-loopback host needs the same consent
 * as without TLS; see {@link NetworkExposureGuard}.
 *
 * <p>This bean is only active when {@code floci.tls.enabled=true}. When TLS is disabled,
 * Quarkus serves HTTP directly on port 4566 and this proxy is not started.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
@ApplicationScoped
@Startup
public class TlsProxyServer {

    private static final Logger LOG = Logger.getLogger(TlsProxyServer.class);

    /** TLS record content type for Handshake (ClientHello). */
    public static final byte TLS_HANDSHAKE = 0x16;

    private static final int HTTP_BACKEND_PORT = TlsConfigSource.HTTP_INTERNAL_PORT;
    private static final int HTTPS_BACKEND_PORT = TlsConfigSource.HTTPS_INTERNAL_PORT;
    private static final long CLIENT_HELLO_TIMEOUT_MILLIS = 5_000;
    private static final String LOOPBACK = "127.0.0.1";

    private final Vertx vertx;
    private final EmulatorConfig config;
    private final String host;
    private final int httpBackendPort;
    private final int httpsBackendPort;
    private final Set<String> endpointHosts = new LinkedHashSet<>();
    private final Set<String> endpointSuffixes = new LinkedHashSet<>();
    private final List<NetServer> proxyServers = new ArrayList<>();
    private Future<NetServer> awsHttpsBind;
    /**
     * Ports whose bind definitively failed. Absent means bound, or not resolved yet: callers
     * default to treating the port as the proxy's until the outcome is known, which is what stops
     * an ELBv2 listener racing the proxy for it during start-up.
     */
    // Package-private for TlsProxyServerReservedPortTest, which needs to stage a failed bind.
    final Set<Integer> failedPorts = ConcurrentHashMap.newKeySet();
    /**
     * Notified with a port the proxy has just given up on. A listener that yielded while the bind
     * was still unresolved has no other way to learn the port came free, and would otherwise stay
     * registered with nothing serving it.
     */
    private final List<IntConsumer> portReleasedHandlers = new CopyOnWriteArrayList<>();

    /** Registers a callback invoked when a bind fails and the port stops being reserved. */
    public void onPortReleased(IntConsumer handler) {
        portReleasedHandlers.add(handler);
        failedPorts.forEach(handler::accept);
    }
    private NetClient client;
    private final ProxyPeerAddresses peerAddresses;
    private final Set<ProxyConnection> connections = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean stopped = new AtomicBoolean();
    private final List<ServerNameRouting> serverNameRoutings = new CopyOnWriteArrayList<>();
    private final Map<BackendConnection, Pin> pins = new ConcurrentHashMap<>();
    private final ClientHelloDeadline clientHelloDeadline;
    private final TlsHostnameContributor.ConfigLookup configLookup;
    private final Iterable<DnsSuffixSource> suffixSources;

    /** Picks the local port that serves a TLS server name arriving on a proxy port. */
    @FunctionalInterface
    public interface ServerNameRoute {
        /**
         * The backend target, or null for none. When {@code allowAliases} is false,
         * only a load balancer's own generated DNS name can claim the connection.
         */
        ServerNameTarget resolve(int listenPort, String serverName, boolean allowAliases);

        /**
         * As above, for a connection from {@code client}, the address the proxy accepted it from. A route that limits
         * who reaches its target ({@link ServerNameTarget#REFUSED}) reads it; others answer as above.
         */
        default ServerNameTarget resolve(int listenPort, String serverName, boolean allowAliases, String client) {
            return resolve(listenPort, serverName, allowAliases);
        }
    }

    /** Where a claimed connection goes: {@code host} and {@code port}, the loopback address by default. */
    public record ServerNameTarget(String host, int port, String routeId) {
        /** A name the route claims for a client it doesn't serve: the proxy closes the connection. */
        public static final ServerNameTarget REFUSED = new ServerNameTarget(null, 0, null);

        public ServerNameTarget(int port, String routeId) {
            this(LOOPBACK, port, routeId);
        }
    }

    /** The route a loopback connection was pinned to from its ClientHello. */
    public record PinnedRoute(String routeId) {}

    /** Arms the one deadline a partial ClientHello has to complete by, from its first bytes. */
    interface ClientHelloDeadline {
        long arm(Runnable expired);

        void cancel(long id);

        static ClientHelloDeadline after(Vertx vertx, long millis) {
            return new ClientHelloDeadline() {
                @Override
                public long arm(Runnable expired) {
                    return vertx.setTimer(millis, id -> expired.run());
                }

                @Override
                public void cancel(long id) {
                    vertx.cancelTimer(id);
                }
            };
        }
    }

    private record ServerNameRouting(IntPredicate claimsServerNames, ServerNameRoute route) {}

    private record BackendConnection(int port, SocketAddress peer) {}

    private record Pin(NetSocket backSocket, PinnedRoute route) {}

    /**
     * Sends ClientHellos on the AWS-HTTPS port whose SNI the route claims to the target it names. A connection
     * waits for its whole ClientHello only while {@code claimsServerNames} of some route holds for the port;
     * otherwise it is dispatched on its first bytes. Each caller (load balancers, EKS) adds its own route; the routes
     * are asked in the order they were added, and the first target wins.
     */
    public void routeServerNames(IntPredicate claimsServerNames, ServerNameRoute route) {
        serverNameRoutings.add(new ServerNameRouting(claimsServerNames, route));
    }

    /**
     * As {@link #routeServerNames}, for a route that claims only names a resource owns outright, as an EKS cluster's
     * endpoint name: it is asked before every route that may claim a name as an alias (a load balancer's host rule),
     * whenever either was added, as DNS sends such a name only to its owner.
     */
    public void routeOwnedServerNames(IntPredicate claimsServerNames, ServerNameRoute route) {
        serverNameRoutings.add(0, new ServerNameRouting(claimsServerNames, route));
    }

    /**
     * Whether a ClientHello reaching port 443 can be routed by its server name, as an {@code https://} URL without a
     * port reaches it: TLS is on, the AWS-HTTPS port is 443 and not Floci's public port, and the proxy has bound it.
     * False while the bind is still pending.
     */
    public boolean routesServerNamesOn443() {
        return config.tls().httpsPort() == 443 && routesServerNamesOnAwsHttpsPort(0);
    }

    /**
     * Whether the proxy's listeners accept connections to {@code address}, an IP literal: they bind it, or a wildcard
     * that covers it ({@code ::} every address, {@code 0.0.0.0} every IPv4 one). A Floci on its default loopback host
     * doesn't accept connections to its Docker bridge address, though its DNS answers there.
     */
    public boolean listensOn(String address) {
        if (address == null || address.isBlank()) {
            return false;
        }
        String bound = NetworkExposureGuard.unbracket(host.strip());
        String wanted = NetworkExposureGuard.unbracket(address.strip());
        try {
            InetAddress target = InetAddress.getByName(wanted);
            if (NetworkExposureGuard.isWildcard(bound)) {
                return bound.contains(":") || target instanceof Inet4Address;
            }
            return InetAddress.getByName(bound).equals(target);
        } catch (UnknownHostException e) {
            return false;
        }
    }

    /** As above, waiting up to {@code timeoutMillis} for the bind's outcome when it is still pending. */
    public boolean routesServerNamesOn443(long timeoutMillis) {
        return config.tls().httpsPort() == 443 && routesServerNamesOnAwsHttpsPort(timeoutMillis);
    }

    /**
     * Whether the separate AWS-HTTPS port is bound, waiting up to {@code timeoutMillis} for a pending bind. Unlike
     * {@link #reservesPort}, a bind not resolved yet is not taken as held: an unprivileged Floci never binds port 443.
     */
    boolean routesServerNamesOnAwsHttpsPort(long timeoutMillis) {
        Future<NetServer> bind = awsHttpsBind;
        if (bind == null) {
            return false;
        }
        if (!bind.isComplete() && timeoutMillis > 0) {
            try {
                bind.toCompletionStage().toCompletableFuture().get(timeoutMillis, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            } catch (ExecutionException | TimeoutException e) {
                return false;
            }
        }
        return bind.succeeded();
    }

    /** Returns the route selected from the ClientHello for this loopback connection, or null. */
    public PinnedRoute pinnedRoute(int backendPort, SocketAddress peer) {
        Pin pin = pins.get(new BackendConnection(backendPort, peer));
        return pin == null ? null : pin.route();
    }

    @Inject
    public TlsProxyServer(Vertx vertx, EmulatorConfig config, Config mpConfig, Instance<DnsSuffixSource> suffixSources,
                          ProxyPeerAddresses peerAddresses) {
        this(vertx, config, NetworkExposureGuard.publicHost(mpConfig), HTTP_BACKEND_PORT, HTTPS_BACKEND_PORT,
                ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS),
                key -> mpConfig.getOptionalValue(key, String.class).filter(value -> !value.isBlank()),
                suffixSources, peerAddresses);
    }

    /** Visible for testing: lets tests point the proxy at backends on non-default ports. */
    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ProxyPeerAddresses peerAddresses) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort,
                ClientHelloDeadline.after(vertx, CLIENT_HELLO_TIMEOUT_MILLIS), peerAddresses);
    }

    /** Visible for testing: lets tests fire the ClientHello deadline themselves. */
    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ClientHelloDeadline clientHelloDeadline, ProxyPeerAddresses peerAddresses) {
        this(vertx, config, host, httpBackendPort, httpsBackendPort, clientHelloDeadline, key -> Optional.empty(),
                List.of(), peerAddresses);
    }

    /**
     * Visible for testing: {@code configLookup} is what the {@link TlsHostnameContributor}s read their
     * settings from, and {@code suffixSources} the DNS suffixes Floci claims beyond its own.
     */
    TlsProxyServer(Vertx vertx, EmulatorConfig config, String host, int httpBackendPort, int httpsBackendPort,
                   ClientHelloDeadline clientHelloDeadline, TlsHostnameContributor.ConfigLookup configLookup,
                   Iterable<DnsSuffixSource> suffixSources, ProxyPeerAddresses peerAddresses) {
        this.peerAddresses = peerAddresses;
        this.vertx = vertx;
        this.config = config;
        this.host = host;
        this.httpBackendPort = httpBackendPort;
        this.httpsBackendPort = httpsBackendPort;
        this.clientHelloDeadline = clientHelloDeadline;
        this.configLookup = configLookup;
        this.suffixSources = suffixSources;
        startIfTlsEnabled();
    }

    private void startIfTlsEnabled() {
        if (!config.tls().enabled()) {
            return;
        }

        NetworkExposureGuard.requireConsent(host, config.security());

        if (config.tls().httpsPort() > 0 && config.tls().httpsPort() != config.port()) {
            configureEndpointNames();
        }
        client = vertx.createNetClient();

        for (int port : listenPorts()) {
            NetServerOptions options = new NetServerOptions()
                    .setHost(host)
                    .setPort(port);
            NetServer server = vertx.createNetServer(options);
            server.connectHandler(buildConnectHandler(port));
            proxyServers.add(server);
            Future<NetServer> bind = server.listen();
            if (port != config.port()) {
                awsHttpsBind = bind;
            }
            bind.onComplete(ar -> {
                if (ar.succeeded()) {
                    failedPorts.remove(port);
                    LOG.infov("TLS proxy: listening on {0}:{1} (HTTP→{2}, HTTPS→{3})",
                            host, String.valueOf(port), String.valueOf(httpBackendPort), String.valueOf(httpsBackendPort));
                } else if (port == config.port()) {
                    LOG.errorv("TLS proxy: failed to start on public port {0}: {1}",
                            String.valueOf(port), ar.cause().getMessage());
                } else {
                    failedPorts.add(port);
                    portReleasedHandlers.forEach(h -> h.accept(port));
                    // The extra AWS-HTTPS port (443 by default) is privileged; binding it fails in
                    // unprivileged environments (e.g. CI/test). Non-fatal — HTTPS on that port is
                    // simply unavailable. Set floci.tls.https-port=0 to skip the attempt.
                    LOG.warnv("TLS proxy: could not bind AWS-HTTPS port {0} ({1}); HTTPS on {0} unavailable. "
                            + "Binding privileged ports needs elevated privileges — set floci.tls.https-port=0 to disable.",
                            String.valueOf(port), ar.cause().getMessage());
                }
            });
            if (port == config.port()) {
                try {
                    bind.toCompletionStage().toCompletableFuture().join();
                } catch (CompletionException e) {
                    stop();
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    throw new IllegalStateException(
                            "TLS proxy failed to bind public port " + port, cause);
                }
            }
        }
    }

    private void configureEndpointNames() {
        endpointHosts.addAll(TlsConfigSource.defaultEndpointHostnames());
        Set<String> suffixes = new LinkedHashSet<>(EmbeddedDnsServer.emulatorSuffixes(config, suffixSources));
        suffixes.add("localhost");
        try {
            String baseHost = URI.create(config.baseUrl()).getHost();
            if (baseHost != null) {
                suffixes.add(baseHost);
            }
        } catch (IllegalArgumentException e) {
            LOG.debugv(e, "TLS proxy: cannot read the hostname from floci.base-url");
        }
        config.docker().hostOverride().map(TlsProxyServer::normalizeHost).ifPresent(endpointHosts::add);
        for (TlsHostnameContributor contributor : TlsHostnameContributor.discover()) {
            contributor.endpointHosts(configLookup).stream().map(TlsProxyServer::normalizeHost)
                    .forEach(endpointHosts::add);
        }
        suffixes.stream().map(TlsProxyServer::normalizeHost).filter(suffix -> !suffix.isEmpty())
                .forEach(endpointSuffixes::add);
        endpointHosts.addAll(endpointSuffixes);
    }

    private static String normalizeHost(String host) {
        String name = host.strip().toLowerCase(Locale.ROOT);
        return name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
    }

    /** Completes with the actual listening port, or fails with the reason a socket was never bound. */
    public Future<Integer> boundAwsHttpsPort() {
        if (awsHttpsBind == null) {
            return Future.failedFuture("TLS proxy did not attempt a separate AWS-HTTPS bind (tls.enabled="
                    + config.tls().enabled() + ", tls.https-port=" + config.tls().httpsPort()
                    + ", public port=" + config.port() + ")");
        }
        return awsHttpsBind.map(NetServer::actualPort);
    }

    /**
     * Whether the proxy holds, or is still expected to hold, {@code port}.
     *
     * <p>False once a bind has definitively failed. That is not fatal for the AWS-HTTPS port: it is
     * privileged, so binding it fails in unprivileged environments and HTTPS there is simply
     * unavailable. Anything that yields ports to the proxy has to consult this rather than
     * configuration alone, or a port the proxy never acquired ends up served by nobody.
     */
    public boolean reservesPort(int port) {
        return config.tls().enabled() && listenPorts().contains(port) && !failedPorts.contains(port);
    }

    /**
     * The set of ports the proxy listens on: always the public Floci {@link EmulatorConfig#port()},
     * plus {@code floci.tls.https-port} (443 by default) so AWS-style HTTPS callbacks reach
     * Floci. Deduplicated (a coinciding https-port yields a single listener); a non-positive
     * https-port disables the extra binding.
     */
    Set<Integer> listenPorts() {
        Set<Integer> ports = new LinkedHashSet<>();
        ports.add(config.port());
        int awsHttpsPort = config.tls().httpsPort();
        if (awsHttpsPort > 0) {
            ports.add(awsHttpsPort);
        }
        return ports;
    }

    /**
     * Builds the connect handler that peeks the first bytes to detect TLS and pipes the connection
     * to the matching backend. On the AWS-HTTPS port, while a load balancer listener is served behind it, it
     * buffers a whole ClientHello record first so the listener can claim the connection by its SNI server name.
     */
    private Handler<NetSocket> buildConnectHandler(int listenPort) {
        return frontSocket -> {
            // Pause incoming data until we've peeked at the first bytes
            frontSocket.pause();
            Buffer buffer = Buffer.buffer();
            ServerNameRoute route = serverNameRoute(listenPort);
            AtomicBoolean dispatched = new AtomicBoolean();
            AtomicLong helloDeadline = new AtomicLong(-1);
            Runnable cancelDeadline = () -> {
                long id = helloDeadline.get();
                if (id != -1) {
                    clientHelloDeadline.cancel(id);
                }
            };
            ProxyConnection connection = new ProxyConnection(frontSocket, () -> {
                dispatched.set(true);
                cancelDeadline.run();
            });
            connections.add(connection);
            if (stopped.get()) {
                connection.close();
                return;
            }
            frontSocket.closeHandler(ignored -> connection.closeBeforeForwarding());
            frontSocket.exceptionHandler(error -> {
                LOG.debugv("TLS proxy: front socket failed: {0}", error.getMessage());
                connection.close();
            });

            Runnable dispatch = () -> {
                if (!dispatched.compareAndSet(false, true)) {
                    return;
                }
                cancelDeadline.run();
                // Remove handler and keep socket paused to prevent data loss
                // while we establish the backend connection.
                frontSocket.handler(null);
                frontSocket.pause();
                boolean tls = buffer.length() > 0 && buffer.getByte(0) == TLS_HANDSHAKE;
                ServerNameTarget target = tls ? serverNameTarget(listenPort, route, buffer,
                        frontSocket.remoteAddress() == null ? null : frontSocket.remoteAddress().hostAddress()) : null;
                if (target == ServerNameTarget.REFUSED) {
                    connection.close();
                    return;
                }
                int backendPort = target == null ? (tls ? httpsBackendPort : httpBackendPort) : target.port();
                connection.connect(buffer, target == null ? LOOPBACK : target.host(), backendPort, target);
            };

            frontSocket.handler(chunk -> {
                buffer.appendBuffer(chunk);
                if (route != null && TlsClientHello.needsMore(buffer)) {
                    // One deadline from the first partial chunk, never extended: a client that
                    // stalls or trickles its ClientHello is served by Floci rather than held open.
                    if (helloDeadline.get() == -1) {
                        long id = clientHelloDeadline.arm(dispatch);
                        helloDeadline.set(id);
                        if (dispatched.get()) {
                            clientHelloDeadline.cancel(id);
                        }
                    }
                    return;
                }
                dispatch.run();
            });

            // Resume to receive the first buffer
            frontSocket.resume();
        };
    }

    /**
     * The route for a connection on {@code listenPort}: the routes that claim names there, asked in turn. Null when
     * none can claim it by name.
     */
    private ServerNameRoute serverNameRoute(int listenPort) {
        if (listenPort == config.port()) {
            return null;
        }
        List<ServerNameRoute> claiming = serverNameRoutings.stream()
                .filter(routing -> routing.claimsServerNames().test(listenPort))
                .map(ServerNameRouting::route)
                .toList();
        if (claiming.isEmpty()) {
            return null;
        }
        return new ServerNameRoute() {
            @Override
            public ServerNameTarget resolve(int port, String serverName, boolean allowAliases) {
                return resolve(port, serverName, allowAliases, null);
            }

            @Override
            public ServerNameTarget resolve(int port, String serverName, boolean allowAliases, String client) {
                for (ServerNameRoute route : claiming) {
                    ServerNameTarget target = route.resolve(port, serverName, allowAliases, client);
                    if (target != null) {
                        return target;
                    }
                }
                return null;
            }
        };
    }

    private ServerNameTarget serverNameTarget(int listenPort, ServerNameRoute route, Buffer buffer, String client) {
        String serverName = route == null ? null : TlsClientHello.serverName(buffer);
        if (serverName == null || endpointHosts.contains(serverName)) {
            return null;
        }
        boolean allowAliases = endpointSuffixes.stream().noneMatch(suffix -> DomainNames.isWithin(serverName, suffix));
        try {
            return route.resolve(listenPort, serverName, allowAliases, client);
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "TLS proxy: routing server name {0} failed; Floci serves it", serverName);
            return null;
        }
    }

    /** Owns both sockets and their metadata, including a backend connect completing after close or stop. */
    private final class ProxyConnection {
        private final NetSocket frontSocket;
        private final Runnable cancelDispatch;
        private NetSocket backSocket;
        private Runnable unregister;
        private boolean closed;
        private int pendingPipes = 2;

        private ProxyConnection(NetSocket frontSocket, Runnable cancelDispatch) {
            this.frontSocket = frontSocket;
            this.cancelDispatch = cancelDispatch;
        }

        private synchronized void connect(Buffer buffer, String host, int port, ServerNameTarget target) {
            if (closed || stopped.get()) {
                return;
            }
            client.connect(port, host).onComplete(ar -> {
                if (ar.succeeded()) {
                    forward(ar.result(), buffer, port, target);
                } else {
                    LOG.warnv("TLS proxy: failed to connect to backend {0}:{1}: {2}",
                            host, String.valueOf(port), ar.cause().getMessage());
                    close();
                }
            });
        }

        // stop() can run off the socket's event loop. Serialize it with publication and the first write.
        private synchronized void forward(NetSocket backend, Buffer buffer, int port, ServerNameTarget target) {
            if (closed || stopped.get()) {
                backend.close();
                close();
                return;
            }
            backSocket = backend;
            Runnable removePeer = peerAddresses.register(backend.localAddress(), backend.remoteAddress(),
                    frontSocket.remoteAddress());
            if (target == null) {
                unregister = removePeer;
            } else {
                BackendConnection key = new BackendConnection(port, backend.localAddress());
                Pin pin = new Pin(backend, new PinnedRoute(target.routeId()));
                pins.put(key, pin);
                unregister = () -> {
                    removePeer.run();
                    pins.remove(key, pin);
                };
            }

            // Publish the peer and optional route before the backend can receive any bytes.
            backend.write(buffer).onFailure(this::failed);
            if (closed) {
                return;
            }
            frontSocket.pipeTo(backend).onComplete(this::pipeFinished);
            if (closed) {
                return;
            }
            backend.pipeTo(frontSocket).onComplete(this::pipeFinished);
        }

        private synchronized void closeBeforeForwarding() {
            if (backSocket == null) {
                close();
            }
        }

        // A socket can close while its read stream is paused with buffered bytes still to deliver.
        private synchronized void pipeFinished(AsyncResult<Void> result) {
            if (closed) {
                return;
            }
            if (result.failed()) {
                failed(result.cause());
            } else if (--pendingPipes == 0) {
                close();
            }
        }

        private void failed(Throwable error) {
            LOG.debugv("TLS proxy: forwarding failed: {0}", error.getMessage());
            close();
        }

        private synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            cancelDispatch.run();
            if (unregister != null) {
                unregister.run();
            }
            connections.remove(this);
            frontSocket.close();
            if (backSocket != null) {
                backSocket.close();
            }
        }
    }

    @PreDestroy
    void stop() {
        stopped.set(true);
        connections.forEach(ProxyConnection::close);
        for (NetServer server : proxyServers) {
            server.close();
        }
        if (client != null) {
            client.close();
        }
        LOG.info("TLS proxy: stopped");
    }
}
