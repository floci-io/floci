package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.spectrum.SpectrumInterceptor;
import io.floci.aws.services.redshift.spectrum.SpectrumReadException;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

@Timeout(15)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RedshiftCopyTransactionTest {
    @Test
    void readyForQueryClearsDiscardStateBeforeTheClientParsesRollback() throws Exception {
        withBridgeSockets((client, bridgeClient, bridgeBackend, backend) -> {
            CountDownLatch rollbackParsed = new CountDownLatch(1);
            AtomicBoolean readyForwarded = new AtomicBoolean();
            RedshiftInterceptingBridge.WireFrameTracker tracker = new RedshiftInterceptingBridge.WireFrameTracker(
                    (type, body) -> {
                        if (type == 'Z') {
                            readyForwarded.set(true);
                        }
                    });
            OutputStream output = new FilterOutputStream(bridgeClient.getOutputStream()) {
                @Override
                public void write(byte[] bytes, int offset, int length) throws IOException {
                    out.write(bytes, offset, length);
                    tracker.consume(bytes, offset, length);
                }

                @Override
                public void flush() throws IOException {
                    out.flush();
                    if (readyForwarded.compareAndSet(true, false)) {
                        try {
                            assertTrue(rollbackParsed.await(5, TimeUnit.SECONDS));
                        } catch (InterruptedException exception) {
                            Thread.currentThread().interrupt();
                            throw new IOException(exception);
                        }
                    }
                }
            };
            Socket observedClient = spy(bridgeClient);
            doReturn(output).when(observedClient).getOutputStream();
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try {
                    PostgresWireDecoder decoder = new PostgresWireDecoder(backend.getInputStream());
                    assertEquals('P', decoder.nextMessage().type());
                    assertEquals('B', decoder.nextMessage().type());
                    PostgresWire.write(backend.getOutputStream(), '1');
                    PostgresWire.write(backend.getOutputStream(), '2');
                    backend.getOutputStream().flush();
                    assertEquals('P', decoder.nextMessage().type());
                    assertEquals('B', decoder.nextMessage().type());
                    assertEquals('E', decoder.nextMessage().type());
                    PostgresWire.write(backend.getOutputStream(), 'E',
                            S3CopySimulator.errorBody("25P02", "transaction is aborted"));
                    backend.getOutputStream().flush();
                    assertEquals('S', decoder.nextMessage().type());
                    PostgresWire.write(backend.getOutputStream(), 'Z', new byte[]{'E'});
                    backend.getOutputStream().flush();
                    PostgresWireDecoder.FrontendMessage rollback = decoder.nextMessage();
                    assertEquals('P', rollback.type());
                    assertEquals("ROLLBACK TO SAVEPOINT client_sp", decoder.decodeParse(rollback).sql());
                    rollbackParsed.countDown();
                    PostgresWire.write(backend.getOutputStream(), '1');
                    backend.getOutputStream().flush();
                    assertEquals('B', decoder.nextMessage().type());
                    assertEquals('E', decoder.nextMessage().type());
                    assertEquals('S', decoder.nextMessage().type(), "Rollback must not execute the previous COPY");
                    PostgresWire.write(backend.getOutputStream(), '2');
                    PostgresWire.write(backend.getOutputStream(), 'C', PostgresWire.cStringBytes("ROLLBACK"));
                    PostgresWire.write(backend.getOutputStream(), 'Z', new byte[]{'T'});
                    backend.getOutputStream().flush();
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
            Thread.ofVirtual().start(new RedshiftInterceptingBridge(observedClient, bridgeBackend,
                    mock(S3Service.class), mock(IamService.class))::run);
            OutputStream frontend = client.getOutputStream();
            PostgresWireDecoder responses = new PostgresWireDecoder(client.getInputStream());
            frontend.write(PostgresWireDecoder.encodeParse(new PostgresWireDecoder.ParseMessage("",
                    "COPY events FROM 's3://bucket/data' MAXERROR 2", List.of()),
                    "COPY events FROM 's3://bucket/data' MAXERROR 2"));
            PostgresWire.write(frontend, 'B', new byte[8]);
            frontend.flush();
            assertEquals('1', responses.nextMessage().type());
            assertEquals('2', responses.nextMessage().type());
            ByteArrayOutputStream failed = new ByteArrayOutputStream();
            statement(failed, "", "SELECT count(*) FROM events");
            frontend.write(failed.toByteArray());
            frontend.flush();
            assertEquals('E', responses.nextMessage().type());
            PostgresWire.write(frontend, 'S');
            frontend.flush();
            assertEquals('Z', responses.nextMessage().type());
            frontend.write(PostgresWireDecoder.encodeParse(new PostgresWireDecoder.ParseMessage("",
                    "ROLLBACK TO SAVEPOINT client_sp", List.of()), "ROLLBACK TO SAVEPOINT client_sp"));
            frontend.flush();
            assertEquals('1', responses.nextMessage().type());
            PostgresWire.write(frontend, 'B', new byte[8]);
            PostgresWire.write(frontend, 'E', new byte[5]);
            PostgresWire.write(frontend, 'S');
            frontend.flush();
            server.get(5, TimeUnit.SECONDS);
            assertEquals('2', responses.nextMessage().type());
            assertEquals('C', responses.nextMessage().type());
            assertEquals('T', responses.nextMessage().body()[0]);
        });
    }

    @Test
    void rollbackToSavepointRetainsOwnershipUntilClientSync() throws Exception {
        runCycle(List.of(), List.of("SAVEPOINT client_sp", "ROLLBACK TO SAVEPOINT client_sp"), false);
    }

    @Test
    void fullRollbackBeforeCopyStartsANewOwnedTransaction() throws Exception {
        runCycle(List.of("BEGIN", "ROLLBACK"), List.of(), false);
    }

    @Test
    void syncCompletionWaitsForTheRestOfAnAsynchronousFrame() throws Exception {
        runCycle(List.of(), List.of("SAVEPOINT client_sp"), true);
    }

    @Test
    void commitFailureAtClientSyncReturnsErrorWithoutDroppingSession() throws Exception {
        withBridgeSockets((client, bridgeClient, bridgeBackend, backend) -> {
            S3Service s3 = mock(S3Service.class);
            when(s3.objectExists("bucket", "data")).thenReturn(true);
            when(s3.getObject("bucket", "data")).thenReturn(new S3Object("bucket", "data",
                    "1\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try {
                    serve(backend, false, true, null);
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
            Thread.ofVirtual().start(new RedshiftInterceptingBridge(bridgeClient, bridgeBackend, s3,
                    mock(IamService.class))::run);
            ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
            statement(pipeline, "copy", "COPY events FROM 's3://bucket/data' MAXERROR 2");
            pipeline.writeBytes(PostgresWire.frame('S', new byte[0]));
            client.getOutputStream().write(pipeline.toByteArray());
            client.getOutputStream().flush();
            PostgresWireDecoder decoder = new PostgresWireDecoder(client.getInputStream());
            boolean sawError = false;
            boolean sawReady = false;
            while (true) {
                PostgresWireDecoder.FrontendMessage response = decoder.nextMessage();
                assertNotNull(response, "COPY must leave the connection usable");
                if (response.type() == 'E') {
                    sawError = true;
                } else if (response.type() == 'Z') {
                    sawReady = true;
                    assertEquals('I', response.body()[0], "The aborted cycle must report Idle at Sync");
                    break;
                }
            }
            assertTrue(sawError, "Commit failure must report an error frame to the client");
            assertTrue(sawReady, "The client must receive ReadyForQuery");
            server.get(5, TimeUnit.SECONDS);
        });
    }

    @ParameterizedTest
    @CsvSource({"false,false", "false,true", "true,false", "true,true"})
    void failedCopyCycleRollsBackWhenSyncWasQueuedOrSentAfterError(boolean queuedSync, boolean localFailure)
            throws Exception {
        withBridgeSockets((client, bridgeClient, bridgeBackend, backend) -> {
            S3Service s3 = mock(S3Service.class);
            when(s3.objectExists("bucket", "data")).thenReturn(true);
            when(s3.getObject("bucket", "data")).thenReturn(new S3Object("bucket", "data",
                    "1\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
            List<String> commands = new ArrayList<>();
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try {
                    new FakeCopyBackend(backend).serveUntilSync(false, commands::add);
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
            SpectrumInterceptor spectrum = inlineMock(SpectrumInterceptor.class);
            SpectrumInterceptor.Plan.Query plan = new SpectrumInterceptor.Plan.Query(null, null, null, "refused");
            when(spectrum.plan(eq("SELECT * FROM external_refused"), any(SpectrumSession.class))).thenReturn(plan);
            when(spectrum.execute(eq(plan), eq("000000000000"), eq("dev"), eq(bridgeBackend)))
                    .thenThrow(new SpectrumReadException("42501", "Local Spectrum permission refusal"));
            Thread.ofVirtual().start(new RedshiftInterceptingBridge(bridgeClient, bridgeBackend, s3,
                    mock(IamService.class), "000000000000", List.of(), spectrum, "000000000000:cluster", "dev")::run);
            ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
            statement(pipeline, "copy", "COPY events FROM 's3://bucket/data' MAXERROR 2");
            statement(pipeline, "failure", localFailure ? "SELECT * FROM external_refused" : "SELECT 1 / 0");
            if (queuedSync) {
                PostgresWire.write(pipeline, 'S');
            }
            client.getOutputStream().write(pipeline.toByteArray());
            client.getOutputStream().flush();
            PostgresWireDecoder decoder = new PostgresWireDecoder(client.getInputStream());
            boolean sawError = false;
            while (true) {
                PostgresWireDecoder.FrontendMessage response = decoder.nextMessage();
                assertNotNull(response);
                if (response.type() == 'E') {
                    sawError = true;
                    if (!queuedSync) {
                        PostgresWire.write(client.getOutputStream(), 'S');
                        client.getOutputStream().flush();
                    }
                } else if (response.type() == 'Z') {
                    assertEquals('I', response.body()[0]);
                    break;
                }
            }
            server.get(5, TimeUnit.SECONDS);
            assertTrue(sawError);
            assertTrue(commands.contains("BEGIN"), "COPY must own the transaction");
            assertEquals(List.of("BEGIN", "ROLLBACK"), commands.stream()
                    .filter(sql -> sql.equals("BEGIN") || sql.equals("ROLLBACK") || sql.equals("COMMIT"))
                    .toList(), "A failed owned COPY cycle must roll back, including local Spectrum errors");
        });
    }

    private void runCycle(List<String> before, List<String> after, boolean fragmentNotice) throws Exception {
        withBridgeSockets((client, bridgeClient, bridgeBackend, backend) -> {
            S3Service s3 = mock(S3Service.class);
            when(s3.objectExists("bucket", "data")).thenReturn(true);
            when(s3.getObject("bucket", "data")).thenReturn(new S3Object("bucket", "data",
                    "1\n".getBytes(StandardCharsets.UTF_8), "text/plain"));
            Semaphore midFrameTimeout = new Semaphore(0);
            Socket observedBackend = observePumpTimeout(bridgeBackend, midFrameTimeout);
            CompletableFuture<Void> server = CompletableFuture.runAsync(() -> {
                try {
                    serve(backend, fragmentNotice, false, midFrameTimeout);
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
            Thread.ofVirtual().start(new RedshiftInterceptingBridge(bridgeClient, observedBackend, s3,
                    mock(IamService.class))::run);
            ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
            int index = 0;
            for (String sql : before) {
                statement(pipeline, "stmt" + index++, sql);
            }
            statement(pipeline, "copy", "COPY events FROM 's3://bucket/data' MAXERROR 2");
            for (String sql : after) {
                statement(pipeline, "stmt" + index++, sql);
            }
            if (!fragmentNotice) {
                pipeline.writeBytes(PostgresWire.frame('S', new byte[0]));
            }
            client.getOutputStream().write(pipeline.toByteArray());
            client.getOutputStream().flush();
            if (fragmentNotice) {
                assertTrue(midFrameTimeout.tryAcquire(5, TimeUnit.SECONDS),
                        "Pump must read the incomplete notice before client Sync");
                PostgresWire.write(client.getOutputStream(), 'S');
                client.getOutputStream().flush();
            }
            PostgresWireDecoder decoder = new PostgresWireDecoder(client.getInputStream());
            int completed = 0;
            while (true) {
                PostgresWireDecoder.FrontendMessage response = decoder.nextMessage();
                assertNotNull(response, "COPY must leave the connection usable");
                assertFalse(response.type() == 'E', () -> "Unexpected COPY error: "
                        + new String(response.body(), StandardCharsets.UTF_8));
                if (response.type() == 'C') {
                    completed++;
                } else if (response.type() == 'Z') {
                    assertEquals('I', response.body()[0], "The implicit cycle must finish at client Sync");
                    break;
                }
            }
            assertEquals(before.size() + after.size() + 1, completed);
            server.get(5, TimeUnit.SECONDS);
        });
    }

    private static void withBridgeSockets(BridgeSocketTest test) throws Exception {
        try (ServerSocket clients = new ServerSocket(0, 50, InetAddress.getLoopbackAddress()); ServerSocket backends = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Socket client = new Socket(clients.getInetAddress(), clients.getLocalPort()); Socket bridgeClient = clients.accept();
                Socket bridgeBackend = new Socket(backends.getInetAddress(), backends.getLocalPort()); Socket backend = backends.accept()) {
            client.setSoTimeout(5000);
            backend.setSoTimeout(5000);
            test.run(client, bridgeClient, bridgeBackend, backend);
        }
    }

    @FunctionalInterface
    private interface BridgeSocketTest {
        void run(Socket client, Socket bridgeClient, Socket bridgeBackend, Socket backend) throws Exception;
    }

    private static void statement(ByteArrayOutputStream output, String name, String sql) throws IOException {
        output.writeBytes(PostgresWireDecoder.encodeParse(new PostgresWireDecoder.ParseMessage(name, sql, List.of()), sql));
        PostgresWire.write(output, 'B', PostgresWire.cStringBytes(name), PostgresWire.cStringBytes(name), new byte[6]);
        PostgresWire.write(output, 'E', PostgresWire.cStringBytes(name), new byte[4]);
    }

    private static Socket observePumpTimeout(Socket backend, Semaphore midFrameTimeout) throws IOException {
        InputStream input = new FilterInputStream(backend.getInputStream()) {
            private final RedshiftInterceptingBridge.WireFrameTracker tracker =
                    new RedshiftInterceptingBridge.WireFrameTracker((type, body) -> {
                        // Only frame boundaries matter to the timeout observation.
                    });

            @Override
            public int read(byte[] bytes) throws IOException {
                try {
                    int count = in.read(bytes);
                    if (count > 0) {
                        tracker.consume(bytes, 0, count);
                    }
                    return count;
                } catch (SocketTimeoutException exception) {
                    if (!tracker.betweenMessages()) {
                        midFrameTimeout.release();
                    }
                    throw exception;
                }
            }
        };
        Socket observed = spy(backend);
        doReturn(input).when(observed).getInputStream();
        return observed;
    }

    private static void serve(Socket socket, boolean fragmentNotice, boolean failCommit,
                              Semaphore midFrameTimeout) throws Exception {
        new FakeCopyBackend(socket).serveUntilSync(failCommit, sql -> {
            if (fragmentNotice && sql.equals("SAVEPOINT client_sp")) {
                byte[] notice = PostgresWire.frame('N', S3CopySimulator.errorBody("00000", "async notice"));
                socket.getOutputStream().write(notice, 0, 3);
                socket.getOutputStream().flush();
                assertEquals('H', new PostgresWireDecoder(socket.getInputStream()).nextMessage().type(),
                        "Client Sync must request backend completion while the notice is incomplete");
                midFrameTimeout.drainPermits();
                assertTrue(midFrameTimeout.tryAcquire(5, TimeUnit.SECONDS),
                        "Pump must time out mid-notice while client Sync is pending");
                socket.getOutputStream().write(notice, 3, notice.length - 3);
                socket.getOutputStream().flush();
            }
        });
    }
}
