package io.floci.aws.services.iot;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.tls.TlsKeyAlgorithm;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbItemAccess;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.iam.IamAuthorizedActions.BrokerCheck;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.IotWebSocketSigV4;
import io.floci.aws.testing.MqttPackets;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.TcpListenerProbe;
import io.floci.aws.testing.ThreadStates;
import io.floci.aws.testutil.FreePorts;
import io.netty.handler.codec.mqtt.MqttConnectReturnCode;
import io.netty.handler.codec.mqtt.MqttProperties;
import io.netty.handler.codec.mqtt.MqttQoS;
import io.quarkus.tls.CertificateUpdatedEvent;
import io.quarkus.tls.TlsConfiguration;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.quarkus.tls.runtime.config.TlsConfig;
import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.KeyCertOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.SocketAddress;
import io.vertx.mqtt.MqttEndpoint;
import io.vertx.mqtt.MqttTopicSubscription;
import io.vertx.mqtt.MqttWill;
import io.vertx.mqtt.messages.MqttDisconnectMessage;
import io.vertx.mqtt.messages.MqttPublishMessage;
import io.vertx.mqtt.messages.MqttSubscribeMessage;
import io.vertx.mqtt.messages.MqttUnsubscribeMessage;
import io.vertx.mqtt.messages.codes.MqttDisconnectReasonCode;
import io.vertx.mqtt.messages.codes.MqttSubAckReasonCode;
import jakarta.enterprise.inject.Instance;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.AdditionalAnswers;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLSession;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The MQTT over TLS listener against a real Vert.x and a mocked TLS registry: what it serves,
 * when it is not opened, how a bind failure is reported, and how a reloaded server certificate
 * reaches the next handshake without a restart. Also that a publish's topic rules run on the
 * broker's own single-thread worker, off the event loop, and the AWS lifecycle events of a session.
 */
@ResourceLock(ParallelLocks.PORTS)
class IotMqttBrokerServiceTest {
    private static final int BIND_ATTEMPTS = 3;


    private static final CertificateGenerator GENERATOR = new CertificateGenerator();
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * AWS IoT's default security policy, IoTSecurityPolicy_TLS13_1_2_2022_10, in JSSE names: the
     * TLS 1.3 suites and the RSA-authenticated TLS 1.2 suites it lists (transport-security page).
     */
    private static final Set<String> AWS_TLS13_SUITES = Set.of(
            "TLS_AES_128_GCM_SHA256", "TLS_AES_256_GCM_SHA384", "TLS_CHACHA20_POLY1305_SHA256");
    private static final Set<String> AWS_TLS12_RSA_SUITES = Set.of(
            "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256", "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA256",
            "TLS_ECDHE_RSA_WITH_AES_128_CBC_SHA", "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
            "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA384", "TLS_ECDHE_RSA_WITH_AES_256_CBC_SHA",
            "TLS_RSA_WITH_AES_128_GCM_SHA256", "TLS_RSA_WITH_AES_128_CBC_SHA256", "TLS_RSA_WITH_AES_128_CBC_SHA",
            "TLS_RSA_WITH_AES_256_GCM_SHA384", "TLS_RSA_WITH_AES_256_CBC_SHA256", "TLS_RSA_WITH_AES_256_CBC_SHA");

    private static final MqttDisconnectMessage DISCONNECT =
            MqttDisconnectMessage.create(MqttDisconnectReasonCode.NORMAL, MqttProperties.NO_PROPERTIES);
    private static Vertx vertx;
    private static FlociCertificateAuthority ca;
    private static CertificateGenerator.GeneratedCertificate bootLeaf;
    private static CertificateGenerator.GeneratedCertificate reissuedLeaf;

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final TlsConfigurationRegistry registry = mock(TlsConfigurationRegistry.class);
    private final TlsConfiguration tls = mock(TlsConfiguration.class);
    @SuppressWarnings("unchecked")
    private final Instance<IotService> iotService = mock(Instance.class);
    private final IotCustomAuthorizer customAuthorizer = mock(IotCustomAuthorizer.class);
    private final IotPublishEventRecorder recorder = new IotPublishEventRecorder();
    /** The broker's clock, which a test moves forward instead of sleeping. */
    private final AtomicLong nanoTime = new AtomicLong();
    private int plainPort;
    private int tlsPort;
    private IotMqttBrokerService broker;

    @BeforeAll
    static void keyMaterial(@TempDir Path dir) {
        vertx = Vertx.vertx();
        ca = FlociCertificateAuthority.loadOrCreate(dir);
        bootLeaf = ca.issueServerCertificate("localhost", List.of("localhost", "127.0.0.1"), TlsKeyAlgorithm.RSA_2048, null);
        reissuedLeaf = ca.issueServerCertificate("localhost",
                List.of("localhost", "127.0.0.1", "iot.dev.localhost.floci.io"), TlsKeyAlgorithm.RSA_2048, null);
    }

    @AfterAll
    static void closeVertx() {
        vertx.close().toCompletionStage().toCompletableFuture().join();
    }

    @BeforeEach
    void brokerWithTlsOn() throws IOException {
        int[] ports = FreePorts.anyInterfacePorts(2);
        plainPort = ports[0];
        tlsPort = ports[1];
        when(config.services().iot().enabled()).thenReturn(true);
        when(config.services().iot().mqtt().enabled()).thenReturn(true);
        when(config.services().iot().mqtt().host()).thenReturn("127.0.0.1");
        when(config.services().iot().mqtt().port()).thenReturn(plainPort);
        when(config.services().iot().mqtt().tlsPort()).thenReturn(tlsPort);
        when(config.tls().enabled()).thenReturn(true);
        when(registry.getDefault()).thenReturn(Optional.of(tls));
        when(tls.getKeyStoreOptions()).thenReturn(pem(bootLeaf));
        broker = new IotMqttBrokerService(config, vertx, iotService, customAuthorizer, registry, nanoTime::get);
    }

    @AfterEach
    void stopBroker() {
        broker.stop();
    }

    @Test
    void tlsListenerServesTheRegistryLeafAndAsksForAClientCertificateWithoutRequiringOne() throws Exception {
        startBroker();

        RecordingKeyManager clientKeys = new RecordingKeyManager();
        X509Certificate served = handshake(new KeyManager[] {clientKeys});

        assertEquals(serial(bootLeaf), served.getSerialNumber(), "the leaf from the TLS registry's default configuration");
        assertTrue(clientKeys.asked.get(), "the server sent a CertificateRequest");
        assertTrue(accepts(plainPort), "the plaintext listener is up as well");
    }

    @Test
    void aDeviceOnAwsDefaultSecurityPolicyNegotiatesTls13() throws Exception {
        startBroker();

        SSLSession session = negotiate("TLSv1.3", AWS_TLS13_SUITES);

        assertEquals("TLSv1.3", session.getProtocol());
        assertTrue(AWS_TLS13_SUITES.contains(session.getCipherSuite()), session.getCipherSuite());
    }

    @Test
    void aDeviceOnAwsDefaultSecurityPolicyNegotiatesTls12() throws Exception {
        startBroker();

        SSLSession session = negotiate("TLSv1.2", AWS_TLS12_RSA_SUITES);

        assertEquals("TLSv1.2", session.getProtocol());
        assertTrue(AWS_TLS12_RSA_SUITES.contains(session.getCipherSuite()), session.getCipherSuite());
    }

    @Test
    void aClientCertificateFromAnyIssuerCompletesTheHandshake() throws Exception {
        startBroker();
        CertificateGenerator.GeneratedCertificate device = GENERATOR.generateSelfSignedCertificate("device", List.of(), KeyAlgorithm.RSA_2048);

        X509Certificate served = handshake(keyManagers(device));

        assertEquals(serial(bootLeaf), served.getSerialNumber());
    }

    @Test
    void tlsPortZeroOpensOnlyThePlaintextListener() {
        when(config.services().iot().mqtt().tlsPort()).thenReturn(0);

        startBroker();

        assertTrue(accepts(plainPort));
        verifyNoInteractions(registry);
    }

    @Test
    void tlsDisabledOpensOnlyThePlaintextListener() {
        when(config.tls().enabled()).thenReturn(false);

        startBroker();

        assertTrue(accepts(plainPort));
        assertFalse(accepts(tlsPort), "no TLS listener while floci.tls.enabled is false");
        verifyNoInteractions(registry);
    }

    @Test
    void noDefaultTlsConfigurationLeavesTheTlsPortClosed() {
        when(registry.getDefault()).thenReturn(Optional.empty());

        startBroker();

        assertTrue(broker.isRunning());
        assertTrue(accepts(plainPort));
        assertFalse(accepts(tlsPort));
    }

