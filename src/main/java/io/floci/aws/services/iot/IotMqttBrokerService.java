package io.floci.aws.services.iot;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.tls.ReloadingKeyManager;
import io.floci.aws.core.common.tls.SniHostNames;
import io.floci.aws.services.iam.IamAuthorizedActions.BrokerCheck;
import io.floci.aws.services.iot.model.IotRetainedMessage;
import io.floci.core.lifecycle.Resettable;
import io.netty.handler.codec.TooLongFrameException;
import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttProperties;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import io.quarkus.tls.CertificateUpdatedEvent;
import io.quarkus.tls.TlsConfiguration;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.quarkus.tls.runtime.config.TlsConfig;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.ClientAuth;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.SocketAddress;
import io.vertx.core.net.TrustOptions;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttServer;
import io.vertx.mqtt.MqttServerOptions;
import io.vertx.mqtt.MqttTopicSubscription;
import io.vertx.mqtt.MqttWill;
import io.vertx.mqtt.messages.MqttPublishMessage;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import io.vertx.mqtt.messages.MqttUnsubscribeMessage;
import io.vertx.mqtt.messages.codes.MqttDisconnectReasonCode;
import io.vertx.mqtt.messages.codes.MqttPubAckReasonCode;
import io.vertx.mqtt.messages.codes.MqttSubAckReasonCode;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLSession;
import javax.net.ssl.X509ExtendedTrustManager;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.regex.Pattern;

@ApplicationScoped
public class IotMqttBrokerService implements Resettable {

    private static final Logger LOG = Logger.getLogger(IotMqttBrokerService.class);

    /**
     * The TLS listener asks for a client certificate and lets the handshake complete with whichever
     * one is presented: AWS IoT trusts a device certificate because it is registered, not because
     * of its issuer, and that lookup happens on the CONNECT in {@link #handleEndpoint}, where a
     * certificate that is missing, unregistered, inactive or not allowed to connect is answered
     * with CONNACK not authorized.
     */
    static final X509ExtendedTrustManager ACCEPT_ANY_CLIENT_CERTIFICATE = new X509ExtendedTrustManager() {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) throws CertificateException {
            throw new CertificateException("server-side trust manager");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) throws CertificateException {
            throw new CertificateException("server-side trust manager");
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) throws CertificateException {
            throw new CertificateException("server-side trust manager");
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    };

    /** AWS IoT Core's MQTT payload quota; a larger PUBLISH disconnects the client unacknowledged. */
    private static final int MAX_PAYLOAD_SIZE = 128 * 1024;

    /** A shared subscription is {@code $share/<share name>/<topic filter>}. */
    private static final String SHARED_SUBSCRIPTION_PREFIX = "$share/";

    /** AWS IoT Core's limits on a shared subscription's share name and topic filter, in characters. */
    private static final int MAX_SHARE_NAME_LENGTH = 128;
    private static final int MAX_SHARED_TOPIC_FILTER_LENGTH = 256;

    /** AWS IoT Core's MQTT packet quota, counted as Netty's decoder counts: variable header plus payload. */
    private static final int MAX_PACKET_SIZE = 146 * 1024;

    /** The QoS value MQTT reserves; a CONNECT whose Will QoS is this value is malformed. */
    private static final int RESERVED_QOS = 3;

    /** AWS IoT Core's default persistent session expiry period quota, which also bounds an MQTT 5 Session Expiry Interval. */
    static final long PERSISTENT_SESSION_EXPIRY_SECONDS = 3600;

    private static final Pattern IPV4_LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    static final int MAX_PENDING_RULE_EVALUATIONS = 1_000;

    static final String CLIENT_INITIATED_DISCONNECT = "CLIENT_INITIATED_DISCONNECT";
    static final String CONNECTION_LOST = "CONNECTION_LOST";
    static final String MQTT_KEEP_ALIVE_TIMEOUT = "MQTT_KEEP_ALIVE_TIMEOUT";
    static final String PRESENCE_TOPIC_PREFIX = "$aws/events/presence/";
    static final String DUPLICATE_CLIENTID = "DUPLICATE_CLIENTID";
    static final String API_INITIATED_DISCONNECT = "API_INITIATED_DISCONNECT";
    private static final String CLIENT_ERROR = "CLIENT_ERROR";
    private static final String AUTH_ERROR = "AUTH_ERROR";
    private static final long KEEP_ALIVE_SLACK_NANOS = TimeUnit.MILLISECONDS.toNanos(250);

    private static final long RULES_RESETTING = 1;
    private static final long RULES_STOPPED = 2;
    private static final long RULE_STATE_STEP = 4;

    private final EmulatorConfig config;
    private final Vertx vertx;
    private final Instance<IotService> iotService;
    private final IotCustomAuthorizer customAuthorizer;
    private final TlsConfigurationRegistry tlsRegistry;
    private final LongSupplier nanoTime;
    final WorkerExecutor ruleWorker;
    private final Map<String, ClientSession> sessionsByClient = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Subscription>> subscriptionsByClient = new ConcurrentHashMap<>();
    private final Map<HistoryKey, StoredSession> storedSessions = new ConcurrentHashMap<>();
    /** Serializes admitting and ending sessions and the versionNumbers they take; never held across endpoint I/O. */
    private final Object sessionLock = new Object();
    /** The last lifecycle event versionNumber per client id; neither a state reset nor a broker restart clears it. */
    private final Map<String, Long> presenceVersions = new ConcurrentHashMap<>();
    /** How a client id's last session in an account and region ended, for fleet indexing; a state reset clears it. */
    private final Map<HistoryKey, Connectivity> lastDisconnects = new ConcurrentHashMap<>();
    private final AtomicInteger pendingRuleEvaluations = new AtomicInteger();
    private final AtomicBoolean ruleEvaluationsThrottled = new AtomicBoolean();
    /**
     * Rule admission in one value: the {@link #RULES_RESETTING} and {@link #RULES_STOPPED} bits suspend rules, and
     * every change also adds {@link #RULE_STATE_STEP}, so an evaluation runs its rules only while the state is still
     * the one it was admitted under.
     */
    private final AtomicLong ruleState = new AtomicLong();
    private final Map<SocketAddress, IotCustomAuthorizer.WebSocketUpgrade> webSocketUpgrades = new ConcurrentHashMap<>();
    private MqttServer server;
    private MqttServer tlsServer;
    private ReloadingKeyManager keyManager;

    @Inject
    public IotMqttBrokerService(EmulatorConfig config, Vertx vertx, Instance<IotService> iotService,
                                IotCustomAuthorizer customAuthorizer, TlsConfigurationRegistry tlsRegistry) {
        this(config, vertx, iotService, customAuthorizer, tlsRegistry, System::nanoTime);
    }

    IotMqttBrokerService(EmulatorConfig config, Vertx vertx, Instance<IotService> iotService,
                         IotCustomAuthorizer customAuthorizer, TlsConfigurationRegistry tlsRegistry, LongSupplier nanoTime) {
        this.config = config;
        this.vertx = vertx;
        this.iotService = iotService;
        this.customAuthorizer = customAuthorizer;
        this.tlsRegistry = tlsRegistry;
        this.nanoTime = nanoTime;
        this.ruleWorker = vertx.createSharedWorkerExecutor("floci-iot-mqtt-rules", 1);
    }

    void onStart(@Observes StartupEvent ignored) {
        if (!config.services().iot().enabled() || !config.services().iot().mqtt().enabled()) {
            LOG.info("IoT MQTT broker disabled by configuration");
            return;
        }
        if (!config.services().iot().mqtt().autoStart()) {
            LOG.info("IoT MQTT broker auto-start disabled by configuration");
            return;
        }
        startIfEnabled();
    }

    // Rules stop before EmulatorLifecycle's default-priority storage flush and shutdown. The blocking server close
    // stays at default priority, so this ordering does not move it ahead of the flush.
    void onShutdownStarted(@Observes @Priority(1000) ShutdownEvent ignored) {
        suspendRules(RULES_STOPPED);
    }

