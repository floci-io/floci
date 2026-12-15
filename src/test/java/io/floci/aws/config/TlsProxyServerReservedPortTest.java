package io.floci.aws.config;

import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.net.NetClient;
import io.vertx.core.net.NetServer;
import io.vertx.core.net.NetServerOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The proxy only reserves a port it holds or still expects to hold. Binding the AWS-HTTPS port is
 * privileged and its failure is non-fatal, so a port the proxy never acquired has to stay
 * available: anything that yields to the proxy on configuration alone would leave it unserved.
 */
@ResourceLock(ParallelLocks.TLS_CONFIG)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class TlsProxyServerReservedPortTest {

    private static TlsProxyServer proxyWith(int flociPort, boolean tlsEnabled, int awsHttpsPort) {
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        when(tls.enabled()).thenReturn(tlsEnabled);
        when(tls.awsHttpsPort()).thenReturn(awsHttpsPort);

        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(flociPort);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.tls()).thenReturn(tls);

        // The listen() future is left uncompleted on purpose: that is the "bind outcome not yet
        // known" state, which must still reserve the port. Tests that need a resolved outcome
        // stage it directly on failedPorts.
        NetServer server = mock(NetServer.class);
        when(server.connectHandler(any())).thenReturn(server);
        when(server.listen()).thenReturn(Future.succeededFuture(server), Promise.<NetServer>promise().future());

        Vertx vertx = mock(Vertx.class);
        when(vertx.createNetClient()).thenReturn(mock(NetClient.class));
        when(vertx.createNetServer(any(NetServerOptions.class))).thenReturn(server);

        return new TlsProxyServer(vertx, config, "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
    }

    /**
     * Variant that resolves listen() to {@code outcome} and lets the caller register a handler
     * before construction, since the bind callback fires during the constructor.
     */
    private static TlsProxyServer proxyWith(int flociPort, boolean tlsEnabled, int awsHttpsPort,
                                            Future<NetServer> outcome,
                                            Consumer<TlsProxyServer> beforeStart) {
        return proxyWith(flociPort, tlsEnabled, awsHttpsPort,
                Future.succeededFuture(mock(NetServer.class)), outcome, beforeStart);
    }

    private static TlsProxyServer proxyWith(int flociPort, boolean tlsEnabled, int awsHttpsPort,
                                            Future<NetServer> publicOutcome,
                                            Future<NetServer> awsHttpsOutcome,
                                            Consumer<TlsProxyServer> beforeStart) {
        EmulatorConfig.TlsConfig tls = mock(EmulatorConfig.TlsConfig.class);
        when(tls.enabled()).thenReturn(tlsEnabled);
        when(tls.awsHttpsPort()).thenReturn(awsHttpsPort);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.port()).thenReturn(flociPort);
        when(config.baseUrl()).thenReturn("http://localhost:4566");
        when(config.tls()).thenReturn(tls);

        NetServer server = mock(NetServer.class);
        when(server.connectHandler(any())).thenReturn(server);
        when(server.listen()).thenReturn(publicOutcome, awsHttpsOutcome);

        Vertx vertx = mock(Vertx.class);
        when(vertx.createNetClient()).thenReturn(mock(NetClient.class));
        when(vertx.createNetServer(any(NetServerOptions.class))).thenReturn(server);

        TlsProxyServer proxy = new TlsProxyServer(vertx, config, "127.0.0.1", 4510, 4511, new ProxyPeerAddresses());
        beforeStart.accept(proxy);
        return proxy;
    }

    @Test
    void reservesTheAwsHttpsPortBeforeTheBindOutcomeIsKnown() {
        TlsProxyServer proxy = proxyWith(4566, true, 443);
        assertTrue(proxy.reservesPort(443),
                "an unresolved bind must still hold the port, or a listener races the proxy for it");
        assertFalse(proxy.boundAwsHttpsPort().isComplete());
    }

    @Test
    void releasesTheAwsHttpsPortOnceItsBindHasFailed() {
        TlsProxyServer proxy = proxyWith(4566, true, 443);
        proxy.failedPorts.add(443);
        assertFalse(proxy.reservesPort(443),
                "a port the proxy failed to bind must stay available to load balancer listeners");
    }

    @Test
    void reservesNothingWhenTlsIsDisabled() {
        TlsProxyServer proxy = proxyWith(4566, false, 443);
        assertFalse(proxy.reservesPort(443));
        assertTrue(proxy.boundAwsHttpsPort().failed());
    }

    @Test
    void doesNotReserveTheAwsHttpsPortWhenItIsDisabled() {
        TlsProxyServer proxy = proxyWith(4566, true, 0);
        assertFalse(proxy.reservesPort(443));
        assertTrue(proxy.boundAwsHttpsPort().failed());
    }

    @Test
    void notifiesHandlersWhenABindFails() {
        List<Integer> released = new ArrayList<>();
        // listen() resolving to a failure is what happens when the privileged port is refused.
        RuntimeException failure = new RuntimeException("permission denied");
        TlsProxyServer proxy = proxyWith(4566, true, 443,
                Future.failedFuture(failure),
                p -> p.onPortReleased(released::add));

        assertTrue(released.contains(443),
                "a listener that yielded 443 has no other way to learn the bind failed");
        assertFalse(proxy.reservesPort(443));
        assertSame(failure, proxy.boundAwsHttpsPort().cause());
    }

    @Test
    void failsStartupWhenThePublicPortCannotBind() {
        assertThrows(IllegalStateException.class, () -> proxyWith(4566, true, 443,
                Future.failedFuture(new RuntimeException("address already in use")),
                Future.succeededFuture(mock(NetServer.class)),
                ignored -> {
                }));
    }

    @Test
    void doesNotReserveAnUnrelatedPort() {
        TlsProxyServer proxy = proxyWith(4566, true, 443);
        assertFalse(proxy.reservesPort(8080));
    }
}
