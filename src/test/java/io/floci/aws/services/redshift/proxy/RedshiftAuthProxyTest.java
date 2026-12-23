package io.floci.aws.services.redshift.proxy;

import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.rds.proxy.RdsProxyTlsCertificates;
import io.floci.aws.services.rds.proxy.RdsSigV4Validator;
import io.floci.aws.services.redshift.RedshiftAuditLogPublisher;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.ThreadStates;
import io.floci.aws.testutil.FreePorts;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ResourceLock(ParallelLocks.PORTS)
class RedshiftAuthProxyTest {

    @Test
    void aDataApiLoginIsNotRefusedByABrokerCredentialLiveUnderItsRoleName() {
        PasswordValidator broker = (user, password) -> "broker-password".equals(password)
                ? PasswordValidator.AuthResult.MASTER_EQUIVALENT : PasswordValidator.AuthResult.REJECT;

        assertEquals(PasswordValidator.AuthResult.PASSTHROUGH,
                RedshiftAuthProxy.forLogin(broker, "admin", () -> true).validate("IAMR:floci", "role-password"));
        assertEquals(PasswordValidator.AuthResult.REJECT,
                RedshiftAuthProxy.forLogin(broker, "admin", () -> false).validate("IAMR:floci", "role-password"));
        assertEquals(PasswordValidator.AuthResult.REJECT,
                RedshiftAuthProxy.forLogin(broker, "admin", () -> true).validate("admin", "wrong"));
        assertEquals(PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                RedshiftAuthProxy.forLogin(broker, "admin", () -> true).validate("IAMR:floci", "broker-password"));
    }

