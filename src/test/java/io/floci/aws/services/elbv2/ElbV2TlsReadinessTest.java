package io.floci.aws.services.elbv2;

import io.floci.aws.testing.ParallelLocks;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLProtocolException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@ResourceLock(ParallelLocks.PORTS)
class ElbV2TlsReadinessTest {

    @Test
    void connectionRefusalBeforeBindDoesNotEndReadiness() throws Exception {
        try (ServerSocket listener = new ServerSocket()) {
            int port = unusedLoopbackPort();
            AtomicInteger refusals = new AtomicInteger();
            ElbV2TlsReadiness.await(() -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 500);
                    try (Socket accepted = listener.accept()) {
                        accepted.getOutputStream().write(42);
                        socket.setSoTimeout(500);
                        assertEquals(42, socket.getInputStream().read());
                    }
                } catch (ConnectException refusal) {
                    assertEquals(1, refusals.incrementAndGet());
                    listener.bind(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
                    listener.setSoTimeout(500);
                    throw refusal;
                }
            });
            assertEquals(1, refusals.get());
        }
    }

    @Test
    void resetConnectionBeforeTlsReplacementDoesNotEndReadiness() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            listener.setSoTimeout(500);
            ElbV2TlsReadiness.await(() -> ElbV2TlsReadiness.connect(() -> {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(),
                            listener.getLocalPort()), 500);
                    socket.setSoTimeout(500);
                    try (Socket accepted = listener.accept()) {
                        if (attempts.incrementAndGet() == 1) {
                            accepted.setSoLinger(true, 0);
                        } else {
                            accepted.getOutputStream().write(42);
                        }
                    }
                    assertEquals(42, socket.getInputStream().read());
                }
                return null;
            }));
            assertEquals(2, attempts.get());
        }
    }

    @Test
    void connectionResetIsRetryableOnlyDuringSetup() {
        IOException failure = new SocketException("Connection reset by peer");
        Exception classified = assertThrows(IOException.class, () -> ElbV2TlsReadiness.connect(() -> {
            throw failure;
        }));
        assertSame(failure, classified.getCause());
        assertTrue(ElbV2TlsReadiness.isRetryable(classified));
        assertFalse(ElbV2TlsReadiness.isRetryable(failure));
    }

    @Test
    void permanentlyStoppedListenerStillTimesOut() throws Exception {
        int port = unusedLoopbackPort();
        assertThrows(ConditionTimeoutException.class, () -> ElbV2TlsReadiness.await(
                Duration.ofMillis(350), () -> {
                    try (Socket socket = new Socket()) {
                        socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 500);
                        fail("Stopped listener unexpectedly accepted a connection");
                    }
                }));
    }

    @Test
    void wrongResponseStillTimesOut() {
        assertThrows(ConditionTimeoutException.class, () -> ElbV2TlsReadiness.await(
                Duration.ofMillis(350), () -> assertEquals("winner", "wrong listener")));
    }

    @Test
    void transientHandshakeFailureRetainsAcceptedRetry() {
        AtomicInteger attempts = new AtomicInteger();
        ElbV2TlsReadiness.await(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new SSLHandshakeException("TLS material not installed yet");
            }
        });
        assertEquals(2, attempts.get());
    }

    @Test
    void nonTlsBackendIsRetryableOnlyDuringSetup() {
        IOException failure = new SSLException("Unrecognized SSL message, plaintext connection?");
        Exception classified = assertThrows(IOException.class, () -> ElbV2TlsReadiness.connect(() -> {
            throw failure;
        }));
        assertSame(failure, classified.getCause());
        assertTrue(ElbV2TlsReadiness.isRetryable(classified));
        assertFalse(ElbV2TlsReadiness.isRetryable(failure));
    }

    @Test
    void unrelatedIoFailureIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        IOException failure = new IOException("Unexpected protocol failure");
        assertSame(failure, assertThrows(IOException.class, () -> ElbV2TlsReadiness.await(() -> {
            attempts.incrementAndGet();
            throw failure;
        })));
        assertEquals(1, attempts.get());
    }

    @Test
    void transientRecordFailureDuringHandshakeIsRetried() {
        AtomicInteger attempts = new AtomicInteger();
        ElbV2TlsReadiness.await(() -> ElbV2TlsReadiness.connect(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw new SSLProtocolException("TLS backend not installed yet");
            }
            return null;
        }));
        assertEquals(2, attempts.get());
    }

    @Test
    void unrelatedConnectionSetupFailureIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        IOException failure = new IOException("Unexpected setup failure");
        assertSame(failure, assertThrows(IOException.class, () -> ElbV2TlsReadiness.await(
                () -> ElbV2TlsReadiness.connect(() -> {
                    attempts.incrementAndGet();
                    throw failure;
                }))));
        assertEquals(1, attempts.get());
    }

    @Test
    void applicationRecordFailureAfterHandshakeIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        SSLProtocolException failure = new SSLProtocolException("Invalid application record");
        assertSame(failure, assertThrows(SSLProtocolException.class, () -> ElbV2TlsReadiness.await(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw failure;
            }
        })));
        assertEquals(1, attempts.get());
    }

    @Test
    void applicationResetAfterHandshakeIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        SocketException failure = new SocketException("Connection reset during response");
        assertSame(failure, assertThrows(SocketException.class, () -> ElbV2TlsReadiness.await(() -> {
            if (attempts.incrementAndGet() == 1) {
                throw failure;
            }
        })));
        assertEquals(1, attempts.get());
    }

    private static int unusedLoopbackPort() throws IOException {
        try (ServerSocket reservation = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return reservation.getLocalPort();
        }
    }
}