    void onStop(@Observes ShutdownEvent ignored) {
        stop();
    }

    /**
     * Emulator reset: rules still waiting are skipped, and publishes received until
     * {@link #afterReset()} run none, so none writes into the cleared state; one already running
     * finishes.
     */
    @Override
    public void beforeReset() {
        suspendRules(RULES_RESETTING);
    }

    /**
     * Rules run again for publishes received from now on, unless the broker is stopped. The state
     * moves on only if {@link #beforeReset()} suspended rules, so an evaluation queued before or
     * during the reset still skips its rules, and one waiting when a lone afterReset() runs does
     * not.
     */
    @Override
    public void afterReset() {
        resumeRules(RULES_RESETTING);
    }

    /**
     * The broker keeps nothing in Floci storage; a reset forgets how earlier sessions ended and
     * discards disconnected persistent sessions, and suspends rules in {@link #beforeReset()}.
     * Live sessions stay connected.
     */
    @Override
    public void clear() {
        synchronized (sessionLock) {
            lastDisconnects.clear();
            storedSessions.values().forEach(stored -> vertx.cancelTimer(stored.expiryTimer()));
            storedSessions.clear();
        }
    }

    synchronized void startIfEnabled() {
        if (!config.services().iot().enabled() || !config.services().iot().mqtt().enabled()) {
            return;
        }
        if (server != null) {
            return;
        }

        // Rules resume before either listener accepts a connection, so a shutdown starting during the listen
        // keeps them off, and a failed start suspends them again.
        resumeRules(RULES_STOPPED);
        MqttServer mqttServer = null;
        try {
            mqttServer = listen(new MqttServerOptions()
                    .setHost(config.services().iot().mqtt().host())
                    .setPort(config.services().iot().mqtt().port())
                    .setMaxMessageSize(MAX_PACKET_SIZE), "IoT MQTT broker", false);
            startTlsListener();
        } catch (RuntimeException e) {
            suspendRules(RULES_STOPPED);
            if (mqttServer != null) {
                mqttServer.close().toCompletionStage().toCompletableFuture().join();
            }
            throw e;
        }
        server = mqttServer;
    }

    /**
     * The MQTT over TLS listener, AWS IoT's 8883, sharing every handler with the plaintext one but
     * admitting only registered devices whose policies allow the connect. Its key material is the
     * TLS registry's default configuration, the same certificate the HTTPS endpoint presents. Not
     * opened when the port is 0 or TLS is off.
     */
    private void startTlsListener() {
        int tlsPort = config.services().iot().mqtt().tlsPort();
        if (tlsPort <= 0) {
            return;
        }
        if (!config.tls().enabled()) {
            LOG.infov("IoT MQTT TLS listener not started on port {0}: floci.tls.enabled is false", Integer.toString(tlsPort));
            return;
        }
        TlsConfiguration tls = tlsRegistry.getDefault().orElse(null);
        if (tls == null) {
            LOG.warnv("IoT MQTT TLS listener not started on port {0}: no default TLS configuration is registered",
                    Integer.toString(tlsPort));
            return;
        }
        ReloadingKeyManager manager = new ReloadingKeyManager(ReloadingKeyManager.keyManagerOf(vertx, tls.getKeyStoreOptions()));
        tlsServer = listen(new MqttServerOptions()
                .setHost(config.services().iot().mqtt().host())
                .setPort(tlsPort)
                .setMaxMessageSize(MAX_PACKET_SIZE)
                .setSsl(true)
                .setKeyCertOptions(KeyCertOptions.wrap(manager))
                .setTrustOptions(TrustOptions.wrap(ACCEPT_ANY_CLIENT_CERTIFICATE))
                .setClientAuth(ClientAuth.REQUEST), "IoT MQTT TLS broker", true);
        keyManager = manager;
    }

    private MqttServer listen(MqttServerOptions options, String name, boolean verifyDevice) {
        MqttServer mqttServer = MqttServer.create(vertx, options);
        mqttServer.endpointHandler(endpoint -> handleEndpoint(endpoint, verifyDevice));
        mqttServer.exceptionHandler(error -> LOG.warnv("{0} error: {1}", name, error.getMessage()));
        try {
            mqttServer.listen().toCompletionStage().toCompletableFuture().join();
        } catch (Exception e) {
            mqttServer.close().toCompletionStage().toCompletableFuture().join();
            throw new IllegalStateException("Failed to start " + name + " on port " + options.getPort(), e);
        }
        LOG.infov("{0} started on {1}:{2}", name, options.getHost(), Integer.toString(options.getPort()));
        return mqttServer;
    }

    /**
     * The HTTPS server switches to a reissued server certificate through this event (a hostname
     * learned by {@code TlsCertificateManager.ensureHost}, or a reload). The TLS listener follows
     * by handing its key manager the reloaded key store: the next handshake presents the new
     * certificate, established sessions keep theirs, and a failed reload keeps the previous one.
     */
    synchronized void onCertificateUpdated(@Observes CertificateUpdatedEvent event) {
        ReloadingKeyManager manager = keyManager;
        if (manager == null || !TlsConfig.DEFAULT_NAME.equalsIgnoreCase(event.name())) {
            return;
        }
        try {
            manager.reload(ReloadingKeyManager.keyManagerOf(vertx, event.tlsConfiguration().getKeyStoreOptions()));
            LOG.debug("IoT MQTT TLS broker serves the reloaded server certificate");
        } catch (Exception e) {
            LOG.warnv(e, "IoT MQTT TLS broker keeps its previous server certificate: {0}", e.getMessage());
        }
    }

    synchronized void stop() {
        suspendRules(RULES_STOPPED);
        MqttServer mqttServer = server;
        MqttServer mqttTlsServer = tlsServer;
        if (mqttServer == null && mqttTlsServer == null) {
            return;
        }
        server = null;
        tlsServer = null;
        keyManager = null;
        sessionsByClient.values().forEach(session -> {
            // Ended before the close, so a broker shutdown publishes neither the will nor a disconnected event.
            session.ended().set(true);
            closeEndpoint(session);
        });
        sessionsByClient.clear();
        subscriptionsByClient.clear();
        storedSessions.values().forEach(stored -> vertx.cancelTimer(stored.expiryTimer()));
        storedSessions.clear();
        if (mqttServer != null) {
            mqttServer.close().toCompletionStage().toCompletableFuture().join();
        }
        if (mqttTlsServer != null) {
            mqttTlsServer.close().toCompletionStage().toCompletableFuture().join();
        }
        LOG.info("IoT MQTT broker stopped");
    }

    private void suspendRules(long reason) {
        ruleState.updateAndGet(state -> (state | reason) + RULE_STATE_STEP);
    }

    private void resumeRules(long reason) {
        ruleState.updateAndGet(state -> (state & reason) == 0 ? state : (state & ~reason) + RULE_STATE_STEP);
    }

    /**
     * The WebSocket bridge's upgrades, keyed by the address its connection to the plaintext
     * listener comes from: put before the first frame is piped, taken by that connection's CONNECT,
     * dropped when the bridge session ends. A method, as the bridge holds a client proxy.
     */
    Map<SocketAddress, IotCustomAuthorizer.WebSocketUpgrade> webSocketUpgrades() {
        return webSocketUpgrades;
    }

    public synchronized boolean isRunning() {
        return server != null;
    }

    void publish(String topic, byte[] payload) {
        publish(topic, payload, 0);
    }

    void publish(String topic, byte[] payload, int qos) {
        fanOut(topic, payload, qos, MqttProperties.NO_PROPERTIES);
    }

    /**
     * Delivers {@code payload} at QoS 0 only to the live sessions of {@code accountId} in {@code region}, for a
     * message that carries one account's data, as a shadow reply does: AWS gives each account a broker of its own
     * in each region. A plaintext session counts in the default account and region.
     */
    void publishInAccount(String accountId, String region, String topic, byte[] payload) {
        // Fails closed: a message without an owner counts in the default account and region, never in all of them.
        String owner = accountId != null ? accountId : config.defaultAccountId();
        String ownerRegion = region != null ? region : config.defaultRegion();
        fanOut(topic, payload, 0, MqttProperties.NO_PROPERTIES, nanoTime.getAsLong(),
                session -> owner.equals(session.accountId()) && ownerRegion.equals(session.region()));
    }

