package io.floci.aws.testing;

import java.io.IOException;
import java.net.ServerSocket;
import java.net.SocketException;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Holds an accept call open after the proxy closes its listener. */
public final class ProxyListenerShutdown {

    private final ServerSocket listener = mock(ServerSocket.class);
    private final CountDownLatch accepting = new CountDownLatch(1);
    private final CountDownLatch closed = new CountDownLatch(1);
    private final CountDownLatch releaseAccept = new CountDownLatch(1);

    public ProxyListenerShutdown() throws IOException {
        when(listener.accept()).thenAnswer(call -> {
            accepting.countDown();
            releaseAccept.await();
            throw new SocketException("Listener closed");
        });
        doAnswer(call -> {
            closed.countDown();
            return null;
        }).when(listener).close();
    }

    public ServerSocket listener() {
        return listener;
    }

    public void assertStopWaitsForAcceptLoop(Runnable stop) throws Exception {
        FutureTask<Void> stopped = new FutureTask<>(stop, null);
        try {
            assertTrue(accepting.await(5, TimeUnit.SECONDS), "accept loop never entered accept");
            Thread stopping = Thread.ofVirtual().start(stopped);
            assertTrue(closed.await(5, TimeUnit.SECONDS), "stop never closed the listener");
            assertEquals(Thread.State.TIMED_WAITING, ThreadStates.awaitState(stopping,
                    Set.of(Thread.State.TIMED_WAITING, Thread.State.TERMINATED), Duration.ofSeconds(5),
                    "stop waiting for the accept loop to exit"));
        } finally {
            releaseAccept.countDown();
        }
        stopped.get(5, TimeUnit.SECONDS);
    }
}
