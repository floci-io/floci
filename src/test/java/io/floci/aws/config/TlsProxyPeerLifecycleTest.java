package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import io.vertx.core.net.NetSocket;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Controllable socket futures exercise close/connect and error races without relying on network timing. */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class TlsProxyPeerLifecycleTest {
    private final ProxyPeerAddresses peers = new ProxyPeerAddresses();
    private final NetSocket front = mock(NetSocket.class);
    private final NetSocket back = mock(NetSocket.class);
    private final Promise<NetSocket> connected = Promise.promise();
    private final Promise<Void> initialWrite = Promise.promise();
    private final Promise<Void> frontPipe = Promise.promise();
    private final Promise<Void> backPipe = Promise.promise();
    private final SocketAddress client = SocketAddress.inetSocketAddress(32000, "127.0.0.1");
    private final SocketAddress server = SocketAddress.inetSocketAddress(4510, "127.0.0.1");
    private final SocketAddress original = SocketAddress.inetSocketAddress(41000, "192.0.2.10");
    private final NetClient netClient = mock(NetClient.class);
    private final TlsProxyServer.ClientHelloDeadline deadline = mock(TlsProxyServer.ClientHelloDeadline.class);
    private TlsProxyServer proxy;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.tls().enabled()).thenReturn(true);
        when(config.port()).thenReturn(4566);
        when(config.tls().awsHttpsPort()).thenReturn(4567);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(deadline.arm(any())).thenReturn(42L);
        NetServer listener = mock(NetServer.class);
        when(listener.listen()).thenReturn(Future.succeededFuture(listener));
        Vertx vertx = mock(Vertx.class);
        when(vertx.createNetServer(any(NetServerOptions.class))).thenReturn(listener);
        when(vertx.createNetClient()).thenReturn(netClient);
        when(netClient.connect(4510, "127.0.0.1")).thenReturn(connected.future());
        when(front.remoteAddress()).thenReturn(original);
        when(back.localAddress()).thenReturn(client);
        when(back.remoteAddress()).thenReturn(server);
        when(back.write(any(Buffer.class))).thenAnswer(invocation -> {
            assertEquals(original, peers.resolve(client, server), "identity must precede the first write");
            return initialWrite.future();
        });
        when(front.pipeTo(back)).thenReturn(frontPipe.future());
        when(back.pipeTo(front)).thenReturn(backPipe.future());
        proxy = new TlsProxyServer(vertx, config, "127.0.0.1", 4510, 4511, deadline,
                key -> Optional.empty(), List.of(), peers);
        proxy.routeServerNames(port -> true, (port, name, aliases) -> null);
        ArgumentCaptor<Handler<NetSocket>> accept = ArgumentCaptor.captor();
        verify(listener, times(2)).connectHandler(accept.capture());
        accept.getAllValues().getLast().handle(front);
    }

    @AfterEach
    void tearDown() {
        proxy.stop();
    }

    private void dispatch() {
        ArgumentCaptor<Handler<Buffer>> data = ArgumentCaptor.captor();
        verify(front).handler(data.capture());
        data.getValue().handle(Buffer.buffer("GET / HTTP/1.1\r\n\r\n"));
    }

    private void closeFront() {
        ArgumentCaptor<Handler<Void>> close = ArgumentCaptor.captor();
        verify(front).closeHandler(close.capture());
        close.getValue().handle(null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"front", "stop"})
    void lateBackendConnectCannotPublishAfterCloseOrStop(String reason) {
        dispatch();
        if (reason.equals("front")) {
            closeFront();
        } else {
            proxy.stop();
        }
        connected.complete(back);
        assertEquals(client, peers.resolve(client, server));
        verify(back).close();
        verify(back, never()).write(any(Buffer.class));
        verify(front, never()).pipeTo(back);
    }

    @Test
    void failedConnectClosesFrontWithoutPublishingIdentity() {
        dispatch();
        connected.fail("connection refused");
        assertEquals(client, peers.resolve(client, server));
        verify(front).close();
        verify(back, never()).write(any(Buffer.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"write", "frontPipe", "backPipe"})
    void failureRemovesIdentityAndClosesBothSocketsOnce(String reason) {
        dispatch();
        connected.complete(back);
        assertEquals(original, peers.resolve(client, server));
        switch (reason) {
            case "write" -> initialWrite.fail("write failed");
            case "frontPipe" -> frontPipe.fail("front pipe failed");
            case "backPipe" -> backPipe.fail("back pipe failed");
            default -> throw new IllegalArgumentException(reason);
        }
        assertEquals(client, peers.resolve(client, server));
        verify(front, times(1)).close();
        verify(back, times(1)).close();
        proxy.stop();
        closeFront();
        assertEquals(client, peers.resolve(client, server));
        verify(front, times(1)).close();
        verify(back, times(1)).close();
    }

    @Test
    void frontErrorBeforeDispatchClosesTheIdleConnection() {
        ArgumentCaptor<Handler<Throwable>> error = ArgumentCaptor.captor();
        verify(front).exceptionHandler(error.capture());
        error.getValue().handle(new IllegalStateException("read failed"));
        verify(front).close();
        verify(netClient, never()).connect(4510, "127.0.0.1");
    }

    @Test
    void stopClosesAnIdleFrontAndIsIdempotent() {
        proxy.stop();
        proxy.stop();
        verify(front, times(1)).close();
        verify(netClient, never()).connect(4510, "127.0.0.1");
    }

    @ParameterizedTest
    @ValueSource(strings = {"error", "stop", "frontClose"})
    void closingAPartialClientHelloCancelsDispatchBeforeTheCloseEvent(String reason) {
        ArgumentCaptor<Handler<Buffer>> data = ArgumentCaptor.captor();
        verify(front).handler(data.capture());
        data.getValue().handle(Buffer.buffer(new byte[]{TlsProxyServer.TLS_HANDSHAKE}));
        ArgumentCaptor<Runnable> expired = ArgumentCaptor.captor();
        verify(deadline).arm(expired.capture());
        switch (reason) {
            case "error" -> {
                ArgumentCaptor<Handler<Throwable>> error = ArgumentCaptor.captor();
                verify(front).exceptionHandler(error.capture());
                error.getValue().handle(new IllegalStateException("read failed"));
            }
            case "stop" -> proxy.stop();
            case "frontClose" -> closeFront();
            default -> throw new IllegalArgumentException(reason);
        }
        verify(deadline).cancel(42L);
        // Model a timer already queued when it was cancelled, without delivering a socket close event.
        expired.getValue().run();
        verify(netClient, never()).connect(4511, "127.0.0.1");
        verify(front).close();
    }

    @Test
    void stoppingWhileTheDeadlineIsBeingArmedCancelsTheReturnedTimer() {
        when(deadline.arm(any())).thenAnswer(invocation -> {
            proxy.stop();
            return 42L;
        });
        ArgumentCaptor<Handler<Buffer>> data = ArgumentCaptor.captor();
        verify(front).handler(data.capture());
        data.getValue().handle(Buffer.buffer(new byte[]{TlsProxyServer.TLS_HANDSHAKE}));
        verify(deadline).cancel(42L);
        verify(netClient, never()).connect(4511, "127.0.0.1");
    }

    @Test
    void aFrontCloseWaitsForBothPipesToDrainBeforeRemovingIdentity() {
        dispatch();
        connected.complete(back);
        closeFront();
        assertEquals(original, peers.resolve(client, server));
        verify(back, never()).close();
        frontPipe.complete();
        assertEquals(original, peers.resolve(client, server));
        backPipe.complete();
        assertEquals(client, peers.resolve(client, server));
        verify(front).close();
        verify(back).close();
    }
}