    @Test
    void failedLoginAuditsTheRequestedUserAndDatabase() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        int port = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", 1, "admin", "password", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, password) -> PasswordValidator.AuthResult.REJECT,
                mock(S3Service.class), mock(IamService.class), "111111111111", List.of(), 5000, 5000, 10, null, audit, null);
        proxy.start(port);
        try (Socket client = new Socket("localhost", port)) {
            client.setSoTimeout(5000);
            client.getOutputStream().write(PostgresWire.startupMessage(Map.of("user", "analyst", "database", "analytics")));
            client.getOutputStream().flush();
            assertEquals(9, client.getInputStream().readNBytes(9).length);
            PostgresWire.write(client.getOutputStream(), 'p', "bad\0".getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            assertEquals('E', client.getInputStream().read());
            verify(audit, timeout(2000)).publishRegisteredConnection(eq("111111111111"), eq("c1"), eq("analytics"),
                    eq("analyst"), eq("authentication failure"), anyString(), anyInt());
        }
    }

    @Test
    void successfulLoginAndActivityUseTheRequestedIdentity() throws Exception {
        fakeBackend = new ServerSocket(0);
        Thread.ofVirtual().start(() -> {
            try (Socket backend = fakeBackend.accept()) {
                PostgresWire.readStartup(backend.getInputStream(), 10000, "startup");
                PostgresWire.write(backend.getOutputStream(), 'R', new byte[4]);
                PostgresWire.write(backend.getOutputStream(), 'Z', new byte[]{'I'});
                backend.getOutputStream().flush();
                PostgresWire.read(backend.getInputStream(), 10000, "query");
            } catch (IOException expected) {
                // Closing the test sockets ends the fake server.
            }
        });
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        int port = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(), "admin", "password", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, password) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), "111111111111", List.of(), 5000, 5000, 10, null, audit, null);
        proxy.start(port);
        try (Socket client = new Socket("localhost", port)) {
            client.setSoTimeout(5000);
            client.getOutputStream().write(PostgresWire.startupMessage(Map.of("user", "analyst", "database", "analytics")));
            client.getOutputStream().flush();
            assertEquals(9, client.getInputStream().readNBytes(9).length);
            PostgresWire.write(client.getOutputStream(), 'p', "password\0".getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            assertEquals('R', PostgresWire.read(client.getInputStream(), 10000, "authenticated").type());
            assertEquals('Z', PostgresWire.read(client.getInputStream(), 10000, "ready").type());
            PostgresWire.write(client.getOutputStream(), 'Q', "SELECT 1\0".getBytes(StandardCharsets.UTF_8));
            client.getOutputStream().flush();
            verify(audit, timeout(2000)).publishRegisteredActivity("111111111111", "c1", "analytics", "analyst", "SELECT 1");
            verify(audit, timeout(2000)).publishRegisteredConnection(eq("111111111111"), eq("c1"), eq("analytics"),
                    eq("analyst"), eq("authenticated"), anyString(), anyInt());
        }
    }

    @TempDir
    Path tempDir;

    private RedshiftAuthProxy proxy;
    private ServerSocket fakeBackend;

    @AfterEach
    void tearDown() throws IOException {
        if (proxy != null) {
            proxy.stop();
        }
        if (fakeBackend != null && !fakeBackend.isClosed()) {
            fakeBackend.close();
        }
    }

    @Test
    void bridgesClientBytesToTheBackendAfterASuccessfulPasswordAuth() throws Exception {
        // The fake backend accepts one connection and records the first bytes it receives
        // from the proxy (the forwarded PostgreSQL startup packet).
        fakeBackend = new ServerSocket(0);
        AtomicReference<byte[]> seenByBackend = new AtomicReference<>();
        CountDownLatch backendDone = new CountDownLatch(1);
        Thread.ofVirtual().start(() -> {
            try (Socket s = fakeBackend.accept()) {
                InputStream in = s.getInputStream();
                byte[] buf = new byte[256];
                int n = in.read(buf);
                byte[] out = new byte[Math.max(n, 0)];
                System.arraycopy(buf, 0, out, 0, out.length);
                seenByBackend.set(out);
                backendDone.countDown();
            } catch (IOException ignored) {
                backendDone.countDown();
            }
        });

        int proxyPort = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(),
                "admin", "Secret123", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 100);
        proxy.start(proxyPort);

        try (Socket client = new Socket("localhost", proxyPort)) {
            // Minimal PostgreSQL v3 startup: length(4) + protocol(4) + "user\0admin\0\0"
            OutputStream out = client.getOutputStream();
            byte[] params = "user\0admin\0\0".getBytes(StandardCharsets.UTF_8);
            int len = 8 + params.length;
            out.write(new byte[]{(byte) (len >>> 24), (byte) (len >>> 16), (byte) (len >>> 8), (byte) len});
            out.write(new byte[]{0, 3, 0, 0}); // protocol 196608
            out.write(params);
            out.flush();

            // Read the AuthenticationCleartextPassword request ('R') and reply with a password message.
            InputStream in = client.getInputStream();
            assertEquals('R', in.read());
            in.readNBytes(7); // remaining length(4) + auth code(3 of the 4-byte int)

            OutputStream pw = client.getOutputStream();
            byte[] pwBytes = "Secret123\0".getBytes(StandardCharsets.UTF_8);
            pw.write('p');
            int pwLen = 4 + pwBytes.length;
            pw.write(new byte[]{(byte) (pwLen >>> 24), (byte) (pwLen >>> 16), (byte) (pwLen >>> 8), (byte) pwLen});
            pw.write(pwBytes);
            pw.flush();

            assertTrue(backendDone.await(5, TimeUnit.SECONDS), "backend never saw the forwarded startup packet");
            byte[] forwarded = seenByBackend.get();
            assertTrue(forwarded != null && forwarded.length > 0, "proxy forwarded no bytes to the backend");
        }
    }

    @Test
    void neverConnectsToTheBackendWhenTheClientDropsBeforeSendingAStartupPacket() throws Exception {
        // The backend connection is opened only after the client's startup message has been
        // validated; a client that vanishes beforehand must never cause a backend connection.
        fakeBackend = new ServerSocket(0);
        fakeBackend.setSoTimeout(500);

        int proxyPort = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(),
                "admin", "Secret123", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 100);
        proxy.start(proxyPort);

        // Connect, then drop without ever sending a startup packet.
        new Socket("localhost", proxyPort).close();

        assertThrows(SocketTimeoutException.class, fakeBackend::accept,
                "proxy connected to the backend before validating the client's startup message");
    }

    @Test
    void idleClientIsDroppedAfterTheConfiguredHandshakeTimeout() throws Exception {
        fakeBackend = new ServerSocket(0);
        int proxyPort = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(),
                "admin", "Secret123", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), 200, 5000, 100);
        proxy.start(proxyPort);

        try (Socket client = new Socket("localhost", proxyPort)) {
            client.setSoTimeout(5000);
            // Send nothing; the proxy must drop the connection once the handshake timeout
            // elapses. The client observes this as EOF once the proxy closes its end.
            int result = client.getInputStream().read();
            assertEquals(-1, result, "proxy did not drop an idle client after the handshake timeout");
        }
    }

    @Test
    void refusesAConnectionBeyondTheConfiguredLimit() throws Exception {
        fakeBackend = new ServerSocket(0);
        int proxyPort = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(),
                "admin", "Secret123", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 1);
        proxy.start(proxyPort);

        // Hold the proxy's single connection permit from the test thread itself, so the
        // refusal below is deterministic rather than a race against a real first connection.
        Field permitsField = RedshiftAuthProxy.class.getDeclaredField("connectionPermits");
        permitsField.setAccessible(true);
        Semaphore permits = (Semaphore) permitsField.get(proxy);
        assertTrue(permits.tryAcquire(), "expected the single configured permit to be available");

        try (Socket client = new Socket("localhost", proxyPort)) {
            int result = client.getInputStream().read();
            assertEquals(-1, result, "connection was not refused once the connection limit was reached");
        } finally {
            permits.release();
        }
    }

    @Test
    void activeConnectionsCountsOpenClientsAndFallsOnClose() throws Exception {
        fakeBackend = new ServerSocket(0);
        int proxyPort = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(),
                "admin", "Secret123", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 5);
        proxy.start(proxyPort);
        assertEquals(0, proxy.activeConnections());

        try (Socket first = new Socket("localhost", proxyPort); Socket second = new Socket("localhost", proxyPort)) {
            awaitActiveConnections(2);
            first.close();
            awaitActiveConnections(1);
        }
        awaitActiveConnections(0);
    }

    private void awaitActiveConnections(int expected) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (proxy.activeConnections() != expected && System.nanoTime() < deadline) {
            Thread.sleep(25);
        }
        assertEquals(expected, proxy.activeConnections());
    }

    @Test
    void stopWaitsForTheAcceptLoopToExitAfterClosingTheListener() throws Exception {
        CountDownLatch accepting = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        CountDownLatch releaseAccept = new CountDownLatch(1);
        ServerSocket listener = mock(ServerSocket.class);
        when(listener.accept()).thenAnswer(call -> {
            accepting.countDown();
            releaseAccept.await();
            throw new SocketException("Listener closed");
        });
        doAnswer(call -> {
            closed.countDown();
            return null;
        }).when(listener).close();
        proxy = new RedshiftAuthProxy("cluster", "localhost", 1, "admin", "password", "dev",
                mock(RdsSigV4Validator.class), mock(RdsProxyTlsCertificates.class),
                (user, password) -> PasswordValidator.AuthResult.REJECT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 1) {
            @Override
            ServerSocket listenSocket(int port, int backlog) {
                return listener;
            }
        };

        proxy.start(0);
        FutureTask<Void> stopped = new FutureTask<>(proxy::stop, null);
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

    @Test
    void startRetriesTheBindWhileThePortIsMomentarilyStillInUse() throws Exception {
        fakeBackend = new ServerSocket(0);
        int proxyPort = FreePorts.anyInterfacePort();

        // Hold the port, mimicking a just-closed predecessor the kernel has not released
        // yet; free it shortly after so the retrying bind can finally take it.
        ServerSocket squatter = new ServerSocket();
        squatter.setReuseAddress(true);
        squatter.bind(new InetSocketAddress(proxyPort));
        Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(200);
                squatter.close();
            } catch (Exception ignored) {
            }
        });

        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(),
                "admin", "Secret123", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 100);
        proxy.start(proxyPort); // must not throw despite the port being busy at first

        assertTrue(portAccepts(proxyPort), "proxy never bound the port after the squatter released it");
    }

    @Test
    void updateMasterPasswordSwapsTheSnapshotUsedForNewConnections() throws Exception {
        fakeBackend = new ServerSocket(0);
        int proxyPort = FreePorts.anyInterfacePort();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", fakeBackend.getLocalPort(),
                "admin", "old", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 100);
        proxy.start(proxyPort);

        proxy.updateMasterPassword("rotated");

        Field f = RedshiftAuthProxy.class.getDeclaredField("masterPassword");
        f.setAccessible(true);
        assertEquals("rotated", f.get(proxy));
    }

    @Test
    void bindsWithABurstTolerantAcceptBacklog() throws Exception {
        AtomicInteger acceptBacklog = new AtomicInteger();
        proxy = new RedshiftAuthProxy("111111111111:c1", "localhost", 1,
                "admin", "Secret123", "dev",
                mock(RdsSigV4Validator.class), realTls(), (user, pw) -> PasswordValidator.AuthResult.REJECT,
                mock(S3Service.class), mock(IamService.class), 5000, 5000, 100) {
            @Override
            ServerSocket listenSocket(int proxyPort, int backlog) throws IOException {
                acceptBacklog.set(backlog);
                return super.listenSocket(proxyPort, backlog);
            }
        };
        proxy.start(0);
        assertEquals(4096, acceptBacklog.get(),
                "a connection burst must not overflow the proxy's accept queue");
    }

    private RdsProxyTlsCertificates realTls() {
        return new RdsProxyTlsCertificates(FlociCertificateAuthority.loadOrCreate(tempDir.resolve("tls")),
                new CertificateGenerator());
    }

    private static boolean portAccepts(int port) {
        for (int attempt = 0; attempt < 50; attempt++) {
            try (Socket ignored = new Socket("localhost", port)) {
                return true;
            } catch (IOException e) {
                try {
                    Thread.sleep(20);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
        }
        return false;
    }
}