    boolean disconnectClient(String clientId, boolean cleanSession) {
        return disconnectClient(clientId, cleanSession, false);
    }

    boolean disconnectClient(String clientId, boolean cleanSession, boolean preventWillMessage) {
        ClientSession session;
        synchronized (sessionLock) {
            session = sessionsByClient.get(clientId);
            if (session == null) {
                return false;
            }
            boolean sessionEnded = endSession(session, API_INITIATED_DISCONNECT, session.sessionExpirySeconds(), !preventWillMessage);
            if (!sessionEnded) {
                return false;
            }
            if (cleanSession) {
                discardStoredSession(session.historyKey());
                subscriptionsByClient.remove(clientId);
            }
        }
        closeEndpoint(session);
        return true;
    }

    // Vert.x MQTT reports an endpoint that is already closed with an IllegalStateException up to 4.x and an
    // IllegalArgumentException from 5.0.
    private static void closeEndpoint(ClientSession session) {
        try {
            session.endpoint().close();
        } catch (IllegalStateException | IllegalArgumentException e) {
            LOG.debugv("IoT MQTT client {0} was already closed", session.clientId());
        }
    }

    Optional<ConnectionInfo> getConnection(String clientId) {
        if (server == null) {
            return Optional.empty();
        }
        ClientSession session = sessionsByClient.get(clientId);
        if (session == null || !session.endpoint().isConnected()) {
            return Optional.empty();
        }
        return Optional.of(new ConnectionInfo(session.clientId(), session.sourceIp(), session.sourcePort()));
    }

    /**
     * A client id's connection as fleet indexing reports it in an account and region: its live
     * session, else how its last one ended. Empty when it has not connected there since the last
     * reset. A plaintext session counts in the default account and region, as the broker's shadow
     * topics do; a TLS session in its certificate's. Read under the session lock, so a session
     * being ended is never reported connected after its disconnect is recorded; the lock is never
     * held across endpoint calls, so liveness is the session's own ended flag.
     */
    Optional<Connectivity> connectivity(String accountId, String region, String clientId) {
        synchronized (sessionLock) {
            ClientSession session = sessionsByClient.get(clientId);
            if (session != null && !session.ended().get()
                    && accountId.equals(session.accountId()) && region.equals(session.region())) {
                return Optional.of(session.connected());
            }
            return Optional.ofNullable(lastDisconnects.get(new HistoryKey(accountId, region, clientId)));
        }
    }

    boolean hasSession(String accountId, String region, String clientId) {
        return getConnection(clientId).isPresent() || storedSessions.containsKey(new HistoryKey(accountId, region, clientId));
    }

    List<String> listSubscriptions(String accountId, String region, String clientId) {
        StoredSession stored = storedSessions.get(new HistoryKey(accountId, region, clientId));
        Map<String, Subscription> subscriptions = sessionsByClient.containsKey(clientId) || stored == null
                ? subscriptionsByClient.getOrDefault(clientId, Map.of())
                : stored.subscriptions();
        return subscriptions.keySet().stream()
                .sorted()
                .toList();
    }

    /**
     * On the TLS listener the CONNECT is admitted only for a presented certificate that IoT Core
     * has registered and whose attached policies allow {@code iot:Connect} for the client id;
     * anything else is answered with CONNACK not authorized (return code 5, reason code 0x87 on
     * MQTT 5) and never becomes a session, so a client already holding that client id keeps its
     * connection. The plaintext listener stays open to every client except one that names a custom
     * authorizer, see {@link #authorizeCustom}. A WebSocket client that names none goes through the
     * default authorizer unless its upgrade carries a SigV4 signature, which is not verified.
     * A will no client could publish, QoS above 1, a wildcard in its topic or a disallowed
     * {@code $} topic, is refused before any of this on either listener: MQTT 5 with AWS's
     * reason code, MQTT 3.1.1 closed without a CONNACK.
     */
    void handleEndpoint(MqttEndpoint endpoint, boolean verifyDevice) {
        long connectNanos = nanoTime.getAsLong();
        String clientId = endpoint.clientIdentifier();
        SocketAddress remoteAddress = endpoint.remoteAddress();
        Refusal refusal = willRefusal(endpoint.will());
        if (refusal != null) {
            LOG.debugv("IoT MQTT client {0} refused for its will: {1}", clientId, refusal);
            refuseConnect(endpoint, refusal);
            return;
        }
        String sourceIp = remoteAddress == null ? null : remoteAddress.host();
        int sourcePort = remoteAddress == null ? -1 : remoteAddress.port();
        IotService.RegisteredDevice device = null;
        IotService.ConnectionPolicies policies = null;
        if (verifyDevice) {
            device = admittedDevice(endpoint, clientId, sourceIp);
            if (device == null) {
                endpoint.reject(endpoint.protocolVersion() == 5
                        ? MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED_5
                        : MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED);
                return;
            }
            policies = iotService.get().devicePolicies(device, clientId, sourceIp, requestedServerName(endpoint.sslSession()));
        } else {
            IotCustomAuthorizer.WebSocketUpgrade upgrade = remoteAddress == null ? null : webSocketUpgrades.remove(remoteAddress);
            if (upgrade != null && upgrade.sourceIp() != null) {
                sourceIp = upgrade.sourceIp();
                sourcePort = upgrade.sourcePort();
            }
            String username = endpoint.auth() == null ? null : endpoint.auth().getUsername();
            String authorizerName = IotCustomAuthorizer.authorizerName(username, upgrade);
            if (authorizerName != null || (upgrade != null && !upgrade.isSigV4Signed())) {
                authorizeCustom(endpoint, authorizerName, upgrade, sourceIp, sourcePort, connectNanos);
                return;
            }
        }
        admit(endpoint, device, policies, sourceIp, sourcePort, connectNanos);
    }

    /**
     * A CONNECT through the named custom authorizer, or the default authorizer when
     * {@code authorizerName} is null, is admitted only when the authorizer's function allows it and
     * the policies it returns allow {@code iot:Connect} for the client id; with no default authorizer
     * set it is refused. Those policies then decide the session's publish, subscribe and receive.
     * The function runs off the event loop. A refusal closes an MQTT 3.1.1 connection without a
     * CONNACK and answers MQTT 5 with reason code 0x87, as AWS IoT does.
     */
    private void authorizeCustom(MqttEndpoint endpoint, String authorizerName, IotCustomAuthorizer.WebSocketUpgrade upgrade,
                                 String sourceIp, int sourcePort, long connectNanos) {
        String clientId = endpoint.clientIdentifier();
        String username = endpoint.auth() == null ? null : endpoint.auth().getUsername();
        String password = endpoint.auth() == null ? null : endpoint.auth().getPassword();
        String serverName = upgrade == null ? null : upgrade.serverName();
        AtomicBoolean closed = new AtomicBoolean();
        endpoint.closeHandler(ignored -> closed.set(true));
        vertx.executeBlocking(() -> {
            List<String> policies = customAuthorizer.connectPolicies(authorizerName, clientId, username, password, upgrade);
            return iotService.get().isConnectAllowedBy(policies, clientId, sourceIp, serverName) ? policies : null;
        }, false).onComplete(decision -> {
            if (closed.get()) {
                return;
            }
            if (decision.succeeded() && decision.result() != null) {
                admit(endpoint, null, iotService.get().authorizerPolicies(decision.result(), clientId, sourceIp, serverName),
                        sourceIp, sourcePort, connectNanos);
                return;
            }
            LOG.debugv("IoT MQTT client {0} refused by custom authorizer {1}: {2}", clientId,
                    authorizerName == null ? "(default)" : authorizerName,
                    decision.failed() ? decision.cause().getMessage() : "iot:Connect is not allowed");
            refuseConnect(endpoint, Refusal.NOT_AUTHORIZED);
        });
    }

