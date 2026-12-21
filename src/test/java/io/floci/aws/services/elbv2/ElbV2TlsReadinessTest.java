package io.floci.aws.services.elbv2;

import io.floci.aws.testing.ParallelLocks;
import org.awaitility.core.ConditionTimeoutException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLProtocolException;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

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
    void resetBeforeFirstPlainResponseByteDoesNotEndReadiness() throws Exception {
        byte[] request = "ping".getBytes(StandardCharsets.US_ASCII);
        byte[] response = "pong".getBytes(StandardCharsets.US_ASCII);
        AtomicInteger accepted = new AtomicInteger();
        AtomicReference<IOException> serverFailure = new AtomicReference<>();
        try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            listener.setSoTimeout(5000);
            Thread server = Thread.ofVirtual().start(() -> {
                try {
                    try (Socket unserved = listener.accept()) {
                        accepted.incrementAndGet();
                        unserved.setSoLinger(true, 0);
                    }
                    try (Socket served = listener.accept()) {
                        accepted.incrementAndGet();
                        served.getInputStream().readNBytes(request.length);
                        served.getOutputStream().write(response);
                    }
                } catch (IOException failure) {
                    serverFailure.set(failure);
                }
            });
            ElbV2TlsReadiness.await(() -> assertArrayEquals(response,
                    ElbV2TlsReadiness.plainExchange(listener.getLocalPort(), 500, request)));
            server.join();
        }
        assertNull(serverFailure.get());
        assertEquals(2, accepted.get());
    }

    @Test
    void resetOnFirstPlainResponseReadIsRetried() {
        byte[] response = "pong".getBytes(StandardCharsets.US_ASCII);
        AtomicInteger attempts = new AtomicInteger();
        ElbV2TlsReadiness.await(() -> {
            boolean unserved = attempts.incrementAndGet() == 1;
            InputStream served = new ByteArrayInputStream(response);
            assertArrayEquals(response, ElbV2TlsReadiness.readServed(new InputStream() {
                @Override
                public int read() throws IOException {
                    if (unserved) {
                        throw new SocketException("Connection reset");
                    }
                    return served.read();
                }
            }));
        });
        assertEquals(2, attempts.get());
    }

    @Test
    void resetAfterFirstPlainResponseByteIsNotRetried() {
        AtomicInteger attempts = new AtomicInteger();
        SocketException failure = new SocketException("Connection reset");
        assertSame(failure, assertThrows(SocketException.class, () -> ElbV2TlsReadiness.await(() -> {
            attempts.incrementAndGet();
            ElbV2TlsReadiness.readServed(new InputStream() {
                private boolean started;

                @Override
                public int read() throws IOException {
                    if (started) {
                        throw failure;
                    }
                    started = true;
                    return 'H';
                }
            });
        })));
        assertEquals(1, attempts.get());
    }

    @Test
    void plainConnectionClosedWithoutResponseServesNothing() throws Exception {
        assertEquals(0, ElbV2TlsReadiness.readServed(new ByteArrayInputStream(new byte[0])).length);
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
