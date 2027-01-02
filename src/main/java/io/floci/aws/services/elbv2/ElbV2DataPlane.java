package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.config.TlsProxyServer.PinnedRoute;
import io.floci.aws.config.TlsProxyServer.ServerNameTarget;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RequestHost;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.WebSocketUpgrades;
import io.floci.aws.core.common.tls.ReloadingKeyManager;
import io.floci.aws.core.common.tls.SelectiveHttp2EngineOptions;
import io.floci.aws.services.ec2.Ec2InstancePorts;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.PathPatternRegexValues.Compiled;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.core.lifecycle.Resettable;
import io.netty.channel.ConnectTimeoutException;
import io.netty.handler.ssl.SslHandshakeTimeoutException;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.JdkSSLEngineOptions;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetClientOptions;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import javax.naming.InvalidNameException;
import javax.naming.ldap.LdapName;
import javax.naming.ldap.Rdn;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;
import java.util.function.IntPredicate;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class ElbV2DataPlane implements Resettable {

    private static final Logger LOG = Logger.getLogger(ElbV2DataPlane.class);

    static final List<String> HOP_BY_HOP_HEADERS = List.of(
            "connection", "keep-alive", "transfer-encoding", "upgrade", "http2-settings", "te", "trailers",
            "proxy-authorization", "proxy-authenticate"
    );
    static final String HTTP2_ENABLED_ATTRIBUTE = "routing.http2.enabled";
    private static final int MAX_CONCURRENT_STREAMS = 128;
    private static final String PRESERVE_HOST_HEADER_ATTRIBUTE = "routing.http.preserve_host_header.enabled";
    static final String LAMBDA_MULTI_VALUE_HEADERS_ATTRIBUTE = "lambda.multi_value_headers.enabled";
    /*
     * ALB HTTP header quotas: 64 KB for the request header block, 16 KB for the request line and
     * 32 KB for the response header block. Vert.x defaults to 8 KB and 4 KB, so a browser carrying
     * several JWT cookies got 431 from the listener and an oversized target response failed to proxy.
     */
    static final int MAX_REQUEST_HEADER_SIZE = 64 * 1024;
    static final int MAX_REQUEST_LINE_LENGTH = 16 * 1024;
    static final int MAX_RESPONSE_HEADER_SIZE = 32 * 1024;
    private static final String IDLE_TIMEOUT_ATTRIBUTE = "idle_timeout.timeout_seconds";
    static final String TCP_IDLE_TIMEOUT_ATTRIBUTE = "tcp.idle_timeout.seconds";
    private static final long DEFAULT_IDLE_TIMEOUT_SECONDS = 60;
    private static final int MAX_LAMBDA_BODY_BYTES = 1024 * 1024;
    static final int TCP_IDLE_TIMEOUT_SECONDS = 350;
    static final int MIN_TCP_IDLE_TIMEOUT_SECONDS = 60;
    static final int MAX_TCP_IDLE_TIMEOUT_SECONDS = 6000;
    private static final long INITIAL_BIND_RETRY_MILLIS = 100;
    private static final long MAX_BIND_RETRY_MILLIS = 5000;
    private static final int DEDICATED_LOCK_STRIPES = 64;
    private static final int DEDICATED_BIND_ATTEMPTS = 8;
    private static final long DEDICATED_BIND_TIMEOUT_SECONDS = 10;

    @Inject
    Vertx vertx;

    @Inject
    ElbV2Service elbV2Service;

    @Inject
    ElbV2HealthChecker healthChecker;

    @Inject
    EmulatorConfig config;

    @Inject
    TlsProxyServer tlsProxyServer;

    @Inject
    LambdaService lambdaService;

    @Inject
    Ec2Service ec2Service;

    @Inject
    Ec2InstancePorts instancePorts;

    @Inject
    CertificateReferenceResolver certificateResolver;

    @Inject
    ObjectMapper objectMapper;

    @Inject
    ElbV2AccessLogs accessLogs;

    @Inject
    ElbV2TargetDrains drains;

    // Each client connection's conn_trace_id, kept for as long as the connection is.
    private final Map<HttpConnection, String> connTraceIds = Collections.synchronizedMap(new WeakHashMap<>());
    // Listener certificates parsed once each for access log entries, kept while a binding holds them.
    private final Map<CertificateMaterial, Optional<X509Certificate>> parsedCertificates =
            Collections.synchronizedMap(new WeakHashMap<>());

    private final Map<Integer, HttpServer> servers = new ConcurrentHashMap<>();
    private final Map<Integer, NetServer> tcpServers = new ConcurrentHashMap<>();
    private final Map<Integer, PortState> portStates = new ConcurrentHashMap<>();
    /** Each listener's own socket, by listener ARN, while its load balancer has nodes in its VPC. */
    private final Map<String, DedicatedSocket> dedicatedSockets = new ConcurrentHashMap<>();
    /** Locks by listener, striped so they stay bounded: one listener's own socket starts once at a time. */
    private final Object[] dedicatedLocks = new Object[DEDICATED_LOCK_STRIPES];
    private volatile boolean stopping;

    /**
     * A listener's own socket, which the relays of its load balancer's nodes forward to: it serves that listener
     * alone, so a request needs no Host header to find it and a TCP listener needs no port of its own on Floci's
     * address. It listens on a free port, which no client is told about.
     */
    private static final class DedicatedSocket {
        private final int port;
        private final boolean secure;
        private final boolean tcp;
        private final Supplier<Future<Void>> close;
        /** The HTTPS socket's certificates, which a change to the listener's reloads; null otherwise. */
        private final ReloadingKeyManager keyManager;
        private volatile List<CertificateMaterial> certificates;

        private DedicatedSocket(int port, boolean secure, boolean tcp, Supplier<Future<Void>> close,
                                ReloadingKeyManager keyManager, List<CertificateMaterial> certificates) {
            this.port = port;
            this.secure = secure;
            this.tcp = tcp;
            this.close = close;
            this.keyManager = keyManager;
            this.certificates = certificates;
        }

        private void close() {
            close.get().onFailure(err -> LOG.warnv(err, "ELBv2 listener socket on port {0} failed to close",
                    String.valueOf(port)));
        }
    }

    private static final class PortState {
        private int depth;
        private int closing;
        private long generation;
        private long bindRetryTimer = -1;
        private long bindRetryDelay = INITIAL_BIND_RETRY_MILLIS;
        private ReloadingKeyManager tlsKeyManager;
        /** The server listens on loopback behind the TLS proxy, which holds the public port. */
        private volatile boolean behindProxy;
        /** Its loopback port once listening, which the proxy forwards claimed SNI names to; 0 otherwise. */
        private volatile int serverNamePort;
        private volatile RoutingView routing = new RoutingView(Map.of(), Map.of());
    }

    private <T> T onPort(int port, Function<PortState, T> operation) {
        while (true) {
            PortState state = portStates.computeIfAbsent(port, ignored -> new PortState());
            synchronized (state) {
                if (portStates.get(port) != state) {
                    continue;
                }
                state.depth++;
                try {
                    return operation.apply(state);
                } finally {
                    if (state.depth == 1) {
                        refreshRouting(port, state);
                    }
                    state.depth--;
                    retirePortState(port, state);
                }
            }
        }
    }

    private <T> T onPorts(List<Integer> ports, int index, Supplier<T> operation) {
        if (index == ports.size()) {
            return operation.get();
        }
        return onPort(ports.get(index), state -> onPorts(ports, index + 1, operation));
    }

    private void onCurrentPort(int port, PortState state, Runnable operation) {
        synchronized (state) {
            if (stopping || portStates.get(port) != state) {
                return;
            }
            state.depth++;
            try {
                operation.run();
            } finally {
                if (state.depth == 1) {
                    refreshRouting(port, state);
                }
                state.depth--;
                retirePortState(port, state);
            }
        }
    }

    private void retirePortState(int port, PortState state) {
        if (state.depth == 0 && state.closing == 0 && !servers.containsKey(port) && !tcpServers.containsKey(port)
                && !listenersByHostAndPort.containsKey(port)) {
            cancelBindRetry(state);
            portStates.remove(port, state);
        }
    }

    private final AtomicBoolean releaseHandlerRegistered =
            new AtomicBoolean();
    private final Map<Integer, Map<String, String>> listenersByHostAndPort = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, ListenerBinding> listenerBindings;
    private final Map<String, AtomicReference<List<CompiledRule>>> ruleChains = new ConcurrentHashMap<>();
    private final Map<String, AtomicInteger> rrCounters = new ConcurrentHashMap<>();
    private final Map<String, String> listenerRegions = new ConcurrentHashMap<>();
    private final ElbV2StickyCookie stickyCookie = new ElbV2StickyCookie();

    private final ProxyPeerAddresses peerAddresses;

    private HttpClient proxyClient;
    private ElbV2Http2Targets http2Targets;
    private NetClient tcpClient;
    private NetClient tlsTargetClient;

    @Inject
    public ElbV2DataPlane(ProxyPeerAddresses peerAddresses) {
        this(new ConcurrentHashMap<>(), peerAddresses);
    }

    ElbV2DataPlane(ConcurrentMap<String, ListenerBinding> listenerBindings, ProxyPeerAddresses peerAddresses) {
        this.peerAddresses = peerAddresses;
        this.listenerBindings = listenerBindings;
        for (int i = 0; i < DEDICATED_LOCK_STRIPES; i++) {
            dedicatedLocks[i] = new Object();
        }
    }

    record ListenerBinding(int port, String host, String loadBalancerArn,
                           boolean secure, Set<String> certificateHosts, List<CertificateMaterial> certificates,
                           boolean tcp) {
        boolean dedicatedOnly() {
            return secure && tcp;
        }
    }

    static void validateConfiguration(EmulatorConfig.ElbV2ServiceConfig config) {
        if (config.maxHealthCheckIntervalMillis() < 0) {
            throw new IllegalArgumentException(
                    "floci.services.elbv2.max-health-check-interval-millis must not be negative");
        }
        int keepAliveTimeoutSeconds = config.backendKeepAliveTimeoutSeconds();
        if (keepAliveTimeoutSeconds < 0) {
            throw new IllegalArgumentException(
                    "floci.services.elbv2.backend-keep-alive-timeout-seconds must be non-negative");
        }
    }

    @PostConstruct
    void init() {
        validateConfiguration(config.services().elbv2());
        int keepAliveTimeoutSeconds = config.services().elbv2().backendKeepAliveTimeoutSeconds();
        proxyClient = vertx.createHttpClient(new HttpClientOptions()
                .setTrustAll(true)
                .setVerifyHost(false)
                .setConnectTimeout(10_000)
                .setSslHandshakeTimeout(10)
                .setSslHandshakeTimeoutUnit(TimeUnit.SECONDS)
                .setKeepAlive(true)
                .setKeepAliveTimeout(keepAliveTimeoutSeconds)
                .setMaxHeaderSize(MAX_RESPONSE_HEADER_SIZE), new PoolOptions().setHttp1MaxSize(100));
        http2Targets = new ElbV2Http2Targets(vertx, keepAliveTimeoutSeconds);
        NetClientOptions tcpOptions = new NetClientOptions().setConnectTimeout(5000)
                .setTcpKeepAlive(true);
        tcpClient = vertx.createNetClient(tcpOptions);
        // A Network Load Balancer does not validate the certificates of a TLS target group's targets.
        NetClientOptions tlsTargetOptions = new NetClientOptions(tcpOptions);
        tlsTargetOptions.setSsl(true)
                .setTrustAll(true)
                .setHostnameVerificationAlgorithm("")
                .setSslHandshakeTimeout(10)
                .setSslHandshakeTimeoutUnit(TimeUnit.SECONDS);
        tlsTargetClient = vertx.createNetClient(tlsTargetOptions);
    }

    @PreDestroy
    void shutdown() {
        stopping = true;
        for (Map.Entry<Integer, PortState> entry : portStates.entrySet()) {
            synchronized (entry.getValue()) {
                cancelBindRetry(entry.getValue());
                HttpServer server = servers.remove(entry.getKey());
                if (server != null) {
                    server.close();
                }
                NetServer tcpServer = tcpServers.remove(entry.getKey());
                if (tcpServer != null) {
                    tcpServer.close();
                }
            }
        }
        portStates.clear();
        servers.clear();
        tcpServers.clear();
        List.copyOf(dedicatedSockets.keySet()).forEach(this::closeDedicatedSocket);
        if (http2Targets != null) {
            http2Targets.close();
        }
        if (tcpClient != null) {
            tcpClient.close();
        }
        if (tlsTargetClient != null) {
            tlsTargetClient.close();
        }
        listenersByHostAndPort.clear();
        listenerBindings.clear();
        ruleChains.clear();
        rrCounters.clear();
        listenerRegions.clear();
    }

    /**
     * A reset wipes the listeners whose own sockets these are, so they close; the next load balancer served in its
     * VPC starts its listeners' sockets again.
     */
    @Override
    public void clear() {
        List.copyOf(dedicatedSockets.keySet()).forEach(this::closeDedicatedSocket);
    }

    boolean publishListener(Listener listener, String region, Integer previousPort,
                            BooleanSupplier publication, Supplier<List<Rule>> rules,
                            Function<Supplier<Boolean>, Boolean> admission) {
        boolean live = !config.services().elbv2().mock() && !stopping && listener.getPort() != null
                && (servesOnFlociAddress(listener.getProtocol())
                || ("TLS".equalsIgnoreCase(listener.getProtocol()) && listener.getDefaultCertificate() != null
                && elbV2Service.hasNetworkNodes(region, listener.getLoadBalancerArn())));
        // Certificate ownership and material resolution must precede every port gate.
        ListenerBinding prepared = live ? binding(listener, region) : null;
        String arn = listener.getListenerArn();
        ListenerBinding expected = listenerBindings.get(arn);
        Integer runtimePort = expected == null ? previousPort : Integer.valueOf(expected.port());
        List<Integer> ports = Stream.of(previousPort, runtimePort, listener.getPort())
                .filter(Objects::nonNull).distinct().sorted().toList();
        boolean applied = admission.apply(() -> {
            // Recheck snapshots under the certificate guards, before taking any port gate.
            if (prepared != null) {
                for (CertificateMaterial material : prepared.certificates()) {
                    if (!material.equals(certificateResolver.publishedMaterial(arn, region, material.arn()))) {
                        return false;
                    }
                }
            }
            return onPorts(ports, 0, () -> {
                if (listenerBindings.get(arn) != expected) {
                    return false;
                }
                if (!live) {
                    if (!publication.getAsBoolean()) {
                        return false;
                    }
                    if (expected != null) {
                        dropBinding(arn, expected);
                    }
                    return true;
                }
                return installBinding(arn, expected, prepared, region,
                        () -> compileRules(rules.get()), publication, true);
            });
        });
        if (applied && live && !prepared.dedicatedOnly() && !stopping) {
            ensureReleaseHandlerRegistered();
            onPort(prepared.port(), state -> {
                if (!stopping && listenerBindings.containsKey(arn)) {
                    ensurePortServer(prepared.port());
                }
                return null;
            });
        }
        return applied;
    }

    boolean updateListener(Integer storedPort, BooleanSupplier publication) {
        return storedPort == null ? publication.getAsBoolean()
                : onPort(storedPort, state -> publication.getAsBoolean());
    }

    boolean removeListener(String arn, Integer storedPort, BooleanSupplier publication) {
        ListenerBinding expected = listenerBindings.get(arn);
        Integer runtimePort = expected == null ? storedPort : Integer.valueOf(expected.port());
        List<Integer> ports = Stream.of(storedPort, runtimePort).filter(Objects::nonNull).distinct().sorted().toList();
        return onPorts(ports, 0, () -> {
            if (listenerBindings.get(arn) != expected || !publication.getAsBoolean()) {
                return false;
            }
            if (expected != null) {
                dropBinding(arn, expected);
            }
            return true;
        });
    }

    private void dropBinding(String arn, ListenerBinding expected) {
        ruleChains.remove(arn);
        listenerRegions.remove(arn);
        listenerBindings.remove(arn, expected);
        if (!expected.dedicatedOnly()) {
            removePortBinding(arn, expected);
        }
        closeDedicatedSocket(arn);
    }

    /**
     * Whether Floci's address serves a listener of {@code protocol}: HTTP and HTTPS through its HTTP servers, TCP
     * through its byte relay. A TLS, UDP, TCP_UDP, QUIC or GENEVE listener is registered but takes no port there,
     * so it neither conflicts with nor shares a port with another load balancer's listener. A listener without a
     * protocol is served as HTTP, as {@link #binding} reads it.
     */
    static boolean servesOnFlociAddress(String protocol) {
        return protocol == null || "HTTP".equalsIgnoreCase(protocol) || "HTTPS".equalsIgnoreCase(protocol)
                || "TCP".equalsIgnoreCase(protocol);
    }

    private boolean installBinding(String arn, ListenerBinding expected, ListenerBinding prepared,
                                   String region, Supplier<List<CompiledRule>> compiled,
                                   BooleanSupplier publication, boolean preserveRules) {
        if (stopping) {
            return publication.getAsBoolean();
        }
        if (listenerBindings.get(arn) != expected) {
            return false;
        }
        requireCompatiblePort(prepared, arn);
        boolean claimed = expected == null
                ? listenerBindings.putIfAbsent(arn, prepared) == null
                : listenerBindings.replace(arn, expected, prepared);
        if (!claimed) {
            return false;
        }
        try {
            if (!publication.getAsBoolean()) {
                restoreReservation(arn, expected, prepared);
                return false;
            }
        } catch (RuntimeException failure) {
            restoreReservation(arn, expected, prepared);
            throw failure;
        }
        if (expected != null && !expected.dedicatedOnly()) {
            removeHostBindings(arn, expected);
            if (prepared.dedicatedOnly() || expected.port() != prepared.port()) {
                removePortBinding(arn, expected);
            }
        }
        publishBinding(arn, prepared);
        if (preserveRules) {
            ruleChains.computeIfAbsent(arn, ignored -> new AtomicReference<>(compiled.get()));
        } else {
            ruleChains.put(arn, new AtomicReference<>(compiled.get()));
        }
        listenerRegions.put(arn, region);
        if (prepared.dedicatedOnly()) {
            return true;
        }
        if (conflictsWithServedListener(prepared.port(), prepared.tcp(), arn)) {
            LOG.warnv("ELBv2 listener {0} on port {1} is registered but serves no traffic on Floci''s address: a TCP "
                    + "listener needs a dedicated local port and another listener already serves it. It takes over "
                    + "the port once the serving listener is deleted or moved.", arn, String.valueOf(prepared.port()));
            return true;
        }
        Map<String, String> peers = listenersByHostAndPort.computeIfAbsent(
                prepared.port(), ignored -> new ConcurrentHashMap<>());
        warnOnSharedPort(prepared, peers);
        addHostBindings(arn, prepared);
        promoteParkedListeners(prepared.port());
        if (expected != null && !expected.dedicatedOnly() && expected.port() == prepared.port()
                && (expected.secure() != prepared.secure() || expected.tcp() != prepared.tcp())) {
            restartPortServer(prepared.port());
        } else {
            HttpServer server = servers.get(prepared.port());
            if (server == null) {
                ensurePortServer(prepared.port());
            } else if (prepared.secure()) {
                refreshTlsOptions(prepared.port(), server);
            }
        }
        return true;
    }

    private void restoreReservation(String arn, ListenerBinding expected, ListenerBinding prepared) {
        if (expected == null) {
            listenerBindings.remove(arn, prepared);
        } else {
            listenerBindings.replace(arn, prepared, expected);
        }
    }

    private void removePortBinding(String listenerArn, ListenerBinding binding) {
        removeHostBindings(listenerArn, binding);
        Map<String, String> listenersByHost = listenersByHostAndPort.get(binding.port());
        if ((listenersByHost == null || listenersByHost.isEmpty()) && promoteParkedListeners(binding.port())) {
            restartPortServer(binding.port());
        } else if (listenersByHost == null || listenersByHost.isEmpty()) {
            closePortServerIfUnused(binding.port(), listenersByHost);
        } else if (binding.secure()) {
            HttpServer server = servers.get(binding.port());
            if (server != null) {
                refreshTlsOptions(binding.port(), server);
            }
        }
    }

    public void recompileRules(String listenerArn, Supplier<List<Rule>> rules) {
        while (!stopping) {
            ListenerBinding expected = listenerBindings.get(listenerArn);
            if (expected == null) {
                return;
            }
            boolean applied = onPort(expected.port(), state -> {
                if (listenerBindings.get(listenerArn) != expected) {
                    return false;
                }
                AtomicReference<List<CompiledRule>> ref = ruleChains.get(listenerArn);
                if (ref != null) {
                    ref.set(compileRules(rules.get()));
                }
                return true;
            });
            if (applied) {
                return;
            }
        }
    }

    /**
     * The port of the listener's own socket, which the relays of its load balancer's nodes forward to: started on a
     * free port on first use, and again on another when the listener changes between TCP, TLS, HTTP and HTTPS; a secure
     * socket serves the listener's current certificates. A port {@code taken} answers for, as one a relay Docker did
     * not remove still forwards to, is passed over. The socket closes when the listener goes.
     *
     * @return the port, or -1 while the listener has no binding, as in mock mode or once it is deleted
     * @throws IllegalStateException when no socket could be started
     */
    int dedicatedPort(String listenerArn, IntPredicate taken) {
        synchronized (dedicatedLocks[Math.floorMod(listenerArn.hashCode(), DEDICATED_LOCK_STRIPES)]) {
            ListenerBinding binding = listenerBindings.get(listenerArn);
            DedicatedSocket current = dedicatedSockets.get(listenerArn);
            if (binding == null || stopping) {
                closeDedicatedSocket(listenerArn);
                return -1;
            }
            if (current != null && current.secure == binding.secure() && current.tcp == binding.tcp()) {
                refreshDedicatedCertificates(current, binding);
                return current.port;
            }
            closeDedicatedSocket(listenerArn);
            DedicatedSocket started = startDedicatedSocket(listenerArn, binding, taken);
            dedicatedSockets.put(listenerArn, started);
            ListenerBinding now = listenerBindings.get(listenerArn);
            if (now == null || stopping) {
                // Removed while the socket started, before it was there for the removal to close.
                closeDedicatedSocket(listenerArn);
                return -1;
            }
            // Certificates published while it started reached the sockets there were then, not this one.
            refreshDedicatedCertificates(started, now);
            LOG.infov("ELBv2 listener {0} has its own socket on port {1}", listenerArn, String.valueOf(started.port));
            return started.port;
        }
    }

    private void closeDedicatedSocket(String listenerArn) {
        DedicatedSocket socket = dedicatedSockets.remove(listenerArn);
        if (socket != null) {
            socket.close();
        }
    }

    private DedicatedSocket startDedicatedSocket(String listenerArn, ListenerBinding binding, IntPredicate taken) {
        // A port passed over stays bound until a socket starts, so the next one is not given the same port again.
        List<DedicatedSocket> passedOver = new ArrayList<>();
        try {
            for (int attempt = 0; attempt < DEDICATED_BIND_ATTEMPTS; attempt++) {
                DedicatedSocket socket = listenDedicated(listenerArn, binding);
                if (!taken.test(socket.port)) {
                    return socket;
                }
                passedOver.add(socket);
            }
            throw new IllegalStateException("ELBv2 listener " + listenerArn + " found no free port for its socket");
        } finally {
            passedOver.forEach(DedicatedSocket::close);
        }
    }

    private DedicatedSocket listenDedicated(String listenerArn, ListenerBinding binding) {
        boolean secure = binding.secure();
        if (binding.tcp()) {
            NetServerOptions options = new NetServerOptions().setHost("0.0.0.0").setPort(0).setTcpKeepAlive(true);
            ReloadingKeyManager keyManager = configureDedicatedTls(options, binding);
            NetServer server = vertx.createNetServer(options);
            server.connectHandler(socket -> {
                socket.pause();
                socket.exceptionHandler(err -> socket.close());
                RoutedListener listener = routedListener(listenerArn, true, secure);
                if (listener == null) {
                    socket.close();
                    return;
                }
                relayTcpConnection(socket, listener);
            });
            int port = awaitListening(server.listen().map(NetServer::actualPort), server::close);
            return new DedicatedSocket(port, binding.secure(), true, server::close, keyManager, binding.certificates());
        }
        HttpServerOptions options = httpListenerOptions("0.0.0.0", 0);
        ReloadingKeyManager keyManager = configureDedicatedTls(options, binding);
        if (secure) {
            offerHttp2(options, serverName -> http2Enabled(routedListener(listenerArn, false, true)));
        }
        HttpServer server = vertx.createHttpServer(options);
        server.requestHandler(req -> {
            if (refusesVersion(req)) {
                return;
            }
            RoutedListener listener = routedListener(listenerArn, false, secure);
            if (listener == null) {
                req.response().setStatusCode(502).end("No listener");
                return;
            }
            routeRequest(req, listener, req.remoteAddress());
        });
        int port = awaitListening(server.listen().map(HttpServer::actualPort), server::close);
        return new DedicatedSocket(port, binding.secure(), false, server::close, keyManager, binding.certificates());
    }

    /**
     * An HTTP listener's socket speaks HTTP/1.x only: "You can use HTTP/2 only with HTTPS listeners", so neither an
     * upgrade to HTTP/2 nor its connection preface is taken.
     */
    private static HttpServerOptions httpListenerOptions(String host, int port) {
        return new HttpServerOptions()
                .setHost(host)
                .setPort(port)
                .setHttp2ClearTextEnabled(false)
                .setMaxHeaderSize(MAX_REQUEST_HEADER_SIZE)
                .setMaxInitialLineLength(MAX_REQUEST_LINE_LENGTH);
    }

    /** Has a TLS listener's socket negotiate HTTP/2 besides HTTP/1.1 for the server names {@code allowed} takes. */
    private static void offerHttp2(HttpServerOptions options, Predicate<String> allowed) {
        options.setUseAlpn(true)
                .setSslEngineOptions(new SelectiveHttp2EngineOptions(allowed));
        options.getInitialSettings()
                .setMaxConcurrentStreams(MAX_CONCURRENT_STREAMS)
                .setMaxHeaderListSize(MAX_REQUEST_HEADER_SIZE);
    }

    /** Whether clients can connect to the listener's load balancer using HTTP/2, as they can by default. */
    private boolean http2Enabled(RoutedListener listener) {
        return listener == null || !"false".equalsIgnoreCase(
                loadBalancerAttribute(listener.arn(), listener.region(), HTTP2_ENABLED_ATTRIBUTE));
    }

    /**
     * Answers a request of an HTTP version an HTTP/1.x connection cannot carry, such as HTTP/2's connection preface,
     * which Vert.x hands over with no version.
     */
    private static boolean refusesVersion(HttpServerRequest req) {
        if (req.version() != null) {
            return false;
        }
        req.response().setStatusCode(505).putHeader("Connection", "close").end("HTTP version not supported");
        return true;
    }

    private static int awaitListening(Future<Integer> listening, Supplier<Future<Void>> close) {
        try {
            return listening.toCompletionStage().toCompletableFuture()
                    .get(DEDICATED_BIND_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            close.get();
            throw new IllegalStateException("Interrupted while an ELBv2 listener socket started", e);
        } catch (ExecutionException | TimeoutException e) {
            close.get();
            throw new IllegalStateException("An ELBv2 listener socket did not start", e);
        }
    }

    private ReloadingKeyManager configureDedicatedTls(NetServerOptions options, ListenerBinding binding) {
        if (!binding.secure()) {
            return null;
        }
        ReloadingKeyManager keyManager = new ReloadingKeyManager(
                new ElbV2TlsKeyManager(vertx, tlsKeyCertOptions(binding.certificates())));
        options.setSsl(true)
                .setSslEngineOptions(new JdkSSLEngineOptions())
                .setKeyCertOptions(KeyCertOptions.wrap(keyManager));
        return keyManager;
    }

    /** The listener as its own socket serves it: its current rules, region and certificates. */
    private RoutedListener routedListener(String listenerArn, boolean tcp, boolean secure) {
        ListenerBinding binding = listenerBindings.get(listenerArn);
        AtomicReference<List<CompiledRule>> chain = ruleChains.get(listenerArn);
        String region = listenerRegions.get(listenerArn);
        if (binding == null || chain == null || region == null
                || binding.tcp() != tcp || binding.secure() != secure) {
            return null;
        }
        return new RoutedListener(listenerArn, region, chain.get(), binding.certificateHosts());
    }

    private void refreshDedicatedCertificates(DedicatedSocket socket, ListenerBinding binding) {
        if (socket.keyManager == null || !binding.secure() || binding.certificates().equals(socket.certificates)) {
            return;
        }
        try {
            socket.keyManager.reload(new ElbV2TlsKeyManager(vertx, tlsKeyCertOptions(binding.certificates())));
            socket.certificates = binding.certificates();
        } catch (RuntimeException failure) {
            LOG.warnv(failure, "ELBv2 listener socket on port {0} keeps its previous certificates: {1}",
                    String.valueOf(socket.port), failure.getMessage());
        }
    }

    /**
     * Ports Floci reserves for itself, which a load balancer listener must not take.
     *
     * <p>The emulator's own port is always reserved. With TLS enabled the TLS proxy also binds
     * {@code floci.tls.https-port} (443 by default), because CDK's custom-resource
     * {@code cfn-response} callback hardcodes {@code https://} and ignores the port in the
     * ResponseURL, so it always lands on 443.
     *
     * <p>Without this the two raced: whichever started first won. A stack restored from
     * persistence could hand 443 to an ALB listener, which then answered CDK's callback in plain
     * HTTP and hung every {@code Custom::} resource - and the reverse on a fresh start. Yielding
     * here makes the outcome deterministic and keeps the emulator's own control path working. To
     * give 443 to load balancers instead, set {@code floci.tls.https-port=0} or disable TLS.
     * An HTTPS listener on a port the proxy holds is served on loopback instead, and the proxy
     * forwards it the connections whose SNI server name it claims.
     */
    // Package-private for ElbV2ReservedPortTest.
    boolean isReservedByFloci(int port) {
        if (port == config.port()) {
            return true;
        }
        // Ask the proxy whether it actually holds the port rather than inferring it from config.
        // Binding the AWS-HTTPS port is privileged and its failure is non-fatal, so a port the
        // proxy never acquired must stay available to listeners instead of going unserved.
        return tlsProxyServer.reservesPort(port);
    }

    /** Bindings of the listeners that actually serve a port, excluding parked ones. */
    private Stream<ListenerBinding> servedBindings(int port) {
        Map<String, String> served = listenersByHostAndPort.getOrDefault(port, Map.of());
        return served.values().stream()
                .map(listenerBindings::get)
                .filter(binding -> binding != null && binding.port() == port);
    }

    /**
     * A TCP listener owns its local port outright, so it cannot share it with any other listener.
     * Only listeners that serve the port count: a parked one must not keep a newcomer off it.
     */
    private boolean conflictsWithServedListener(int port, boolean tcp, String listenerArn) {
        Map<String, String> served = listenersByHostAndPort.getOrDefault(port, Map.of());
        for (String otherArn : served.values()) {
            ListenerBinding other = listenerBindings.get(otherArn);
            if (!otherArn.equals(listenerArn) && other != null && other.port() == port && (other.tcp() || tcp)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Lets parked listeners serve a port that no longer conflicts with them, in ARN order so the
     * outcome does not depend on map iteration. Returns whether any listener was promoted.
     */
    private boolean promoteParkedListeners(int port) {
        Set<String> served = Set.copyOf(listenersByHostAndPort.getOrDefault(port, Map.of()).values());
        List<String> parked = listenerBindings.entrySet().stream()
                .filter(entry -> !entry.getValue().dedicatedOnly() && entry.getValue().port() == port
                        && !served.contains(entry.getKey())
                        && ruleChains.containsKey(entry.getKey()) && listenerRegions.containsKey(entry.getKey()))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
        boolean promoted = false;
        for (String parkedArn : parked) {
            ListenerBinding binding = listenerBindings.get(parkedArn);
            if (binding != null && !conflictsWithServedListener(port, binding.tcp(), parkedArn)) {
                addHostBindings(parkedArn, binding);
                LOG.infov("ELBv2 listener {0} now serves port {1}", parkedArn, String.valueOf(port));
                promoted = true;
            }
        }
        return promoted;
    }

    /**
     * Binds any registered listener whose port the proxy has just released. Yielding a port whose
     * bind had not resolved yet is the safe default, but if that bind then fails nothing else
     * would ever retry the listener, leaving it registered with no data plane and the port free.
     */
    private void bindListenersWaitingOn(int port) {
        PortState state = portStates.get(port);
        if (state != null) {
            onCurrentPort(port, state, () -> {
                if (!listenersByHostAndPort.containsKey(port)) {
                    return;
                }
                if (state.behindProxy && servers.containsKey(port)) {
                    restartPortServer(port);
                } else {
                    ensurePortServer(port);
                }
            });
        }
    }

    /**
     * Subscribes to the proxy's released ports, once, on the first listener to need it: the data
     * plane is only live once a listener exists, and this keeps the proxy out of the mock-mode
     * path entirely.
     *
     * <p>Placement is load-bearing on both sides. It runs after the listener is in
     * {@code listenersByHostAndPort}, so the replay of ports already given up finds it, and before
     * {@code servers.computeIfAbsent}, because {@code onPortReleased} replays synchronously: doing
     * this from inside the mapping function re-entered {@code computeIfAbsent} for the very key it
     * was still computing, which a {@link ConcurrentHashMap} rejects outright.
     */
    private void ensureReleaseHandlerRegistered() {
        if (releaseHandlerRegistered.compareAndSet(false, true)) {
            tlsProxyServer.onPortReleased(this::bindListenersWaitingOn);
            tlsProxyServer.routeServerNames(this::servesBehindProxy, this::serverNameTarget);
        }
    }

    private void ensurePortServer(int port) {
        PortState state = portStates.get(port);
        if (!stopping && state != null && state.closing == 0 && state.bindRetryTimer == -1
                && !servers.containsKey(port) && !tcpServers.containsKey(port)
                && listenersByHostAndPort.containsKey(port)) {
            startPortServer(port, state);
        }
    }

    /**
     * The loopback port and identity of the HTTPS listener behind the TLS proxy that claims {@code serverName}
     * on {@code port}, by the same selection as a Host header but without the sole-listener
     * fallback. Inside Floci's endpoint suffixes, only a load balancer's generated DNS name
     * can claim the connection.
     */
    private ServerNameTarget serverNameTarget(int port, String serverName, boolean allowAliases) {
        PortState state = portStates.get(port);
        int backend = state == null ? 0 : state.serverNamePort;
        if (backend <= 0) {
            return null;
        }
        RoutingView routing = state.routing;
        if (!allowAliases) {
            String arn = routing.hosts().get(serverName);
            return arn == null ? null : new ServerNameTarget(backend, arn);
        }
        RoutedListener listener = resolveListener(routing, serverName, false);
        return listener == null ? null : new ServerNameTarget(backend, listener.arn());
    }

    /** Whether an HTTPS listener on {@code port} is listening on loopback behind the TLS proxy right now. */
    private boolean servesBehindProxy(int port) {
        PortState state = portStates.get(port);
        return state != null && state.serverNamePort > 0;
    }

    private void startPortServer(int port, PortState state) {
        boolean behindProxy = isReservedByFloci(port) && port != config.port() && portIsSecure(port)
                && servedBindings(port).noneMatch(ListenerBinding::tcp);
        if (isReservedByFloci(port) && !behindProxy) {
            // Returning null leaves `servers` untouched: computeIfAbsent skips a null mapping.
            // The emulator's own port cannot be handed over, so the two cases need different
            // advice: freeing floci.tls.https-port is only meaningful for the TLS proxy.
            String remedy = port == config.port()
                    ? "This is the emulator's own port, so it cannot be freed; give the listener a different port."
                    : "Only HTTPS listeners share it, by TLS server name; set floci.tls.https-port=0 "
                            + "(or disable TLS) to free it.";
            LOG.warnv("ELBv2 listener port {0} is reserved by Floci itself; the listener is "
                    + "registered but serves no traffic on Floci''s address. {1}", String.valueOf(port), remedy);
            return;
        }
        if (servedBindings(port).anyMatch(ListenerBinding::tcp)) {
            startTcpServer(port, state);
            return;
        }
        boolean secure = portIsSecure(port);
        HttpServerOptions options = httpListenerOptions(behindProxy ? "127.0.0.1" : "0.0.0.0", behindProxy ? 0 : port);
        if (secure) {
            state.tlsKeyManager = new ReloadingKeyManager(new ElbV2TlsKeyManager(vertx, tlsKeyCertOptions(port)));
            options.setSsl(true)
                    .setKeyCertOptions(KeyCertOptions.wrap(state.tlsKeyManager));
            offerHttp2(options, serverName -> http2Enabled(resolveListener(state.routing, serverName, true)));
        }
        HttpServer server = vertx.createHttpServer(options);
        long generation = ++state.generation;
        servers.put(port, server);
        state.behindProxy = behindProxy;
        try {
            server.requestHandler(req -> handleRequest(req, port, behindProxy));
            server.listen()
                    .onSuccess(s -> {
                        if (behindProxy) {
                            onCurrentPort(port, state, () -> {
                                if (state.generation == generation) {
                                    state.serverNamePort = s.actualPort();
                                }
                            });
                        }
                        portStarted(port, state, generation, secure ? "HTTPS" : "HTTP");
                    })
                    .onFailure(err -> onCurrentPort(port, state, () -> {
                        if (state.generation == generation && servers.remove(port, server)) {
                            scheduleBindRetry(port, state);
                            closeOwnedServer(port, state, server);
                        } else {
                            server.close();
                        }
                        LOG.warnv("ELBv2 listener port failed to start on {0}: {1}",
                                String.valueOf(port), err.getMessage());
                    }));
        } catch (RuntimeException failure) {
            if (state.generation == generation && servers.remove(port, server)) {
                clearPortBindings(port);
                try {
                    closeOwnedServer(port, state, server);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    private void startTcpServer(int port, PortState state) {
        NetServer server = vertx.createNetServer(new NetServerOptions()
                .setHost("0.0.0.0").setPort(port).setTcpKeepAlive(true));
        long generation = ++state.generation;
        tcpServers.put(port, server);
        try {
            server.connectHandler(socket -> handleTcpConnection(socket, state));
            server.listen().onSuccess(ignored -> portStarted(port, state, generation, "TCP"))
                    .onFailure(err -> onCurrentPort(port, state, () -> {
                        if (state.generation == generation && tcpServers.remove(port, server)) {
                            scheduleBindRetry(port, state);
                            closeOwnedServer(port, state, server::close);
                        } else {
                            server.close();
                        }
                        LOG.warnv("ELBv2 TCP listener port failed to start on {0}: {1}",
                                String.valueOf(port), err.getMessage());
                    }));
        } catch (RuntimeException failure) {
            if (state.generation == generation && tcpServers.remove(port, server)) {
                clearPortBindings(port);
                try {
                    closeOwnedServer(port, state, server::close);
                } catch (RuntimeException cleanupFailure) {
                    failure.addSuppressed(cleanupFailure);
                }
            }
            throw failure;
        }
    }

    private void portStarted(int port, PortState state, long generation, String protocol) {
        onCurrentPort(port, state, () -> {
            if (state.generation == generation) {
                state.bindRetryDelay = INITIAL_BIND_RETRY_MILLIS;
                LOG.infov("ELBv2 {0} listener port started on {1}", protocol, String.valueOf(port));
            }
        });
    }

    private void scheduleBindRetry(int port, PortState state) {
        if (state.bindRetryTimer != -1) {
            return;
        }
        long delay = state.bindRetryDelay;
        state.bindRetryDelay = Math.min(delay * 2, MAX_BIND_RETRY_MILLIS);
        state.bindRetryTimer = vertx.setTimer(delay, timer -> onCurrentPort(port, state, () -> {
            if (state.bindRetryTimer == timer) {
                state.bindRetryTimer = -1;
                ensurePortServer(port);
            }
        }));
    }

    private void cancelBindRetry(PortState state) {
        if (state.bindRetryTimer != -1) {
            long timer = state.bindRetryTimer;
            state.bindRetryTimer = -1;
            vertx.cancelTimer(timer);
        }
    }

    private void handleTcpConnection(NetSocket socket, PortState state) {
        socket.pause();
        socket.exceptionHandler(err -> socket.close());
        RoutingView routing = state.routing;
        if (routing.listeners().size() != 1) {
            socket.close();
            return;
        }
        relayTcpConnection(socket, routing.listeners().values().iterator().next());
    }

    private static boolean supportsTlsTermination(TargetGroup group) {
        return ("TCP".equalsIgnoreCase(group.getProtocol()) || "TLS".equalsIgnoreCase(group.getProtocol()))
                && ("instance".equals(group.getTargetType()) || "ip".equals(group.getTargetType()));
    }

    private void relayTcpConnection(NetSocket socket, RoutedListener listener) {
        Action action = listener.chain().stream().map(rule -> rule.action)
                .filter(candidate -> candidate != null && "forward".equals(candidate.getType()))
                .findFirst().orElse(null);
        String tgArn = action == null ? null : resolveTgArn(action);
        TargetGroup tg = tgArn == null ? null
                : asOwner(listener.arn(), () -> elbV2Service.getTargetGroup(listener.region(), tgArn));
        if (tg == null || "lambda".equals(tg.getTargetType())) {
            socket.close();
            return;
        }
        if (socket.isSsl() && !supportsTlsTermination(tg)) {
            LOG.debugv("ELBv2 TLS listener {0} cannot forward to target group {1} with protocol {2} and type {3}",
                    listener.arn(), tgArn, tg.getProtocol(), tg.getTargetType());
            socket.close();
            return;
        }
        NetClient targetClient = socket.isSsl() && "TLS".equalsIgnoreCase(tg.getProtocol())
                ? tlsTargetClient : tcpClient;
        List<TargetDescription> candidates = targetCandidates(tgArn, tg);
        if (candidates == null) {
            socket.close();
            return;
        }
        TargetDescription target = pickRoundRobin(tgArn, candidates);
        Ec2InstancePorts.Endpoint endpoint = ElbV2TargetResolver.resolve(ec2Service, instancePorts, tg,
                target.getId(), ElbV2HealthChecker.effectivePort(target, tg));
        int port = endpoint.port();
        String host = endpoint.host();
        ElbV2TargetDrains.Connection connection = drains.open(tgArn, target, tg);
        if (connection == null) {
            socket.close();
            return;
        }
        connection.closeWith(socket::close);
        AtomicBoolean disconnected = new AtomicBoolean();
        socket.closeHandler(ignored -> disconnected.set(true));
        vertx.executeBlocking(() -> ElbV2TargetResolver.resolveCheckedAddress(host))
                .compose(address -> disconnected.get() ? Future.<NetSocket>failedFuture("Client disconnected")
                        : targetClient.connect(port, address))
                .onSuccess(upstream -> {
                    if (disconnected.get()) {
                        upstream.close();
                        connection.done();
                        return;
                    }
                    long idleTimeoutMillis = tcpIdleTimeoutMillis(listener.arn(), listener.region());
                    connection.closeWith(tunnel(socket, upstream, idleTimeoutMillis, ignored -> { }, ignored -> { },
                            connection::done));
                    socket.resume();
                })
                .onFailure(err -> {
                    LOG.debugv("ELBv2 TCP connection to {0}:{1} failed: {2}", host, port, err.getMessage());
                    socket.close();
                    connection.done();
                });
    }

    private void closePortServerIfUnused(int port, Map<String, String> listenersByHost) {
        if (listenersByHost != null && !listenersByHost.isEmpty()) {
            return;
        }
        if (listenersByHost != null) {
            listenersByHostAndPort.remove(port, listenersByHost);
        }
        PortState state = portStates.get(port);
        if (state != null) {
            cancelBindRetry(state);
        }
        restartPortServer(port);
    }

    private void clearPortBindings(int port) {
        listenersByHostAndPort.remove(port);
        for (Map.Entry<String, ListenerBinding> entry : listenerBindings.entrySet()) {
            if (!entry.getValue().dedicatedOnly() && entry.getValue().port() == port) {
                // Retain the old binding claim until its metadata is gone. A publisher on
                // another port cannot install the same listener's new metadata in between.
                ruleChains.remove(entry.getKey());
                listenerRegions.remove(entry.getKey());
                listenerBindings.remove(entry.getKey(), entry.getValue());
                closeDedicatedSocket(entry.getKey());
            }
        }
    }

    /**
     * Warns when a second load balancer takes a port another one already serves. Real AWS gives
     * every load balancer its own address, so two listeners on port 80 are correct there and a
     * template that works in AWS is not wrong. Floci serves them all from one socket per port,
     * which leaves the collision invisible: nothing fails, and every request whose Host header
     * names neither load balancer answers 502 with perfectly healthy targets behind it.
     */
    private void warnOnSharedPort(ListenerBinding binding, Map<String, String> listenersOnPort) {
        for (String otherArn : listenersOnPort.values()) {
            ListenerBinding other = listenerBindings.get(otherArn);
            if (other == null || other.loadBalancerArn().equals(binding.loadBalancerArn())) {
                continue;
            }
            LOG.warnv("ELBv2 port {0} now serves two load balancers, {1} and {2}. Floci runs them "
                            + "on one socket and dispatches by Host header, so a request must send {3} "
                            + "or {4}, or a hostname one of their rules declares in a host-header "
                            + "condition. Any other Host header answers 502.",
                    String.valueOf(binding.port()), other.loadBalancerArn(), binding.loadBalancerArn(),
                    other.host(), binding.host());
            return;
        }
    }

    private void publishBinding(String listenerArn, ListenerBinding binding) {
        listenerBindings.put(listenerArn, binding);
        if (!binding.secure()) {
            return;
        }
        Map<String, CertificateMaterial> current = new LinkedHashMap<>();
        for (CertificateMaterial certificate : binding.certificates()) {
            current.put(certificate.arn(), certificate);
        }
        listenerBindings.replaceAll((peerArn, peer) -> {
            if (peer.port() != binding.port() || !peer.secure()) {
                return peer;
            }
            List<CertificateMaterial> material = new ArrayList<>();
            Set<String> hosts = new LinkedHashSet<>();
            for (CertificateMaterial certificate : peer.certificates()) {
                CertificateMaterial replacement = current.getOrDefault(certificate.arn(), certificate);
                material.add(replacement);
                addCertificateHosts(hosts, replacement);
            }
            return new ListenerBinding(peer.port(), peer.host(), peer.loadBalancerArn(), true,
                    Set.copyOf(hosts), List.copyOf(material), peer.tcp());
        });
        dedicatedSockets.forEach((arn, socket) -> {
            ListenerBinding served = listenerBindings.get(arn);
            if (served != null) {
                refreshDedicatedCertificates(socket, served);
            }
        });
    }

    private ListenerBinding binding(Listener listener, String region) {
        LoadBalancer loadBalancer = elbV2Service.getLoadBalancer(region, listener.getLoadBalancerArn());
        String host = loadBalancer != null ? normalizeHost(loadBalancer.getDnsName()) : listener.getLoadBalancerArn();
        boolean tls = "TLS".equalsIgnoreCase(listener.getProtocol());
        boolean secure = tls || "HTTPS".equalsIgnoreCase(listener.getProtocol());
        Set<String> hosts = new LinkedHashSet<>();
        List<CertificateMaterial> certificates = new ArrayList<>();
        if (secure) {
            List<String> served = listener.servedCertificates();
            if (served.isEmpty()) {
                throw new IllegalStateException("HTTPS listener has no default certificate");
            }
            for (String certificateArn : served) {
                CertificateMaterial certificate = certificateResolver.publishedMaterial(
                        listener.getListenerArn(), region, certificateArn);
                try {
                    if (!Pem.isPair(Pem.parsePrivateKey(certificate.privateKey()),
                            Pem.parseCertificate(certificate.certificateBody()).getPublicKey())) {
                        throw new IllegalArgumentException("Certificate and private key do not match");
                    }
                } catch (Exception failure) {
                    throw new IllegalStateException("Certificate " + certificateArn + " has unusable TLS material", failure);
                }
                certificates.add(certificate);
                addCertificateHosts(hosts, certificate);
            }
        }
        return new ListenerBinding(listener.getPort(), host, listener.getLoadBalancerArn(),
                secure, Set.copyOf(hosts), List.copyOf(certificates), tls || "TCP".equalsIgnoreCase(listener.getProtocol()));
    }

    public void requireCompatibleListenerProtocol(String listenerArn, int port, String protocol) {
        if (config.services().elbv2().mock() || !servesOnFlociAddress(protocol)) {
            return;
        }
        onPort(port, state -> {
            requireCompatiblePort(port, "HTTPS".equalsIgnoreCase(protocol), "TCP".equalsIgnoreCase(protocol), listenerArn);
            return null;
        });
    }

    private void requireCompatiblePort(ListenerBinding binding, String listenerArn) {
        requireCompatiblePort(binding.port(), binding.secure(), binding.tcp(), listenerArn);
    }

    private void requireCompatiblePort(int port, boolean secure, boolean tcp, String listenerArn) {
        for (Map.Entry<String, ListenerBinding> entry : listenerBindings.entrySet()) {
            ListenerBinding existing = entry.getValue();
            if (!entry.getKey().equals(listenerArn) && existing.port() == port && existing.secure() != secure
                    && !existing.tcp() && !tcp) {
                throw new IncompatibleListenerProtocolException(port);
            }
        }
    }

    static final class IncompatibleListenerProtocolException extends IllegalStateException {
        IncompatibleListenerProtocolException(int port) {
            super("ELBv2 listeners sharing port " + port + " must use the same front-end protocol");
        }

        IncompatibleListenerProtocolException(String message) {
            super(message);
        }
    }

    private void addHostBindings(String listenerArn, ListenerBinding binding) {
        listenersByHostAndPort.computeIfAbsent(binding.port(), ignored -> new ConcurrentHashMap<>())
                .put(binding.host(), listenerArn);
    }

    private void removeHostBindings(String listenerArn, ListenerBinding binding) {
        Map<String, String> listenersByHost = listenersByHostAndPort.get(binding.port());
        if (listenersByHost != null) {
            listenersByHost.remove(binding.host(), listenerArn);
        }
    }

    private void refreshTlsOptions(int port, HttpServer server) {
        PortState state = portStates.get(port);
        if (state != null && servers.get(port) == server && state.tlsKeyManager != null) {
            try {
                state.tlsKeyManager.reload(new ElbV2TlsKeyManager(vertx, tlsKeyCertOptions(port)));
            } catch (RuntimeException failure) {
                LOG.warnv(failure, "ELBv2 listener TLS certificates failed to refresh on {0}: {1}",
                        String.valueOf(port), failure.getMessage());
            }
        }
    }

    private void restartPortServer(int port) {
        PortState state = portStates.get(port);
        NetServer tcpServer = tcpServers.remove(port);
        if (tcpServer != null) {
            closeOwnedServer(port, state, tcpServer::close);
            return;
        }
        HttpServer server = servers.remove(port);
        if (server == null) {
            ensurePortServer(port);
            return;
        }
        closeOwnedServer(port, state, server);
    }

    private void closeOwnedServer(int port, PortState state, HttpServer server) {
        closeOwnedServer(port, state, server::close);
    }

    private void closeOwnedServer(int port, PortState state, Supplier<Future<Void>> close) {
        long generation = ++state.generation;
        state.behindProxy = false;
        state.serverNamePort = 0;
        state.closing++;
        Future<Void> closed;
        try {
            closed = close.get();
        } catch (RuntimeException failure) {
            state.closing--;
            throw failure;
        }
        closed.onComplete(result -> onCurrentPort(port, state, () -> {
            if (result.failed()) {
                LOG.warnv(result.cause(), "ELBv2 server close failed on port {0}", String.valueOf(port));
            }
            state.closing--;
            if (state.generation == generation) {
                ensurePortServer(port);
            }
        }));
    }

    private PemKeyCertOptions tlsKeyCertOptions(int port) {
        Map<String, CertificateMaterial> certificates = new LinkedHashMap<>();
        for (ListenerBinding binding : servedBindings(port).filter(ListenerBinding::secure).toList()) {
            for (CertificateMaterial certificate : binding.certificates()) {
                certificates.putIfAbsent(certificate.arn(), certificate);
            }
        }
        if (certificates.isEmpty()) {
            throw new IllegalStateException("HTTPS listener port " + port + " has no certificate");
        }
        return tlsKeyCertOptions(certificates.values());
    }

    private static PemKeyCertOptions tlsKeyCertOptions(Collection<CertificateMaterial> certificates) {
        PemKeyCertOptions options = new PemKeyCertOptions();
        for (CertificateMaterial certificate : certificates) {
            if (certificate.privateKey() == null || certificate.privateKey().isBlank()
                    || certificate.certificateBody() == null || certificate.certificateBody().isBlank()) {
                throw new IllegalStateException("Certificate " + certificate.arn()
                        + " does not contain TLS key material");
            }
            options.addKeyValue(Buffer.buffer(certificate.privateKey()));
            options.addCertValue(Buffer.buffer(certificatePemChain(certificate)));
        }
        return options;
    }

    private boolean portIsSecure(int port) {
        return servedBindings(port)
                .findFirst()
                .map(ListenerBinding::secure)
                .orElse(false);
    }

    private static String certificatePemChain(CertificateMaterial certificate) {
        String body = certificate.certificateBody().stripTrailing();
        String chain = certificate.certificateChain();
        if (chain == null || chain.isBlank()) {
            return body + "\n";
        }
        try {
            CertificateFactory.getInstance("X.509").generateCertificates(
                    new ByteArrayInputStream(chain.getBytes(StandardCharsets.US_ASCII)));
            return body + "\n" + chain.strip() + "\n";
        } catch (CertificateException e) {
            LOG.warnv("Certificate {0} has an invalid optional chain; serving its leaf certificate only",
                    certificate.arn());
            return body + "\n";
        }
    }

    private static void addCertificateHosts(Set<String> hosts, CertificateMaterial certificate) {
        X509Certificate leaf = Pem.parseCertificate(certificate.certificateBody());
        try {
            Set<String> leafHosts = new LinkedHashSet<>();
            Collection<List<?>> names = leaf.getSubjectAlternativeNames();
            if (names != null) {
                for (List<?> name : names) {
                    if (Integer.valueOf(2).equals(name.get(0)) && name.get(1) instanceof String hostname) {
                        leafHosts.add(normalizeHost(hostname));
                    }
                }
            }
            if (leafHosts.isEmpty()) {
                for (Rdn name : new LdapName(leaf.getSubjectX500Principal().getName()).getRdns()) {
                    if ("CN".equalsIgnoreCase(name.getType())) {
                        leafHosts.add(normalizeHost(name.getValue().toString()));
                    }
                }
            }
            hosts.addAll(leafHosts);
        } catch (CertificateException | InvalidNameException failure) {
            throw new IllegalStateException("Unable to read certificate hostnames", failure);
        }
    }

    private record RoutedListener(String arn, String region, List<CompiledRule> chain, Set<String> certificateHosts) {}

    private record RoutingView(Map<String, String> hosts, Map<String, RoutedListener> listeners) {}

    /** Publishes membership, region and compiled chain together after a coordinated write. */
    private void refreshRouting(int port, PortState state) {
        Map<String, String> hosts = listenersByHostAndPort.getOrDefault(port, Map.of());
        Map<String, RoutedListener> routes = new HashMap<>();
        for (String arn : hosts.values()) {
            ListenerBinding binding = listenerBindings.get(arn);
            AtomicReference<List<CompiledRule>> chain = ruleChains.get(arn);
            String region = listenerRegions.get(arn);
            if (binding != null && binding.port() == port && chain != null && region != null) {
                routes.put(arn, new RoutedListener(arn, region, chain.get(), binding.certificateHosts()));
            }
        }
        state.routing = new RoutingView(Map.copyOf(hosts), Map.copyOf(routes));
    }

    private void handleRequest(HttpServerRequest req, int port, boolean behindProxy) {
        if (refusesVersion(req)) {
            return;
        }
        PortState state = portStates.get(port);
        RoutingView routing = state == null ? null : state.routing;
        RoutedListener listener = null;
        SocketAddress client = req.remoteAddress();
        if (routing != null) {
            if (behindProxy) {
                PinnedRoute pin = tlsProxyServer.pinnedRoute(req.localAddress().port(), req.remoteAddress());
                if (pin != null) {
                    listener = routing.listeners().get(pin.routeId());
                    client = peerAddresses.resolve(req.remoteAddress(), req.localAddress());
                }
            } else {
                listener = resolveListener(routing, RequestHost.of(req), true);
                if (misdirected(req, listener)) {
                    req.response().setStatusCode(421).end("Misdirected request");
                    return;
                }
            }
        }
        if (listener == null) {
            req.response().setStatusCode(502).end("No listener for host");
            return;
        }
        routeRequest(req, listener, client);
    }

    /**
     * Whether an HTTP/2 request is for a listener whose load balancer does not take HTTP/2. On AWS each load balancer
     * has its own addresses, so its own connections too. On a port several listeners share here, a connection that
     * negotiated HTTP/2 for the server name of one can carry a request whose authority names another. A 421 lets the
     * client send it over another connection (RFC 9110 section 15.5.20), which negotiates HTTP/1.1.
     */
    private boolean misdirected(HttpServerRequest req, RoutedListener listener) {
        return req.version() == HttpVersion.HTTP_2 && !http2Enabled(listener);
    }

    private void routeRequest(HttpServerRequest req, RoutedListener listener, SocketAddress client) {
        ElbV2AccessLogEntry accessLog = accessLogEntry(req, listener, client);
        if (req.version() == HttpVersion.HTTP_2) {
            convertHttp2Headers(req.headers());
        }
        for (CompiledRule compiled : listener.chain()) {
            if (compiled.matches(req)) {
                accessLog.matched(compiled.rule.isDefault(), compiled.rule.getPriority());
                executeAction(req, client, compiled.action, listener.region(), listener.arn(), accessLog);
                return;
            }
        }
        req.response().setStatusCode(502).end("No matching rule");
    }

    /**
     * An HTTP/2 client may split its cookies over several headers, which one header must hold for anything but HTTP/2
     * (RFC 9113 section 8.2.3). Its {@code Expect: 100-continue} is neither answered nor forwarded.
     */
    private static void convertHttp2Headers(MultiMap headers) {
        List<String> cookies = headers.getAll("Cookie");
        if (cookies.size() > 1) {
            headers.set("Cookie", String.join("; ", cookies));
        }
        headers.remove("Expect");
    }

    /**
     * The access log entry of a request a listener received. It is recorded once the response is sent, or for a
     * WebSocket once the connection closes, when the listener's load balancer has access logs on; otherwise it records
     * nothing and its methods do no more than keep what they are given.
     */
    private ElbV2AccessLogEntry accessLogEntry(HttpServerRequest req, RoutedListener listener, SocketAddress client) {
        ListenerBinding binding = listenerBindings.get(listener.arn());
        LoadBalancer loadBalancer = binding == null ? null : asOwner(listener.arn(),
                () -> elbV2Service.getLoadBalancer(listener.region(), binding.loadBalancerArn()));
        Consumer<ElbV2AccessLogRecord> sink = null;
        // Only an Application Load Balancer's access logs hold HTTP requests.
        if (loadBalancer != null && "application".equals(loadBalancer.getType())
                && loadBalancer.getAttributes() != null && config.services().elbv2().accessLogsEnabled()) {
            sink = ElbV2AccessLogs.logOf(AwsArnUtils.parse(listener.arn()).accountId(), listener.region(),
                            loadBalancer.getLoadBalancerArn(), loadBalancer.getAttributes())
                    .<Consumer<ElbV2AccessLogRecord>>map(log -> record -> accessLogs.record(log, record))
                    .orElse(null);
        }
        if (sink == null) {
            return new ElbV2AccessLogEntry(req, client, listener.arn(), null, 0, presented -> null, null, null);
        }
        List<CertificateMaterial> certificates = binding.certificates();
        ElbV2AccessLogEntry accessLog = new ElbV2AccessLogEntry(req, client, loadBalancer.getLoadBalancerArn(),
                nodeAddress(loadBalancer, req), binding.port(), presented -> certificateArn(certificates, presented),
                connTraceId(req), sink);
        req.response().headersEndHandler(ignored -> accessLog.responseStarted());
        req.response().endHandler(ignored -> {
            if (!accessLog.webSocket()) {
                accessLog.finish();
            }
        });
        if (req.version() == HttpVersion.HTTP_2) {
            req.response().closeHandler(ignored -> accessLog.clientCancelled());
        }
        return accessLog;
    }

    // The node that handled the request: its address in its subnet when load balancers have their own, else the
    // address the request arrived on.
    private static String nodeAddress(LoadBalancer loadBalancer, HttpServerRequest req) {
        if (loadBalancer.getAvailabilityZones() != null) {
            for (AvailabilityZone zone : loadBalancer.getAvailabilityZones()) {
                if (zone.getNodeAddress() != null) {
                    return zone.getNodeAddress();
                }
            }
        }
        return req.localAddress().hostAddress();
    }

    // The listener certificate whose leaf a handshake presented.
    private String certificateArn(List<CertificateMaterial> certificates, Certificate presented) {
        for (CertificateMaterial certificate : certificates) {
            Optional<X509Certificate> leaf = parsedCertificates.computeIfAbsent(certificate, material -> {
                try {
                    return Optional.of(Pem.parseCertificate(material.certificateBody()));
                } catch (RuntimeException e) {
                    LOG.debugv(e, "Certificate {0} does not parse", material.arn());
                    return Optional.empty();
                }
            });
            if (leaf.filter(presented::equals).isPresent()) {
                return certificate.arn();
            }
        }
        return null;
    }

    private String connTraceId(HttpServerRequest req) {
        return connTraceIds.computeIfAbsent(req.connection(),
                ignored -> String.format("TID_%016x", ThreadLocalRandom.current().nextLong()));
    }

    /** Floci's shared socket first uses load-balancer DNS, then unique rule or certificate hosts. */
    private RoutedListener resolveListener(RoutingView routing, String hostHeader, boolean soleListenerFallback) {
        String host = normalizeHost(hostHeader);
        String direct = routing.hosts().get(host);
        if (direct != null) {
            return routing.listeners().get(direct);
        }
        List<RoutedListener> declaring = routing.listeners().values().stream()
                .filter(listener -> listener.chain().stream().anyMatch(rule -> rule.declaresHost(host)))
                .toList();
        if (!declaring.isEmpty()) {
            return declaring.size() == 1 ? declaring.getFirst() : null;
        }
        List<RoutedListener> certificates = routing.listeners().values().stream()
                .filter(listener -> listener.certificateHosts().stream()
                        .anyMatch(candidate -> DomainNames.isCertifiedBy(host, candidate)))
                .toList();
        if (!certificates.isEmpty()) {
            return certificates.size() == 1 ? certificates.getFirst() : null;
        }
        return soleListenerFallback && routing.hosts().size() == 1
                ? routing.listeners().get(routing.hosts().values().iterator().next()) : null;
    }

    private static String normalizeHost(String host) {
        if (host == null) {
            return "";
        }
        String normalized = host.trim().toLowerCase();
        int colon = normalized.lastIndexOf(':');
        int bracket = normalized.lastIndexOf(']');
        if (colon > -1 && colon > bracket) {
            normalized = normalized.substring(0, colon);
        }
        return normalized;
    }

    private void executeAction(HttpServerRequest req, SocketAddress client, Action action, String region,
                               String listenerArn, ElbV2AccessLogEntry accessLog) {
        if (action == null) {
            req.response().setStatusCode(502).end("No action");
            return;
        }
        accessLog.action(action.getType());
        if (accessLog.recording() && !"forward".equals(action.getType())) {
            // Answered by the load balancer itself, so only its access log entry carries the trace ID it gets.
            ElbV2TraceHeader.update(req.headers());
        }
        switch (action.getType() != null ? action.getType() : "") {
            case "forward" -> executeForward(req, client, action, region, listenerArn, accessLog);
            case "redirect" -> executeRedirect(req, action);
            case "fixed-response" -> executeFixedResponse(req, action);
            default -> req.response().setStatusCode(502).end("Unsupported action type");
        }
    }

    private void executeForward(HttpServerRequest req, SocketAddress client, Action action, String region,
                                String listenerArn, ElbV2AccessLogEntry accessLog) {
        ElbV2TraceHeader.update(req.headers());
        String tgArn = resolveTgArn(action);
        if (tgArn == null) {
            req.response().setStatusCode(502).end("No target group");
            return;
        }
        TargetGroup tg = asOwner(listenerArn, () -> elbV2Service.getTargetGroup(region, tgArn));
        if (tg == null) {
            req.response().setStatusCode(502).end("Target group not found");
            return;
        }
        accessLog.targetGroup(tgArn, "GRPC".equalsIgnoreCase(tg.getProtocolVersion()));

        ListenerBinding binding = listenerBindings.get(listenerArn);
        int listenerPort = binding != null ? binding.port() : req.localAddress().port();
        ElbV2ForwardedHeaders forwarded = ElbV2ForwardedHeaders.of(req, client, listenerPort,
                loadBalancerAttribute(listenerArn, region, ElbV2ForwardedHeaders.XFF_MODE_ATTRIBUTE),
                Boolean.parseBoolean(
                        loadBalancerAttribute(listenerArn, region, ElbV2ForwardedHeaders.XFF_CLIENT_PORT_ATTRIBUTE)));
        boolean preserveHost = Boolean.parseBoolean(
                loadBalancerAttribute(listenerArn, region, PRESERVE_HOST_HEADER_ATTRIBUTE));
        String authority = RequestHost.of(req);
        String hostHeader = preserveHost
                ? (req.headers().contains("Host") ? null : authority)
                : ElbV2HostHeader.normalize(req.uri(), authority, listenerPort);

        if ("lambda".equals(tg.getTargetType())) {
            if (isWebSocketUpgrade(req)) {
                req.response().setStatusCode(400).end("WebSockets are not supported for Lambda targets");
                return;
            }
            List<TargetDescription> targets = tg.getTargets();
            if (targets.isEmpty()) {
                req.response().setStatusCode(503).end("No Lambda targets registered");
                return;
            }
            String functionArn = targets.get(0).getId();
            Map<String, String> attributes = tg.getAttributes();
            boolean multiValueHeaders = attributes != null
                    && Boolean.parseBoolean(attributes.get(LAMBDA_MULTI_VALUE_HEADERS_ATTRIBUTE));
            invokeLambdaTarget(req, functionArn, region, forwarded, hostHeader, multiValueHeaders, accessLog);
            return;
        }

        if (!ElbV2ProtocolVersions.accepts(tg, req)) {
            req.response().setStatusCode(ElbV2ProtocolVersions.INCOMPATIBLE_PROTOCOL).end("Incompatible protocol");
            return;
        }
        List<TargetDescription> candidates = targetCandidates(tgArn, tg);
        if (candidates == null) {
            req.response().setStatusCode(503).end("No targets available");
            return;
        }
        long duration = ElbV2StickyCookie.durationSeconds(tg);
        String scope = binding != null ? binding.loadBalancerArn() + "\n" + tgArn : "";
        TargetDescription target = stickyCookie.target(req.headers().getAll("Cookie"), scope, tg, candidates, duration);
        if (target == null) {
            target = pickRoundRobin(tgArn, candidates);
        }
        List<String> cookies = duration > 0 ? stickyCookie.headers(scope, tg, target) : List.of();
        Ec2InstancePorts.Endpoint endpoint = ElbV2TargetResolver.resolve(ec2Service, instancePorts, tg,
                target.getId(), ElbV2HealthChecker.effectivePort(target, tg));
        int targetPort = endpoint.port();
        String host = endpoint.host();
        ElbV2TargetDrains.Connection connection = drains.open(tgArn, target, tg);
        if (connection == null) {
            req.response().setStatusCode(503).end("No targets available");
            return;
        }
        accessLog.target(host, targetPort);
        boolean secure = "HTTPS".equals(tg.getProtocol());
        if (isWebSocketUpgrade(req)) {
            proxyUpgrade(req, host, targetPort, secure, hostHeader, forwarded,
                    idleTimeoutMillis(listenerArn, region), cookies, accessLog, connection);
            return;
        }
        proxyRequest(req, host, targetPort, secure, ElbV2ProtocolVersions.sendsHttp2(tg), hostHeader, forwarded, cookies,
                accessLog, connection);
    }

    private String loadBalancerAttribute(String listenerArn, String region, String key) {
        ListenerBinding binding = listenerBindings.get(listenerArn);
        if (binding == null) {
            return null;
        }
        LoadBalancer loadBalancer = asOwner(listenerArn,
                () -> elbV2Service.getLoadBalancer(region, binding.loadBalancerArn()));
        if (loadBalancer == null || loadBalancer.getAttributes() == null) {
            return null;
        }
        return loadBalancer.getAttributes().get(key);
    }

    /** A request on a listener port carries no credentials, so its reads run as the listener's owner. */
    private static <T> T asOwner(String listenerArn, Supplier<T> read) {
        return RequestScopes.callAs(AwsArnUtils.parse(listenerArn).accountId(), read);
    }

    private long parseTimeoutMillis(String configured, String attributeKey, long defaultSeconds) {
        long seconds = defaultSeconds;
        if (configured != null) {
            try {
                seconds = Long.parseLong(configured.trim());
            } catch (NumberFormatException e) {
                LOG.debugv("Ignoring non-numeric {0} value {1}", attributeKey, configured);
            }
        }
        return Math.max(1, seconds) * 1000L;
    }

    private long idleTimeoutMillis(String listenerArn, String region) {
        return parseTimeoutMillis(loadBalancerAttribute(listenerArn, region, IDLE_TIMEOUT_ATTRIBUTE),
                IDLE_TIMEOUT_ATTRIBUTE, DEFAULT_IDLE_TIMEOUT_SECONDS);
    }

    private String listenerAttribute(String listenerArn, String region, String key) {
        Listener listener = asOwner(listenerArn, () -> elbV2Service.getListener(region, listenerArn));
        if (listener == null || listener.getAttributes() == null) {
            return null;
        }
        return listener.getAttributes().get(key);
    }

    long tcpIdleTimeoutMillis(String listenerArn, String region) {
        return parseTimeoutMillis(listenerAttribute(listenerArn, region, TCP_IDLE_TIMEOUT_ATTRIBUTE),
                TCP_IDLE_TIMEOUT_ATTRIBUTE, TCP_IDLE_TIMEOUT_SECONDS);
    }

    /** Healthy targets, falling back to all registered ones; null when none are registered at all. */
    private List<TargetDescription> targetCandidates(String tgArn, TargetGroup tg) {
        List<TargetDescription> all = tg.getTargets();
        List<TargetDescription> healthy = all.stream()
                .filter(t -> healthChecker.isHealthy(tgArn, t, ElbV2HealthChecker.effectivePort(t, tg)))
                .toList();
        List<TargetDescription> candidates = healthy.isEmpty() ? all : healthy;
        return candidates.isEmpty() ? null : candidates;
    }

    private TargetDescription pickRoundRobin(String tgArn, List<TargetDescription> candidates) {
        int index = Math.floorMod(
                rrCounters.computeIfAbsent(tgArn, ignored -> new AtomicInteger()).getAndIncrement(),
                candidates.size());
        return candidates.get(index);
    }

    private void invokeLambdaTarget(HttpServerRequest req, String functionArn, String region,
                                    ElbV2ForwardedHeaders forwarded, String hostHeader, boolean multiValueHeaders,
                                    ElbV2AccessLogEntry accessLog) {
        if (req.isEnded()) {
            invokeLambdaWithBody(req, functionArn, region, forwarded, hostHeader, Buffer.buffer(), multiValueHeaders,
                    accessLog);
            return;
        }
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        AtomicBoolean rejected = new AtomicBoolean();
        req.handler(chunk -> {
            if (rejected.get()) {
                return;
            }
            if (body.size() > MAX_LAMBDA_BODY_BYTES - chunk.length()) {
                rejected.set(true);
                accessLog.targetFailed("LambdaRequestTooLarge");
                req.response().setStatusCode(413).end();
                return;
            }
            body.writeBytes(chunk.getBytes());
        });
        req.exceptionHandler(error -> {
            if (rejected.compareAndSet(false, true)) {
                req.response().setStatusCode(502).end("Request body error");
            }
        });
        req.endHandler(ignored -> {
            if (rejected.get()) {
                return;
            }
            invokeLambdaWithBody(req, functionArn, region, forwarded, hostHeader, Buffer.buffer(body.toByteArray()),
                    multiValueHeaders, accessLog);
        });
    }

    private void invokeLambdaWithBody(HttpServerRequest req, String functionArn, String region,
                                      ElbV2ForwardedHeaders forwarded, String hostHeader, Buffer body,
                                      boolean multiValueHeaders, ElbV2AccessLogEntry accessLog) {
        Map<String, Object> event = buildAlbEvent(req, forwarded, hostHeader, body, multiValueHeaders);
        accessLog.dispatched(false);
        // Lambda invocation is synchronous and may take seconds while a cold container
        // boots and polls the Runtime API. The Runtime API itself runs on Vert.x event
        // loops, so blocking the listener's event loop here would deadlock the runtime
        // and the function would time out. Offload to a worker thread, same as WebSocket.
        // ordered=false so independent ALB requests run in parallel on the worker pool.
        vertx.<InvokeResult>executeBlocking(() -> {
            byte[] payload = objectMapper.writeValueAsBytes(event);
            return lambdaService.invoke(region, functionArn, payload, InvocationType.RequestResponse);
        }, false).onSuccess(result -> {
            try {
                writeLambdaResponse(req, result, multiValueHeaders, accessLog);
            } catch (Exception e) {
                LOG.errorf(e, "Error writing Lambda response for %s", functionArn);
                accessLog.targetFailed("LambdaInvalidResponse");
                req.response().setStatusCode(502).end("Lambda invocation error");
            }
        }).onFailure(e -> {
            LOG.errorf(e, "Error invoking Lambda target %s", functionArn);
            accessLog.targetFailed(lambdaFailureReason(e));
            req.response().setStatusCode(502).end("Lambda invocation error");
        });
    }

    // The guide's error_reason code for an invocation Lambda refused: a missing function, throttling, or else its own
    // internal error.
    private static String lambdaFailureReason(Throwable failure) {
        String code = failure instanceof AwsException aws ? aws.getErrorCode() : null;
        return switch (code == null ? "" : code) {
            case "ResourceNotFoundException" -> "LambdaResourceNotFound";
            case "TooManyRequestsException" -> "LambdaThrottling";
            default -> "LambdaServiceException";
        };
    }

    private void writeLambdaResponse(HttpServerRequest req, InvokeResult result, boolean multiValueHeaders,
                                     ElbV2AccessLogEntry accessLog) throws IOException {
        if (result.getFunctionError() != null) {
            accessLog.targetFailed("LambdaUnhandled");
            req.response().setStatusCode(502).end("Lambda function error: " + result.getFunctionError());
            return;
        }

        if (result.getPayload() == null || result.getPayload().length == 0) {
            accessLog.targetResponded(200);
            req.response().setStatusCode(200).end();
            return;
        }
        Map<String, Object> lambdaResp = objectMapper.readValue(result.getPayload(),
                new TypeReference<Map<String, Object>>() {});

        Object responseBody = lambdaResp.get("body");
        Boolean isBase64 = (Boolean) lambdaResp.get("isBase64Encoded");
        byte[] decodedBody = null;
        String textBody = null;
        if (responseBody != null) {
            if (Boolean.TRUE.equals(isBase64)) {
                decodedBody = Base64.getDecoder().decode(String.valueOf(responseBody));
                if (decodedBody.length > MAX_LAMBDA_BODY_BYTES) {
                    accessLog.targetFailed("LambdaResponseTooLarge");
                    req.response().setStatusCode(502).end();
                    return;
                }
            } else {
                textBody = String.valueOf(responseBody);
                if (textBody.getBytes(StandardCharsets.UTF_8).length > MAX_LAMBDA_BODY_BYTES) {
                    accessLog.targetFailed("LambdaResponseTooLarge");
                    req.response().setStatusCode(502).end();
                    return;
                }
            }
        }

        int statusCode = 200;
        Object sc = lambdaResp.get("statusCode");
        if (sc != null) {
            statusCode = ((Number) sc).intValue();
        }
        accessLog.targetResponded(statusCode);
        req.response().setStatusCode(statusCode);

        lambdaResponseHeaders(lambdaResp, multiValueHeaders)
                .forEach((name, values) -> req.response().putHeader(name, values));

        if (responseBody == null) {
            req.response().end();
        } else if (decodedBody != null) {
            req.response().end(Buffer.buffer(decodedBody));
        } else {
            req.response().end(textBody);
        }
    }

    /**
     * The headers of a Lambda response, read from the one field the target group's format names:
     * {@code multiValueHeaders} with lambda.multi_value_headers.enabled, {@code headers} without it. The other field
     * is not read.
     */
    static Map<String, List<String>> lambdaResponseHeaders(Map<String, Object> lambdaResp, boolean multiValueHeaders) {
        Map<String, List<String>> headers = new LinkedHashMap<>();
        if (!(lambdaResp.get(multiValueHeaders ? "multiValueHeaders" : "headers") instanceof Map<?, ?> declared)) {
            return headers;
        }
        for (Map.Entry<?, ?> entry : declared.entrySet()) {
            String name = String.valueOf(entry.getKey());
            if (!multiValueHeaders) {
                headers.put(name, List.of(String.valueOf(entry.getValue())));
            } else if (entry.getValue() instanceof List<?> values && !values.isEmpty()) {
                headers.put(name, values.stream().map(String::valueOf).toList());
            }
        }
        return headers;
    }

    private static Map<String, String> lastValues(Map<String, List<String>> values) {
        Map<String, String> last = new HashMap<>();
        values.forEach((name, all) -> last.put(name, all.getLast()));
        return last;
    }

    /**
     * The event of one request, in the format the target group's lambda.multi_value_headers.enabled picks: every value
     * of a name under {@code multiValueHeaders} and {@code multiValueQueryStringParameters}, or the last value the
     * client sent under {@code headers} and {@code queryStringParameters}.
     */
    Map<String, Object> buildAlbEvent(HttpServerRequest req, ElbV2ForwardedHeaders forwarded,
                                    String hostHeader, Buffer body, boolean multiValueHeaders) {
        Map<String, Object> event = new HashMap<>();
        event.put("requestContext", Map.of("elb", Map.of("targetGroupArn", "")));
        event.put("httpMethod", req.method().name());
        event.put("path", req.path() != null ? req.path() : "/");

        Map<String, List<String>> queryParams = new HashMap<>();
        String query = req.query();
        if (query != null && !query.isEmpty()) {
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                String key = eq >= 0 ? pair.substring(0, eq) : pair;
                String val = eq >= 0 ? pair.substring(eq + 1) : "";
                queryParams.computeIfAbsent(key, k -> new ArrayList<>()).add(val);
            }
        }

        Map<String, List<String>> headers = new HashMap<>();
        MultiMap eventHeaders = MultiMap.caseInsensitiveMultiMap().addAll(req.headers());
        forwarded.applyTo(req.headers(), eventHeaders);
        if (hostHeader != null) {
            eventHeaders.set("Host", hostHeader);
        }
        eventHeaders.forEach(entry ->
                headers.computeIfAbsent(entry.getKey().toLowerCase(), k -> new ArrayList<>()).add(entry.getValue()));

        if (multiValueHeaders) {
            event.put("multiValueQueryStringParameters", queryParams.isEmpty() ? null : queryParams);
            event.put("multiValueHeaders", headers);
        } else {
            event.put("queryStringParameters", queryParams.isEmpty() ? null : lastValues(queryParams));
            event.put("headers", lastValues(headers));
        }

        boolean isBase64 = false;
        String bodyStr = null;
        if (body != null && body.length() > 0) {
            String contentType = req.getHeader("Content-Type");
            if (contentType != null && !contentType.startsWith("text/") && !contentType.contains("json")
                    && !contentType.contains("xml") && !contentType.contains("form")) {
                bodyStr = Base64.getEncoder().encodeToString(body.getBytes());
                isBase64 = true;
            } else {
                bodyStr = body.toString(StandardCharsets.UTF_8);
            }
        }
        event.put("body", bodyStr);
        event.put("isBase64Encoded", isBase64);

        return event;
    }

    private String resolveTgArn(Action action) {
        if (action.getTargetGroupArn() != null) {
            return action.getTargetGroupArn();
        }
        List<Action.TargetGroupTuple> tuples = action.getTargetGroups();
        if (tuples == null || tuples.isEmpty()) {
            return null;
        }
        double total = tuples.stream().mapToDouble(t -> t.getWeight() != null ? t.getWeight() : 1).sum();
        double roll = Math.random() * total;
        double cumulative = 0;
        for (Action.TargetGroupTuple tuple : tuples) {
            cumulative += (tuple.getWeight() != null ? tuple.getWeight() : 1);
            if (roll < cumulative) {
                return tuple.getTargetGroupArn();
            }
        }
        return tuples.get(tuples.size() - 1).getTargetGroupArn();
    }

    private void proxyRequest(HttpServerRequest req, String host, int port, boolean secure, boolean http2,
                              String hostHeader, ElbV2ForwardedHeaders forwarded, List<String> cookies,
                              ElbV2AccessLogEntry accessLog, ElbV2TargetDrains.Connection connection) {
        req.pause();
        if (ElbV2TargetResolver.isIpLiteral(host)) {
            try {
                proxyRequestTo(req, ElbV2TargetResolver.resolveCheckedAddress(host), port,
                        secure, http2, hostHeader, forwarded, cookies, accessLog, connection);
            } catch (IOException e) {
                rejectTarget(req, host, e, connection);
            }
            return;
        }
        vertx.<String>executeBlocking(() -> ElbV2TargetResolver.resolveCheckedAddress(host))
                .onSuccess(address -> proxyRequestTo(req, address, port, secure, http2, hostHeader, forwarded, cookies,
                        accessLog, connection))
                .onFailure(err -> rejectTarget(req, host, err, connection));
    }

    private void rejectTarget(HttpServerRequest req, String host, Throwable err,
                              ElbV2TargetDrains.Connection connection) {
        connection.done();
        LOG.warnv("Refusing to proxy to target {0}: {1}", host, err.getMessage());
        req.resume();
        req.response().setStatusCode(503).end("Service unavailable");
    }

    /**
     * Sends the request to the target and relays its response. The exchange stays open to the target until the
     * target's response ends; when the target's deregistration delay runs out first, the request to it is cancelled,
     * which the client sees as {@code 502} before the response started and as a cut connection after.
     */
    private void proxyRequestTo(HttpServerRequest req, String address, int port, boolean secure, boolean http2,
                                String hostHeader, ElbV2ForwardedHeaders forwarded, List<String> cookies,
                                ElbV2AccessLogEntry accessLog, ElbV2TargetDrains.Connection connection) {
        RequestOptions opts = new RequestOptions()
                .setSsl(secure)
                .setHost(address)
                .setPort(port)
                .setURI(req.uri())
                .setMethod(req.method());
        if (http2) {
            http2Targets.forward(req, opts, hostHeader != null ? hostHeader : RequestHost.of(req), forwarded, cookies,
                    accessLog, error -> backendConnectionFailed(req, error), connection);
            return;
        }
        proxyClient.request(opts)
                .onSuccess(clientReq -> {
                    connection.closeWith(clientReq::cancel);
                    copyRequestHeaders(req, clientReq.headers(), forwarded);
                    clientReq.putHeader(ElbV2TraceHeader.NAME, req.getHeader(ElbV2TraceHeader.NAME));
                    if (hostHeader != null) {
                        clientReq.putHeader("Host", hostHeader);
                    }
                    if (!config.services().elbv2().backendKeepAlive()) {
                        clientReq.putHeader("Connection", "close");
                    }
                    AtomicBoolean requestFailed = new AtomicBoolean();
                    clientReq.response().onSuccess(resp -> {
                        resp.end().onComplete(ignored -> connection.done());
                        if (requestFailed.get()) {
                            return;
                        }
                        accessLog.targetResponded(resp.statusCode());
                        req.response().setStatusCode(resp.statusCode());
                        copyTargetResponseHeaders(resp.headers(), req.response());
                        cookies.forEach(cookie -> req.response().headers().add("Set-Cookie", cookie));
                        if (resp.getHeader("Content-Length") == null) {
                            req.response().setChunked(true);
                        }
                        resp.pipeTo(req.response());
                        resp.exceptionHandler(error -> targetFailed(req, accessLog, "Body error"));
                    }).onFailure(error -> {
                        connection.done();
                        vertx.runOnContext(ignored -> {
                            if (requestFailed.compareAndSet(false, true) && !clientReset(req)) {
                                targetFailed(req, accessLog, "Bad gateway");
                            }
                        });
                    });

                    accessLog.dispatched(false);
                    if (req.version() == HttpVersion.HTTP_2) {
                        ElbV2Http2Targets.sendFromHttp2(req, clientReq);
                    } else {
                        clientReq.send(req);
                    }
                    req.resume();
                })
                .onFailure(err -> {
                    connection.done();
                    backendConnectionFailed(req, err);
                });
    }

    private static boolean clientReset(HttpServerRequest req) {
        return req.version() == HttpVersion.HTTP_2 && req.response().closed();
    }

    private void backendConnectionFailed(HttpServerRequest req, Throwable error) {
        req.resume();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectTimeoutException || cause instanceof SslHandshakeTimeoutException
                    || cause instanceof SocketTimeoutException || cause instanceof TimeoutException) {
                req.response().setStatusCode(504).end("Gateway timeout");
                return;
            }
        }
        req.response().setStatusCode(502).end("Bad gateway");
    }

    /** Copies what a target gets of the client's headers, whatever HTTP version either of them speaks. */
    static void copyRequestHeaders(HttpServerRequest req, MultiMap target, ElbV2ForwardedHeaders forwarded) {
        for (Map.Entry<String, String> header : req.headers()) {
            if (!HOP_BY_HOP_HEADERS.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                target.add(header.getKey(), header.getValue());
            }
        }
        forwarded.applyTo(req.headers(), target);
    }

    /**
     * Ends the response to a request whose target failed: with a 502 and {@code body} or, once it has started, by
     * cutting it. A response that is cut never ends, so its access log entry is recorded then.
     */
    static void targetFailed(HttpServerRequest req, ElbV2AccessLogEntry accessLog, String body) {
        if (req.response().headWritten()) {
            accessLog.finish();
            cut(req);
        } else {
            accessLog.targetFailed(null);
            req.response().setStatusCode(502).end(body);
        }
    }

    /** Ends a response that cannot be completed: its stream over HTTP/2, which others share the connection with. */
    private static void cut(HttpServerRequest req) {
        if (req.version() == HttpVersion.HTTP_2) {
            req.response().reset(ElbV2Http2Targets.INTERNAL_ERROR);
        } else {
            req.connection().close();
        }
    }

    static void copyTargetResponseHeaders(MultiMap headers, HttpServerResponse response) {
        for (String name : headers.names()) {
            if (!HOP_BY_HOP_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                response.putHeader(name, headers.getAll(name));
            }
        }
    }

    /** An ALB forwards a WebSocket handshake to an instance or ip target with its upgrade headers intact. */
    static boolean isWebSocketUpgrade(HttpServerRequest req) {
        return WebSocketUpgrades.isHandshake(req);
    }

    private void proxyUpgrade(HttpServerRequest req, String host, int port, boolean secure, String hostHeader,
                              ElbV2ForwardedHeaders forwarded, long idleTimeoutMillis, List<String> cookies,
                              ElbV2AccessLogEntry accessLog, ElbV2TargetDrains.Connection connection) {
        req.pause();
        if (ElbV2TargetResolver.isIpLiteral(host)) {
            try {
                proxyUpgradeTo(req, ElbV2TargetResolver.resolveCheckedAddress(host), host, port,
                        secure, hostHeader, forwarded, idleTimeoutMillis, cookies, accessLog, connection);
            } catch (IOException e) {
                rejectTarget(req, host, e, connection);
            }
            return;
        }
        vertx.<String>executeBlocking(() -> ElbV2TargetResolver.resolveCheckedAddress(host))
                .onSuccess(address -> proxyUpgradeTo(req, address, host, port, secure, hostHeader,
                        forwarded, idleTimeoutMillis, cookies, accessLog, connection))
                .onFailure(err -> rejectTarget(req, host, err, connection));
    }

    /**
     * Sends the handshake to the target and, once it answers {@code 101 Switching Protocols},
     * relays that answer and joins the two connections into a byte tunnel. Any other answer means
     * the target refused the upgrade and is relayed as an ordinary response. The tunnel stays open to
     * the target until either side closes it, or the target's deregistration delay runs out.
     */
    private void proxyUpgradeTo(HttpServerRequest req, String address, String host, int port, boolean secure,
                                String hostHeader, ElbV2ForwardedHeaders forwarded,
                                long idleTimeoutMillis, List<String> cookies, ElbV2AccessLogEntry accessLog,
                                ElbV2TargetDrains.Connection connection) {
        RequestOptions opts = new RequestOptions()
                .setSsl(secure)
                .setHost(address)
                .setPort(port)
                .setURI(req.uri())
                .setMethod(req.method());
        proxyClient.request(opts)
                .onSuccess(clientReq -> {
                    connection.closeWith(clientReq::cancel);
                    copyRequestHeaders(req, clientReq.headers(), forwarded);
                    clientReq.putHeader("Connection", "Upgrade");
                    clientReq.putHeader("Upgrade", req.getHeader("Upgrade"));
                    if (hostHeader != null) {
                        clientReq.putHeader("Host", hostHeader);
                    }
                    accessLog.dispatched(true);
                    clientReq.connect()
                            .onSuccess(resp -> {
                                accessLog.targetResponded(resp.statusCode());
                                req.response().setStatusCode(resp.statusCode());
                                copyTargetResponseHeaders(resp.headers(), req.response());
                                cookies.forEach(cookie -> req.response().headers().add("Set-Cookie", cookie));
                                if (resp.statusCode() != 101) {
                                    resp.end().onComplete(ignored -> connection.done());
                                    req.resume();
                                    if (resp.getHeader("Content-Length") == null) {
                                        req.response().setChunked(true);
                                    }
                                    resp.pipeTo(req.response())
                                            .onComplete(result -> {
                                                if (result.failed()) {
                                                    LOG.warnv(result.cause(),
                                                            "Failed relaying refused WebSocket upgrade from {0}:{1}",
                                                            host, port);
                                                }
                                                WebSocketUpgrades.closeRefusedRequest(clientReq);
                                            });
                                    return;
                                }
                                req.response().putHeader("Connection", "Upgrade");
                                req.response().putHeader("Upgrade", resp.getHeader("Upgrade"));
                                NetSocket targetSocket = resp.netSocket();
                                connection.closeWith(targetSocket::close);
                                accessLog.responseStarted();
                                req.toNetSocket()
                                        .onSuccess(clientSocket -> connection.closeWith(tunnel(clientSocket,
                                                targetSocket, idleTimeoutMillis,
                                                bytes -> accessLog.tunnelled(true, bytes),
                                                bytes -> accessLog.tunnelled(false, bytes), () -> {
                                                    accessLog.finish();
                                                    connection.done();
                                                })))
                                        .onFailure(err -> {
                                            LOG.debugv("WebSocket upgrade to {0}:{1} lost the client: {2}",
                                                    host, String.valueOf(port), err.getMessage());
                                            targetSocket.close();
                                            accessLog.finish();
                                            connection.done();
                                        });
                            })
                            .onFailure(err -> {
                                connection.done();
                                LOG.debugv("WebSocket upgrade to {0}:{1} failed: {2}",
                                        host, String.valueOf(port), err.getMessage());
                                req.resume();
                                if (req.response().headWritten()) {
                                    accessLog.finish();
                                    req.connection().close();
                                } else {
                                    accessLog.targetFailed(null);
                                    req.response().setStatusCode(502).end("Bad gateway");
                                }
                            });
                })
                .onFailure(err -> {
                    connection.done();
                    backendConnectionFailed(req, err);
                });
    }

    /**
     * Relays bytes both ways until either side closes or no data crosses the tunnel in either
     * direction for the configured idle timeout (an ALB load balancer's
     * {@code idle_timeout.timeout_seconds} or an NLB listener's {@code tcp.idle_timeout.seconds}).
     * {@code fromClient} and {@code toClient} take the size of each buffer relayed that way, and
     * {@code closed} runs once the tunnel closes.
     *
     * @return what closes the tunnel
     */
    private Runnable tunnel(NetSocket client, NetSocket target, long idleTimeoutMillis, IntConsumer fromClient,
                            IntConsumer toClient, Runnable closed) {
        AtomicLong lastActivity = new AtomicLong(System.nanoTime());
        AtomicLong timerId = new AtomicLong(-1);
        AtomicBoolean over = new AtomicBoolean();
        Runnable close = () -> {
            if (over.compareAndSet(false, true)) {
                vertx.cancelTimer(timerId.get());
                client.close();
                target.close();
                closed.run();
            }
        };
        WebSocketUpgrades.relay(client, target, bytes -> {
            lastActivity.set(System.nanoTime());
            fromClient.accept(bytes);
        }, close);
        WebSocketUpgrades.relay(target, client, bytes -> {
            lastActivity.set(System.nanoTime());
            toClient.accept(bytes);
        }, close);
        scheduleIdleCheck(idleTimeoutMillis, idleTimeoutMillis, lastActivity, timerId, over, close);
        return close;
    }

    private void scheduleIdleCheck(long delayMillis, long idleTimeoutMillis, AtomicLong lastActivity,
                                   AtomicLong timerId, AtomicBoolean closed, Runnable close) {
        if (closed.get()) {
            return;
        }
        timerId.set(vertx.setTimer(delayMillis, ignored -> {
            long idleMillis = (System.nanoTime() - lastActivity.get()) / 1_000_000;
            if (idleMillis >= idleTimeoutMillis) {
                close.run();
            } else {
                scheduleIdleCheck(idleTimeoutMillis - idleMillis, idleTimeoutMillis, lastActivity, timerId,
                        closed, close);
            }
        }));
    }

    private void executeRedirect(HttpServerRequest req, Action action) {
        String reqHost = RequestHost.of(req);
        String reqPort = "";
        if (reqHost != null && reqHost.contains(":")) {
            String[] parts = reqHost.split(":", 2);
            reqHost = parts[0];
            reqPort = parts[1];
        }
        String reqPath = req.path() != null ? req.path() : "/";
        String reqQuery = req.query();
        String reqProtocol = "HTTP";

        String protocol = action.getRedirectProtocol() != null ? action.getRedirectProtocol() : reqProtocol;
        String host = action.getRedirectHost() != null ? action.getRedirectHost() : reqHost;
        String portStr = action.getRedirectPort() != null ? action.getRedirectPort() : reqPort;
        String path = action.getRedirectPath() != null ? action.getRedirectPath() : reqPath;
        String query = action.getRedirectQuery() != null ? action.getRedirectQuery() : (reqQuery != null ? reqQuery : "");

        final String finalReqHost = reqHost;
        final String finalReqPort = reqPort;
        String pathWithoutLeadingSlash = reqPath.startsWith("/") ? reqPath.substring(1) : reqPath;

        protocol = substitute(protocol, finalReqHost, finalReqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        host = substitute(host, finalReqHost, finalReqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        portStr = substitute(portStr, finalReqHost, finalReqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        path = substitute(path, finalReqHost, finalReqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);
        query = substitute(query, finalReqHost, finalReqPort, pathWithoutLeadingSlash, reqProtocol, reqQuery);

        StringBuilder location = new StringBuilder(protocol.toLowerCase()).append("://").append(host);
        if (!portStr.isEmpty()) {
            location.append(":").append(portStr);
        }
        location.append(path);
        if (!query.isEmpty()) {
            location.append("?").append(query);
        }

        int statusCode = "HTTP_301".equals(action.getRedirectStatusCode()) ? 301 : 302;
        req.response()
                .setStatusCode(statusCode)
                .putHeader("Location", location.toString())
                .end();
    }

    private String substitute(String template, String host, String port, String path, String protocol, String query) {
        if (template == null) {
            return "";
        }
        String result = template
                .replace("#{host}", host != null ? host : "")
                .replace("#{port}", port != null ? port : "")
                .replace("#{path}", path != null ? path : "/")
                .replace("#{protocol}", protocol != null ? protocol : "HTTP");
        if (query != null && !query.isEmpty()) {
            result = result.replace("#{query}", query);
        } else {
            result = result.replace("#{query}", "");
        }
        return result;
    }

    private void executeFixedResponse(HttpServerRequest req, Action action) {
        int statusCode = 200;
        try {
            if (action.getFixedResponseStatusCode() != null) {
                statusCode = Integer.parseInt(action.getFixedResponseStatusCode());
            }
        } catch (NumberFormatException ignored) {
        }
        req.response().setStatusCode(statusCode);
        if (action.getFixedResponseContentType() != null) {
            req.response().putHeader("Content-Type", action.getFixedResponseContentType());
        }
        String body = action.getFixedResponseMessageBody() != null ? action.getFixedResponseMessageBody() : "";
        req.response().end(body);
    }

    private List<CompiledRule> compileRules(List<Rule> rules) {
        return rules.stream()
                .map(CompiledRule::new)
                .collect(Collectors.toList());
    }

    private Action getRoutingAction(Rule rule) {
        List<Action> actions = rule.getActions();
        if (actions == null || actions.isEmpty()) {
            return null;
        }
        Action last = null;
        for (Action a : actions) {
            String type = a.getType();
            if ("forward".equals(type) || "redirect".equals(type) || "fixed-response".equals(type)) {
                last = a;
            }
        }
        return last;
    }

    static List<Compiled> compilePathRegexes(List<String> regexValues) {
        List<Compiled> compiled = new ArrayList<>();
        for (String regex : regexValues) {
            try {
                compiled.add(PathPatternRegexValues.compile(regex));
            } catch (AwsException e) {
                LOG.warnv("Ignoring path-pattern regex value that does not compile: {0}", regex);
            }
        }
        return List.copyOf(compiled);
    }

    static boolean pathRegexMatches(List<Compiled> patterns, String path) {
        return path != null && patterns.stream().anyMatch(p -> p.matches(path));
    }

    private static boolean globMatches(String pattern, String text) {
        if (text == null) {
            return false;
        }
        StringBuilder regex = new StringBuilder("(?i)");
        for (char c : pattern.toCharArray()) {
            if (c == '*') {
                regex.append(".*");
            } else if (c == '?') {
                regex.append('.');
            } else {
                regex.append(Pattern.quote(String.valueOf(c)));
            }
        }
        return Pattern.matches(regex.toString(), text);
    }

    private class CompiledRule {
        final Rule rule;
        final Action action;
        final List<String> hostHeaderPatterns;
        private final Map<RuleCondition, List<Compiled>> pathRegexes =
                Collections.synchronizedMap(new IdentityHashMap<>());

        CompiledRule(Rule rule) {
            this.rule = rule;
            this.action = getRoutingAction(rule);
            this.hostHeaderPatterns = hostHeaderPatterns(rule);
        }

        /**
         * The hostnames this rule declares through its {@code host-header} conditions. Collected
         * at compile time because listener selection consults them on every request, before any
         * rule is evaluated. The default rule declares nothing: it matches every Host header, so
         * counting it would make every listener claim every hostname.
         */
        private static List<String> hostHeaderPatterns(Rule rule) {
            if (rule.isDefault() || rule.getConditions() == null) {
                return List.of();
            }
            List<String> patterns = new ArrayList<>();
            for (RuleCondition condition : rule.getConditions()) {
                if (!"host-header".equals(condition.getField())) {
                    continue;
                }
                patterns.addAll(condition.getHostHeaderValues().isEmpty()
                        ? condition.getValues()
                        : condition.getHostHeaderValues());
            }
            return patterns;
        }

        boolean declaresHost(String host) {
            return hostHeaderPatterns.stream().anyMatch(p -> globMatches(p, host));
        }

        /**
         * ALB regex path conditions: the condition holds when any expression matches the whole
         * request path (not its query string). Expressions are compiled once per rule chain; one
         * that does not compile never matches.
         */
        private boolean matchesPathRegex(RuleCondition condition, String path) {
            List<Compiled> patterns = pathRegexes.computeIfAbsent(condition,
                    c -> compilePathRegexes(c.getPathPatternRegexValues()));
            return pathRegexMatches(patterns, path);
        }

        boolean matches(HttpServerRequest req) {
            if (rule.isDefault()) {
                return true;
            }
            for (RuleCondition condition : rule.getConditions()) {
                if (!matchesCondition(condition, req)) {
                    return false;
                }
            }
            return true;
        }

        private boolean matchesCondition(RuleCondition condition, HttpServerRequest req) {
            String field = condition.getField();
            if (field == null) {
                return true;
            }
            return switch (field) {
                case "host-header" -> {
                    List<String> patterns = condition.getHostHeaderValues().isEmpty()
                            ? condition.getValues()
                            : condition.getHostHeaderValues();
                    String host = RequestHost.of(req);
                    if (host != null && host.contains(":")) {
                        host = host.substring(0, host.indexOf(':'));
                    }
                    String effectiveHost = host;
                    yield patterns.stream().anyMatch(p -> globMatches(p, effectiveHost));
                }
                case "path-pattern" -> {
                    String path = req.path();
                    if (!condition.getPathPatternRegexValues().isEmpty()) {
                        yield matchesPathRegex(condition, path);
                    }
                    List<String> patterns = condition.getPathPatternValues().isEmpty()
                            ? condition.getValues()
                            : condition.getPathPatternValues();
                    yield patterns.stream().anyMatch(p -> globMatches(p, path));
                }
                case "http-header" -> {
                    String headerName = condition.getHttpHeaderName();
                    if (headerName == null) {
                        yield true;
                    }
                    String headerValue = req.getHeader(headerName);
                    yield condition.getHttpHeaderValues().stream().anyMatch(p -> globMatches(p, headerValue));
                }
                case "http-request-method" -> {
                    String method = req.method().name();
                    yield condition.getHttpMethodValues().stream()
                            .anyMatch(m -> m.equalsIgnoreCase(method));
                }
                case "query-string" -> {
                    String queryString = req.query();
                    Map<String, String> queryParams = parseQueryString(queryString);
                    yield condition.getQueryStringValues().stream().allMatch(pair -> {
                        String key = pair.getKey();
                        String valuePattern = pair.getValue();
                        if (key == null) {
                            return queryParams.values().stream().anyMatch(v -> globMatches(valuePattern, v));
                        }
                        String paramValue = queryParams.get(key);
                        return paramValue != null && globMatches(valuePattern, paramValue);
                    });
                }
                case "source-ip" -> true;
                default -> true;
            };
        }

        private Map<String, String> parseQueryString(String query) {
            Map<String, String> params = new LinkedHashMap<>();
            if (query == null || query.isEmpty()) {
                return params;
            }
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq >= 0) {
                    params.put(pair.substring(0, eq), pair.substring(eq + 1));
                } else {
                    params.put(pair, "");
                }
            }
            return params;
        }
    }
}