    /**
     * {@code device} is the registered device a TLS client was admitted as, null otherwise; its
     * certificate id is the session's principal, and its account and region the session's.
     * {@code policies} decide the session's publish, subscribe and receive, null for a session that
     * went through no authorizer on the plaintext listener or the WebSocket bridge, which is
     * unrestricted. {@code clientIp} and {@code clientPort} are the address the client connected
     * from: the socket's, or for a WebSocket client the one the bridge recorded at the upgrade, as
     * the bridge's own socket is loopback. {@code connectNanos} is when the CONNECT arrived, which
     * the keep-alive runs from. A CONNECT without a clean session resumes the client id's
     * persistent session created in the same account and region over the same MQTT version: the
     * CONNACK reports it present and its stored messages follow, each only if its Message Expiry
     * Interval has not passed and the new session's policies allow {@code iot:Receive} on its
     * topic; any other CONNECT from that account and region discards it, and one from elsewhere
     * leaves it stored.
     * A will whose topic {@code policies} do not allow {@code iot:Publish} on refuses the CONNECT
     * first, so the client id's existing session stays.
     */
    private void admit(MqttEndpoint endpoint, IotService.RegisteredDevice device, IotService.ConnectionPolicies policies,
                       String clientIp, int clientPort, long connectNanos) {
        String clientId = endpoint.clientIdentifier();
        boolean cleanSession = endpoint.isCleanSession();
        int protocolVersion = endpoint.protocolVersion();
        if (!isWillAllowed(policies, endpoint.will(), clientId)) {
            refuseConnect(endpoint, Refusal.NOT_AUTHORIZED);
            return;
        }
        long requestedSessionExpiry = protocolVersion == 5
                ? sessionExpiryInterval(endpoint.connectProperties(), 0)
                : cleanSession ? 0 : PERSISTENT_SESSION_EXPIRY_SECONDS;
        long sessionExpirySeconds = Math.min(requestedSessionExpiry, PERSISTENT_SESSION_EXPIRY_SECONDS);
        String principal = device == null ? null : device.certificate().getCertificateId();
        ClientSession session;
        ClientSession replaced = null;
        boolean sessionPresent;
        synchronized (sessionLock) {
            long versionNumber = presenceVersions.merge(clientId, 0L, (last, unused) -> last + 1);
            session = new ClientSession(
                    clientId,
                    endpoint,
                    clientIp,
                    clientPort,
                    cleanSession,
                    protocolVersion,
                    sessionExpirySeconds,
                    UUID.randomUUID().toString(),
                    principal,
                    versionNumber,
                    new AtomicBoolean(),
                    new AtomicLong(connectNanos),
                    device == null ? config.defaultAccountId() : device.accountId(),
                    device == null ? config.defaultRegion() : device.region(),
                    System.currentTimeMillis(),
                    endpoint.keepAliveTimeSeconds(),
                    new AtomicInteger(),
                    policies);
            ClientSession previous = sessionsByClient.put(clientId, session);
            boolean takeover = previous != null && previous.endpoint() != endpoint;
            StoredSession stored = storedSessions.get(session.historyKey());
            sessionPresent = !cleanSession && (takeover
                    ? previous.sessionExpirySeconds() > 0 && previous.historyKey().equals(session.historyKey())
                            && sameMqttVersion(previous.protocolVersion(), protocolVersion)
                    : stored != null && sameMqttVersion(stored.protocolVersion(), protocolVersion));
            if (!sessionPresent) {
                discardStoredSession(session.historyKey());
                subscriptionsByClient.remove(clientId);
            } else if (!takeover) {
                subscriptionsByClient.put(clientId, stored.subscriptions());
            }
            if (takeover) {
                endSession(previous, DUPLICATE_CLIENTID);
                replaced = previous;
            }
        }
        if (replaced != null) {
            closeEndpoint(replaced);
        }

        try {
            endpoint.subscriptionAutoAck(false);
            endpoint.publishAutoAck(false);
            endpoint.exceptionHandler(error -> {
                LOG.warnv("IoT MQTT client {0} error: {1}", clientId, error.getMessage());
                if (error instanceof TooLongFrameException) {
                    endSession(session, CLIENT_ERROR);
                    endpoint.close();
                }
            });
            endpoint.subscribeHandler(message -> handleSubscribe(session, message));
            endpoint.unsubscribeHandler(message -> handleUnsubscribe(session, message));
            endpoint.publishHandler(message -> handlePublish(session, message));
            endpoint.pingHandler(ignored -> received(session));
            endpoint.publishAcknowledgeHandler(ignored -> received(session));
            endpoint.disconnectMessageHandler(message -> {
                long expirySeconds = session.sessionExpirySeconds() == 0 ? 0 : Math.min(PERSISTENT_SESSION_EXPIRY_SECONDS,
                        sessionExpiryInterval(message.properties(), session.sessionExpirySeconds()));
                boolean withWill = message.code() != MqttDisconnectReasonCode.NORMAL;
                endSession(session, CLIENT_INITIATED_DISCONNECT, expirySeconds, withWill);
            });
            endpoint.closeHandler(ignored -> endSession(session, keepAliveExpired(session) ? MQTT_KEEP_ALIVE_TIMEOUT : CONNECTION_LOST));
            MqttProperties connack = new MqttProperties();
            if (requestedSessionExpiry > sessionExpirySeconds) {
                connack.add(new MqttProperties.IntegerProperty(
                        MqttProperties.MqttPropertyType.SESSION_EXPIRY_INTERVAL.value(), (int) sessionExpirySeconds));
            }
            endpoint.accept(sessionPresent, connack);
            List<QueuedMessage> resumed = List.of();
            synchronized (sessionLock) {
                if (sessionsByClient.get(clientId) == session) {
                    StoredSession stored = discardStoredSession(session.historyKey());
                    resumed = stored == null ? List.of() : stored.queued();
                }
            }
            for (QueuedMessage message : resumed) {
                if (!isAllowed(session, BrokerCheck.DELIVERY, message.topic())) {
                    continue;
                }
                if (nanoTime.getAsLong() - message.receivedNanos() >= message.expiryNanos()) {
                    continue;
                }
                endpoint.publish(message.topic(), Buffer.buffer(message.payload()), MqttQoS.AT_LEAST_ONCE, false, false,
                        session.packetId(MqttQoS.AT_LEAST_ONCE), message.properties());
            }
        } catch (IllegalStateException | IllegalArgumentException e) {
            // Only another thread closes the endpoint here: a takeover, DeleteConnection or stop,
            // each of which has already ended the session, so its connected event pairs with that.
            LOG.debugv("IoT MQTT client {0} closed before it was accepted: {1}", clientId, e.getMessage());
        }
        if (principal != null) {
            LOG.debugv("IoT MQTT TLS client {0} admitted as {1}", clientId, principal);
        }
        publishPresence(session, "connected", null);
    }

    /** Why the will's QoS, topic or retain flag makes the broker refuse the CONNECT, or null if valid. */
    private static Refusal willRefusal(MqttWill will) {
        if (will == null || !will.isWillFlag()) {
            return null;
        }
        int qos = will.getWillQos();
        if (qos == MqttQoS.EXACTLY_ONCE.value()) {
            return Refusal.QOS_2_NOT_SUPPORTED;
        }
        if (qos == RESERVED_QOS) {
            return Refusal.MALFORMED_PACKET;
        }
        String topic = will.getWillTopic();
        // AWS IoT Core answers a wildcard as not authorized, even when the policies allow every topic.
        if (topic.contains("#") || topic.contains("+")) {
            return Refusal.NOT_AUTHORIZED;
        }
        if (topic.startsWith("$")) {
            if (will.isWillRetain()) {
                return Refusal.RETAIN_ON_RESERVED_TOPIC;
            }
            // AWS IoT Core accepts a will on a reserved topic only under $aws/things/ and $aws/rules/.
            if (!topic.startsWith("$aws/things/") && !topic.startsWith("$aws/rules/")) {
                return Refusal.RESERVED_TOPIC;
            }
        }
        return null;
    }

