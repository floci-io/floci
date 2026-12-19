package io.floci.aws.services.opensearch;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientAgent;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.mockito.ArgumentCaptor;

import java.net.BindException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.time.Clock;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class OpenSearchSecurityFrontBindTest {

    private static final int KEPT_PORT = 9201;
    private final Vertx vertx = mock(Vertx.class);
    private final HttpClientAgent client = mock(HttpClientAgent.class);
    private final OpenSearchSecurityFront front = new OpenSearchSecurityFront(vertx, mock(IamService.class),
            Clock.systemUTC(), "domain", "us-east-1", "key", "http://127.0.0.1:1", 64);

    @BeforeEach
    void setUp() {
        when(vertx.createHttpClient(any(HttpClientOptions.class))).thenReturn(client);
        when(vertx.setTimer(anyLong(), any())).thenAnswer(call -> {
            Handler<Long> timer = call.getArgument(1);
            timer.handle(1L);
            return 1L;
        });
    }

    @Test
    void retriesTheKeptPortAfterThePreviousListenerReleasesIt() throws Exception {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        Vertx network = Vertx.vertx();
        try (ServerSocket previous = new ServerSocket(0, 1, loopback)) {
            int port = previous.getLocalPort();
            HttpServerOptions options = new HttpServerOptions().setHost(loopback.getHostAddress()).setPort(port);
            // Keep the socket until the first bind has failed, independent of how quickly the event loop runs.
            when(vertx.createHttpServer(argThat((HttpServerOptions requested) -> requested.getPort() == port)))
                    .thenAnswer(call -> network.createHttpServer(options))
                    .thenAnswer(call -> {
                        previous.close();
                        return network.createHttpServer(options);
                    });

            front.start(port);
            assertEquals(port, front.port());
        } finally {
            front.stop();
            network.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void reportsTheBindFailureWhenThePortStaysBusy() {
        BindException failure = new BindException("Address already in use");
        HttpServer busy = failedListener(failure);
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(busy);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> front.start(KEPT_PORT)).getCause());
        ArgumentCaptor<Long> delays = ArgumentCaptor.forClass(Long.class);
        verify(vertx, times(6)).setTimer(delays.capture(), any());
        assertEquals(List.of(10L, 20L, 40L, 80L, 160L, 320L), delays.getAllValues());
        verify(vertx, times(7)).createHttpServer(any(HttpServerOptions.class));
    }

    @Test
    void stopsRetryingIfTheFailedListenerCannotClose() {
        BindException bindFailure = new BindException("Address already in use");
        IllegalStateException closeFailure = new IllegalStateException("close failed");
        HttpServer busy = failedListener(bindFailure);
        when(busy.close()).thenReturn(Future.failedFuture(closeFailure)).thenReturn(Future.succeededFuture());
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(busy);

        Throwable cause = assertThrows(IllegalStateException.class, () -> front.start(KEPT_PORT)).getCause();

        verify(vertx).createHttpServer(any(HttpServerOptions.class));
        verify(busy, times(2)).close();
        verify(client).close();
        assertSame(bindFailure, cause);
        assertEquals(1, cause.getSuppressed().length);
        assertSame(closeFailure, cause.getSuppressed()[0]);
    }

    @Test
    void propagatesOtherListenerFailuresImmediately() {
        IllegalStateException failure = new IllegalStateException("listener closed");
        HttpServer closed = failedListener(failure);
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(closed);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> front.start(KEPT_PORT)).getCause());
        verify(vertx).createHttpServer(any(HttpServerOptions.class));
    }

    @Test
    void propagatesAnEphemeralPortBindFailureImmediately() {
        BindException failure = new BindException("No free port");
        HttpServer busy = failedListener(failure);
        when(vertx.createHttpServer(any(HttpServerOptions.class))).thenReturn(busy);

        assertSame(failure, assertThrows(IllegalStateException.class, () -> front.start(0)).getCause());
        verify(vertx).createHttpServer(any(HttpServerOptions.class));
    }

    private static HttpServer failedListener(Throwable failure) {
        HttpServer server = mock(HttpServer.class, RETURNS_SELF);
        when(server.listen()).thenReturn(Future.failedFuture(failure));
        when(server.close()).thenReturn(Future.succeededFuture());
        return server;
    }
}