    /** The start the other tests use moves to a fresh pair when another process took a released port first. */
    @Test
    void aStartWhosePortWasTakenMovesToAFreshPair() throws Exception {
        try (ServerSocket blocker = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))) {
            int taken = blocker.getLocalPort();
            plainPort = taken;
            when(config.services().iot().mqtt().port()).thenReturn(taken);

            startBroker();

            assertTrue(broker.isRunning());
            assertNotEquals(taken, plainPort);
            assertTrue(accepts(plainPort));
            assertTrue(accepts(tlsPort));
        }
    }

    @Test
    void aTlsBindFailureLeavesNoListenerBehindAndTheNextStartSucceeds() throws Exception {
        try (ServerSocket blocker = new ServerSocket()) {
            blocker.bind(new InetSocketAddress("127.0.0.1", tlsPort));

            IllegalStateException failure = assertThrows(IllegalStateException.class, broker::startIfEnabled);

            assertTrue(failure.getMessage().contains(Integer.toString(tlsPort)), failure.getMessage());
            assertFalse(broker.isRunning());
            awaitClosed(plainPort);
        }

        startBroker();

        assertTrue(broker.isRunning());
        assertTrue(accepts(plainPort));
        assertEquals(serial(bootLeaf), handshake(null).getSerialNumber());
    }

    @Test
    void certificateUpdatedEventSwapsTheLeafForTheNextHandshake() throws Exception {
        startBroker();
        assertEquals(serial(bootLeaf), handshake(null).getSerialNumber());
        when(tls.getKeyStoreOptions()).thenReturn(pem(reissuedLeaf));

        broker.onCertificateUpdated(new CertificateUpdatedEvent(TlsConfig.DEFAULT_NAME, tls));

        assertEquals(serial(reissuedLeaf), handshake(null).getSerialNumber());
    }

    @Test
    void anEventForAnotherTlsConfigurationIsIgnored() throws Exception {
        startBroker();
        when(tls.getKeyStoreOptions()).thenReturn(pem(reissuedLeaf));

        broker.onCertificateUpdated(new CertificateUpdatedEvent("rds-proxy", tls));

        assertEquals(serial(bootLeaf), handshake(null).getSerialNumber());
    }

    @Test
    void aFailedSwapKeepsThePreviousLeaf() throws Exception {
        startBroker();
        when(tls.getKeyStoreOptions()).thenReturn(new PemKeyCertOptions()
                .addCertValue(Buffer.buffer("not a certificate"))
                .addKeyValue(Buffer.buffer("not a key")));

        broker.onCertificateUpdated(new CertificateUpdatedEvent(TlsConfig.DEFAULT_NAME, tls));

        assertEquals(serial(bootLeaf), handshake(null).getSerialNumber());
    }

    @Test
    void eventsBeforeStartAndAfterStopAreIgnored() {
        broker.onCertificateUpdated(new CertificateUpdatedEvent(TlsConfig.DEFAULT_NAME, tls));

        startBroker();
        broker.stop();
        broker.onCertificateUpdated(new CertificateUpdatedEvent(TlsConfig.DEFAULT_NAME, tls));

        assertFalse(broker.isRunning());
        awaitClosed(tlsPort);
        awaitClosed(plainPort);
    }

    @Test
    void stopClosesBothListenersAndStartReopensThem() throws Exception {
        startBroker();
        broker.stop();
        awaitClosed(tlsPort);
        awaitClosed(plainPort);
        when(tls.getKeyStoreOptions()).thenReturn(pem(reissuedLeaf));

        startBroker();

        assertTrue(accepts(plainPort));
        assertEquals(serial(reissuedLeaf), handshake(null).getSerialNumber(), "a restart reads the registry again");
    }

    /**
     * Reloads while connections arrive: every handshake completes with one of the two leaves.
     * Rebuilding the listener's SSL context instead would drop the connections accepted while
     * the new context is being built (Vert.x serves a pending update to them as null).
     */
    @Test
    void concurrentCertificateEventsAndHandshakesAllSucceed() throws Exception {
        startBroker();
        when(tls.getKeyStoreOptions()).thenAnswer(ignored -> pem(reissuedLeaf));
        int threads = 8;
        int rounds = 10;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads * 2);
        List<Future<?>> outcomes = new ArrayList<>();
        try {
            for (int i = 0; i < threads; i++) {
                outcomes.add(pool.submit(() -> {
                    start.await();
                    for (int round = 0; round < rounds; round++) {
                        broker.onCertificateUpdated(new CertificateUpdatedEvent(TlsConfig.DEFAULT_NAME, tls));
                    }
                    return null;
                }));
                outcomes.add(pool.submit(() -> {
                    start.await();
                    for (int round = 0; round < rounds; round++) {
                        X509Certificate served = handshake(null);
                        assertTrue(served.getSerialNumber().equals(serial(bootLeaf))
                                || served.getSerialNumber().equals(serial(reissuedLeaf)), "one of the two leaves");
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> outcome : outcomes) {
                outcome.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertEquals(serial(reissuedLeaf), handshake(null).getSerialNumber());
    }

    /**
     * A rule action that blocks (here a DynamoDB put held on a latch) runs off the event loop: the
     * publisher gets its PUBACK and a subscriber its copy while the put is still held, and the put
     * then lands as the rule's owner in the rule's region.
     */
    @Test
    void aBlockedRuleActionHoldsNeitherThePubackNorTheFanOut() throws Exception {
        CountDownLatch putStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch putDone = new CountDownLatch(1);
        AtomicReference<Scope> written = new AtomicReference<>();
        DynamoDbItemAccess items = mock(DynamoDbItemAccess.class);
        doAnswer(invocation -> {
            putStarted.countDown();
            release.await(10, TimeUnit.SECONDS);
            written.set(invocation.getArgument(0));
            putDone.countDown();
            return null;
        }).when(items).putItem(any(), any(), any(), any(), any(), any());
        startBrokerWithRuleWriting(items);
        BlockingQueue<String> fannedOut = new LinkedBlockingQueue<>();
        MqttClient subscriber = connectPlain("subscriber");
        try {
            subscriber.subscribe("devices/+/metrics", 0,
                    (topic, message) -> fannedOut.add(new String(message.getPayload(), StandardCharsets.UTF_8)));
            MqttClient publisher = connectPlain("publisher");
            try {
                // A QoS 1 publish returns once its PUBACK arrives.
                publisher.publish("devices/d1/metrics", "{\"t\":1}".getBytes(StandardCharsets.UTF_8), 1, false);

                assertTrue(putStarted.await(10, TimeUnit.SECONDS), "the rule action started");
                assertEquals("{\"t\":1}", fannedOut.poll(10, TimeUnit.SECONDS), "fanned out while the put is held");
                assertEquals(1, putDone.getCount(), "the put is still held");
            } finally {
                release.countDown();
                disconnect(publisher);
            }
        } finally {
            disconnect(subscriber);
        }

        assertTrue(putDone.await(10, TimeUnit.SECONDS));
        assertEquals(new Scope("111122223333", "eu-west-1"), written.get());
    }

    /**
     * A rule action held on a latch occupies only the broker's own worker: an ordered blocking task
     * of the context that started the broker still runs.
     */
    @Test
    void aHeldRuleActionDoesNotHoldBlockingTasksOfTheContextThatStartedTheBroker() throws Exception {
        CountDownLatch putStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        DynamoDbItemAccess items = mock(DynamoDbItemAccess.class);
        doAnswer(invocation -> {
            putStarted.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).when(items).putItem(any(), any(), any(), any(), any(), any());
        startBrokerWithRuleWriting(items);
        MqttClient publisher = connectPlain("publisher");
        try {
            publisher.publish("devices/d1/metrics", "{\"t\":1}".getBytes(StandardCharsets.UTF_8), 1, false);
            assertTrue(putStarted.await(10, TimeUnit.SECONDS), "the rule action started");

            assertEquals("ran", vertx.executeBlocking(() -> "ran", true)
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS),
                    "an ordered blocking task of the starting context ran while the put is held");
        } finally {
            release.countDown();
            disconnect(publisher);
        }
    }

    /**
     * A subscriber whose endpoint closes between the connected check and the write is skipped: the
     * publish still reaches every other subscriber.
     */
    @Test
    void aSubscriberClosingMidFanOutDoesNotStopTheOthersGettingTheirCopy() throws Exception {
        startBrokerWithRuleWriting(mock(DynamoDbItemAccess.class));
        AtomicReference<Handler<MqttSubscribeMessage>> subscribeHandler = new AtomicReference<>();
        MqttEndpoint closing = mock(MqttEndpoint.class);
        when(closing.clientIdentifier()).thenReturn("closing");
        when(closing.isConnected()).thenReturn(true);
        when(closing.subscribeHandler(any())).thenAnswer(invocation -> {
            subscribeHandler.set(invocation.getArgument(0));
            return closing;
        });
        when(closing.publish(anyString(), any(), any(), anyBoolean(), anyBoolean(), anyInt(), any(MqttProperties.class)))
                .thenThrow(new IllegalStateException("the connection closed"));
        MqttTopicSubscription requested = mock(MqttTopicSubscription.class);
        when(requested.topicName()).thenReturn("devices/+/metrics");
        when(requested.qualityOfService()).thenReturn(MqttQoS.AT_MOST_ONCE);
        MqttSubscribeMessage subscribe = mock(MqttSubscribeMessage.class);
        when(subscribe.topicSubscriptions()).thenReturn(List.of(requested));
        broker.handleEndpoint(closing, false);
        subscribeHandler.get().handle(subscribe);

        BlockingQueue<String> fannedOut = new LinkedBlockingQueue<>();
        MqttClient subscriber = connectPlain("subscriber");
        try {
            subscriber.subscribe("devices/+/metrics", 0,
                    (topic, message) -> fannedOut.add(new String(message.getPayload(), StandardCharsets.UTF_8)));

            broker.publish("devices/d1/metrics", "{\"t\":1}".getBytes(StandardCharsets.UTF_8));

            verify(closing).publish(eq("devices/d1/metrics"), any(), any(), anyBoolean(), anyBoolean(), anyInt(), any(MqttProperties.class));
            assertEquals("{\"t\":1}", fannedOut.poll(10, TimeUnit.SECONDS), "the other subscriber got its copy");
        } finally {
            disconnect(subscriber);
        }
    }

    /** As documented for AWS IoT: a share name is required and holds no /, + or #, and at most 128 characters. */
    @Test
    void subscribeRefusesASharedSubscriptionWithoutAValidShareName() throws Exception {
        startBrokerWithRuleWriting(mock(DynamoDbItemAccess.class));
        AtomicReference<Handler<MqttSubscribeMessage>> subscribeHandler = new AtomicReference<>();
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn("shared");
        when(endpoint.isConnected()).thenReturn(true);
        when(endpoint.subscribeHandler(any())).thenAnswer(invocation -> {
            subscribeHandler.set(invocation.getArgument(0));
            return endpoint;
        });
        List<String> filters = List.of(
                "$share/devices",
                "$share//devices/#",
                "$share/a+b/devices/#",
                "$share/a#b/devices/#",
                "$share/" + "s".repeat(129) + "/devices/#",
                "$share/workers/devices/#/events",
                "$share/" + "s".repeat(128) + "/devices/#");
        List<MqttTopicSubscription> requested = new ArrayList<>();
        for (String filter : filters) {
            MqttTopicSubscription subscription = mock(MqttTopicSubscription.class);
            when(subscription.topicName()).thenReturn(filter);
            when(subscription.qualityOfService()).thenReturn(MqttQoS.AT_MOST_ONCE);
            requested.add(subscription);
        }
        MqttSubscribeMessage subscribe = mock(MqttSubscribeMessage.class);
        when(subscribe.messageId()).thenReturn(7);
        when(subscribe.topicSubscriptions()).thenReturn(requested);
        broker.handleEndpoint(endpoint, false);

        subscribeHandler.get().handle(subscribe);

        List<MqttSubAckReasonCode> expected = new ArrayList<>();
        for (int i = 0; i < filters.size() - 1; i++) {
            expected.add(MqttSubAckReasonCode.qosGranted(MqttQoS.FAILURE));
        }
        expected.add(MqttSubAckReasonCode.qosGranted(MqttQoS.AT_MOST_ONCE));
        verify(endpoint).subscribeAcknowledge(eq(7), eq(expected), any());
    }

    /**
     * A WebSocket client's CONNECT reaches the broker from the bridge's loopback socket, so the
     * policies its custom authorizer returns are evaluated against the address the bridge recorded
     * for the WebSocket client.
     */
    @Test
    void aWebSocketConnectThroughACustomAuthorizerIsEvaluatedAgainstTheWebSocketClientsAddress() {
        IotService service = mock(IotService.class);
        when(iotService.get()).thenReturn(service);
        when(customAuthorizer.connectPolicies(eq("ws-auth"), eq("ws-client"), any(), any(), any()))
                .thenReturn(List.of("{}"));
        MqttEndpoint endpoint = bridgedEndpoint("ws-client", IotCustomAuthorizer.NAME_PARAM + "=ws-auth");

        broker.handleEndpoint(endpoint, false);

        verify(service, timeout(10_000)).isConnectAllowedBy(List.of("{}"), "ws-client", "203.0.113.7", null);
    }

    @Test
    void anUnsignedWebSocketConnectNamingNoAuthorizerGoesThroughTheDefaultAuthorizer() {
        IotService service = mock(IotService.class);
        when(iotService.get()).thenReturn(service);
        when(customAuthorizer.connectPolicies(isNull(), eq("ws-unsigned"), any(), any(), any())).thenReturn(List.of("{}"));
        MqttEndpoint endpoint = bridgedEndpoint("ws-unsigned", "");

        broker.handleEndpoint(endpoint, false);

        verify(service, timeout(10_000)).isConnectAllowedBy(List.of("{}"), "ws-unsigned", "203.0.113.7", null);
    }

    @Test
    void aWebSocketClientsConnectedEventCarriesTheWebSocketClientsAddress() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint endpoint = bridgedEndpoint("ws-client", IotWebSocketSigV4.QUERY.substring(1));
        when(endpoint.isConnected()).thenReturn(true);

        broker.handleEndpoint(endpoint, false);

        assertEquals("203.0.113.7", awaitPresence("connected", "ws-client", 1).get(0).get("ipAddress").asString(),
                "the WebSocket client's address, not the bridge's loopback socket");
        assertEquals(new IotMqttBrokerService.ConnectionInfo("ws-client", "203.0.113.7", 41233),
                broker.getConnection("ws-client").orElseThrow(), "the WebSocket client's address and port");
    }

    @Test
    void aConnectPublishesTheConnectedEventInAwsFieldOrder() throws Exception {
        startBrokerRecordingPublishes();
        long before = System.currentTimeMillis();
        MqttClient client = connectPlain("presence-client");
        try {
            JsonNode connected = awaitPresence("connected", "presence-client", 1).get(0);

            assertEquals(List.of("clientId", "timestamp", "eventType", "sessionIdentifier", "versionNumber", "ipAddress"),
                    fieldNames(connected), "no principalIdentifier on the plaintext listener");
            assertEquals("presence-client", connected.get("clientId").asString());
            assertTrue(connected.get("timestamp").isIntegralNumber(), connected.toString());
            assertTrue(connected.get("timestamp").asLong() >= before
                    && connected.get("timestamp").asLong() <= System.currentTimeMillis(), "epoch milliseconds: " + connected);
            assertEquals("connected", connected.get("eventType").asString());
            assertDashedUuid(connected.get("sessionIdentifier").asString());
            assertTrue(connected.get("versionNumber").isIntegralNumber(), connected.toString());
            assertEquals(0, connected.get("versionNumber").asLong(), "a fresh client id starts at 0");
            assertEquals("127.0.0.1", connected.get("ipAddress").asString());
        } finally {
            disconnect(client);
        }
    }

    @Test
    void aCleanDisconnectEndsTheSameSessionAndAReconnectCountsUpByTwo() throws Exception {
        startBrokerRecordingPublishes();
        disconnect(connectPlain("presence-client"));

        JsonNode connected = awaitPresence("connected", "presence-client", 1).get(0);
        JsonNode disconnected = awaitPresence("disconnected", "presence-client", 1).get(0);
        assertEquals(List.of("clientId", "timestamp", "eventType", "sessionIdentifier", "versionNumber",
                "clientInitiatedDisconnect", "disconnectReason"), fieldNames(disconnected), "no ipAddress on disconnected");
        assertEquals("presence-client", disconnected.get("clientId").asString());
        assertTrue(disconnected.get("timestamp").isIntegralNumber(), disconnected.toString());
        assertEquals("disconnected", disconnected.get("eventType").asString());
        assertEquals(connected.get("sessionIdentifier"), disconnected.get("sessionIdentifier"));
        assertEquals(0, disconnected.get("versionNumber").asLong());
        assertTrue(disconnected.get("clientInitiatedDisconnect").isBoolean(), disconnected.toString());
        assertTrue(disconnected.get("clientInitiatedDisconnect").asBoolean());
        assertEquals("CLIENT_INITIATED_DISCONNECT", disconnected.get("disconnectReason").asString());

        disconnect(connectPlain("presence-client"));

        JsonNode reconnected = awaitPresence("connected", "presence-client", 2).get(1);
        assertEquals(2, reconnected.get("versionNumber").asLong(), "a reconnect after a session ended adds 2");
        assertNotEquals(connected.get("sessionIdentifier"), reconnected.get("sessionIdentifier"));
        JsonNode redisconnected = awaitPresence("disconnected", "presence-client", 2).get(1);
        assertEquals(reconnected.get("sessionIdentifier"), redisconnected.get("sessionIdentifier"));
        assertEquals(2, redisconnected.get("versionNumber").asLong());
    }

    @Test
    void aConnectionClosedWithoutDisconnectIsReportedAsConnectionLost() throws Exception {
        startBrokerRecordingPublishes();
        try (Socket socket = rawConnect("abrupt")) {
            awaitPresence("connected", "abrupt", 1);
        }

        JsonNode disconnected = awaitPresence("disconnected", "abrupt", 1).get(0);
        assertEquals("CONNECTION_LOST", disconnected.get("disconnectReason").asString());
        assertTrue(disconnected.get("clientInitiatedDisconnect").isBoolean(), disconnected.toString());
        assertFalse(disconnected.get("clientInitiatedDisconnect").asBoolean());
        assertEquals(0, disconnected.get("versionNumber").asLong());
    }

    @Test
    void aSecondConnectWithTheSameClientIdEndsTheFirstSessionAsADuplicateBeforeTheNewOneConnects() throws Exception {
        startBrokerRecordingPublishes();
        MqttClient first = connectPlain("shared", "devices/first/shared");
        MqttClient second = null;
        try {
            awaitPresence("connected", "shared", 1);
            second = connectPlain("shared", "devices/second/shared");
            awaitPresence("connected", "shared", 2);
            awaitDisconnected(first);
            barrier();

            List<JsonNode> events = presenceOf("shared");
            assertEquals(List.of("connected", "disconnected", "connected"), eventTypes(events),
                    "the replaced session's own close publishes nothing more: " + events);
            JsonNode replaced = events.get(1);
            assertEquals("DUPLICATE_CLIENTID", replaced.get("disconnectReason").asString());
            assertFalse(replaced.get("clientInitiatedDisconnect").asBoolean());
            assertEquals(events.get(0).get("sessionIdentifier"), replaced.get("sessionIdentifier"));
            assertEquals(0, replaced.get("versionNumber").asLong());
            assertEquals(1, events.get(2).get("versionNumber").asLong(), "a takeover adds 1");
            assertNotEquals(events.get(0).get("sessionIdentifier"), events.get(2).get("sessionIdentifier"));
            assertEquals(List.of("devices/first/shared"), recorder.recentEvents().stream()
                    .map(IotPublishEvent::topic)
                    .filter(topic -> topic.startsWith("devices/"))
                    .toList());
        } finally {
            disconnect(first);
            if (second != null) {
                disconnect(second);
            }
        }
    }

    @Test
    void deleteConnectionReportsOneApiInitiatedDisconnect() throws Exception {
        startBrokerRecordingPublishes();
        MqttClient client = connectPlain("deleted");
        try {
            awaitPresence("connected", "deleted", 1);

            assertTrue(broker.disconnectClient("deleted", false));
            awaitPresence("disconnected", "deleted", 1);
            awaitDisconnected(client);
            barrier();

            List<JsonNode> disconnected = presence("disconnected", "deleted");
            assertEquals(1, disconnected.size(), disconnected.toString());
            assertEquals("API_INITIATED_DISCONNECT", disconnected.get(0).get("disconnectReason").asString());
            assertFalse(disconnected.get(0).get("clientInitiatedDisconnect").asBoolean());
        } finally {
            disconnect(client);
        }
    }

    /**
     * A DeleteConnection that finds the session after another ending won it, here a broker stop
     * still closing the endpoint, reports the client as not connected instead of closing the
     * endpoint again.
     */
    @Test
    void deleteConnectionLosingTheSessionToAnotherEndingReportsNotConnected() throws Exception {
        startBrokerRecordingPublishes();
        CountDownLatch closing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean closed = new AtomicBoolean();
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn("racing");
        doAnswer(invocation -> {
            if (!closed.compareAndSet(false, true)) {
                throw new IllegalStateException("MQTT endpoint is closed");
            }
            closing.countDown();
            release.await(10, TimeUnit.SECONDS);
            return null;
        }).when(endpoint).close();
        broker.handleEndpoint(endpoint, false);
        ExecutorService stopping = Executors.newSingleThreadExecutor();
        try {
            Future<?> stop = stopping.submit(broker::stop);
            assertTrue(closing.await(10, TimeUnit.SECONDS), "the stop is closing the endpoint");

            assertFalse(broker.disconnectClient("racing", false));

            release.countDown();
            stop.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            stopping.shutdown();
        }
    }

    /**
     * A DeleteConnection that wins the session can still find the endpoint closed: the client's
     * DISCONNECT, arriving in between, loses the session, yet Vert.x closes the endpoint after it.
     */
    @Test
    void deleteConnectionOfAnEndpointAlreadyClosedByTheClientStillSucceeds() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn("closed-by-client");
        doThrow(new IllegalStateException("MQTT endpoint is closed")).when(endpoint).close();
        broker.handleEndpoint(endpoint, false);

        assertTrue(broker.disconnectClient("closed-by-client", false));

        List<JsonNode> disconnected = awaitPresence("disconnected", "closed-by-client", 1);
        assertEquals(1, disconnected.size(), disconnected.toString());
        assertEquals("API_INITIATED_DISCONNECT", disconnected.get(0).get("disconnectReason").asString());
    }

    /** A takeover can find the previous endpoint already closed by its own client, and still admits the new one. */
    @Test
    void aTakeoverOfAnEndpointAlreadyClosedStillAcceptsTheNewConnection() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint previous = mock(MqttEndpoint.class);
        when(previous.clientIdentifier()).thenReturn("closed-takeover");
        doThrow(new IllegalStateException("MQTT endpoint is closed")).when(previous).close();
        broker.handleEndpoint(previous, false);
        MqttEndpoint replacement = mock(MqttEndpoint.class);
        when(replacement.clientIdentifier()).thenReturn("closed-takeover");

        assertDoesNotThrow(() -> broker.handleEndpoint(replacement, false));

        verify(replacement).accept(anyBoolean(), any(MqttProperties.class));
        awaitPresence("connected", "closed-takeover", 2);
        List<JsonNode> events = presenceOf("closed-takeover");
        assertEquals(List.of("connected", "disconnected", "connected"), eventTypes(events), events.toString());
        assertEquals("DUPLICATE_CLIENTID", events.get(1).get("disconnectReason").asString());
    }

    @Test
    void aConnectTakingOverALivePersistentSessionReportsTheSessionPresent() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint first = persistentEndpoint("resumed-takeover");
        broker.handleEndpoint(first, false);
        MqttEndpoint second = persistentEndpoint("resumed-takeover");

        broker.handleEndpoint(second, false);

        verify(first).accept(eq(false), any(MqttProperties.class));
        verify(second).accept(eq(true), any(MqttProperties.class));
    }

    @Test
    void deleteConnectionKeepsAPersistentSessionUnlessAskedToCleanIt() throws Exception {
        startBrokerRecordingPublishes();
        broker.handleEndpoint(persistentEndpoint("deleted-persistent"), false);
        assertTrue(broker.disconnectClient("deleted-persistent", false));
        MqttEndpoint resumed = persistentEndpoint("deleted-persistent");
        broker.handleEndpoint(resumed, false);
        verify(resumed).accept(eq(true), any(MqttProperties.class));

        assertTrue(broker.disconnectClient("deleted-persistent", true));
        MqttEndpoint fresh = persistentEndpoint("deleted-persistent");
        broker.handleEndpoint(fresh, false);

        verify(fresh).accept(eq(false), any(MqttProperties.class));
    }

    @Test
    void aClientDisconnectPublishesNoWill() throws Exception {
        startBrokerRecordingPublishes();
        String topic = "devices/clean/status";

        disconnect(connectPlain("clean", topic));
        awaitPresence("disconnected", "clean", 1);

        assertTrue(published(topic).isEmpty());
    }

    @Test
    void anMqtt5DisconnectPublishesTheWillUnlessItsReasonCodeIsNormal() throws Exception {
        startBrokerRecordingPublishes();
        for (MqttDisconnectReasonCode code : List.of(MqttDisconnectReasonCode.NORMAL,
                MqttDisconnectReasonCode.WITH_WILL_MESSAGE, MqttDisconnectReasonCode.PROTOCOL_ERROR)) {
            String topic = "devices/" + code.name() + "/status";
            MqttEndpoint device = mqtt5Endpoint(code.name(), 0);
            when(device.will()).thenReturn(new MqttWill(true, topic, Buffer.buffer("offline"),
                    1, false, MqttProperties.NO_PROPERTIES));
            broker.handleEndpoint(device, false);
            ArgumentCaptor<Handler<MqttDisconnectMessage>> disconnect = handlerCaptor();
            verify(device).disconnectMessageHandler(disconnect.capture());

            disconnect.getValue().handle(MqttDisconnectMessage.create(code, MqttProperties.NO_PROPERTIES));
            drainContext();

            assertEquals(code == MqttDisconnectReasonCode.NORMAL ? 0 : 1, published(topic).size(), code.name());
        }
    }

    @Test
    void aLostConnectionPublishesTheRetainedWillOnceAndRunsItsRule() throws Exception {
        DynamoDbItemAccess items = mock(DynamoDbItemAccess.class);
        startBrokerWithRuleWriting(items);
        String topic = "devices/lost/metrics";
        Buffer payload = Buffer.buffer("{\"online\":false}");
        MqttWill will = new MqttWill(true, topic, payload, 1, true, MqttProperties.NO_PROPERTIES);
        AtomicReference<Handler<Void>> close = new AtomicReference<>();
        MqttEndpoint device = endpointCapturing("lost", new AtomicReference<>(), close);
        when(device.will()).thenReturn(will);
        broker.handleEndpoint(device, false);

        close.get().handle(null);
        close.get().handle(null);

        awaitPresence("disconnected", "lost", 1);
        drainContext();
        List<IotPublishEvent> wills = published(topic);
        assertEquals(1, wills.size(), wills.toString());
        assertArrayEquals(payload.getBytes(), wills.get(0).payload());
        assertEquals(1, iotService.get().getRetainedMessage(topic).getQos());
        verify(items, timeout(10_000)).putItem(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aStoredWillExpiresFromConnectionEndEvenWhenPublishingTakesTime() {
        String topic = "devices/expiry/status";
        IotService service = mock(IotService.class);
        when(iotService.get()).thenReturn(service);
        when(service.listRetainedMessages(null, null)).thenReturn(new IotService.Page<>(List.of(), null));
        doAnswer(invocation -> {
            nanoTime.addAndGet(Duration.ofMillis(5).toNanos());
            return null;
        }).when(service).publish(eq(topic), any(), anyBoolean(), eq(1), isNull(), eq("device"), any());

        for (MqttEndpoint subscriber : List.of(persistentEndpoint("before-expiry"), persistentEndpoint("at-expiry"))) {
            broker.handleEndpoint(subscriber, false);
            subscribeQos1(subscriber, topic);
            broker.disconnectClient(subscriber.clientIdentifier(), false);
        }

        MqttProperties properties = new MqttProperties();
        properties.add(new MqttProperties.IntegerProperty(
                MqttProperties.MqttPropertyType.PUBLICATION_EXPIRY_INTERVAL.value(), 1));
        MqttEndpoint device = mqtt5Endpoint("device", 0);
        when(device.will()).thenReturn(new MqttWill(true, topic, Buffer.buffer("offline"), 1, false, properties));
        broker.handleEndpoint(device, false);

        nanoTime.addAndGet(Duration.ofSeconds(2).toNanos());
        broker.disconnectClient("device", false);
        verify(service, timeout(10_000)).publish(eq("$aws/events/presence/disconnected/device"), any(),
                anyBoolean(), anyInt(), any(), any(), any());
        verify(service).publish(eq(topic), any(), anyBoolean(), eq(1), isNull(), eq("device"), any());
        broker.publish(topic, "kept".getBytes(StandardCharsets.UTF_8), 1);

        nanoTime.addAndGet(Duration.ofMillis(994).toNanos());
        MqttEndpoint before = persistentEndpoint("before-expiry");
        broker.handleEndpoint(before, false);
        verify(before).publish(eq(topic), eq(Buffer.buffer("offline")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));

        nanoTime.addAndGet(Duration.ofMillis(1).toNanos());
        MqttEndpoint atExpiry = persistentEndpoint("at-expiry");
        broker.handleEndpoint(atExpiry, false);
        verify(atExpiry).accept(eq(true), any(MqttProperties.class));
        verify(atExpiry, never()).publish(eq(topic), eq(Buffer.buffer("offline")), any(), anyBoolean(),
                anyBoolean(), anyInt(), any(MqttProperties.class));
        verify(atExpiry).publish(eq(topic), eq(Buffer.buffer("kept")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
    }

    @Test
    void aWillOnAShadowUpdateTopicIsPublishedWithoutChangingTheShadow() throws Exception {
        startBrokerRecordingPublishes();
        when(config.defaultAccountId()).thenReturn("111122223333");
        when(config.defaultRegion()).thenReturn("eu-west-1");
        IotService service = iotService.get();
        JsonNode online = MAPPER.readTree("{\"state\":{\"reported\":{\"online\":true}}}");
        service.updateThingShadow("deleted", null, online, "eu-west-1");
        recorder.clear();
        String topic = "$aws/things/deleted/shadow/update";
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn("deleted");
        when(endpoint.isCleanSession()).thenReturn(true);
        when(endpoint.will()).thenReturn(new MqttWill(true, topic,
                Buffer.buffer("{\"state\":{\"reported\":{\"online\":false}}}"), 0, false, MqttProperties.NO_PROPERTIES));
        broker.handleEndpoint(endpoint, false);

        assertTrue(broker.disconnectClient("deleted", false));

        awaitPresence("disconnected", "deleted", 1);
        assertEquals(List.of(topic), recorder.recentEvents().stream()
                .map(IotPublishEvent::topic)
                .filter(name -> name.startsWith(topic))
                .toList());
        assertEquals(online.get("state"), service.getThingShadow("deleted", null, "eu-west-1").get("state"));
    }

    @Test
    void aConnectWhosePoliciesDenyPublishingToTheWillTopicIsRefused() throws Exception {
        startBrokerRecordingPublishes();
        String policy = """
                {"Version": "2012-10-17", "Statement": [
                    {"Effect": "Allow", "Action": "iot:Connect", "Resource": "*"},
                    {"Effect": "Allow", "Action": "%s", "Resource": "arn:*:iot:*:*:topic/devices/status"}
                ]}""";
        when(customAuthorizer.connectPolicies(eq("will-auth"), eq("denied"), any(), any(), any()))
                .thenReturn(List.of(policy.formatted("iot:Receive")));
        MqttEndpoint withoutWill = bridgedEndpoint("denied", IotCustomAuthorizer.NAME_PARAM + "=will-auth");
        when(withoutWill.protocolVersion()).thenReturn(5);
        broker.handleEndpoint(withoutWill, false);
        verify(withoutWill, timeout(10_000)).accept(eq(false), any(MqttProperties.class));

        MqttWill will = new MqttWill(true, "devices/status", Buffer.buffer("offline"),
                0, false, MqttProperties.NO_PROPERTIES);
        MqttEndpoint mqtt5 = bridgedEndpoint("denied", IotCustomAuthorizer.NAME_PARAM + "=will-auth");
        when(mqtt5.protocolVersion()).thenReturn(5);
        when(mqtt5.will()).thenReturn(will);
        broker.handleEndpoint(mqtt5, false);
        assertWillRefusal(mqtt5, MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED_5,
                "Client is not authenticated/authorized to send the message");
        verify(mqtt5, never()).accept(anyBoolean(), any(MqttProperties.class));

        MqttEndpoint mqtt3 = bridgedEndpoint("denied", IotCustomAuthorizer.NAME_PARAM + "=will-auth");
        when(mqtt3.protocolVersion()).thenReturn(4);
        when(mqtt3.will()).thenReturn(will);
        broker.handleEndpoint(mqtt3, false);
        verify(mqtt3, timeout(10_000)).close();
        verify(mqtt3, never()).reject(any());
        verify(mqtt3, never()).reject(any(), any());
        verify(mqtt3, never()).accept(anyBoolean(), any(MqttProperties.class));
        verify(withoutWill, never()).close();

        when(customAuthorizer.connectPolicies(eq("will-auth"), eq("allowed"), any(), any(), any()))
                .thenReturn(List.of(policy.formatted("iot:Publish")));
        MqttEndpoint allowed = bridgedEndpoint("allowed", IotCustomAuthorizer.NAME_PARAM + "=will-auth");
        when(allowed.protocolVersion()).thenReturn(5);
        when(allowed.will()).thenReturn(will);
        broker.handleEndpoint(allowed, false);
        verify(allowed, timeout(10_000)).accept(eq(false), any(MqttProperties.class));
    }

    /** The guide's policy for a retained will allows {@code iot:RetainPublish} on its topic beside iot:Publish. */
    @Test
    void aRetainedWillNeedsRetainPublishOnItsTopicToo() throws Exception {
        startBrokerRecordingPublishes();
        String policy = """
                {"Version": "2012-10-17", "Statement": [
                    {"Effect": "Allow", "Action": "iot:Connect", "Resource": "*"},
                    {"Effect": "Allow", "Action": [%s], "Resource": "arn:*:iot:*:*:topic/devices/status"}
                ]}""";
        when(customAuthorizer.connectPolicies(eq("will-auth"), eq("publishes"), any(), any(), any()))
                .thenReturn(List.of(policy.formatted("\"iot:Publish\"")));
        when(customAuthorizer.connectPolicies(eq("will-auth"), eq("retains"), any(), any(), any()))
                .thenReturn(List.of(policy.formatted("\"iot:Publish\", \"iot:RetainPublish\"")));

        MqttEndpoint publishes = connectWithWill("publishes", true);
        assertWillRefusal(publishes, MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED_5,
                "Client is not authenticated/authorized to send the message");
        verify(connectWithWill("retains", true), timeout(10_000)).accept(eq(false), any(MqttProperties.class));
        verify(connectWithWill("publishes", false), timeout(10_000)).accept(eq(false), any(MqttProperties.class));
    }

    private MqttEndpoint connectWithWill(String clientId, boolean retained) {
        MqttEndpoint endpoint = bridgedEndpoint(clientId, IotCustomAuthorizer.NAME_PARAM + "=will-auth");
        when(endpoint.protocolVersion()).thenReturn(5);
        when(endpoint.will()).thenReturn(new MqttWill(true, "devices/status", Buffer.buffer("offline"),
                0, retained, MqttProperties.NO_PROPERTIES));
        broker.handleEndpoint(endpoint, false);
        return endpoint;
    }

    @Test
    void aFailureCheckingTheWillPolicyRefusesTheClient() {
        when(config.defaultAccountId()).thenReturn("111111111111");
        when(config.defaultRegion()).thenReturn("us-east-1");
        IotService service = mock(IotService.class);
        when(iotService.get()).thenReturn(service);
        List<String> documents = List.of("{}");
        IotService.ConnectionPolicies policies = new IotService.ConnectionPolicies(
                () -> documents, Map.of(), config.defaultRegion(), config.defaultAccountId());
        when(customAuthorizer.connectPolicies(eq("will-auth"), eq("failed"), any(), any(), any()))
                .thenReturn(documents);
        when(service.isConnectAllowedBy(documents, "failed", "203.0.113.7", null)).thenReturn(true);
        when(service.authorizerPolicies(documents, "failed", "203.0.113.7", null)).thenReturn(policies);
        when(service.isAllowed(policies, BrokerCheck.PUBLISH, "devices/status"))
                .thenThrow(new IllegalStateException("storage unavailable"));
        MqttEndpoint endpoint = bridgedEndpoint("failed", IotCustomAuthorizer.NAME_PARAM + "=will-auth");
        when(endpoint.protocolVersion()).thenReturn(5);
        when(endpoint.will()).thenReturn(new MqttWill(true, "devices/status", Buffer.buffer("offline"),
                0, false, MqttProperties.NO_PROPERTIES));

        broker.handleEndpoint(endpoint, false);

        assertWillRefusal(endpoint, MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED_5,
                "Client is not authenticated/authorized to send the message");
        verify(service).isAllowed(policies, BrokerCheck.PUBLISH, "devices/status");
        verify(endpoint, never()).accept(anyBoolean(), any(MqttProperties.class));
        assertTrue(broker.connectivity("111111111111", "us-east-1", "failed").isEmpty());
    }

    @Test
    void anInvalidWillIsRefusedBeforeCallingTheCustomAuthorizer() {
        MqttEndpoint endpoint = bridgedEndpoint("invalid", IotCustomAuthorizer.NAME_PARAM + "=will-auth");
        when(endpoint.protocolVersion()).thenReturn(5);
        when(endpoint.will()).thenReturn(new MqttWill(true, "devices/status", Buffer.buffer("offline"),
                2, false, MqttProperties.NO_PROPERTIES));

        broker.handleEndpoint(endpoint, false);

        assertWillRefusal(endpoint, MqttConnectReturnCode.CONNECTION_REFUSED_QOS_NOT_SUPPORTED,
                "QOS 2 is not supported");
        verify(endpoint, never()).closeHandler(any());
        verifyNoInteractions(customAuthorizer);
    }

    @Test
    void anInvalidWillIsRefusedBeforeVerifyingTheDevice() {
        assertInvalidWillRefused(2, "devices/status", false, MqttConnectReturnCode.CONNECTION_REFUSED_QOS_NOT_SUPPORTED,
                "QOS 2 is not supported");
        assertInvalidWillRefused(3, "devices/status", false, MqttConnectReturnCode.CONNECTION_REFUSED_MALFORMED_PACKET,
                "Packet is malformed");
        for (String topic : List.of("devices/+", "devices/#")) {
            assertInvalidWillRefused(0, topic, false, MqttConnectReturnCode.CONNECTION_REFUSED_NOT_AUTHORIZED_5,
                    "Client is not authenticated/authorized to send the message");
        }
        for (String topic : List.of("$aws/things/device/shadow/update", "$other/x")) {
            assertInvalidWillRefused(1, topic, true, MqttConnectReturnCode.CONNECTION_REFUSED_UNSPECIFIED_ERROR,
                    "The retain parameter can't be true when publishing to a reserved topic.");
        }
        assertInvalidWillRefused(1, "$aws/events/presence/connected/x", false,
                MqttConnectReturnCode.CONNECTION_REFUSED_TOPIC_NAME_INVALID, "Topic can't start with $");
        MqttEndpoint mqtt3 = persistentEndpoint("will-mqtt3");
        when(mqtt3.will()).thenReturn(new MqttWill(true, "devices/status", Buffer.buffer("offline"),
                2, false, MqttProperties.NO_PROPERTIES));
        broker.handleEndpoint(mqtt3, true);
        verify(mqtt3).close();
        verify(mqtt3, never()).reject(any());
        verify(mqtt3, never()).reject(any(), any());
    }

    private void assertInvalidWillRefused(int qos, String topic, boolean retain, MqttConnectReturnCode code, String text) {
        MqttEndpoint endpoint = mqtt5Endpoint("will-mqtt5", 0);
        when(endpoint.will()).thenReturn(new MqttWill(true, topic, Buffer.buffer("offline"),
                qos, retain, MqttProperties.NO_PROPERTIES));
        broker.handleEndpoint(endpoint, true);
        assertWillRefusal(endpoint, code, text);
    }

    @Test
    void invalidWillsAreRefusedOnTheWire() throws IOException {
        startBroker();

        assertWillConnack(2, "devices/status", 0x9B, "QOS 2 is not supported");
        assertWillConnack(3, "devices/status", 0x81, "Packet is malformed");
        assertWillConnack(0, "devices/+", 0x87, "Client is not authenticated/authorized to send the message");
        try (Socket socket = rawConnect("will-mqtt3", 4, 2, "devices/status")) {
            assertEquals(-1, socket.getInputStream().read(), "MQTT 3.1.1 closes without a CONNACK");
        }
    }

    private void assertWillConnack(int qos, String topic, int code, String text) throws IOException {
        try (Socket socket = rawConnect("will-mqtt5", 5, qos, topic)) {
            DataInputStream in = new DataInputStream(socket.getInputStream());
            assertEquals(0x20, in.readUnsignedByte(), "CONNACK");
            int remaining = in.readUnsignedByte();
            assertEquals(0, in.readUnsignedByte(), "no session present");
            assertEquals(code, in.readUnsignedByte(), "reason code");
            assertEquals(remaining - 3, in.readUnsignedByte(), "properties length");
            assertEquals(0x1F, in.readUnsignedByte(), "reason string");
            assertWillReason(in.readUTF(), text);
        }
    }

    private static void assertWillRefusal(MqttEndpoint endpoint, MqttConnectReturnCode code, String text) {
        ArgumentCaptor<MqttProperties> connack = ArgumentCaptor.forClass(MqttProperties.class);
        verify(endpoint, timeout(10_000)).reject(eq(code), connack.capture());
        String reason = connack.getValue().getProperty(MqttProperties.MqttPropertyType.REASON_STRING.value())
                .value().toString();
        assertWillReason(reason, text);
    }

    private static void assertWillReason(String reason, String text) {
        String prefix = "CONNACK:" + text + ":";
        assertTrue(reason.startsWith(prefix), reason);
        assertDashedUuid(reason.substring(prefix.length()));
    }

    @Test
    void aPersistentSessionIsResumedOnlyFromTheAccountAndRegionThatCreatedIt() throws Exception {
        startBrokerRecordingPublishes();
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("111111111111");
        String topic = "devices/scoped/commands";
        MqttEndpoint first = persistentEndpoint("scoped");
        broker.handleEndpoint(first, false);
        subscribeQos1(first, topic);
        broker.disconnectClient("scoped", false);
        broker.publish(topic, "stored".getBytes(StandardCharsets.UTF_8), 1);

        when(config.defaultAccountId()).thenReturn("222222222222");
        MqttEndpoint otherAccount = persistentEndpoint("scoped");
        broker.handleEndpoint(otherAccount, false);
        broker.disconnectClient("scoped", true);

        assertFalse(broker.hasSession("222222222222", "us-east-1", "scoped"));
        assertTrue(broker.hasSession("111111111111", "us-east-1", "scoped"));
        assertEquals(List.of(topic), broker.listSubscriptions("111111111111", "us-east-1", "scoped"));
        when(config.defaultAccountId()).thenReturn("111111111111");
        MqttEndpoint resumed = persistentEndpoint("scoped");
        broker.handleEndpoint(resumed, false);

        verify(otherAccount).accept(eq(false), any(MqttProperties.class));
        verify(otherAccount, never()).publish(eq(topic), any(), any(), anyBoolean(), anyBoolean(), anyInt(),
                any(MqttProperties.class));
        verify(resumed).accept(eq(true), any(MqttProperties.class));
        verify(resumed).publish(eq(topic), eq(Buffer.buffer("stored")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
    }

    @Test
    void aResetDiscardsADisconnectedPersistentSession() throws Exception {
        startBrokerRecordingPublishes();
        String topic = "devices/reset-persistent/commands";
        MqttEndpoint first = persistentEndpoint("reset-persistent");
        broker.handleEndpoint(first, false);
        subscribeQos1(first, topic);
        broker.disconnectClient("reset-persistent", false);
        broker.publish(topic, "stored".getBytes(StandardCharsets.UTF_8), 1);

        broker.clear();
        broker.publish(topic, "after-reset".getBytes(StandardCharsets.UTF_8), 1);
        MqttEndpoint reconnected = persistentEndpoint("reset-persistent");
        broker.handleEndpoint(reconnected, false);

        verify(reconnected).accept(eq(false), any(MqttProperties.class));
        verify(reconnected, never()).publish(eq(topic), any(), any(), anyBoolean(), anyBoolean(), anyInt(),
                any(MqttProperties.class));
    }

    @Test
    void aStoredSessionEndsWhenItsExpiryTimerFires() throws Exception {
        List<ExpiryTimer> timers = brokerCapturingExpiryTimers();
        broker.handleEndpoint(mqtt5Endpoint("expired", 60), false);
        broker.disconnectClient("expired", false);

        assertEquals(List.of(60_000L), delays(timers));
        timers.get(0).fire();
        MqttEndpoint reconnected = mqtt5Endpoint("expired", 60);
        broker.handleEndpoint(reconnected, false);

        verify(reconnected).accept(eq(false), any(MqttProperties.class));
    }

    @Test
    void anEarlierSessionsExpiryDoesNotEndASessionStoredAfterIt() throws Exception {
        List<ExpiryTimer> timers = brokerCapturingExpiryTimers();
        broker.handleEndpoint(mqtt5Endpoint("re-expiring", 60), false);
        broker.disconnectClient("re-expiring", false);
        broker.handleEndpoint(mqtt5Endpoint("re-expiring", 120), false);
        broker.disconnectClient("re-expiring", false);

        assertEquals(List.of(60_000L, 120_000L), delays(timers));
        timers.get(0).fire();
        MqttEndpoint resumed = mqtt5Endpoint("re-expiring", 120);
        broker.handleEndpoint(resumed, false);

        verify(resumed).accept(eq(true), any(MqttProperties.class));
    }

    @Test
    void aQos1PublishWhileAResumedSessionIsBeingAcceptedIsDelivered() throws Exception {
        startBrokerRecordingPublishes();
        String topic = "devices/resuming/commands";
        MqttEndpoint first = persistentEndpoint("resuming");
        broker.handleEndpoint(first, false);
        subscribeQos1(first, topic);
        broker.disconnectClient("resuming", false);
        MqttEndpoint resuming = persistentEndpoint("resuming");
        AtomicBoolean accepted = new AtomicBoolean();
        when(resuming.isConnected()).thenAnswer(invocation -> accepted.get());
        when(resuming.accept(anyBoolean(), any())).thenAnswer(invocation -> {
            broker.publish(topic, "during-accept".getBytes(StandardCharsets.UTF_8), 1);
            accepted.set(true);
            return resuming;
        });

        broker.handleEndpoint(resuming, false);

        verify(resuming).publish(eq(topic), eq(Buffer.buffer("during-accept")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
    }

    @Test
    void aTakeoverBeforeAResumedSessionIsAcceptedReceivesItsStoredMessages() throws Exception {
        startBrokerRecordingPublishes();
        String topic = "devices/taken-over/commands";
        MqttEndpoint first = persistentEndpoint("taken-over");
        broker.handleEndpoint(first, false);
        subscribeQos1(first, topic);
        broker.disconnectClient("taken-over", false);
        broker.publish(topic, "stored".getBytes(StandardCharsets.UTF_8), 1);
        MqttEndpoint resuming = persistentEndpoint("taken-over");
        MqttEndpoint replacement = persistentEndpoint("taken-over");
        when(resuming.accept(anyBoolean(), any())).thenAnswer(invocation -> {
            broker.handleEndpoint(replacement, false);
            return resuming;
        });

        broker.handleEndpoint(resuming, false);

        verify(replacement).accept(eq(true), any(MqttProperties.class));
        verify(replacement).publish(eq(topic), eq(Buffer.buffer("stored")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
        verify(resuming, never()).publish(eq(topic), any(), any(), anyBoolean(), anyBoolean(), anyInt(),
                any(MqttProperties.class));
    }

    @Test
    void aSessionResumedAsItsExpiryRunsOutKeepsItsMessagesAndSubscriptions() throws Exception {
        List<ExpiryTimer> timers = brokerCapturingExpiryTimers();
        String topic = "devices/expiring/commands";
        MqttEndpoint first = mqtt5Endpoint("resumed-expiring", 60);
        broker.handleEndpoint(first, false);
        subscribeQos1(first, topic);
        broker.disconnectClient("resumed-expiring", false);
        broker.publish(topic, "stored".getBytes(StandardCharsets.UTF_8), 1);
        MqttEndpoint resuming = mqtt5Endpoint("resumed-expiring", 60);
        when(resuming.accept(anyBoolean(), any())).thenAnswer(invocation -> {
            timers.get(0).fire();
            return resuming;
        });

        broker.handleEndpoint(resuming, false);
        broker.publish(topic, "live".getBytes(StandardCharsets.UTF_8), 1);

        verify(resuming).accept(eq(true), any(MqttProperties.class));
        verify(resuming).publish(eq(topic), eq(Buffer.buffer("stored")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
        verify(resuming).publish(eq(topic), eq(Buffer.buffer("live")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
    }

    @Test
    void aStoredMessageIsDeliveredOnlyBeforeItsExpiry() throws Exception {
        startBrokerRecordingPublishes();
        String topic = "devices/expiry/commands";
        for (MqttEndpoint device : List.of(persistentEndpoint("at-publish"), persistentEndpoint("at-one-second"),
                mqtt5Endpoint("before-expiry", 120), persistentEndpoint("at-expiry"))) {
            broker.handleEndpoint(device, false);
            subscribeQos1(device, topic);
            broker.disconnectClient(device.clientIdentifier(), false);
        }
        MqttEndpoint publisher = mqtt5Endpoint("publisher", 0);
        broker.handleEndpoint(publisher, false);
        ArgumentCaptor<Handler<MqttPublishMessage>> publish = handlerCaptor();
        verify(publisher).publishHandler(publish.capture());
        MqttProperties properties = new MqttProperties();
        properties.add(new MqttProperties.IntegerProperty(
                MqttProperties.MqttPropertyType.PUBLICATION_EXPIRY_INTERVAL.value(), 60));
        MqttProperties.UserProperty userProperty = new MqttProperties.UserProperty("seg", "1");
        properties.add(userProperty);
        publish.getValue().handle(MqttPublishMessage.create(1, MqttQoS.AT_LEAST_ONCE, false, false,
                topic, Buffer.buffer("stored"), properties));

        MqttProperties zeroInterval = new MqttProperties();
        zeroInterval.add(new MqttProperties.IntegerProperty(
                MqttProperties.MqttPropertyType.PUBLICATION_EXPIRY_INTERVAL.value(), 0));
        publish.getValue().handle(MqttPublishMessage.create(2, MqttQoS.AT_LEAST_ONCE, false, false,
                topic, Buffer.buffer("zero"), zeroInterval));
        publish.getValue().handle(MqttPublishMessage.create(3, MqttQoS.AT_LEAST_ONCE, false, false,
                topic, Buffer.buffer("kept"), MqttProperties.NO_PROPERTIES));

        MqttEndpoint atPublish = persistentEndpoint("at-publish");
        broker.handleEndpoint(atPublish, false);
        verify(atPublish).publish(eq(topic), eq(Buffer.buffer("zero")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));

        nanoTime.addAndGet(Duration.ofMillis(999).toNanos());
        MqttEndpoint atOneSecond = persistentEndpoint("at-one-second");
        doAnswer(invocation -> {
            nanoTime.addAndGet(Duration.ofMillis(1).toNanos());
            return null;
        }).when(atOneSecond).publish(eq(topic), eq(Buffer.buffer("stored")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
        broker.handleEndpoint(atOneSecond, false);
        verify(atOneSecond).publish(eq(topic), eq(Buffer.buffer("stored")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));

        nanoTime.addAndGet(Duration.ofSeconds(58).toNanos());
        MqttEndpoint before = mqtt5Endpoint("before-expiry", 120);
        broker.handleEndpoint(before, false);
        ArgumentCaptor<MqttProperties> delivered = ArgumentCaptor.forClass(MqttProperties.class);
        verify(before).publish(eq(topic), eq(Buffer.buffer("stored")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), delivered.capture());
        assertNull(delivered.getValue().getProperty(
                MqttProperties.MqttPropertyType.PUBLICATION_EXPIRY_INTERVAL.value()));
        assertEquals(List.of(userProperty), delivered.getValue().getProperties(
                MqttProperties.MqttPropertyType.USER_PROPERTY.value()));

        nanoTime.addAndGet(Duration.ofSeconds(1).toNanos());
        MqttEndpoint atExpiry = persistentEndpoint("at-expiry");
        broker.handleEndpoint(atExpiry, false);
        verify(atExpiry).accept(eq(true), any(MqttProperties.class));
        for (MqttEndpoint device : List.of(atOneSecond, before, atExpiry)) {
            verify(device, never()).publish(eq(topic), eq(Buffer.buffer("zero")), any(), anyBoolean(), anyBoolean(),
                    anyInt(), any(MqttProperties.class));
        }
        for (MqttEndpoint device : List.of(atPublish, atOneSecond, before, atExpiry)) {
            verify(device).publish(eq(topic), eq(Buffer.buffer("kept")), eq(MqttQoS.AT_LEAST_ONCE),
                    eq(false), eq(false), anyInt(), any(MqttProperties.class));
        }
        verify(atExpiry, never()).publish(eq(topic), eq(Buffer.buffer("stored")), any(), anyBoolean(), anyBoolean(),
                anyInt(), any(MqttProperties.class));
    }

    @Test
    void aStoredMessageExpiresFromReceiptEvenWhenPublishingTakesTime() {
        String topic = "devices/receipt/commands";
        IotService service = mock(IotService.class);
        when(iotService.get()).thenReturn(service);
        when(service.listRetainedMessages(null, null)).thenReturn(new IotService.Page<>(List.of(), null));
        doAnswer(invocation -> {
            nanoTime.addAndGet(Duration.ofMillis(5).toNanos());
            return null;
        }).when(service).publish(eq(topic), any(), anyBoolean(), eq(1), isNull(), eq("publisher"), any());

        MqttEndpoint device = persistentEndpoint("receipt");
        broker.handleEndpoint(device, false);
        subscribeQos1(device, topic);
        broker.disconnectClient("receipt", false);

        MqttEndpoint publisher = mqtt5Endpoint("publisher", 0);
        broker.handleEndpoint(publisher, false);
        ArgumentCaptor<Handler<MqttPublishMessage>> publish = handlerCaptor();
        verify(publisher).publishHandler(publish.capture());
        MqttProperties properties = new MqttProperties();
        properties.add(new MqttProperties.IntegerProperty(
                MqttProperties.MqttPropertyType.PUBLICATION_EXPIRY_INTERVAL.value(), 1));
        publish.getValue().handle(MqttPublishMessage.create(1, MqttQoS.AT_LEAST_ONCE, false, false,
                topic, Buffer.buffer("expired"), properties));
        broker.publish(topic, "kept".getBytes(StandardCharsets.UTF_8), 1);

        nanoTime.addAndGet(Duration.ofMillis(995).toNanos());
        MqttEndpoint resumed = persistentEndpoint("receipt");
        broker.handleEndpoint(resumed, false);

        verify(resumed).accept(eq(true), any(MqttProperties.class));
        verify(resumed, never()).publish(eq(topic), eq(Buffer.buffer("expired")), any(), anyBoolean(),
                anyBoolean(), anyInt(), any(MqttProperties.class));
        verify(resumed).publish(eq(topic), eq(Buffer.buffer("kept")), eq(MqttQoS.AT_LEAST_ONCE),
                eq(false), eq(false), anyInt(), any(MqttProperties.class));
    }

    @Test
    void aDisconnectSessionExpiryOfZeroEndsAPersistentSession() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint device = mqtt5Endpoint("disconnect-ends", 3600);
        broker.handleEndpoint(device, false);

        disconnectWithSessionExpiry(device, 0);
        MqttEndpoint reconnected = mqtt5Endpoint("disconnect-ends", 3600);
        broker.handleEndpoint(reconnected, false);

        verify(reconnected).accept(eq(false), any(MqttProperties.class));
    }

    @Test
    void aDisconnectSessionExpiryReplacesTheOneFromConnect() throws Exception {
        List<ExpiryTimer> timers = brokerCapturingExpiryTimers();
        MqttEndpoint device = mqtt5Endpoint("disconnect-extends", 1);
        broker.handleEndpoint(device, false);

        disconnectWithSessionExpiry(device, 60);
        assertEquals(List.of(60_000L), delays(timers));
        MqttEndpoint reconnected = mqtt5Endpoint("disconnect-extends", 60);
        broker.handleEndpoint(reconnected, false);

        verify(reconnected).accept(eq(true), any(MqttProperties.class));
    }

    @Test
    void aDisconnectSessionExpiryCannotPersistASessionThatConnectedWithoutOne() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint device = mqtt5Endpoint("disconnect-ephemeral", 0);
        broker.handleEndpoint(device, false);

        disconnectWithSessionExpiry(device, 60);
        MqttEndpoint reconnected = mqtt5Endpoint("disconnect-ephemeral", 60);
        broker.handleEndpoint(reconnected, false);

        verify(reconnected).accept(eq(false), any(MqttProperties.class));
    }

    @Test
    void connackReportsASessionExpiryIntervalOnlyWhenItLowersTheRequestedOne() throws Exception {
        List<ExpiryTimer> timers = brokerCapturingExpiryTimers();
        MqttEndpoint capped = mqtt5Endpoint("expiry-capped", 7200);
        MqttEndpoint kept = mqtt5Endpoint("expiry-kept", 60);

        broker.handleEndpoint(capped, false);
        broker.handleEndpoint(kept, false);

        ArgumentCaptor<MqttProperties> cappedConnack = ArgumentCaptor.forClass(MqttProperties.class);
        verify(capped).accept(eq(false), cappedConnack.capture());
        assertEquals(3600, cappedConnack.getValue()
                .getProperty(MqttProperties.MqttPropertyType.SESSION_EXPIRY_INTERVAL.value()).value());
        ArgumentCaptor<MqttProperties> keptConnack = ArgumentCaptor.forClass(MqttProperties.class);
        verify(kept).accept(eq(false), keptConnack.capture());
        assertNull(keptConnack.getValue().getProperty(MqttProperties.MqttPropertyType.SESSION_EXPIRY_INTERVAL.value()));
        broker.disconnectClient("expiry-capped", false);
        broker.disconnectClient("expiry-kept", false);
        assertEquals(List.of(3_600_000L, 60_000L), delays(timers), "the stored sessions expire after the granted interval");
    }

    /**
     * Two CONNECTs for one client id admitted at once on two event loops: the first is held after it
     * took its versionNumber while the second completes. The session left current is the one with
     * the highest versionNumber, so DeleteConnection ends that one. The first finds its endpoint
     * closed by the takeover, as Vert.x refuses to configure a closed endpoint, and its connected
     * and DUPLICATE_CLIENTID disconnected events still pair up.
     */
    @Test
    void overlappingConnectsForOneClientIdLeaveTheNewestVersionCurrent() throws Exception {
        startBrokerRecordingPublishes();
        CountDownLatch admitting = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean firstClosed = new AtomicBoolean();
        MqttEndpoint first = mock(MqttEndpoint.class);
        when(first.clientIdentifier()).thenReturn("overlap");
        doAnswer(invocation -> {
            firstClosed.set(true);
            return null;
        }).when(first).close();
        doAnswer(invocation -> {
            admitting.countDown();
            release.await(10, TimeUnit.SECONDS);
            if (firstClosed.get()) {
                throw new IllegalStateException("MQTT endpoint is closed");
            }
            return null;
        }).when(first).subscriptionAutoAck(false);
        MqttEndpoint second = mock(MqttEndpoint.class);
        when(second.clientIdentifier()).thenReturn("overlap");
        ExecutorService firstEventLoop = Executors.newSingleThreadExecutor();
        try {
            Future<?> firstAdmit = firstEventLoop.submit(() -> broker.handleEndpoint(first, false));
            assertTrue(admitting.await(10, TimeUnit.SECONDS), "the first CONNECT is being admitted");
            broker.handleEndpoint(second, false);
            release.countDown();
            firstAdmit.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            firstEventLoop.shutdown();
        }

        List<JsonNode> connected = awaitPresence("connected", "overlap", 2);
        assertTrue(broker.disconnectClient("overlap", false));

        long newest = Math.max(connected.get(0).get("versionNumber").asLong(), connected.get(1).get("versionNumber").asLong());
        assertNotEquals(connected.get(0).get("versionNumber"), connected.get(1).get("versionNumber"), connected.toString());
        JsonNode deleted = awaitPresence("disconnected", "overlap", 2).stream()
                .filter(event -> "API_INITIATED_DISCONNECT".equals(event.get("disconnectReason").asString()))
                .findFirst()
                .orElseThrow();
        assertEquals(newest, deleted.get("versionNumber").asLong(), "the session left current: " + presenceOf("overlap"));
        long overlapped = newest == connected.get(0).get("versionNumber").asLong()
                ? connected.get(1).get("versionNumber").asLong()
                : connected.get(0).get("versionNumber").asLong();
        assertEquals(List.of("connected", "disconnected"), eventTypes(presenceOf("overlap").stream()
                .filter(event -> event.get("versionNumber").asLong() == overlapped)
                .toList()).stream().sorted().toList(), presenceOf("overlap").toString());
    }

    /**
     * A DeleteConnection with cleanSession racing a reconnect of the client id it ends: the reconnect
     * waits until DeleteConnection is done with the old session, so the subscriptions the new
     * session makes stay. The DeleteConnection is held where it schedules the disconnected event.
     */
    @Test
    void deleteConnectionLeavesTheSubscriptionsOfAReconnectRacingIt() throws Exception {
        IotService service = mock(IotService.class);
        when(iotService.get()).thenReturn(service);
        when(service.listRetainedMessages(null, null)).thenReturn(new IotService.Page<>(List.of(), null));
        CountDownLatch ending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> deletingThread = new AtomicReference<>();
        Vertx heldVertx = mock(Vertx.class, AdditionalAnswers.delegatesTo(vertx));
        doAnswer(invocation -> {
            if (Thread.currentThread() == deletingThread.get()) {
                ending.countDown();
                release.await(10, TimeUnit.SECONDS);
            }
            vertx.runOnContext(invocation.getArgument(0));
            return null;
        }).when(heldVertx).runOnContext(any());
        IotMqttBrokerService racing = new IotMqttBrokerService(config, heldVertx, iotService, customAuthorizer, registry);
        MqttEndpoint old = mock(MqttEndpoint.class);
        when(old.clientIdentifier()).thenReturn("reconnecting");
        racing.handleEndpoint(old, false);
        MqttEndpoint reconnect = mock(MqttEndpoint.class);
        when(reconnect.clientIdentifier()).thenReturn("reconnecting");
        AtomicReference<Handler<MqttSubscribeMessage>> subscribeHandler = new AtomicReference<>();
        when(reconnect.subscribeHandler(any())).thenAnswer(invocation -> {
            subscribeHandler.set(invocation.getArgument(0));
            return reconnect;
        });
        MqttTopicSubscription requested = mock(MqttTopicSubscription.class);
        when(requested.topicName()).thenReturn("devices/reconnecting/commands");
        when(requested.qualityOfService()).thenReturn(MqttQoS.AT_MOST_ONCE);
        MqttSubscribeMessage subscribe = mock(MqttSubscribeMessage.class);
        when(subscribe.topicSubscriptions()).thenReturn(List.of(requested));
        AtomicReference<Thread> reconnectingThread = new AtomicReference<>();
        ExecutorService deleting = Executors.newSingleThreadExecutor();
        ExecutorService reconnecting = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> delete = deleting.submit(() -> {
                deletingThread.set(Thread.currentThread());
                return racing.disconnectClient("reconnecting", true);
            });
            assertTrue(ending.await(10, TimeUnit.SECONDS), "DeleteConnection is ending the old session");
            Future<?> reconnected = reconnecting.submit(() -> {
                reconnectingThread.set(Thread.currentThread());
                racing.handleEndpoint(reconnect, false);
                subscribeHandler.get().handle(subscribe);
            });
            ThreadStates.awaitBlockedOrDone(reconnectingThread, reconnected);
            release.countDown();

            assertTrue(delete.get(10, TimeUnit.SECONDS));
            reconnected.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            deleting.shutdown();
            reconnecting.shutdown();
        }
        assertEquals(List.of("devices/reconnecting/commands"), racing.listSubscriptions(config.defaultAccountId(), config.defaultRegion(), "reconnecting"));
    }

    @Test
    void aPayloadAboveTheAwsLimitEndsTheSessionWithAClientError() throws Exception {
        startBrokerRecordingPublishes();
        try (Socket socket = rawConnect("oversized")) {
            rawPublish(socket, 0, "devices/d1/big", new byte[128 * 1024 + 1]);

            awaitPresence("disconnected", "oversized", 1);
        }
        barrier();

        List<JsonNode> disconnected = presence("disconnected", "oversized");
        assertEquals(1, disconnected.size(), disconnected.toString());
        assertEquals("CLIENT_ERROR", disconnected.get(0).get("disconnectReason").asString());
        assertFalse(disconnected.get(0).get("clientInitiatedDisconnect").asBoolean());
    }

    /**
     * A retained message whose stored QoS is negative, which Publish kept as sent before it refused
     * a qos outside 0 and 1, is still sent on subscribe, at QoS 0.
     */
    @Test
    void aRetainedMessageStoredWithANegativeQosIsStillSentOnSubscribe() throws Exception {
        startBrokerRecordingPublishes();
        iotService.get().publish("legacy/status", "{}".getBytes(StandardCharsets.UTF_8), true, -1, null, null, Runnable::run);
        BlockingQueue<String> topics = new LinkedBlockingQueue<>();

        MqttClient subscriber = subscribedPlain("legacy", "legacy/status", topics);
        try {
            assertEquals("legacy/status", topics.poll(10, TimeUnit.SECONDS));
        } finally {
            disconnect(subscriber);
        }
    }

    /**
     * QoS 1 copies fanned out to one client from several threads, none acknowledged yet, each carry
     * their own packet identifier, as MQTT requires.
     */
    @Test
    void concurrentQos1CopiesToOneClientCarryDistinctPacketIdentifiers() throws Exception {
        startBrokerRecordingPublishes();
        int threads = 8;
        int perThread = 2000;
        ExecutorService publishers = Executors.newFixedThreadPool(threads);
        try (Socket socket = rawConnect("packet-ids")) {
            DataInputStream in = rawSubscribeQos1(socket, "ids/#");

            for (int thread = 0; thread < threads; thread++) {
                publishers.execute(() -> {
                    for (int i = 0; i < perThread; i++) {
                        broker.publish("ids/x", new byte[] {1}, 1);
                    }
                });
            }

            Set<Integer> packetIds = new HashSet<>();
            for (int i = 0; i < threads * perThread; i++) {
                packetIds.add(readQos1PublishPacketId(in));
            }
            assertEquals(threads * perThread, packetIds.size(), "no two unacknowledged copies share a packet identifier");
        } finally {
            publishers.shutdownNow();
        }
    }

    /** QoS 1 copies sent to other clients do not use up the packet identifiers of a client whose QoS 1 copy is unacknowledged. */
    @Test
    void anotherClientsTrafficDoesNotRecycleAPacketIdentifierStillInFlight() throws Exception {
        startBrokerRecordingPublishes();
        try (Socket busy = rawConnect("busy"); Socket socket = rawConnect("slow")) {
            rawSubscribeQos1(busy, "busy/#");
            DataInputStream in = rawSubscribeQos1(socket, "slow/#");
            broker.publish("slow/first", new byte[] {1}, 1);
            int first = readQos1PublishPacketId(in);

            for (int i = 0; i < 65_534; i++) {
                broker.publish("busy/x", new byte[] {1}, 1);
            }
            broker.publish("slow/second", new byte[] {2}, 1);

            assertNotEquals(first, readQos1PublishPacketId(in), "the first copy was never acknowledged");
        }
    }

    @Test
    void aQos2PublishEndsTheSessionWithAClientError() throws Exception {
        startBrokerRecordingPublishes();
        try (Socket socket = rawConnect("qos2")) {
            rawPublish(socket, 2, "devices/d1/metrics", "{}".getBytes(StandardCharsets.UTF_8));

            awaitPresence("disconnected", "qos2", 1);
        }
        barrier();

        List<JsonNode> disconnected = presence("disconnected", "qos2");
        assertEquals(1, disconnected.size(), disconnected.toString());
        assertEquals("CLIENT_ERROR", disconnected.get(0).get("disconnectReason").asString());
    }

    /** The decoder rejects an oversized advertised length before reading the body or invoking the publish handler. */
    @Test
    void aPacketAboveTheDecoderLimitEndsTheSessionWithAClientError() throws Exception {
        startBrokerRecordingPublishes();
        try (Socket socket = rawConnect("undecodable")) {
            byte[] body = new byte[150 * 1024];
            byte[] frame = MqttPackets.packet(0x30, body);
            socket.getOutputStream().write(frame, 0, frame.length - body.length);

            awaitPresence("disconnected", "undecodable", 1);
            assertEquals(-1, socket.getInputStream().read(), "the decoder closes without waiting for the body");
        }
        barrier();

        List<JsonNode> disconnected = presence("disconnected", "undecodable");
        assertEquals(1, disconnected.size(), disconnected.toString());
        assertEquals("CLIENT_ERROR", disconnected.get(0).get("disconnectReason").asString());
        assertFalse(disconnected.get(0).get("clientInitiatedDisconnect").asBoolean());
    }

    @Test
    void aClientIdHoldingAWildcardGetsNoLifecycleEvents() throws Exception {
        startBrokerRecordingPublishes();
        try (Socket plus = rawConnect("bad+id"); Socket hash = rawConnect("bad#id")) {
            assertTrue(broker.getConnection("bad+id").isPresent(), "the client is admitted");
            assertTrue(broker.getConnection("bad#id").isPresent(), "the client is admitted");
        }
        barrier();

        assertEquals(List.of(), recorder.recentEvents().stream()
                .map(IotPublishEvent::topic)
                .filter(topic -> topic.contains("bad"))
                .toList());
    }

    /**
     * As AWS IoT does for lifecycle topics: a filter whose first level is a wildcard does not
     * match them. A later ordinary publish both wildcard subscribers match shows they got nothing
     * before it.
     */
    @Test
    void onlyASubscriptionWithALiteralFirstLevelReceivesLifecycleEvents() throws Exception {
        startBrokerRecordingPublishes();
        BlockingQueue<String> catchAll = new LinkedBlockingQueue<>();
        BlockingQueue<String> wildcardFirst = new LinkedBlockingQueue<>();
        BlockingQueue<String> literal = new LinkedBlockingQueue<>();
        MqttClient catchAllSubscriber = subscribedPlain("catch-all", "#", catchAll);
        MqttClient wildcardSubscriber = subscribedPlain("wildcard-first", "+/events/presence/+/+", wildcardFirst);
        MqttClient literalSubscriber = subscribedPlain("literal", "$aws/events/presence/connected/+", literal);
        try {
            MqttClient watched = connectPlain("watched");
            try {
                assertEquals("$aws/events/presence/connected/watched", literal.poll(10, TimeUnit.SECONDS));
                watched.publish("barrier/events/presence/connected/watched", new byte[0], 1, false);
            } finally {
                disconnect(watched);
            }

            assertEquals("barrier/events/presence/connected/watched", catchAll.poll(10, TimeUnit.SECONDS),
                    "no lifecycle event reached the # subscriber");
            assertEquals("barrier/events/presence/connected/watched", wildcardFirst.poll(10, TimeUnit.SECONDS),
                    "no lifecycle event reached the +/events/presence/+/+ subscriber");
        } finally {
            disconnect(catchAllSubscriber);
            disconnect(wildcardSubscriber);
            disconnect(literalSubscriber);
        }
    }

    /** As measured on AWS IoT, a {@code #} subscriber receives the shadow response topics, unlike the lifecycle ones. */
    @Test
    void aSubscriptionOnHashReceivesShadowResponseTopics() throws Exception {
        startBrokerRecordingPublishes();
        BlockingQueue<String> topics = new LinkedBlockingQueue<>();
        MqttClient subscriber = subscribedPlain("shadow-watcher", "#", topics);
        try {
            broker.publish("$aws/things/thermostat/shadow/update/accepted", "{}".getBytes(StandardCharsets.UTF_8));

            assertEquals("$aws/things/thermostat/shadow/update/accepted", topics.poll(10, TimeUnit.SECONDS));
        } finally {
            disconnect(subscriber);
        }
    }

    @Test
    void aBrokerStopPublishesNeitherTheWillNorTheDisconnectedEvent() throws Exception {
        startBrokerRecordingPublishes();
        String topic = "devices/stopped/status";
        MqttClient client = connectPlain("stopped", topic);
        try {
            awaitPresence("connected", "stopped", 1);

            broker.stop();
            awaitDisconnected(client);
            awaitClosed(plainPort);
            awaitClosed(tlsPort);
            startBroker();
            barrier();

            assertEquals(List.of(), presence("disconnected", "stopped"));
            assertTrue(published(topic).isEmpty());
        } finally {
            disconnect(client);
        }
    }

    /**
     * Vert.x runs an endpoint's disconnect callback holding that endpoint's monitor, and a
     * subscriber's isConnected and publish take the subscriber's own. With the subscriber's monitor
     * held, as by its event loop fanning out to the departing client, the callback still returns:
     * the disconnected event reaches the subscriber only afterwards, so the two cannot deadlock.
     */
    @Test
    void aDisconnectCallbackReturnsWhileASubscribersMonitorIsHeld() throws Exception {
        startBrokerRecordingPublishes();
        ReentrantLock subscriberMonitor = new ReentrantLock();
        MqttEndpoint subscriber = mock(MqttEndpoint.class);
        when(subscriber.clientIdentifier()).thenReturn("busy-subscriber");
        when(subscriber.isConnected()).thenAnswer(invocation -> {
            subscriberMonitor.lock();
            try {
                return true;
            } finally {
                subscriberMonitor.unlock();
            }
        });
        AtomicReference<Handler<MqttSubscribeMessage>> subscribeHandler = new AtomicReference<>();
        when(subscriber.subscribeHandler(any())).thenAnswer(invocation -> {
            subscribeHandler.set(invocation.getArgument(0));
            return subscriber;
        });
        MqttTopicSubscription requested = mock(MqttTopicSubscription.class);
        when(requested.topicName()).thenReturn("$aws/events/presence/+/departing");
        when(requested.qualityOfService()).thenReturn(MqttQoS.AT_MOST_ONCE);
        MqttSubscribeMessage subscribe = mock(MqttSubscribeMessage.class);
        when(subscribe.topicSubscriptions()).thenReturn(List.of(requested));
        broker.handleEndpoint(subscriber, false);
        subscribeHandler.get().handle(subscribe);
        MqttEndpoint departing = mock(MqttEndpoint.class);
        when(departing.clientIdentifier()).thenReturn("departing");
        AtomicReference<Handler<MqttDisconnectMessage>> disconnectHandler = new AtomicReference<>();
        when(departing.disconnectMessageHandler(any())).thenAnswer(invocation -> {
            disconnectHandler.set(invocation.getArgument(0));
            return departing;
        });
        broker.handleEndpoint(departing, false);
        verify(subscriber, timeout(10_000))
                .publish(eq("$aws/events/presence/connected/departing"), any(), any(), anyBoolean(), anyBoolean(), anyInt(), any(MqttProperties.class));

        ExecutorService departingEventLoop = Executors.newSingleThreadExecutor();
        subscriberMonitor.lock();
        try {
            Future<?> callback = departingEventLoop.submit(() -> disconnectHandler.get().handle(DISCONNECT));

            assertDoesNotThrow(() -> callback.get(5, TimeUnit.SECONDS),
                    "the disconnect callback returned while the subscriber's monitor is held");
        } finally {
            subscriberMonitor.unlock();
            departingEventLoop.shutdown();
        }
        verify(subscriber, timeout(10_000))
                .publish(eq("$aws/events/presence/disconnected/departing"), any(), any(), anyBoolean(), anyBoolean(), anyInt(), any(MqttProperties.class));
    }

    /** A PUBLISH, SUBSCRIBE, UNSUBSCRIBE or PUBACK counts as traffic for the keep-alive, as a PINGREQ does. */
    @Test
    void anAbruptCloseAfterAPublishSubscribeUnsubscribeOrPubackIsAConnectionLossNotAKeepAliveTimeout() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint publishing = keepAliveEndpoint("publishing");
        MqttEndpoint subscribing = keepAliveEndpoint("subscribing");
        MqttEndpoint unsubscribing = keepAliveEndpoint("unsubscribing");
        MqttEndpoint acknowledging = keepAliveEndpoint("acknowledging");
        nanoTime.addAndGet(Duration.ofSeconds(2).toNanos());

        ArgumentCaptor<Handler<MqttPublishMessage>> publish = handlerCaptor();
        verify(publishing).publishHandler(publish.capture());
        MqttPublishMessage message = mock(MqttPublishMessage.class);
        when(message.payload()).thenReturn(Buffer.buffer("{}"));
        when(message.qosLevel()).thenReturn(MqttQoS.AT_MOST_ONCE);
        when(message.topicName()).thenReturn("keepalive/publishing");
        when(message.properties()).thenReturn(MqttProperties.NO_PROPERTIES);
        publish.getValue().handle(message);
        ArgumentCaptor<Handler<MqttSubscribeMessage>> subscribe = handlerCaptor();
        verify(subscribing).subscribeHandler(subscribe.capture());
        MqttTopicSubscription requested = mock(MqttTopicSubscription.class);
        when(requested.topicName()).thenReturn("keepalive/subscribing");
        when(requested.qualityOfService()).thenReturn(MqttQoS.AT_MOST_ONCE);
        MqttSubscribeMessage subscription = mock(MqttSubscribeMessage.class);
        when(subscription.topicSubscriptions()).thenReturn(List.of(requested));
        subscribe.getValue().handle(subscription);
        ArgumentCaptor<Handler<MqttUnsubscribeMessage>> unsubscribe = handlerCaptor();
        verify(unsubscribing).unsubscribeHandler(unsubscribe.capture());
        MqttUnsubscribeMessage unsubscription = mock(MqttUnsubscribeMessage.class);
        when(unsubscription.topics()).thenReturn(List.of("keepalive/unsubscribing"));
        unsubscribe.getValue().handle(unsubscription);
        ArgumentCaptor<Handler<Integer>> puback = handlerCaptor();
        verify(acknowledging).publishAcknowledgeHandler(puback.capture());
        puback.getValue().handle(1);
        for (MqttEndpoint endpoint : List.of(publishing, subscribing, unsubscribing, acknowledging)) {
            ArgumentCaptor<Handler<Void>> close = handlerCaptor();
            verify(endpoint).closeHandler(close.capture());
            close.getValue().handle(null);
        }

        for (String clientId : List.of("publishing", "subscribing", "unsubscribing", "acknowledging")) {
            assertEquals("CONNECTION_LOST",
                    awaitPresence("disconnected", clientId, 1).get(0).get("disconnectReason").asString(), clientId);
        }
    }

    /** Vert.x times a client out after 1.5 times its keep-alive, so a socket lost before then is a connection loss. */
    @Test
    void anAbruptCloseBeforeTheKeepAliveTimeoutIsDueIsAConnectionLoss() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint dropped = keepAliveEndpoint("dropped");
        nanoTime.addAndGet(Duration.ofMillis(1_500).toNanos());

        ArgumentCaptor<Handler<Void>> close = handlerCaptor();
        verify(dropped).closeHandler(close.capture());
        close.getValue().handle(null);

        assertEquals("CONNECTION_LOST", awaitPresence("disconnected", "dropped", 1).get(0).get("disconnectReason").asString());
    }

    /**
     * Vert.x times the keep-alive from the CONNECT, so a client its custom authorizer took a while
     * to admit, silent since, has timed out when Vert.x closes it.
     */
    @Test
    void aSilentClientTimesOutFromItsConnectNotFromItsCustomAuthorizersDecision() throws Exception {
        startBrokerRecordingPublishes();
        when(customAuthorizer.connectPolicies(eq("slow-auth"), eq("slow"), any(), any(), any())).thenAnswer(invocation -> {
            nanoTime.addAndGet(Duration.ofMillis(1_500).toNanos());
            return List.of("""
                    {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "iot:Connect", "Resource": "*"}]}""");
        });
        MqttEndpoint endpoint = bridgedEndpoint("slow", IotCustomAuthorizer.NAME_PARAM + "=slow-auth");
        when(endpoint.keepAliveTimeSeconds()).thenReturn(1);

        broker.handleEndpoint(endpoint, false);
        awaitPresence("connected", "slow", 1);
        nanoTime.addAndGet(Duration.ofMillis(600).toNanos());
        ArgumentCaptor<Handler<Void>> close = handlerCaptor();
        verify(endpoint, times(2)).closeHandler(close.capture());
        close.getValue().handle(null);

        assertEquals("MQTT_KEEP_ALIVE_TIMEOUT", awaitPresence("disconnected", "slow", 1).get(0).get("disconnectReason").asString());
    }

    /**
     * A SUBSCRIBE or UNSUBSCRIBE the replaced connection still had in flight when a newer one took
     * its client id over changes nothing: the newer session neither inherits the one nor loses a
     * subscription to the other.
     */
    @Test
    void aTakenOverSessionNeitherAddsNorRemovesSubscriptions() throws Exception {
        startBrokerRecordingPublishes();
        MqttEndpoint replaced = mock(MqttEndpoint.class);
        when(replaced.clientIdentifier()).thenReturn("taken");
        when(replaced.isCleanSession()).thenReturn(true);
        broker.handleEndpoint(replaced, false);
        ArgumentCaptor<Handler<MqttSubscribeMessage>> lateSubscribe = handlerCaptor();
        verify(replaced).subscribeHandler(lateSubscribe.capture());
        ArgumentCaptor<Handler<MqttUnsubscribeMessage>> lateUnsubscribe = handlerCaptor();
        verify(replaced).unsubscribeHandler(lateUnsubscribe.capture());
        MqttEndpoint current = mock(MqttEndpoint.class);
        when(current.clientIdentifier()).thenReturn("taken");
        when(current.isCleanSession()).thenReturn(true);
        when(current.isConnected()).thenReturn(true);
        broker.handleEndpoint(current, false);
        ArgumentCaptor<Handler<MqttSubscribeMessage>> subscribe = handlerCaptor();
        verify(current).subscribeHandler(subscribe.capture());
        subscribe.getValue().handle(subscribeMessage("kept/topic"));

        lateSubscribe.getValue().handle(subscribeMessage("stale/topic"));
        MqttUnsubscribeMessage unsubscription = mock(MqttUnsubscribeMessage.class);
        when(unsubscription.topics()).thenReturn(List.of("kept/topic"));
        lateUnsubscribe.getValue().handle(unsubscription);
        broker.publish("stale/topic", "{}".getBytes(StandardCharsets.UTF_8));
        broker.publish("kept/topic", "{}".getBytes(StandardCharsets.UTF_8));

        verify(current, timeout(10_000)).publish(eq("kept/topic"), any(), any(), anyBoolean(), anyBoolean(), anyInt(), any(MqttProperties.class));
        verify(current, never()).publish(eq("stale/topic"), any(), any(), anyBoolean(), anyBoolean(), anyInt(), any(MqttProperties.class));
    }

    /**
     * Fleet indexing connectivity is per account and region: a plaintext session counts in the
     * default account, so switching that default stands in for a second account. Account A's
     * recorded disconnect survives a session of the same client id in account B, while B's session
     * is live and after it ends.
     */
    @Test
    void connectivityHistoryOfAClientIdIsKeptPerAccountAndRegion() {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("111111111111");
        AtomicReference<Handler<MqttDisconnectMessage>> disconnectInA = new AtomicReference<>();
        broker.handleEndpoint(endpointCapturing("device-1", disconnectInA, new AtomicReference<>()), false);
        disconnectInA.get().handle(DISCONNECT);

        when(config.defaultAccountId()).thenReturn("222222222222");
        AtomicReference<Handler<Void>> closeInB = new AtomicReference<>();
        broker.handleEndpoint(endpointCapturing("device-1", new AtomicReference<>(), closeInB), false);

        assertEquals("CLIENT_INITIATED_DISCONNECT",
                broker.connectivity("111111111111", "us-east-1", "device-1").orElseThrow().disconnectReason());
        assertTrue(broker.connectivity("222222222222", "us-east-1", "device-1").orElseThrow().connected());
        closeInB.get().handle(null);
        assertEquals("CLIENT_INITIATED_DISCONNECT",
                broker.connectivity("111111111111", "us-east-1", "device-1").orElseThrow().disconnectReason());
        assertEquals("CONNECTION_LOST",
                broker.connectivity("222222222222", "us-east-1", "device-1").orElseThrow().disconnectReason());
        assertTrue(broker.connectivity("111111111111", "eu-west-1", "device-1").isEmpty());
    }

    /**
     * A client id names one broker session across accounts and regions: a connection in account B
     * displaces account A's live session of the same client id, which then reports
     * DUPLICATE_CLIENTID, also after the displaced connection's close arrives.
     */
    @Test
    void aSessionDisplacedByTheSameClientIdInAnotherAccountReportsDuplicateClientId() {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("111111111111");
        AtomicReference<Handler<Void>> closeInA = new AtomicReference<>();
        MqttEndpoint inA = endpointCapturing("device-1", new AtomicReference<>(), closeInA);
        broker.handleEndpoint(inA, false);

        when(config.defaultAccountId()).thenReturn("222222222222");
        broker.handleEndpoint(endpointCapturing("device-1", new AtomicReference<>(), new AtomicReference<>()), false);

        verify(inA).close();
        assertFalse(broker.connectivity("111111111111", "us-east-1", "device-1").orElseThrow().connected());
        assertEquals("DUPLICATE_CLIENTID",
                broker.connectivity("111111111111", "us-east-1", "device-1").orElseThrow().disconnectReason());
        closeInA.get().handle(null);
        assertEquals("DUPLICATE_CLIENTID",
                broker.connectivity("111111111111", "us-east-1", "device-1").orElseThrow().disconnectReason());
        assertTrue(broker.connectivity("222222222222", "us-east-1", "device-1").orElseThrow().connected());
    }

    /**
     * DeleteConnection ends the session with API_INITIATED_DISCONNECT, the reason AWS gives a
     * disconnect through that API, also after the close it causes reaches the broker.
     */
    @Test
    void deleteConnectionEndsTheSessionWithApiInitiatedDisconnect() {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("111111111111");
        AtomicReference<Handler<Void>> close = new AtomicReference<>();
        MqttEndpoint endpoint = endpointCapturing("device-1", new AtomicReference<>(), close);
        broker.handleEndpoint(endpoint, false);

        assertTrue(broker.disconnectClient("device-1", false));

        verify(endpoint).close();
        IotMqttBrokerService.Connectivity ended =
                broker.connectivity("111111111111", "us-east-1", "device-1").orElseThrow();
        assertFalse(ended.connected());
        assertEquals("API_INITIATED_DISCONNECT", ended.disconnectReason());
        close.get().handle(null);
        assertEquals("API_INITIATED_DISCONNECT",
                broker.connectivity("111111111111", "us-east-1", "device-1").orElseThrow().disconnectReason());
        assertFalse(broker.disconnectClient("device-1", false));
    }

    /**
     * A state reset forgets how sessions ended but keeps a live session connected, and that
     * session's end after the reset is recorded again.
     */
    @Test
    void aResetForgetsEndedSessionsButNotLiveOnes() {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("111111111111");
        AtomicReference<Handler<MqttDisconnectMessage>> disconnectGone = new AtomicReference<>();
        broker.handleEndpoint(endpointCapturing("gone", disconnectGone, new AtomicReference<>()), false);
        disconnectGone.get().handle(DISCONNECT);
        AtomicReference<Handler<MqttDisconnectMessage>> disconnectLive = new AtomicReference<>();
        broker.handleEndpoint(endpointCapturing("live", disconnectLive, new AtomicReference<>()), false);

        broker.clear();

        assertTrue(broker.connectivity("111111111111", "us-east-1", "gone").isEmpty());
        assertTrue(broker.connectivity("111111111111", "us-east-1", "live").orElseThrow().connected());
        disconnectLive.get().handle(DISCONNECT);
        assertEquals("CLIENT_INITIATED_DISCONNECT",
                broker.connectivity("111111111111", "us-east-1", "live").orElseThrow().disconnectReason());
    }

    /**
     * A fleet index lookup and a state reset each wait for a session end in flight, held where it
     * schedules the disconnected event: the lookup then reports API_INITIATED_DISCONNECT rather
     * than a session that is still connected, and the reset forgets that end rather than having
     * it written back after the reset.
     */
    @Test
    void connectivityLookupsAndResetsWaitForASessionEndInFlight() throws Exception {
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(config.defaultAccountId()).thenReturn("111111111111");
        when(iotService.get()).thenReturn(mock(IotService.class));

        assertEquals("API_INITIATED_DISCONNECT", duringHeldDeleteConnection(racing ->
                racing.connectivity("111111111111", "us-east-1", "held").orElseThrow().disconnectReason()));
        IotMqttBrokerService reset = duringHeldDeleteConnection(racing -> {
            racing.clear();
            return racing;
        });
        assertTrue(reset.connectivity("111111111111", "us-east-1", "held").isEmpty());
    }

    /**
     * Runs {@code during} on another thread while a DeleteConnection of client id {@code held} is
     * inside its session end, asserts it waits for that end, and returns its result.
     */
    private <T> T duringHeldDeleteConnection(Function<IotMqttBrokerService, T> during) throws Exception {
        CountDownLatch ending = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> deletingThread = new AtomicReference<>();
        Vertx heldVertx = mock(Vertx.class, AdditionalAnswers.delegatesTo(vertx));
        doAnswer(invocation -> {
            if (Thread.currentThread() == deletingThread.get()) {
                ending.countDown();
                release.await(10, TimeUnit.SECONDS);
            }
            vertx.runOnContext(invocation.getArgument(0));
            return null;
        }).when(heldVertx).runOnContext(any());
        IotMqttBrokerService racing = new IotMqttBrokerService(config, heldVertx, iotService, customAuthorizer, registry);
        racing.handleEndpoint(endpointCapturing("held", new AtomicReference<>(), new AtomicReference<>()), false);
        AtomicReference<Thread> duringThread = new AtomicReference<>();
        ExecutorService deleting = Executors.newSingleThreadExecutor();
        ExecutorService concurrent = Executors.newSingleThreadExecutor();
        try {
            Future<Boolean> delete = deleting.submit(() -> {
                deletingThread.set(Thread.currentThread());
                return racing.disconnectClient("held", false);
            });
            assertTrue(ending.await(10, TimeUnit.SECONDS), "DeleteConnection is ending the session");
            Future<T> result = concurrent.submit(() -> {
                duringThread.set(Thread.currentThread());
                return during.apply(racing);
            });
            ThreadStates.awaitBlockedOrDone(duringThread, result);
            assertFalse(result.isDone(), "waits for the session end in flight");
            release.countDown();
            assertTrue(delete.get(10, TimeUnit.SECONDS));
            return result.get(10, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            deleting.shutdown();
            concurrent.shutdown();
        }
    }

    private static MqttEndpoint endpointCapturing(String clientId, AtomicReference<Handler<MqttDisconnectMessage>> disconnect,
                                                  AtomicReference<Handler<Void>> close) {
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn(clientId);
        when(endpoint.isConnected()).thenReturn(true);
        when(endpoint.disconnectMessageHandler(any())).thenAnswer(invocation -> {
            disconnect.set(invocation.getArgument(0));
            return endpoint;
        });
        when(endpoint.closeHandler(any())).thenAnswer(invocation -> {
            close.set(invocation.getArgument(0));
            return endpoint;
        });
        return endpoint;
    }

    /**
     * Two publishes from two connections, the first one's rule action held on a latch: the second
     * publish is fanned out, so its rules were handed over, yet they start only once the first
     * publish's rules finished.
     */
    @Test
    void rulesOfALaterPublishWaitForTheEarlierPublishToFinish() throws Exception {
        List<String> order = new CopyOnWriteArrayList<>();
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        CountDownLatch secondDone = new CountDownLatch(1);
        DynamoDbItemAccess items = mock(DynamoDbItemAccess.class);
        doAnswer(invocation -> {
            String publish = invocation.<JsonNode>getArgument(2).path("t").path("N").asString();
            order.add(publish + "-start");
            if (publish.equals("1")) {
                firstStarted.countDown();
                releaseFirst.await(10, TimeUnit.SECONDS);
            } else {
                secondStarted.countDown();
            }
            order.add(publish + "-end");
            if (publish.equals("2")) {
                secondDone.countDown();
            }
            return null;
        }).when(items).putItem(any(), any(), any(), any(), any(), any());
        startBrokerWithRuleWriting(items);
        BlockingQueue<String> fannedOut = new LinkedBlockingQueue<>();
        MqttClient subscriber = connectPlain("subscriber");
        try {
            subscriber.subscribe("devices/+/metrics", 0,
                    (topic, message) -> fannedOut.add(new String(message.getPayload(), StandardCharsets.UTF_8)));
            MqttClient publisher = connectPlain("publisher");
            MqttClient publisher2 = connectPlain("publisher2");
            try {
                publisher.publish("devices/d1/metrics", "{\"t\":1}".getBytes(StandardCharsets.UTF_8), 1, false);
                publisher2.publish("devices/d1/metrics", "{\"t\":2}".getBytes(StandardCharsets.UTF_8), 1, false);

                assertTrue(firstStarted.await(10, TimeUnit.SECONDS), "the first publish's rules started");
                assertEquals("{\"t\":1}", fannedOut.poll(10, TimeUnit.SECONDS));
                assertEquals("{\"t\":2}", fannedOut.poll(10, TimeUnit.SECONDS), "the second publish was fanned out");
                assertFalse(secondStarted.await(300, TimeUnit.MILLISECONDS), "the second waits while the first is held");
                order.add("released");
            } finally {
                releaseFirst.countDown();
                disconnect(publisher);
                disconnect(publisher2);
            }
        } finally {
            disconnect(subscriber);
        }

        assertTrue(secondDone.await(10, TimeUnit.SECONDS), "the second publish's rules ran");
        assertEquals(List.of("1-start", "released", "1-end", "2-start", "2-end"), order);
    }

    /**
     * One evaluation held on a latch and the rest of the bound queued behind it: the rules of the
     * next publish are skipped, and once the backlog drains a later publish's rules run again.
     */
    @Test
    void rulesOfAPublishBeyondThePendingBoundAreSkippedUntilTheBacklogDrains() throws Exception {
        String topic = "devices/d1/metrics";
        int queued = IotMqttBrokerService.MAX_PENDING_RULE_EVALUATIONS - 1;
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger queuedRan = new AtomicInteger();
        AtomicBoolean beyondBoundRan = new AtomicBoolean();
        CountDownLatch afterDrainRan = new CountDownLatch(1);

        broker.evaluateRulesOnWorker(topic, () -> {
            firstStarted.countDown();
            try {
                releaseFirst.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the first evaluation was held", e);
            }
        });
        try {
            assertTrue(firstStarted.await(10, TimeUnit.SECONDS), "the first evaluation started");
            for (int i = 0; i < queued; i++) {
                broker.evaluateRulesOnWorker(topic, queuedRan::incrementAndGet);
            }
            broker.evaluateRulesOnWorker(topic, () -> beyondBoundRan.set(true));
        } finally {
            releaseFirst.countDown();
        }

        long deadline = System.currentTimeMillis() + 10_000;
        while (queuedRan.get() < queued) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("only " + queuedRan.get() + " of " + queued + " queued evaluations ran");
            }
            Thread.sleep(10);
        }
        assertFalse(beyondBoundRan.get(), "the evaluation beyond the bound was skipped");

        broker.evaluateRulesOnWorker(topic, afterDrainRan::countDown);
        assertTrue(afterDrainRan.await(10, TimeUnit.SECONDS), "capacity came back once the backlog drained");
        assertFalse(beyondBoundRan.get(), "the evaluation beyond the bound never ran");
    }

    @Test
    void drainedRulesReleaseCapacityWhileTheirCallerContextIsBlocked() throws Exception {
        String topic = "devices/d1/metrics";
        Context context = vertx.getOrCreateContext();
        CountDownLatch submitted = new CountDownLatch(1);
        CountDownLatch releaseCaller = new CountDownLatch(1);
        CountDownLatch callerReturned = new CountDownLatch(1);
        CountDownLatch rulesRan = new CountDownLatch(IotMqttBrokerService.MAX_PENDING_RULE_EVALUATIONS);
        CountDownLatch afterDrainRan = new CountDownLatch(1);
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch releaseWorker = new CountDownLatch(1);
        AtomicReference<Throwable> callerFailure = new AtomicReference<>();
        boolean callerQueued = false;
        try {
            broker.ruleWorker.executeBlocking(() -> {
                workerStarted.countDown();
                releaseWorker.await();
                return null;
            }, false);
            context.runOnContext(ignored -> {
                try {
                    for (int i = 0; i < IotMqttBrokerService.MAX_PENDING_RULE_EVALUATIONS; i++) {
                        broker.evaluateRulesOnWorker(topic, rulesRan::countDown);
                    }
                    submitted.countDown();
                    releaseCaller.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    callerFailure.set(interrupted);
                } catch (RuntimeException failure) {
                    callerFailure.set(failure);
                } finally {
                    submitted.countDown();
                    callerReturned.countDown();
                }
            });
            callerQueued = true;
            assertTrue(workerStarted.await(10, TimeUnit.SECONDS), "the worker held the queued rules");
            assertTrue(submitted.await(10, TimeUnit.SECONDS), "the caller submitted the bounded backlog");
            assertNull(callerFailure.get());
            releaseWorker.countDown();
            assertTrue(rulesRan.await(10, TimeUnit.SECONDS), "the rules drained while their caller remained blocked");
            CountDownLatch workerDrained = new CountDownLatch(1);
            broker.ruleWorker.executeBlocking(() -> {
                workerDrained.countDown();
                return null;
            }, false);
            assertTrue(workerDrained.await(10, TimeUnit.SECONDS), "the worker passed the last rule's cleanup");
            broker.evaluateRulesOnWorker(topic, afterDrainRan::countDown);
            assertTrue(afterDrainRan.await(10, TimeUnit.SECONDS), "drained worker capacity is immediately reusable");
        } finally {
            releaseWorker.countDown();
            releaseCaller.countDown();
            if (callerQueued) {
                assertTrue(callerReturned.await(10, TimeUnit.SECONDS), "the caller context was released");
            }
        }
    }

    @Test
    void rejectedRuleDispatchDoesNotConsumePendingCapacity() {
        Vertx rejectedVertx = mock(Vertx.class);
        WorkerExecutor rejectedWorker = mock(WorkerExecutor.class);
        when(rejectedVertx.createSharedWorkerExecutor("floci-iot-mqtt-rules", 1)).thenReturn(rejectedWorker);
        when(rejectedWorker.executeBlocking(ArgumentMatchers.<Callable<Void>>any(), eq(false)))
                .thenThrow(new IllegalStateException("dispatch unavailable"));
        IotMqttBrokerService rejectedBroker = new IotMqttBrokerService(
                config, rejectedVertx, iotService, customAuthorizer, registry, nanoTime::get);
        for (int i = 0; i <= IotMqttBrokerService.MAX_PENDING_RULE_EVALUATIONS; i++) {
            assertThrows(IllegalStateException.class,
                    () -> rejectedBroker.evaluateRulesOnWorker("devices/d1/metrics", () -> {}));
        }
    }

    @Test
    void rulesAreSkippedFromAResetUntilItEnds() throws Exception {
        assertSkipsWaitingAndLaterRules(broker::beforeReset, broker::afterReset);
        assertTrue(rulesRun(), "rules run again once the reset ends");
    }

    @Test
    void rulesAreSkippedFromAStopUntilARestart() throws Exception {
        startBroker();
        assertSkipsWaitingAndLaterRules(broker::stop, this::startBroker);
        assertTrue(rulesRun(), "a publish after the restart runs its rules");
    }

    @Test
    void rulesAreSkippedFromTheShutdownObserverUntilARestart() throws Exception {
        startBroker();
        assertSkipsWaitingAndLaterRules(() -> broker.onShutdownStarted(null), () -> {
            broker.stop();
            startBroker();
        });
        assertTrue(rulesRun(), "a publish after the restart runs its rules");
    }

    @Test
    void aStartDuringAResetDoesNotResumeRules() throws Exception {
        broker.beforeReset();
        startBroker();
        assertFalse(rulesRun(), "a start during the reset leaves rules suspended");

        broker.afterReset();
        assertTrue(rulesRun(), "rules run again once the reset ends");
    }

    @Test
    void aResetEndingAfterShutdownDoesNotResumeRules() throws Exception {
        startBroker();
        broker.beforeReset();
        broker.stop();
        broker.afterReset();
        assertFalse(rulesRun(), "the end of the reset leaves the stopped broker's rules suspended");
    }

    /**
     * The reset controller calls afterReset() on every service, even one whose beforeReset() never
     * ran; such a lone afterReset() leaves the rule state alone, so an evaluation waiting then
     * still runs its rules.
     */
    @Test
    void anAfterResetWithoutABeforeResetKeepsWaitingRules() throws Exception {
        String topic = "devices/d1/metrics";
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean waitingRan = new AtomicBoolean();

        broker.evaluateRulesOnWorker(topic, () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the first evaluation was held", e);
            }
        });
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS), "the first evaluation started");
            broker.evaluateRulesOnWorker(topic, () -> waitingRan.set(true));
            broker.afterReset();
        } finally {
            release.countDown();
        }

        broker.ruleWorker.executeBlocking(() -> null, false).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertTrue(waitingRan.get(), "the evaluation waiting at the lone afterReset() still ran");
    }

    @Test
    void aRetainedWillQueuedBeforeAResetLeavesNoRetainedMessage() throws Exception {
        serveIotWithRuleWriting(mock(DynamoDbItemAccess.class));
        MqttEndpoint device = mqtt5Endpoint("reset-will", 0);
        when(device.will()).thenReturn(new MqttWill(true, "devices/reset/status", Buffer.buffer("offline"),
                1, true, MqttProperties.NO_PROPERTIES));
        broker.handleEndpoint(device, false);
        Context context = vertx.getOrCreateContext();
        AtomicBoolean disconnected = new AtomicBoolean();
        CountDownLatch drained = new CountDownLatch(1);

        context.runOnContext(ignored -> {
            disconnected.set(broker.disconnectClient("reset-will", false));
            broker.beforeReset();
            broker.afterReset();
            context.runOnContext(queued -> drained.countDown());
        });

        assertTrue(drained.await(10, TimeUnit.SECONDS), "the queued will callback ran");
        assertTrue(disconnected.get(), "DeleteConnection ended the session");
        assertTrue(iotService.get().listRetainedMessages(null, null).items().isEmpty());
    }

    /**
     * A lifecycle event is published once the callback that ended its session returns. Here that
     * callback runs a whole reset first, so the event, queued behind it on the same context, is
     * still recorded but skips the rules it was admitted to before the reset.
     */
    @Test
    void aLifecycleEventQueuedBeforeAResetSkipsItsRules() throws Exception {
        String topic = "$aws/events/presence/disconnected/reset-race";
        IotService service = mock(IotService.class);
        when(iotService.get()).thenReturn(service);
        AtomicBoolean rulesRan = new AtomicBoolean();
        doAnswer(invocation -> {
            invocation.<Executor>getArgument(6).execute(() -> rulesRan.set(true));
            return null;
        }).when(service).publish(eq(topic), any(), anyBoolean(), anyInt(), any(), any(), any());
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn("reset-race");
        broker.handleEndpoint(endpoint, false);
        Context context = vertx.getOrCreateContext();
        AtomicBoolean disconnected = new AtomicBoolean();
        CountDownLatch eventHandled = new CountDownLatch(1);

        context.runOnContext(ignored -> {
            disconnected.set(broker.disconnectClient("reset-race", false));
            broker.beforeReset();
            broker.afterReset();
            context.runOnContext(queued -> eventHandled.countDown());
        });

        assertTrue(eventHandled.await(10, TimeUnit.SECONDS), "the queued lifecycle event was handled");
        broker.ruleWorker.executeBlocking(() -> null, false).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertTrue(disconnected.get(), "DeleteConnection ended the session");
        verify(service).publish(eq(topic), any(), anyBoolean(), anyInt(), any(), any(), any());
        assertFalse(rulesRan.get(), "the event's rules, admitted before the reset, were skipped");
    }

    /**
     * A restart whose TLS listener cannot bind fails and leaves rules off; a later successful start
     * turns them on again.
     */
    @Test
    void aFailedRestartKeepsRulesOff() throws Exception {
        startBroker();
        broker.stop();
        awaitClosed(plainPort);
        awaitClosed(tlsPort);
        try (ServerSocket blocker = new ServerSocket()) {
            blocker.bind(new InetSocketAddress("127.0.0.1", tlsPort));

            assertThrows(IllegalStateException.class, broker::startIfEnabled);
            assertFalse(rulesRun(), "a failed restart leaves rules off");
            awaitClosed(plainPort);
        }

        startBroker();
        assertTrue(rulesRun(), "a later successful start turns rules on again");
    }

    /**
     * One evaluation held on a latch, one queued before {@code suspend} runs and one submitted after
     * it, which is refused at admission, then {@code resume} ends the suspension while the queued
     * one still waits: the held evaluation finishes, the queued one skips its rules and the refused
     * one never runs. The barrier is a task on the broker's single-thread rule worker, which runs
     * tasks in submission order, so it completes only after the evaluations before it.
     */
    private void assertSkipsWaitingAndLaterRules(Runnable suspend, Runnable resume) throws Exception {
        String topic = "devices/d1/metrics";
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean firstFinished = new AtomicBoolean();
        AtomicBoolean waitingRan = new AtomicBoolean();
        AtomicBoolean laterRan = new AtomicBoolean();

        broker.evaluateRulesOnWorker(topic, () -> {
            started.countDown();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted while the first evaluation was held", e);
            }
            firstFinished.set(true);
        });
        try {
            assertTrue(started.await(10, TimeUnit.SECONDS), "the first evaluation started");
            broker.evaluateRulesOnWorker(topic, () -> waitingRan.set(true));
            suspend.run();
            broker.evaluateRulesOnWorker(topic, () -> laterRan.set(true));
            resume.run();
        } finally {
            release.countDown();
        }

        broker.ruleWorker.executeBlocking(() -> null, false).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertTrue(firstFinished.get(), "the running evaluation finished");
        assertFalse(waitingRan.get(), "the waiting evaluation was skipped");
        assertFalse(laterRan.get(), "the evaluation submitted during the suspension was refused");
    }

    /** Submits one evaluation and reports whether its rules ran, once the broker's rule worker processed it. */
    private boolean rulesRun() throws Exception {
        AtomicBoolean ran = new AtomicBoolean();
        broker.evaluateRulesOnWorker("devices/d1/metrics", () -> ran.set(true));
        broker.ruleWorker.executeBlocking(() -> null, false).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        return ran.get();
    }

    /** Starts the broker over a real {@link IotService} whose one rule writes every metrics publish to DynamoDB. */
    private void startBrokerWithRuleWriting(DynamoDbItemAccess items) throws Exception {
        serveIotWithRuleWriting(items);
        startBroker();
    }

    private void serveIotWithRuleWriting(DynamoDbItemAccess items) throws Exception {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        EmulatorConfig serviceConfig = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(serviceConfig.defaultRegion()).thenReturn("us-east-1");
        when(serviceConfig.defaultAccountId()).thenReturn("000000000000");
        when(serviceConfig.services().iot().ruleSqlStrict()).thenReturn(false);
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IotService service = new IotService(storageFactory, serviceConfig, new RegionResolver("eu-west-1", "111122223333"),
                mapper, recorder, broker, mock(SqsService.class), mock(SnsService.class),
                mock(S3Service.class), mock(KinesisService.class),
                new DynamoDbFacade(items, mock(DynamoDbTableAccess.class), new RegionResolver("us-east-1", "000000000000")),
                mock(LambdaService.class), mock(FirehoseService.class), mock(CloudWatchLogsService.class), ca,
                new IamPolicyEvaluator(mapper), null);
        when(iotService.get()).thenReturn(service);
        service.createTopicRule("toTable", mapper.readTree("""
                {"sql": "SELECT * FROM 'devices/+/metrics'",
                 "actions": [{"dynamoDBv2": {"putItem": {"tableName": "metrics"}, "roleArn": "r"}}]}
                """), "eu-west-1");
    }

    private record ExpiryTimer(long delayMillis, long id, Handler<Long> handler) {
        void fire() {
            handler.handle(id);
        }
    }

    private List<ExpiryTimer> brokerCapturingExpiryTimers() throws Exception {
        List<ExpiryTimer> timers = new CopyOnWriteArrayList<>();
        Vertx timerVertx = mock(Vertx.class, AdditionalAnswers.delegatesTo(vertx));
        doAnswer(invocation -> {
            long delay = invocation.getArgument(0);
            Handler<Long> handler = invocation.getArgument(1);
            long id = vertx.setTimer(delay, handler);
            timers.add(new ExpiryTimer(delay, id, handler));
            return id;
        }).when(timerVertx).setTimer(anyLong(), any());
        broker = new IotMqttBrokerService(config, timerVertx, iotService, customAuthorizer, registry, nanoTime::get);
        serveIotWithRuleWriting(mock(DynamoDbItemAccess.class));
        return timers;
    }

    private static List<Long> delays(List<ExpiryTimer> timers) {
        return timers.stream().map(ExpiryTimer::delayMillis).toList();
    }

    /** Starts the broker over a real {@link IotService} whose recorder sees every publish the broker hands it. */
    private void startBrokerRecordingPublishes() throws Exception {
        startBrokerWithRuleWriting(mock(DynamoDbItemAccess.class));
    }

    private List<IotPublishEvent> published(String topic) {
        return recorder.recentEvents().stream()
                .filter(event -> event.topic().equals(topic))
                .toList();
    }

    /** The recorded presence events of one type for one client id, in publish order. */
    private List<JsonNode> presence(String eventType, String clientId) {
        String topic = "$aws/events/presence/" + eventType + "/" + clientId;
        return published(topic).stream()
                .map(event -> json(event.payload()))
                .toList();
    }

    /** Every recorded presence event for one client id, in publish order. */
    private List<JsonNode> presenceOf(String clientId) {
        return recorder.recentEvents().stream()
                .filter(event -> event.topic().equals("$aws/events/presence/connected/" + clientId)
                        || event.topic().equals("$aws/events/presence/disconnected/" + clientId))
                .map(event -> json(event.payload()))
                .toList();
    }

    private List<JsonNode> awaitPresence(String eventType, String clientId, int count) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        List<JsonNode> events = presence(eventType, clientId);
        while (events.size() < count) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("expected " + count + " " + eventType + " events for " + clientId + ", got " + events);
            }
            Thread.sleep(10);
            events = presence(eventType, clientId);
        }
        return events;
    }

    private void drainContext() throws InterruptedException {
        CountDownLatch drained = new CountDownLatch(1);
        vertx.runOnContext(ignored -> drained.countDown());
        assertTrue(drained.await(10, TimeUnit.SECONDS), "the Vert.x context did not drain");
    }

    /**
     * Connects and cleanly disconnects one more client and waits for its disconnected event. The
     * plaintext listener handles every connection on one event loop, so by then it has also handled
     * whatever the earlier connections sent and their closes.
     */
    private void barrier() throws Exception {
        String clientId = "barrier-" + System.nanoTime();
        disconnect(connectPlain(clientId));
        awaitPresence("disconnected", clientId, 1);
    }

    private static void awaitDisconnected(MqttClient client) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 10_000;
        while (client.isConnected()) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("client " + client.getClientId() + " is still connected");
            }
            Thread.sleep(10);
        }
    }

    private static MqttSubscribeMessage subscribeMessage(String topicFilter) {
        return subscribeMessage(topicFilter, MqttQoS.AT_MOST_ONCE);
    }

    private static MqttSubscribeMessage subscribeMessage(String topicFilter, MqttQoS qos) {
        MqttTopicSubscription requested = mock(MqttTopicSubscription.class);
        when(requested.topicName()).thenReturn(topicFilter);
        when(requested.qualityOfService()).thenReturn(qos);
        MqttSubscribeMessage message = mock(MqttSubscribeMessage.class);
        when(message.topicSubscriptions()).thenReturn(List.of(requested));
        return message;
    }

    private MqttEndpoint bridgedEndpoint(String clientId, String queryString) {
        SocketAddress bridge = SocketAddress.inetSocketAddress(50123, "127.0.0.1");
        broker.webSocketUpgrades().put(bridge, new IotCustomAuthorizer.WebSocketUpgrade(
                Map.of(), queryString, null, "203.0.113.7", 41233));
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn(clientId);
        when(endpoint.remoteAddress()).thenReturn(bridge);
        return endpoint;
    }

    /** A connected client with a one-second keep-alive. */
    private MqttEndpoint keepAliveEndpoint(String clientId) {
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn(clientId);
        when(endpoint.keepAliveTimeSeconds()).thenReturn(1);
        broker.handleEndpoint(endpoint, false);
        return endpoint;
    }

    @SuppressWarnings("unchecked")
    private static <T> ArgumentCaptor<Handler<T>> handlerCaptor() {
        return ArgumentCaptor.forClass(Handler.class);
    }

    private static List<String> eventTypes(List<JsonNode> events) {
        return events.stream().map(event -> event.get("eventType").asString()).toList();
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.propertyNames().iterator().forEachRemaining(names::add);
        return names;
    }

    private static void assertDashedUuid(String value) {
        assertEquals(UUID.fromString(value).toString(), value, "a dashed lowercase UUID");
    }

    private static JsonNode json(byte[] payload) {
        try {
            return MAPPER.readTree(payload);
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    /** An MQTT 3.1.1 CONNECT over a plain socket, so the test decides exactly which packets the broker sees. */
    private Socket rawConnect(String clientId) throws IOException {
        Socket socket = rawConnect(clientId, 4, 0, null);
        assertArrayEquals(MqttPackets.CONNACK_ACCEPTED, socket.getInputStream().readNBytes(4), "CONNACK accepted");
        return socket;
    }

    private Socket rawConnect(String clientId, int version, int willQos, String willTopic) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", plainPort), 5_000);
        socket.setSoTimeout(5_000);
        MqttPackets.Will will = willTopic == null ? null : new MqttPackets.Will(willQos, willTopic, "offline");
        socket.getOutputStream().write(MqttPackets.connect(clientId, version, null, null, will));
        return socket;
    }

    private static void rawPublish(Socket socket, int qos, String topic, byte[] payload) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        MqttPackets.writeUtf8(body, topic);
        if (qos > 0) {
            body.write(0x00);
            body.write(0x01);
        }
        body.writeBytes(payload);
        socket.getOutputStream().write(MqttPackets.packet(0x30 | (qos << 1), body.toByteArray()));
    }

    /** Subscribes a raw client to one filter at QoS 1 and returns its stream once the broker granted it. */
    private static DataInputStream rawSubscribeQos1(Socket socket, String topicFilter) throws IOException {
        socket.getOutputStream().write(MqttPackets.subscribe(1, topicFilter));
        DataInputStream in = new DataInputStream(socket.getInputStream());
        assertArrayEquals(new byte[] {(byte) 0x90, 0x03, 0x00, 0x01, 0x01}, in.readNBytes(5), "SUBACK granting QoS 1");
        return in;
    }

    /** Reads one QoS 1 PUBLISH and returns its packet identifier. */
    private static int readQos1PublishPacketId(DataInputStream in) throws IOException {
        assertEquals(0x32, in.readUnsignedByte(), "a QoS 1 PUBLISH without DUP or RETAIN");
        int remaining = 0;
        int multiplier = 1;
        int encoded;
        do {
            encoded = in.readUnsignedByte();
            remaining += (encoded & 127) * multiplier;
            multiplier *= 128;
        } while ((encoded & 128) != 0);
        int topicLength = in.readUnsignedShort();
        in.skipNBytes(topicLength);
        int packetId = in.readUnsignedShort();
        in.skipNBytes(remaining - topicLength - 4);
        return packetId;
    }

    /** A client subscribed to one filter whose callback records the topic of every message the broker sends it. */
    private MqttClient subscribedPlain(String clientId, String topicFilter, BlockingQueue<String> topics) throws MqttException {
        MqttClient client = connectPlain(clientId);
        client.setCallback(new MqttCallback() {
            @Override
            public void connectionLost(Throwable cause) {
                // The test disconnects the client itself.
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                topics.add(topic);
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {
                // Subscribers do not publish.
            }
        });
        client.subscribe(topicFilter, 0);
        return client;
    }

    private static MqttEndpoint mqtt5Endpoint(String clientId, int sessionExpiry) {
        MqttEndpoint endpoint = persistentEndpoint(clientId);
        when(endpoint.protocolVersion()).thenReturn(5);
        when(endpoint.connectProperties()).thenReturn(sessionExpiryProperties(sessionExpiry));
        return endpoint;
    }

    private static MqttProperties sessionExpiryProperties(int sessionExpiry) {
        MqttProperties properties = new MqttProperties();
        properties.add(new MqttProperties.IntegerProperty(
                MqttProperties.MqttPropertyType.SESSION_EXPIRY_INTERVAL.value(), sessionExpiry));
        return properties;
    }

    private static void disconnectWithSessionExpiry(MqttEndpoint endpoint, int sessionExpiry) {
        ArgumentCaptor<Handler<MqttDisconnectMessage>> disconnect = handlerCaptor();
        verify(endpoint).disconnectMessageHandler(disconnect.capture());
        disconnect.getValue().handle(MqttDisconnectMessage.create(
                MqttDisconnectReasonCode.NORMAL, sessionExpiryProperties(sessionExpiry)));
    }

    private static void subscribeQos1(MqttEndpoint endpoint, String topicFilter) {
        ArgumentCaptor<Handler<MqttSubscribeMessage>> subscribe = handlerCaptor();
        verify(endpoint).subscribeHandler(subscribe.capture());
        subscribe.getValue().handle(subscribeMessage(topicFilter, MqttQoS.AT_LEAST_ONCE));
    }

    private static MqttEndpoint persistentEndpoint(String clientId) {
        MqttEndpoint endpoint = mock(MqttEndpoint.class);
        when(endpoint.clientIdentifier()).thenReturn(clientId);
        when(endpoint.protocolVersion()).thenReturn(4);
        when(endpoint.isCleanSession()).thenReturn(false);
        when(endpoint.isConnected()).thenReturn(true);
        return endpoint;
    }

    private MqttClient connectPlain(String clientId) throws MqttException {
        return connectPlain(clientId, null);
    }

    private MqttClient connectPlain(String clientId, String willTopic) throws MqttException {
        MqttClient client = new MqttClient("tcp://127.0.0.1:" + plainPort, clientId, new MemoryPersistence());
        MqttConnectOptions options = new MqttConnectOptions();
        options.setConnectionTimeout(10);
        options.setAutomaticReconnect(false);
        if (willTopic != null) {
            options.setWill(willTopic, "offline".getBytes(StandardCharsets.UTF_8), 0, false);
        }
        client.connect(options);
        client.setTimeToWait(10_000);
        return client;
    }

    private static void disconnect(MqttClient client) throws MqttException {
        try {
            if (client.isConnected()) {
                client.disconnect();
            }
        } finally {
            client.close();
        }
    }

    private X509Certificate handshake(KeyManager[] clientKeys) throws Exception {
        try (SSLSocket socket = connectTls(clientKeys)) {
            socket.startHandshake();
            return (X509Certificate) socket.getSession().getPeerCertificates()[0];
        }
    }

    /** A handshake as a device pinned to one protocol version and AWS's suites for it would do. */
    private SSLSession negotiate(String protocol, Set<String> suites) throws Exception {
        try (SSLSocket socket = connectTls(null)) {
            socket.setEnabledProtocols(new String[] {protocol});
            socket.setEnabledCipherSuites(List.of(socket.getSupportedCipherSuites()).stream()
                    .filter(suites::contains).toArray(String[]::new));
            socket.startHandshake();
            return socket.getSession();
        }
    }

    private SSLSocket connectTls(KeyManager[] clientKeys) throws Exception {
        KeyStore trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null, null);
        trust.setCertificateEntry("floci", ca.certificate());
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trust);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(clientKeys, tmf.getTrustManagers(), null);
        SSLSocket socket = (SSLSocket) context.getSocketFactory().createSocket();
        socket.connect(new InetSocketAddress("127.0.0.1", tlsPort), 5_000);
        return socket;
    }

    private static KeyManager[] keyManagers(CertificateGenerator.GeneratedCertificate leaf) throws Exception {
        KeyStore keys = KeyStore.getInstance(KeyStore.getDefaultType());
        keys.load(null, null);
        PrivateKey key = Pem.parsePrivateKey(leaf.privateKeyPem());
        keys.setKeyEntry("device", key, new char[0], new Certificate[] {Pem.parseCertificate(leaf.certificatePem())});
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(keys, new char[0]);
        return kmf.getKeyManagers();
    }

    private static KeyCertOptions pem(CertificateGenerator.GeneratedCertificate leaf) {
        return new PemKeyCertOptions()
                .addCertValue(Buffer.buffer(leaf.certificatePem()))
                .addKeyValue(Buffer.buffer(leaf.privateKeyPem()));
    }

    private static BigInteger serial(CertificateGenerator.GeneratedCertificate leaf) {
        return Pem.parseCertificate(leaf.certificatePem()).getSerialNumber();
    }

    private static boolean accepts(int port) {
        return TcpListenerProbe.accepts(new InetSocketAddress("127.0.0.1", port), 500);
    }

    /** Vert.x resolves close() a moment before the OS releases the port; poll like the lazy-start test. */
    private static void awaitClosed(int port) {
        long deadline = System.currentTimeMillis() + 5_000;
        while (accepts(port)) {
            if (System.currentTimeMillis() > deadline) {
                throw new AssertionError("port " + port + " still accepts connections");
            }
            try {
                Thread.sleep(50);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while waiting for port " + port + " to close", e);
            }
        }
    }

    /** A client key manager with no certificate that records whether the server asked for one. */
    private static final class RecordingKeyManager extends X509ExtendedKeyManager {
        final AtomicBoolean asked = new AtomicBoolean();

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            asked.set(true);
            return null;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
            asked.set(true);
            return null;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return new String[0];
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return new String[0];
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return null;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return null;
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return null;
        }
    }

    /**
     * Starts the broker on the ports {@link FreePorts} picked. FreePorts releases them before the broker binds, so
     * another process on the machine can take one in between; that start is retried on a fresh pair, which the
     * tests read from {@code plainPort} and {@code tlsPort}. A test that blocks a port on purpose calls
     * {@code broker.startIfEnabled()} itself.
     */
    private void startBroker() {
        for (int attempt = 1; ; attempt++) {
            try {
                broker.startIfEnabled();
                return;
            } catch (IllegalStateException e) {
                if (attempt == BIND_ATTEMPTS || !lostItsPort(e)) {
                    throw e;
                }
                movePorts();
            }
        }
    }

    private void movePorts() {
        int[] ports;
        try {
            ports = FreePorts.anyInterfacePorts(2);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        plainPort = ports[0];
        when(config.services().iot().mqtt().port()).thenReturn(plainPort);
        if (config.services().iot().mqtt().tlsPort() > 0) {
            tlsPort = ports[1];
            when(config.services().iot().mqtt().tlsPort()).thenReturn(tlsPort);
        }
    }

    private static boolean lostItsPort(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof BindException
                    || (cause.getMessage() != null && cause.getMessage().contains("Address already in use"))) {
                return true;
            }
        }
        return false;
    }
}