    /**
     * Whether the client's policies let it publish its will, and publish it retained where it is. A failure
     * while deciding refuses the client rather than leaving the CONNECT unanswered.
     */
    private boolean isWillAllowed(IotService.ConnectionPolicies policies, MqttWill will, String clientId) {
        if (policies == null || will == null || !will.isWillFlag()) {
            return true;
        }
        try {
            boolean allowed = mayPublish(will.isWillRetain(),
                    check -> iotService.get().isAllowed(policies, check, will.getWillTopic()));
            if (!allowed) {
                LOG.debugv("IoT MQTT client {0} refused: publishing its will is not allowed", clientId);
            }
            return allowed;
        } catch (RuntimeException e) {
            LOG.warnv(e, "IoT MQTT client {0} refused: will authorization failed: {1}", clientId, e.getMessage());
            return false;
        }
    }

    /** Whether a message, retained where {@code retain} is set, may be published, {@code allowed} deciding each check. */
    private static boolean mayPublish(boolean retain, Predicate<BrokerCheck> allowed) {
        return allowed.test(BrokerCheck.PUBLISH) && (!retain || allowed.test(BrokerCheck.RETAIN));
    }

    /** Answers a refused CONNECT as AWS IoT Core does: MQTT 3.1.1 is closed without a CONNACK. */
    private void refuseConnect(MqttEndpoint endpoint, Refusal refusal) {
        if (endpoint.protocolVersion() != 5) {
            endpoint.close();
            return;
        }
        endpoint.reject(refusal.code, refusal.reason("CONNACK"));
    }

    private static long sessionExpiryInterval(MqttProperties properties, long absent) {
        MqttProperties.MqttProperty<?> interval = properties == null ? null
                : properties.getProperty(MqttProperties.MqttPropertyType.SESSION_EXPIRY_INTERVAL.value());
        return interval == null ? absent : Integer.toUnsignedLong((Integer) interval.value());
    }

    /** AWS IoT resumes an MQTT 3 session only over MQTT 3, and an MQTT 5 session only over MQTT 5. */
    private static boolean sameMqttVersion(int stored, int connecting) {
        return (stored == 5) == (connecting == 5);
    }

    /**
     * The registered device behind the connection when it may connect, otherwise null.
     * A failure while deciding refuses the client rather than leaving the CONNECT unanswered. A
     * refusal is the client's own doing and reaches it as the CONNACK, so it is logged at debug
     * only: the CONNECT is reachable by anyone.
     */
    private IotService.RegisteredDevice admittedDevice(MqttEndpoint endpoint, String clientId, String sourceIp) {
        try {
            Optional<IotService.RegisteredDevice> device = presentedDevice(endpoint);
            if (device.isEmpty()) {
                LOG.debugv("IoT MQTT TLS client {0} refused: no registered certificate presented", clientId);
                return null;
            }
            String certificateId = device.get().certificate().getCertificateId();
            if (!iotService.get().isConnectAllowed(device.get(), clientId, sourceIp, requestedServerName(endpoint.sslSession()))) {
                LOG.debugv("IoT MQTT TLS client {0} refused: iot:Connect is not allowed for {1}", clientId, certificateId);
                return null;
            }
            return device.get();
        } catch (RuntimeException e) {
            LOG.warnv(e, "IoT MQTT TLS client {0} refused: device verification failed: {1}", clientId, e.getMessage());
            return null;
        }
    }

    /** The registered certificate behind the peer's leaf, if the client presented one at all. */
    private Optional<IotService.RegisteredDevice> presentedDevice(MqttEndpoint endpoint) {
        SSLSession session = endpoint.isSsl() ? endpoint.sslSession() : null;
        if (session == null) {
            return Optional.empty();
        }
        Certificate[] chain;
        try {
            chain = session.getPeerCertificates();
        } catch (SSLPeerUnverifiedException e) {
            LOG.debugv("IoT MQTT TLS client {0} presented no certificate", endpoint.clientIdentifier());
            return Optional.empty();
        }
        if (chain.length == 0 || !(chain[0] instanceof X509Certificate leaf)) {
            return Optional.empty();
        }
        return iotService.get().findRegisteredCertificate(leaf);
    }

    /**
     * The server name the client sent in the handshake, which AWS IoT exposes as
     * {@code iot:DomainName}. An address literal is not a domain name: some clients send the
     * host they dialled as SNI even when it is an IP.
     */
    static String requestedServerName(SSLSession sslSession) {
        String name = SniHostNames.requested(sslSession);
        return name == null || isAddressLiteral(name) ? null : name;
    }

    /** An IPv4 dotted quad, or anything carrying a colon, which only an IPv6 literal does. */
    static boolean isAddressLiteral(String name) {
        return name.indexOf(':') >= 0 || IPV4_LITERAL.matcher(name).matches();
    }

    private void handleSubscribe(ClientSession session, MqttSubscribeMessage message) {
        received(session);
        List<MqttSubAckReasonCode> reasonCodes = new ArrayList<>();
        List<Subscription> accepted = new ArrayList<>();

        for (MqttTopicSubscription requested : message.topicSubscriptions()) {
            String topicFilter = requested.topicName();
            MqttQoS qos = requested.qualityOfService();
            if (!isValidTopicFilter(topicFilter) || qos == MqttQoS.EXACTLY_ONCE) {
                reasonCodes.add(MqttSubAckReasonCode.qosGranted(MqttQoS.FAILURE));
                continue;
            }
            if (!isSubscribeAllowed(session, topicFilter)) {
                if (session.endpoint().protocolVersion() != 5) {
                    endSession(session, AUTH_ERROR);
                    session.endpoint().close();
                    return;
                }
                reasonCodes.add(MqttSubAckReasonCode.NOT_AUTHORIZED);
                continue;
            }

            int granted = qos == MqttQoS.AT_LEAST_ONCE ? 1 : 0;
            accepted.add(new Subscription(topicFilter, granted));
            reasonCodes.add(MqttSubAckReasonCode.qosGranted(MqttQoS.valueOf(granted)));
        }
        synchronized (sessionLock) {
            // An ended session no longer owns its client id's subscriptions; a newer connection may.
            if (session.ended().get()) {
                return;
            }
            Map<String, Subscription> clientSubscriptions = subscriptionsByClient.computeIfAbsent(
                    session.clientId(), ignored -> new ConcurrentHashMap<>());
            for (Subscription subscription : accepted) {
                clientSubscriptions.put(subscription.topicFilter(), subscription);
            }
        }

        session.endpoint().subscribeAcknowledge(message.messageId(), reasonCodes, MqttProperties.NO_PROPERTIES);
        deliverRetained(session, accepted);
    }

    /**
     * AWS does not document which resource it checks for a shared subscription, so one is allowed only
     * when both {@code topicfilter/$share/<name>/<filter>} and {@code topicfilter/<filter>} are: a deny on
     * the plain filter cannot be sidestepped through {@code $share/}.
     */
    private boolean isSubscribeAllowed(ClientSession session, String topicFilter) {
        boolean allowed = isAllowed(session, BrokerCheck.SUBSCRIBE, topicFilter);
        if (!allowed || !topicFilter.startsWith(SHARED_SUBSCRIPTION_PREFIX)) {
            return allowed;
        }
        return isAllowed(session, BrokerCheck.SUBSCRIBE, sharedTopicFilter(topicFilter));
    }

    /** The topic filter of a {@code $share/<name>/<filter>} subscription. */
    private static String sharedTopicFilter(String topicFilter) {
        int shareNameEnd = topicFilter.indexOf('/', SHARED_SUBSCRIPTION_PREFIX.length());
        return topicFilter.substring(shareNameEnd + 1);
    }

