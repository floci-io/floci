package io.floci.aws.services.apigatewayv2.websocket;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.model.Integration;
import io.floci.aws.services.apigatewayv2.model.Route;
import io.floci.aws.services.apigatewayv2.model.Stage;
import io.floci.aws.testing.ThreadStates;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.ext.web.RoutingContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link WebSocketHandler#completeUpgrade} with the upgrade held open: {@code toWebSocket()} writes the 101 and
 * completes its future afterwards, so what is registered before the future completes is what a client that has read
 * the 101 finds through {@code @connections}. Posts and closes run on their own thread, as {@code @connections} runs
 * on a worker.
 */
class WebSocketCompleteUpgradeTest {

    private static final String CONNECTION_ID = "conn-upgrade-1";

    private final WebSocketConnectionManager connections = new WebSocketConnectionManager();
    private final Promise<ServerWebSocket> upgrade = Promise.promise();
    private final ServerWebSocket socket = mock(ServerWebSocket.class);
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final AtomicReference<Thread> workerThread = new AtomicReference<>();
    private WebSocketHandler handler;
    private RoutingContext ctx;
    private HttpServerRequest request;
    private EmulatorConfig config;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(Optional.empty());
        handler = new WebSocketHandler(null, null, connections, null, null, null, null, null, config, null,
                mock(Vertx.class), null, null, null);
        request = mock(HttpServerRequest.class);
        when(request.toWebSocket()).thenReturn(upgrade.future());
        ctx = mock(RoutingContext.class);
        when(ctx.request()).thenReturn(request);
    }

    @AfterEach
    void tearDown() {
        worker.shutdownNow();
    }

    @Test
    void aConnectionIsFoundOnceTheClientHasReadThe101() {
        completeUpgrade();

        ConnectionInfo info = connections.getConnectionInfo(CONNECTION_ID);
        assertNotNull(info, "registered before the 101");
        assertEquals("203.0.113.7", info.getSourceIp());
        assertFalse(connections.isConnected(CONNECTION_ID));

        upgrade.complete(socket);
        assertTrue(connections.isConnected(CONNECTION_ID));
    }

    @Test
    void aPostBeforeTheSocketIsAttachedWaitsForItAndIsWritten() throws Exception {
        completeUpgrade();

        Future<?> post = onWorker(() -> connections.sendMessage(CONNECTION_ID, "hello"));
        awaitWorkerParked();
        verify(socket, never()).writeTextMessage("hello");

        upgrade.complete(socket);
        post.get(10, TimeUnit.SECONDS);
        verify(socket).writeTextMessage("hello");
    }

    @Test
    void aDeleteBeforeTheSocketIsAttachedClosesItWithoutADisconnect() throws Exception {
        completeUpgrade();

        Future<?> delete = onWorker(() -> connections.closeConnection(CONNECTION_ID));
        awaitWorkerParked();
        verify(socket, never()).close();

        upgrade.complete(socket);
        delete.get(10, TimeUnit.SECONDS);
        verify(socket).close();
        assertTrue(connections.isServerInitiatedClose(CONNECTION_ID));
    }

    @Test
    void aPostWaitingForAnUpgradeThatFailsIsGone() throws Exception {
        completeUpgrade();

        Future<?> post = onWorker(() -> connections.sendMessage(CONNECTION_ID, "hello"));
        awaitWorkerParked();
        upgrade.fail("client went away");

        ExecutionException failed = assertThrows(ExecutionException.class, () -> post.get(10, TimeUnit.SECONDS));
        assertInstanceOf(IllegalStateException.class, failed.getCause());
        verify(socket, never()).writeTextMessage("hello");
    }

    @Test
    void aPostAfterAFailedUpgradeIsGone() {
        completeUpgrade();
        upgrade.fail("client went away");

        assertThrows(IllegalStateException.class, () -> connections.sendMessage(CONNECTION_ID, "hello"));
        assertThrows(IllegalStateException.class, () -> connections.closeConnection(CONNECTION_ID));
    }

    @Test
    void anUpgradeThatThrowsLeavesNoConnection() {
        when(request.toWebSocket()).thenThrow(new IllegalStateException("Request has already been read"));

        assertThrows(IllegalStateException.class, this::completeUpgrade);

        assertNull(connections.getConnectionInfo(CONNECTION_ID));
    }

    @Test
    void aFailedUpgradeLeavesNoConnection() {
        completeUpgrade();

        upgrade.fail("client went away");

        assertNull(connections.getConnectionInfo(CONNECTION_ID));
        assertFalse(connections.isConnected(CONNECTION_ID));
    }

    @Test
    void aSocketWhoseConnectionWasResetDuringTheUpgradeIsClosedWithoutADisconnect() {
        completeUpgrade();
        connections.clear();

        upgrade.complete(socket);

        verify(socket).closeHandler(null);
        verify(socket).close();
        assertNull(connections.getConnectionInfo(CONNECTION_ID));
        assertFalse(connections.isConnected(CONNECTION_ID));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aCloseAfterAResetGivesTheDisconnectEventTheConnectionsOwnRecord() throws Exception {
        ApiGatewayV2Service gateway = mock(ApiGatewayV2Service.class);
        Route disconnect = new Route();
        disconnect.setTarget("integrations/int1");
        when(gateway.findRouteByKey("us-east-1", "api1", "$disconnect")).thenReturn(disconnect);
        when(gateway.getStage("us-east-1", "api1", "dev")).thenReturn(new Stage());
        when(gateway.getIntegration("us-east-1", "api1", "int1")).thenReturn(new Integration());
        WebSocketIntegrationInvoker invoker = mock(WebSocketIntegrationInvoker.class);
        ArgumentCaptor<String> event = ArgumentCaptor.forClass(String.class);
        when(invoker.invoke(eq("us-east-1"), any(), eq("$disconnect"), event.capture(), any(), any(), any()))
                .thenReturn(new WebSocketIntegrationInvoker.IntegrationResult(200, null, null));
        Vertx vertx = mock(Vertx.class);
        when(vertx.executeBlocking(any(Callable.class))).thenAnswer(invocation -> {
            Promise<Object> result = Promise.promise();
            result.complete(invocation.<Callable<Object>>getArgument(0).call());
            return result.future();
        });
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        handler = new WebSocketHandler(gateway, null, connections, null,
                new WebSocketProxyEventBuilder(mapper, new RegionResolver("us-east-1", "000000000000")), invoker,
                null, null, config, null, vertx, null, null, null);
        ConnectionInfo connection = connection();
        connection.setAuthorizer(Map.of("principalId", "user"));
        handler.completeUpgrade(ctx, connection);
        upgrade.complete(socket);
        ArgumentCaptor<Handler<Void>> close = ArgumentCaptor.forClass(Handler.class);
        verify(socket).closeHandler(close.capture());

        connections.clear();
        close.getValue().handle(null);

        JsonNode requestContext = mapper.readTree(event.getValue()).path("requestContext");
        assertEquals("user", requestContext.path("authorizer").path("principalId").asString());
        assertEquals("203.0.113.7", requestContext.path("identity").path("sourceIp").asString());
        assertEquals(1_000L, requestContext.path("connectedAt").asLong());
    }

    private void completeUpgrade() {
        handler.completeUpgrade(ctx, connection());
    }

    private static ConnectionInfo connection() {
        return new ConnectionInfo(CONNECTION_ID, "api1", "dev", "us-east-1", 1_000L, 1_000L, "203.0.113.7",
                "test-agent");
    }

    private Future<?> onWorker(Runnable call) {
        return worker.submit(() -> {
            workerThread.set(Thread.currentThread());
            call.run();
        });
    }

    private void awaitWorkerParked() {
        await().until(() -> workerThread.get() != null);
        ThreadStates.awaitParkedOrDone(workerThread.get());
    }
}