    private void handleUnsubscribe(ClientSession session, MqttUnsubscribeMessage message) {
        received(session);
        synchronized (sessionLock) {
            if (session.ended().get()) {
                return;
            }
            Map<String, Subscription> clientSubscriptions = subscriptionsByClient.get(session.clientId());
            if (clientSubscriptions != null) {
                for (String topic : message.topics()) {
                    clientSubscriptions.remove(topic);
                }
                if (clientSubscriptions.isEmpty()) {
                    subscriptionsByClient.remove(session.clientId(), clientSubscriptions);
                }
            }
        }
        session.endpoint().unsubscribeAcknowledge(message.messageId());
    }

    private void handlePublish(ClientSession session, MqttPublishMessage message) {
        long receivedNanos = received(session);
        if (message.payload().length() > MAX_PAYLOAD_SIZE) {
            LOG.debugv("IoT MQTT client {0} disconnected: {1} byte payload on {2} exceeds the AWS limit",
                    session.clientId(), Integer.toString(message.payload().length()), message.topicName());
            endSession(session, CLIENT_ERROR);
            session.endpoint().close();
            return;
        }
        byte[] payload = message.payload().getBytes();
        if (message.qosLevel() == MqttQoS.EXACTLY_ONCE) {
            endSession(session, CLIENT_ERROR);
            session.endpoint().close();
            return;
        }
        String topic = message.topicName();
        if (!mayPublish(message.isRetain(), check -> isAllowed(session, check, topic))) {
            refusePublish(session, message);
            return;
        }
        if (message.qosLevel() == MqttQoS.AT_LEAST_ONCE) {
            session.endpoint().publishAcknowledge(message.messageId());
        }

        if (topic.startsWith("$aws/")) {
            iotService.get().handleReservedMqttPublish(topic, payload, session.accountId(), session.region(),
                    rules -> evaluateRulesOnWorker(topic, rules));
            return;
        }

        iotService.get().publish(topic, payload, message.isRetain(), message.qosLevel().value(), null,
                session.clientId(), rules -> evaluateRulesOnWorker(topic, rules));
        fanOut(topic, payload, message.qosLevel().value(), message.properties(), receivedNanos, ignored -> true);
    }

    private void refusePublish(ClientSession session, MqttPublishMessage message) {
        if (session.endpoint().protocolVersion() == 5 && message.qosLevel() == MqttQoS.AT_LEAST_ONCE) {
            session.endpoint().publishAcknowledge(message.messageId(), MqttPubAckReasonCode.NOT_AUTHORIZED, MqttProperties.NO_PROPERTIES);
            return;
        }
        endSession(session, AUTH_ERROR);
        if (session.endpoint().protocolVersion() == 5) {
            session.endpoint().disconnect(MqttDisconnectReasonCode.NOT_AUTHORIZED, Refusal.NOT_AUTHORIZED.reason("DISCONNECT"));
            return;
        }
        session.endpoint().close();
    }

    private boolean isAllowed(ClientSession session, BrokerCheck check, String name) {
        return session.policies() == null || iotService.get().isAllowed(session.policies(), check, name);
    }

    /** A publish's user properties in the order sent, which AWS IoT forwards unchanged to an MQTT 5 subscriber. */
    private static MqttProperties userProperties(MqttProperties received) {
        MqttProperties forwarded = new MqttProperties();
        received.getProperties(MqttProperties.MqttPropertyType.USER_PROPERTY.value()).forEach(forwarded::add);
        return forwarded;
    }

    /** A publish's Message Expiry Interval in nanoseconds, at least one second, or {@link Long#MAX_VALUE} if absent. */
    private static long messageExpiryNanos(MqttProperties received) {
        MqttProperties.MqttProperty<?> interval = received.getProperty(
                MqttProperties.MqttPropertyType.PUBLICATION_EXPIRY_INTERVAL.value());
        return interval == null ? Long.MAX_VALUE
                : TimeUnit.SECONDS.toNanos(Math.max(1L, Integer.toUnsignedLong((Integer) interval.value())));
    }

    /**
     * Runs a publish's topic rules on the broker's own single-thread worker, one publish at a time
     * in the order they were submitted, so a rule action that blocks holds neither an event loop
     * nor another service's blocking tasks, though it delays the rules of later publishes. At most
     * {@link #MAX_PENDING_RULE_EVALUATIONS} evaluations are pending, running or waiting; beyond
     * that a publish's rules are skipped. A reset or a stop skips the rules of publishes still
     * waiting, and a publish received during the reset or while the broker is stopped never runs
     * its rules.
     */
    void evaluateRulesOnWorker(String topic, Runnable rules) {
        evaluateRulesOnWorker(topic, rules, ruleState.get());
    }

    void evaluateRulesOnWorker(String topic, Runnable rules, long admitted) {
        if ((admitted & (RULES_RESETTING | RULES_STOPPED)) != 0) {
            return;
        }
        // ponytail: beyond the bound a publish's rules are skipped rather than applying backpressure, since QoS 0 has no PUBACK to withhold.
        if (pendingRuleEvaluations.incrementAndGet() > MAX_PENDING_RULE_EVALUATIONS) {
            pendingRuleEvaluations.decrementAndGet();
            if (ruleEvaluationsThrottled.compareAndSet(false, true)) {
                LOG.warnv("IoT rule evaluation for topic {0} is skipped because {1} evaluations are already pending; later skips are not logged until the backlog drains",
                        topic, Integer.toString(MAX_PENDING_RULE_EVALUATIONS));
            }
            return;
        }
        AtomicBoolean released = new AtomicBoolean();
        try {
            ruleWorker.executeBlocking(() -> {
                try {
                    if (ruleState.get() == admitted) {
                        rules.run();
                    }
                    return null;
                } finally {
                    releaseRuleEvaluation(released);
                }
            }, false).onComplete(result -> {
                releaseRuleEvaluation(released);
                if (result.failed()) {
                    LOG.warnv(result.cause(), "IoT rule evaluation for topic {0} failed", topic);
                }
            });
        } catch (RuntimeException dispatchFailure) {
            releaseRuleEvaluation(released);
            throw dispatchFailure;
        }
    }

    private void releaseRuleEvaluation(AtomicBoolean released) {
        if (released.compareAndSet(false, true) && pendingRuleEvaluations.decrementAndGet() == 0) {
            ruleEvaluationsThrottled.set(false);
        }
    }

    /**
     * Delivers a live copy, RETAIN 0 as on AWS, to each subscriber with a matching subscription,
     * unless the subscriber's policies deny {@code iot:Receive} on {@code topic}, at the lower of
     * {@code qos} and the highest QoS among its matching subscriptions. Only the user properties
     * of {@code properties} are forwarded, and Netty encodes them only for an MQTT 5 subscriber.
     * A QoS 1 publish matching a QoS 1 subscription of a disconnected persistent session is stored
     * for it instead, and its Message Expiry Interval and {@code iot:Receive} are checked when it
     * is delivered on the reconnect. Each shared subscription group with a matching filter gets
     * one copy, sent to a connected member chosen at random as AWS IoT chooses; a group with no
     * connected member gets nothing.
     */
    private void fanOut(String topic, byte[] payload, int qos, MqttProperties properties) {
        fanOut(topic, payload, qos, properties, nanoTime.getAsLong(), session -> true);
    }

    private void fanOut(String topic, byte[] payload, int qos, MqttProperties properties,
                        long receivedNanos, Predicate<ClientSession> audience) {
        byte[] safePayload = payload == null ? new byte[0] : payload.clone();
        MqttProperties forwarded = userProperties(properties);
        if (qos > 0) {
            long expiryNanos = messageExpiryNanos(properties);
            storedSessions.forEach((key, stored) -> {
                if (grantedQos(stored.subscriptions().values(), topic) < 1) {
                    return;
                }
                synchronized (sessionLock) {
                    if (storedSessions.get(key) == stored) {
                        stored.queued().add(new QueuedMessage(topic, safePayload, forwarded, receivedNanos, expiryNanos));
                    }
                }
            });
        }
        Map<String, List<SharedMember>> sharedGroups = new HashMap<>();
        for (ClientSession session : sessionsByClient.values()) {
            Map<String, Subscription> subscriptions = subscriptionsByClient.get(session.clientId());
            if (subscriptions == null || !session.endpoint().isConnected() || !audience.test(session)) {
                continue;
            }
            int granted = grantedQos(subscriptions.values(), topic);
            List<Subscription> shared = subscriptions.values().stream()
                    .filter(subscription -> subscription.isShared() && topicMatches(subscription.sharedTopicFilter(), topic))
                    .toList();
            if ((granted < 0 && shared.isEmpty()) || !isAllowed(session, BrokerCheck.DELIVERY, topic)) {
                continue;
            }
            if (granted >= 0) {
                publishLive(session, topic, safePayload, MqttQoS.valueOf(Math.min(qos, granted)), forwarded);
            }
            for (Subscription subscription : shared) {
                sharedGroups.computeIfAbsent(subscription.sharedGroup(), ignored -> new ArrayList<>())
                        .add(new SharedMember(session, subscription.qos()));
            }
        }
        for (List<SharedMember> members : sharedGroups.values()) {
            SharedMember chosen = members.get(ThreadLocalRandom.current().nextInt(members.size()));
            publishLive(chosen.session(), topic, safePayload, MqttQoS.valueOf(Math.min(qos, chosen.qos())), forwarded);
        }
    }

    private void publishLive(ClientSession session, String topic, byte[] payload, MqttQoS delivered,
                             MqttProperties properties) {
        try {
            session.endpoint().publish(topic, Buffer.buffer(payload), delivered, false, false, session.packetId(delivered),
                    properties);
        } catch (IllegalStateException | IllegalArgumentException e) {
            LOG.debugv("IoT MQTT client {0} closed before the publish on {1} reached it", session.clientId(), topic);
        }
    }

    /**
     * The highest QoS among the non-shared subscriptions matching {@code topic}, or -1 when none
     * does. Shared subscriptions are left out: they get no retained messages and no stored copies.
     */
    private int grantedQos(Collection<Subscription> subscriptions, String topic) {
        return subscriptions.stream()
                .filter(subscription -> !subscription.isShared() && topicMatches(subscription.topicFilter(), topic))
                .mapToInt(Subscription::qos)
                .max()
                .orElse(-1);
    }

    private void deliverRetained(ClientSession session, List<Subscription> subscriptions) {
        if (subscriptions.isEmpty()) {
            return;
        }
        Set<String> deliveredTopics = new HashSet<>();
        for (IotRetainedMessage retained : iotService.get().listRetainedMessages(null, null).items()) {
            if (!deliveredTopics.add(retained.getTopic())) {
                continue;
            }
            int granted = grantedQos(subscriptions, retained.getTopic());
            if (granted < 0 || !isAllowed(session, BrokerCheck.DELIVERY, retained.getTopic())) {
                continue;
            }
            byte[] payload = Base64.getDecoder().decode(retained.getPayload());
            // Publish kept a qos outside 0 and 1 as sent before it refused one, so a stored message may carry one.
            MqttQoS delivered = MqttQoS.valueOf(Math.clamp(retained.getQos(), 0, granted));
            session.endpoint().publish(retained.getTopic(), Buffer.buffer(payload), delivered, false, true, session.packetId(delivered));
        }
    }

    /**
     * Ends the session once: the first reason reported wins, and only that one publishes the
     * disconnected event, records how the session ended for fleet indexing, and gets true. The
     * versionNumber counts up only while the session is still the client id's current one, so a
     * session replaced by a newer connection leaves it alone. A current session with a session
     * expiry is stored for its reconnect with its subscriptions; one without drops them.
     * The will is published as well, except after an MQTT 3.1.1 DISCONNECT, an MQTT 5 DISCONNECT
     * with reason code 0x00 or a DeleteConnection that sets preventWillMessage.
     */
    private boolean endSession(ClientSession session, String reason) {
        return endSession(session, reason, session.sessionExpirySeconds(), true);
    }

    private boolean endSession(ClientSession session, String reason, long sessionExpirySeconds, boolean withWill) {
        synchronized (sessionLock) {
            if (!session.ended().compareAndSet(false, true)) {
                return false;
            }
            lastDisconnects.put(session.historyKey(), session.disconnected(reason));
            if (sessionsByClient.remove(session.clientId(), session)) {
                presenceVersions.computeIfPresent(session.clientId(), (id, version) -> version + 1);
                if (sessionExpirySeconds > 0) {
                    store(session, sessionExpirySeconds);
                } else {
                    discardStoredSession(session.historyKey());
                }
            }
            if (sessionExpirySeconds == 0) {
                subscriptionsByClient.remove(session.clientId());
            }
            if (withWill) {
                publishWill(session);
            }
            publishPresence(session, "disconnected", reason);
            return true;
        }
    }

    private void store(ClientSession session, long sessionExpirySeconds) {
        HistoryKey key = session.historyKey();
        StoredSession unresumed = discardStoredSession(key);
        long expiryTimer = vertx.setTimer(TimeUnit.SECONDS.toMillis(sessionExpirySeconds), timer -> {
            synchronized (sessionLock) {
                StoredSession stored = storedSessions.get(key);
                ClientSession live = sessionsByClient.get(key.clientId());
                if (stored != null && stored.expiryTimer() == timer && (live == null || !live.historyKey().equals(key))) {
                    storedSessions.remove(key);
                }
            }
        });
        Map<String, Subscription> subscriptions = subscriptionsByClient.remove(key.clientId());
        storedSessions.put(key, new StoredSession(session.protocolVersion(),
                subscriptions == null ? new ConcurrentHashMap<>() : subscriptions,
                unresumed == null ? new ArrayList<>() : unresumed.queued(), expiryTimer));
    }

    private StoredSession discardStoredSession(HistoryKey key) {
        StoredSession stored = storedSessions.remove(key);
        if (stored != null) {
            vertx.cancelTimer(stored.expiryTimer());
        }
        return stored;
    }

    private void publishWill(ClientSession session) {
        MqttWill will = session.endpoint().will();
        if (will == null || !will.isWillFlag()) {
            return;
        }
        long endedNanos = nanoTime.getAsLong();
        long admitted = ruleState.get();
        vertx.runOnContext(ignored -> {
            if ((admitted & (RULES_RESETTING | RULES_STOPPED)) != 0 || ruleState.get() != admitted) {
                return;
            }
            String topic = will.getWillTopic();
            byte[] payload = will.getWillMessageBytes();
            // The Device Shadow service ignores a will, but subscribers and topic rules still receive it.
            iotService.get().publish(topic, payload, will.isWillRetain(), will.getWillQos(), null,
                    session.clientId(), rules -> evaluateRulesOnWorker(topic, rules, admitted));
            fanOut(topic, payload, will.getWillQos(), will.getWillProperties(), endedNanos, subscriber -> true);
        });
    }

    /**
     * Publishes the AWS lifecycle event of a session the way a client publish goes: recorded, run
     * through every region's topic rules on the rule worker, then fanned out to subscribers. A
     * client id holding {@code #} or {@code +} gets none, as on AWS: its topic would not be valid.
     */
    private void publishPresence(ClientSession session, String eventType, String disconnectReason) {
        if (session.clientId().contains("#") || session.clientId().contains("+")) {
            return;
        }
        String topic = PRESENCE_TOPIC_PREFIX + eventType + "/" + session.clientId();
        ObjectNode event = JsonNodeFactory.instance.objectNode();
        event.put("clientId", session.clientId());
        event.put("timestamp", System.currentTimeMillis());
        event.put("eventType", eventType);
        event.put("sessionIdentifier", session.sessionIdentifier());
        if (session.principalIdentifier() != null) {
            event.put("principalIdentifier", session.principalIdentifier());
        }
        event.put("versionNumber", session.versionNumber());
        if (disconnectReason == null) {
            if (session.sourceIp() != null) {
                event.put("ipAddress", session.sourceIp());
            }
        } else {
            event.put("clientInitiatedDisconnect", CLIENT_INITIATED_DISCONNECT.equals(disconnectReason));
            event.put("disconnectReason", disconnectReason);
        }
        byte[] payload = event.toString().getBytes(StandardCharsets.UTF_8);
        // Vert.x runs an endpoint callback holding that endpoint's monitor and the fan-out takes each subscriber's,
        // so the event is published once the callback returns; events scheduled from one thread keep their order.
        // Its rules are admitted under the rule state at the time of the event.
        long admitted = ruleState.get();
        vertx.runOnContext(ignored -> {
            iotService.get().publish(topic, payload, false, 0, null, session.clientId(),
                    rules -> evaluateRulesOnWorker(topic, rules, admitted));
            fanOut(topic, payload, 0, MqttProperties.NO_PROPERTIES);
        });
    }

    private boolean isValidTopicFilter(String topicFilter) {
        if (topicFilter == null || topicFilter.isBlank()) {
            return false;
        }
        if (topicFilter.startsWith(SHARED_SUBSCRIPTION_PREFIX)) {
            return isValidSharedTopicFilter(topicFilter.substring(SHARED_SUBSCRIPTION_PREFIX.length()));
        }
        String[] levels = topicFilter.split("/", -1);
        for (int i = 0; i < levels.length; i++) {
            String level = levels[i];
            if (level.contains("#") && (!"#".equals(level) || i != levels.length - 1)) {
                return false;
            }
            if (level.contains("+") && !"+".equals(level)) {
                return false;
            }
        }
        return true;
    }

    /** {@code group} is a shared subscription after {@code $share/}: its share name, a slash, and its topic filter. */
    private boolean isValidSharedTopicFilter(String group) {
        int slash = group.indexOf('/');
        if (slash <= 0) {
            return false;
        }
        String shareName = group.substring(0, slash);
        String topicFilter = group.substring(slash + 1);
        if (shareName.contains("+") || shareName.contains("#")
                || shareName.codePointCount(0, shareName.length()) > MAX_SHARE_NAME_LENGTH
                || topicFilter.codePointCount(0, topicFilter.length()) > MAX_SHARED_TOPIC_FILTER_LENGTH) {
            return false;
        }
        return isValidTopicFilter(topicFilter);
    }

    private boolean topicMatches(String topicFilter, String topic) {
        if (topicFilter.equals(topic)) {
            return true;
        }
        String[] filterLevels = topicFilter.split("/", -1);
        // Measured on AWS IoT: a wildcard first level matches the $aws/things shadow topics but not the lifecycle topics.
        if (topic.startsWith(PRESENCE_TOPIC_PREFIX) && ("#".equals(filterLevels[0]) || "+".equals(filterLevels[0]))) {
            return false;
        }
        String[] topicLevels = topic.split("/", -1);
        for (int i = 0; i < filterLevels.length; i++) {
            String filterLevel = filterLevels[i];
            if ("#".equals(filterLevel)) {
                return i == filterLevels.length - 1;
            }
            if (i >= topicLevels.length) {
                return false;
            }
            if (!"+".equals(filterLevel) && !filterLevel.equals(topicLevels[i])) {
                return false;
            }
        }
        return filterLevels.length == topicLevels.length;
    }

    private long received(ClientSession session) {
        long receivedNanos = nanoTime.getAsLong();
        session.lastPacketNanos().set(receivedNanos);
        return receivedNanos;
    }

    private boolean keepAliveExpired(ClientSession session) {
        int keepAlive = session.endpoint().keepAliveTimeSeconds();
        // Vert.x closes a client silent for ceil(1.5 * keep-alive) seconds since Netty's last read.
        // Every packet is stamped here before Netty stamps it, the CONNECT microseconds after.
        long timeout = TimeUnit.SECONDS.toNanos((long) Math.ceil(keepAlive * 1.5)) - KEEP_ALIVE_SLACK_NANOS;
        return keepAlive > 0 && nanoTime.getAsLong() - session.lastPacketNanos().get() >= timeout;
    }

    private record ClientSession(
            String clientId,
            MqttEndpoint endpoint,
            String sourceIp,
            int sourcePort,
            boolean cleanSession,
            int protocolVersion,
            long sessionExpirySeconds,
            String sessionIdentifier,
            String principalIdentifier,
            long versionNumber,
            AtomicBoolean ended,
            AtomicLong lastPacketNanos,
            String accountId,
            String region,
            long connectedAt,
            int keepAliveDuration,
            AtomicInteger packetIds,
            IotService.ConnectionPolicies policies) {

        /**
         * The packet identifier of a copy sent at {@code qos}: none at QoS 0, otherwise the session's
         * next, from 1 to 65535. Vert.x draws its own from an unsynchronized counter, which two threads
         * fanning out to the same client race on.
         */
        int packetId(MqttQoS qos) {
            // ponytail: no in-flight tracking, so an identifier repeats after 65535 QoS 1 copies to one client; track until PUBACK if Floci ever redelivers.
            return qos == MqttQoS.AT_MOST_ONCE ? 0 : packetIds.updateAndGet(id -> id % 65535 + 1);
        }

        HistoryKey historyKey() {
            return new HistoryKey(accountId, region, clientId);
        }

        Connectivity connected() {
            return new Connectivity(true, connectedAt, null, keepAliveDuration, cleanSession);
        }

        Connectivity disconnected(String reason) {
            return new Connectivity(false, System.currentTimeMillis(), reason, keepAliveDuration, cleanSession);
        }
    }

    /** An answer AWS IoT Core gives a client it refuses: the MQTT 5 CONNACK reason code and the reason text. */
    private enum Refusal {
        NOT_AUTHORIZED(MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED_5,
                "Client is not authenticated/authorized to send the message"),
        QOS_2_NOT_SUPPORTED(MqttConnectReturnCode.CONNECTION_REFUSED_QOS_NOT_SUPPORTED, "QOS 2 is not supported"),
        MALFORMED_PACKET(MqttConnectReturnCode.CONNECTION_REFUSED_MALFORMED_PACKET, "Packet is malformed"),
        RETAIN_ON_RESERVED_TOPIC(MqttConnectReturnCode.CONNECTION_REFUSED_UNSPECIFIED_ERROR,
                "The retain parameter can't be true when publishing to a reserved topic."),
        RESERVED_TOPIC(MqttConnectReturnCode.CONNECTION_REFUSED_TOPIC_NAME_INVALID, "Topic can't start with $");

        private final MqttConnectReturnCode code;
        private final String text;

        Refusal(MqttConnectReturnCode code, String text) {
            this.code = code;
            this.text = text;
        }

        /** The reason string as AWS IoT Core forms it: the answering packet, the text and a request id. */
        MqttProperties reason(String packet) {
            MqttProperties properties = new MqttProperties();
            properties.add(new MqttProperties.StringProperty(MqttProperties.MqttPropertyType.REASON_STRING.value(),
                    packet + ":" + text + ":" + UUID.randomUUID()));
            return properties;
        }
    }

    private record HistoryKey(String accountId, String region, String clientId) {
    }

    private record Subscription(String topicFilter, int qos) {

        boolean isShared() {
            return topicFilter.startsWith(SHARED_SUBSCRIPTION_PREFIX);
        }

        /** The share name and topic filter, which together name the group the subscription joins. */
        String sharedGroup() {
            return topicFilter.substring(SHARED_SUBSCRIPTION_PREFIX.length());
        }

        String sharedTopicFilter() {
            return IotMqttBrokerService.sharedTopicFilter(topicFilter);
        }
    }

    private record SharedMember(ClientSession session, int qos) {
    }

    /** A disconnected persistent session; its queue is only touched under the session lock. */
    private record StoredSession(int protocolVersion, Map<String, Subscription> subscriptions, List<QueuedMessage> queued,
                                 long expiryTimer) {
    }

    private record QueuedMessage(String topic, byte[] payload, MqttProperties properties, long receivedNanos,
                                 long expiryNanos) {
    }

    record ConnectionInfo(String clientId, String address, int port) {
    }

    /** Timestamps are epoch milliseconds: the connect while connected, the disconnect after. */
    record Connectivity(boolean connected, long timestamp, String disconnectReason, int keepAliveDuration,
                        boolean cleanSession) {
    }
}
