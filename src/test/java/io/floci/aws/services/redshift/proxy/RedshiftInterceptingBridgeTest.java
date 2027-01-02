package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.RedshiftAuditLogPublisher;
import io.floci.aws.services.redshift.spectrum.BackendSql;
import io.floci.aws.services.redshift.spectrum.SpectrumInterceptor;
import io.floci.aws.services.redshift.spectrum.SpectrumMaterializer;
import io.floci.aws.services.redshift.spectrum.SpectrumQueryPreparation;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.services.redshift.spectrum.SpectrumSqlException;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RedshiftInterceptingBridgeTest {

    @Test
    @Timeout(10)
    void extendedSpectrumReleasesBufferedCloseBeforeTakingBackendOwnership() throws Exception {
        String sql = "ALTER TABLE lake.events ADD PARTITION (dt='today') LOCATION 's3://bucket/today/'";
        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        when(interceptor.plan(eq(sql), any())).thenReturn(new SpectrumInterceptor.Plan.ExternalDdl(
                sql, new SpectrumSession("000000000000", "000000000000:c", "dev", List.of(), false)));
        when(interceptor.execute(any(), anyString(), anyString(), any())).thenReturn(
                new SpectrumInterceptor.Decision.Handled("ALTER TABLE"));
        startBridge(interceptor);
        testClientEnd.setSoTimeout(3000);
        testBackendEnd.setSoTimeout(3000);
        PostgresWireDecoder backendDecoder = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientDecoder = new PostgresWireDecoder(testClientEnd.getInputStream());
        PostgresWireDecoder.ParseMessage previous = new PostgresWireDecoder.ParseMessage("previous", "SELECT 1", List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(previous, previous.sql()));
        testClientEnd.getOutputStream().flush();
        assertEquals('P', backendDecoder.nextMessage().type());
        writeBackendFrame('1', new byte[0]);
        assertEquals('1', clientDecoder.nextMessage().type());

        PostgresWireDecoder.ParseMessage spectrum = new PostgresWireDecoder.ParseMessage("spectrum", sql, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(spectrum, sql));
        testClientEnd.getOutputStream().write(frame('B', concat(cString("spectrum-p"), cString("spectrum"), new byte[6])));
        testClientEnd.getOutputStream().flush();
        assertEquals('1', clientDecoder.nextMessage().type());
        assertEquals('2', clientDecoder.nextMessage().type());
        verify(interceptor, never()).execute(any(), anyString(), anyString(), any());

        AtomicReference<Throwable> backendFailure = new AtomicReference<>();
        Thread backend = Thread.ofVirtual().start(() -> {
            try {
                assertEquals('C', backendDecoder.nextMessage().type());
                assertEquals('H', backendDecoder.nextMessage().type());
                verify(interceptor, never()).execute(any(), anyString(), anyString(), any());
                writeBackendFrame('3', new byte[0]);
                assertEquals('S', backendDecoder.nextMessage().type());
                writeBackendFrame('Z', new byte[]{'I'});
            } catch (Throwable failure) {
                backendFailure.compareAndSet(null, failure);
            }
        });
        ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
        pipeline.write(frame('C', concat(new byte[]{'S'}, cString("previous"))));
        pipeline.write(frame('E', concat(cString("spectrum-p"), new byte[4])));
        pipeline.write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().write(pipeline.toByteArray());
        testClientEnd.getOutputStream().flush();
        for (char expected : new char[]{'3', 'C', 'Z'}) {
            assertEquals(expected, clientDecoder.nextMessage().type());
        }
        backend.join(3000);
        assertFalse(backend.isAlive(), "fake backend did not finish the response sequence");
        if (backendFailure.get() != null) {
            throw new AssertionError("fake backend failed", backendFailure.get());
        }
        verify(interceptor).execute(any(), anyString(), anyString(), any());
    }

    @Test
    void tracksBeginCommandAcrossFragmentedBackendFrames() {
        BackendResponseCoordinator coordinator = new BackendResponseCoordinator(new ExtendedQuerySession());
        RedshiftInterceptingBridge.WireFrameTracker tracker =
                new RedshiftInterceptingBridge.WireFrameTracker(coordinator::onBackendFrame);
        byte[] begin = new byte[]{'C', 0, 0, 0, 10, 'B', 'E', 'G', 'I', 'N', 0};
        tracker.consume(begin, 0, 7);
        assertEquals('I', coordinator.lastReadyStatus());
        tracker.consume(begin, 7, 4);
        assertEquals('T', coordinator.lastReadyStatus());
    }

    private static final Logger LOG = Logger.getLogger(RedshiftInterceptingBridgeTest.class);

    private ServerSocket clientListener;
    private ServerSocket backendListener;
    private Socket testClientEnd;   // test writes client bytes here, reads pump output here
    private Socket bridgeClientEnd; // the bridge's "client" socket
    private Socket bridgeBackendEnd; // the bridge's "backend" socket
    private Socket testBackendEnd;  // test reads what the bridge forwarded, writes backend replies
    private Thread bridgeThread;

    private S3Service s3Stub;

    private void startBridge() throws IOException {
        startBridge(null);
    }

    private void startBridge(SpectrumInterceptor spectrumInterceptor) throws IOException {
        startBridge(spectrumInterceptor, null);
    }

    private void startBridge(SpectrumInterceptor spectrumInterceptor, RedshiftAuditLogPublisher audit) throws IOException {
        openSockets();
        s3Stub = Mockito.mock(S3Service.class);
        RedshiftInterceptingBridge bridge = new RedshiftInterceptingBridge(
                bridgeClientEnd, bridgeBackendEnd, s3Stub, Mockito.mock(IamService.class), "000000000000", List.of(),
                spectrumInterceptor, "000000000000:c", "dev", null, audit, "analyst", null, null);
        bridgeThread = Thread.ofVirtual().name("bridge-under-test").start(bridge::run);
    }

    private void openSockets() throws IOException {
        clientListener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        testClientEnd = new Socket("localhost", clientListener.getLocalPort());
        bridgeClientEnd = clientListener.accept();

        backendListener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        bridgeBackendEnd = new Socket("localhost", backendListener.getLocalPort());
        testBackendEnd = backendListener.accept();
    }

    @Test
    @Timeout(10)
    void multiCommandQueryLogsEveryCommittedUserChange() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        sendAuditQuery("SELECT ';'; /* migration */ CREATE USER alice; ALTER USER alice RENAME TO bob",
                "SELECT 1", "CREATE ROLE", "ALTER ROLE");
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "alice", "Create", null);
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "bob", "Rename", "alice");
    }

    @Test
    @Timeout(10)
    void emptyAndFailedQueriesDoNotMislabelLaterUserChanges() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("; -- empty"));
        nextForwarded();
        testBackendEnd.getOutputStream().write(concat(frame('I', new byte[0]), frame('Z', new byte[]{'I'})));
        testBackendEnd.getOutputStream().flush();
        sendAuditQuery("SELECT broken; CREATE USER skipped", new String[0]);
        sendAuditQuery("CREATE USER actual", "CREATE ROLE");
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "actual", "Create", null);
        verify(audit, never()).publishRegisteredUserChange(anyString(), anyString(), anyString(), eq("skipped"), anyString(), any());
    }

    @Test
    @Timeout(10)
    void implicitTransactionFailureDiscardsEarlierSuccessfulUserChanges() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("CREATE USER rolledback; SELECT broken"));
        nextForwarded();
        testBackendEnd.getOutputStream().write(concat(frame('C', cString("CREATE ROLE")),
                frame('E', cString("failed")), frame('Z', new byte[]{'I'})));
        testBackendEnd.getOutputStream().flush();
        sendAuditQuery("CREATE USER actual", "CREATE ROLE");
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "actual", "Create", null);
        verify(audit, never()).publishRegisteredUserChange(anyString(), anyString(), anyString(), eq("rolledback"), anyString(), any());
    }

    @Test
    @Timeout(10)
    void rollbackInsideAMultiCommandQueryDoesNotPublishDiscardedChanges() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        sendAuditQuery("BEGIN; CREATE USER rolledback; ROLLBACK; CREATE USER actual",
                "BEGIN", "CREATE ROLE", "ROLLBACK", "CREATE ROLE");
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "actual", "Create", null);
        verify(audit, never()).publishRegisteredUserChange(anyString(), anyString(), anyString(), eq("rolledback"), anyString(), any());
    }

    @Test
    @Timeout(10)
    void rollbackToSavepointPreservesOnlyEarlierUserChanges() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        sendAuditQuery("BEGIN; CREATE USER kept; SAVEPOINT s; CREATE USER rolledback; ROLLBACK TO s; COMMIT",
                "BEGIN", "CREATE ROLE", "SAVEPOINT", "CREATE ROLE", "ROLLBACK", "COMMIT");
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "kept", "Create", null);
        verify(audit, never()).publishRegisteredUserChange(anyString(), anyString(), anyString(), eq("rolledback"), anyString(), any());
    }

    @Test
    @Timeout(10)
    void suspendedPortalsDoNotConsumeLaterUserChangeCompletions() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("select", "SELECT 1", List.of());
        pipeline.write(PostgresWireDecoder.encodeParse(parse, parse.sql()));
        pipeline.write(frame('B', concat(cString("portal"), cString("select"), new byte[6])));
        pipeline.write(frame('E', concat(cString("portal"), new byte[]{0, 0, 0, 1})));
        pipeline.write(frame('E', concat(cString("portal"), new byte[4])));
        pipeline.write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().write(pipeline.toByteArray());
        testClientEnd.getOutputStream().flush();
        for (int i = 0; i < 5; i++) {
            nextForwarded();
        }
        testBackendEnd.getOutputStream().write(concat(frame('1', new byte[0]), frame('2', new byte[0]),
                frame('s', new byte[0]), frame('C', cString("SELECT 1")), frame('Z', new byte[]{'I'})));
        testBackendEnd.getOutputStream().flush();
        sendAuditQuery("CREATE USER actual", "CREATE ROLE");
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "actual", "Create", null);
    }

    @Test
    @Timeout(10)
    void rejectedNamedParseDoesNotReplaceTheSqlUsedForUserAudit() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        PostgresWireDecoder.ParseMessage original = new PostgresWireDecoder.ParseMessage("s", "SELECT 1", List.of());
        testClientEnd.getOutputStream().write(concat(PostgresWireDecoder.encodeParse(original, original.sql()), frame('S', new byte[0])));
        nextForwarded();
        nextForwarded();
        testBackendEnd.getOutputStream().write(concat(frame('1', new byte[0]), frame('Z', new byte[]{'I'})));
        testBackendEnd.getOutputStream().flush();
        PostgresWireDecoder replies = new PostgresWireDecoder(testClientEnd.getInputStream());
        assertEquals('1', replies.nextMessage().type());
        assertEquals('Z', replies.nextMessage().type());
        PostgresWireDecoder.ParseMessage rejected = new PostgresWireDecoder.ParseMessage("s", "CREATE USER phantom", List.of());
        testClientEnd.getOutputStream().write(concat(PostgresWireDecoder.encodeParse(rejected, rejected.sql()), frame('S', new byte[0])));
        nextForwarded();
        nextForwarded();
        testBackendEnd.getOutputStream().write(concat(frame('E', cString("duplicate name")), frame('Z', new byte[]{'I'})));
        testBackendEnd.getOutputStream().flush();
        assertEquals('E', replies.nextMessage().type());
        assertEquals('Z', replies.nextMessage().type());
        testClientEnd.getOutputStream().write(concat(frame('B', concat(cString("p"), cString("s"), new byte[6])),
                frame('E', concat(cString("p"), new byte[4])), frame('S', new byte[0])));
        for (int i = 0; i < 3; i++) {
            nextForwarded();
        }
        testBackendEnd.getOutputStream().write(concat(frame('2', new byte[0]), frame('C', cString("SELECT 1")), frame('Z', new byte[]{'I'})));
        testBackendEnd.getOutputStream().flush();
        sendAuditQuery("CREATE USER actual", "CREATE ROLE");
        verify(audit, timeout(2000)).publishRegisteredUserChange("000000000000", "c", "dev", "actual", "Create", null);
        verify(audit, never()).publishRegisteredUserChange(anyString(), anyString(), anyString(), eq("phantom"), anyString(), any());
    }

    private void sendAuditQuery(String sql, String... tags) throws IOException {
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery(sql));
        testClientEnd.getOutputStream().flush();
        nextForwarded();
        for (String tag : tags) {
            testBackendEnd.getOutputStream().write(frame('C', cString(tag)));
        }
        if (tags.length == 0) {
            testBackendEnd.getOutputStream().write(frame('E', cString("failed")));
        }
        testBackendEnd.getOutputStream().write(frame('Z', new byte[]{'I'}));
        testBackendEnd.getOutputStream().flush();
    }

    @AfterEach
    void tearDown() {
        for (Socket s : new Socket[]{testClientEnd, bridgeClientEnd, bridgeBackendEnd, testBackendEnd}) {
            if (s != null && !s.isClosed()) {
                try {
                    s.close();
                } catch (IOException e) {
                    LOG.debugv(e, "Error closing socket during test cleanup");
                }
            }
        }
        for (ServerSocket ss : new ServerSocket[]{clientListener, backendListener}) {
            if (ss != null && !ss.isClosed()) {
                try {
                    ss.close();
                } catch (IOException e) {
                    LOG.debugv(e, "Error closing server socket during test cleanup");
                }
            }
        }
    }

    private PostgresWireDecoder.FrontendMessage nextForwarded() throws IOException {
        return new PostgresWireDecoder(testBackendEnd.getInputStream()).nextMessage();
    }

    @Test
    void rewritesRedshiftCreateTableBeforeForwarding() throws IOException {
        startBridge();
        String ddl = "CREATE TABLE sales (id int ENCODE az64, d date) "
                + "DISTSTYLE KEY DISTKEY (id) COMPOUND SORTKEY (d);";
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery(ddl));
        testClientEnd.getOutputStream().flush();

        PostgresWireDecoder.FrontendMessage forwarded = nextForwarded();
        assertNotNull(forwarded);
        assertEquals('Q', forwarded.type());
        String sent = forwarded.getSql().toUpperCase();
        assertFalse(sent.contains("DISTKEY"), sent);
        assertFalse(sent.contains("SORTKEY"), sent);
        assertFalse(sent.contains("DISTSTYLE"), sent);
        assertFalse(sent.contains("ENCODE"), sent);
        assertTrue(forwarded.getSql().contains("CREATE TABLE sales"), forwarded.getSql());
    }

    @Test
    void forwardsANonDdlQueryByteForByte() throws IOException {
        startBridge();
        byte[] packet = PostgresWireDecoder.encodeQuery("SELECT 'DISTKEY' AS not_a_keyword");
        testClientEnd.getOutputStream().write(packet);
        testClientEnd.getOutputStream().flush();

        assertArrayEquals(packet, nextForwarded().toPacketBytes());
    }

    @Test
    void forwardsAnExtendedProtocolMessageOpaque() throws IOException {
        startBridge();
        byte[] parsePayload = "s1\0SELECT $1\0\0\0".getBytes(StandardCharsets.UTF_8);
        int length = 4 + parsePayload.length;
        byte[] parsePacket = new byte[1 + length];
        parsePacket[0] = 'P';
        parsePacket[1] = (byte) ((length >> 24) & 0xFF);
        parsePacket[2] = (byte) ((length >> 16) & 0xFF);
        parsePacket[3] = (byte) ((length >> 8) & 0xFF);
        parsePacket[4] = (byte) (length & 0xFF);
        System.arraycopy(parsePayload, 0, parsePacket, 5, parsePayload.length);

        testClientEnd.getOutputStream().write(parsePacket);
        testClientEnd.getOutputStream().flush();

        assertArrayEquals(parsePacket, nextForwarded().toPacketBytes());
    }

    @Test
    void rewritesDdlParseWhilePreservingNameAndParameterOids() throws IOException {
        startBridge();
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage(
                "ddl", "CREATE TABLE sales (id int ENCODE az64, d date) "
                        + "DISTSTYLE KEY DISTKEY (id) SORTKEY (d)", List.of(23, 25));
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parse, parse.sql()));
        testClientEnd.getOutputStream().flush();

        PostgresWireDecoder backendDecoder = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder.ParseMessage forwarded = backendDecoder.decodeParse(backendDecoder.nextMessage());

        assertEquals("ddl", forwarded.statementName());
        assertEquals(List.of(23, 25), forwarded.parameterTypeOids());
        String sql = forwarded.sql().toUpperCase();
        assertFalse(sql.contains("DISTSTYLE"), sql);
        assertFalse(sql.contains("DISTKEY"), sql);
        assertFalse(sql.contains("SORTKEY"), sql);
        assertFalse(sql.contains("ENCODE"), sql);
    }

    @Test
    void parameterizedCopyParseFallsOpenByteForByte() throws IOException {
        startBridge();
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage(
                "copy", "COPY t FROM 's3://b/in/data'", List.of(25));
        byte[] packet = PostgresWireDecoder.encodeParse(parse, parse.sql());

        testClientEnd.getOutputStream().write(packet);
        testClientEnd.getOutputStream().flush();

        assertArrayEquals(packet, nextForwarded().toPacketBytes());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @Timeout(15)
    void pipelinedExtendedCopyPreservesResponseOrderAndSyncReadyForQuery(boolean pipelinedSync) throws Exception {
        startBridge();
        Mockito.when(s3Stub.objectExists("b", "in/data")).thenReturn(true);
        Mockito.when(s3Stub.getObject("b", "in/data")).thenReturn(
                new S3Object("b", "in/data", "1|a\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));
        AtomicReference<Throwable> backendFailure = new AtomicReference<>();
        Thread backend = Thread.ofVirtual().start(() -> {
            try {
                PostgresWireDecoder decoder = new PostgresWireDecoder(testBackendEnd.getInputStream());
                assertEquals('C', decoder.nextMessage().type());
                PostgresWireDecoder.ParseMessage parse = decoder.decodeParse(decoder.nextMessage());
                assertEquals("DO $$BEGIN NULL; END$$", parse.sql());
                assertEquals('B', decoder.nextMessage().type());
                assertEquals('D', decoder.nextMessage().type());
                assertEquals('H', decoder.nextMessage().type());
                writeBackendFrame('3', new byte[0]);
                writeBackendFrame('1', new byte[0]);
                writeBackendFrame('2', new byte[0]);
                writeBackendFrame('n', new byte[0]);
                assertEquals('E', decoder.nextMessage().type());
                assertEquals('H', decoder.nextMessage().type());
                writeBackendFrame('C', cString("DO"));
                completeInternalCopy(decoder);
            } catch (Throwable failure) {
                backendFailure.compareAndSet(null, failure);
            }
        });

        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage(
                "copy-s", "COPY t FROM 's3://b/in/data'", List.of());
        ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
        pipeline.write(frame('C', concat(new byte[]{'S'}, cString("obsolete"))));
        pipeline.write(PostgresWireDecoder.encodeParse(parse, parse.sql()));
        pipeline.write(frame('B', concat(cString("copy-p"), cString("copy-s"), new byte[6])));
        pipeline.write(frame('D', concat(new byte[]{'P'}, cString("copy-p"))));
        pipeline.write(frame('E', concat(cString("copy-p"), new byte[4])));
        if (pipelinedSync) {
            pipeline.write(frame('S', new byte[0]));
        }
        testClientEnd.getOutputStream().write(pipeline.toByteArray());
        testClientEnd.getOutputStream().flush();
        PostgresWireDecoder clientDecoder = new PostgresWireDecoder(testClientEnd.getInputStream());
        assertEquals('3', clientDecoder.nextMessage().type());
        assertEquals('1', clientDecoder.nextMessage().type());
        assertEquals('2', clientDecoder.nextMessage().type());
        assertEquals('n', clientDecoder.nextMessage().type());
        assertEquals('C', clientDecoder.nextMessage().type());
        if (!pipelinedSync) {
            testClientEnd.setSoTimeout(200);
            assertThrows(SocketTimeoutException.class, clientDecoder::nextMessage);
            testClientEnd.setSoTimeout(5000);
            testClientEnd.getOutputStream().write(frame('S', new byte[0]));
            testClientEnd.getOutputStream().flush();
        }
        assertEquals('Z', clientDecoder.nextMessage().type());
        backend.join();
        if (backendFailure.get() != null) {
            throw new AssertionError("fake backend failed", backendFailure.get());
        }
    }

    @Test
    @Timeout(10)
    void queryAfterErrorSyncBeforeReadyPreservesSqlForAudit() throws Exception {
        RedshiftAuditLogPublisher audit = mock(RedshiftAuditLogPublisher.class);
        startBridge(null, audit);
        testClientEnd.setSoTimeout(3000);
        testBackendEnd.setSoTimeout(3000);
        PostgresWireDecoder backendDecoder = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientDecoder = new PostgresWireDecoder(testClientEnd.getInputStream());

        sendUnnamedExtendedQuery("INVALID");
        for (char expected : new char[]{'P', 'B', 'D', 'E', 'S'}) {
            assertEquals(expected, backendDecoder.nextMessage().type());
        }
        writeBackendFrame('E', "SERROR\0C42601\0Msyntax error\0\0".getBytes(StandardCharsets.US_ASCII));
        assertEquals('E', clientDecoder.nextMessage().type());

        // Hold the prior ReadyForQuery so the next cycle always reaches the proxy during recovery.
        sendUnnamedExtendedQuery("CREATE USER after_error");
        PostgresWireDecoder.FrontendMessage nextParse = backendDecoder.nextMessage();
        assertEquals('P', nextParse.type());
        assertTrue(backendDecoder.decodeParse(nextParse).sql().contains("after_error"));
        for (char expected : new char[]{'B', 'D', 'E', 'S'}) {
            assertEquals(expected, backendDecoder.nextMessage().type());
        }
        writeBackendFrame('Z', new byte[]{'I'});
        writeBackendFrame('1', new byte[0]);
        writeBackendFrame('2', new byte[0]);
        writeBackendFrame('n', new byte[0]);
        writeBackendFrame('C', cString("CREATE ROLE"));
        writeBackendFrame('Z', new byte[]{'I'});
        for (char expected : new char[]{'Z', '1', '2', 'n', 'C', 'Z'}) {
            assertEquals(expected, clientDecoder.nextMessage().type());
        }
        verify(audit, timeout(2000)).publishRegisteredUserChange(
                "000000000000", "c", "dev", "after_error", "Create", null);
    }

    private void sendUnnamedExtendedQuery(String sql) throws IOException {
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("", sql, List.of());
        ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
        pipeline.write(PostgresWireDecoder.encodeParse(parse, sql));
        pipeline.write(frame('B', new byte[8]));
        pipeline.write(frame('D', new byte[]{'P', 0}));
        pipeline.write(frame('E', new byte[5]));
        pipeline.write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().write(pipeline.toByteArray());
        testClientEnd.getOutputStream().flush();
    }

    @Test
    @Timeout(5)
    void extendedUnloadWithManifestCompletesAfterCopyOutCommandComplete() throws Exception {
        startBridge();
        Mockito.when(s3Stub.putObject(
                Mockito.eq("b"), Mockito.anyString(), Mockito.any(), Mockito.anyString(), Mockito.any()))
                .thenReturn(null);
        AtomicReference<Throwable> backendFailure = new AtomicReference<>();
        Thread backend = Thread.ofVirtual().start(() -> {
            try {
                PostgresWireDecoder decoder = new PostgresWireDecoder(testBackendEnd.getInputStream());
                PostgresWireDecoder.ParseMessage parse = decoder.decodeParse(decoder.nextMessage());
                assertTrue(parse.sql().startsWith("COPY (select id from t) TO STDOUT"), parse.sql());
                assertEquals('B', decoder.nextMessage().type());
                assertEquals('D', decoder.nextMessage().type());
                assertEquals('H', decoder.nextMessage().type());
                assertEquals('E', decoder.nextMessage().type());
                assertEquals('H', decoder.nextMessage().type());
                writeBackendFrame('1', new byte[0]);
                writeBackendFrame('2', new byte[0]);
                writeBackendFrame('n', new byte[0]);
                writeBackendFrame('H', new byte[]{0, 0, 0});
                writeBackendFrame('d', "1\n".getBytes(StandardCharsets.US_ASCII));
                writeBackendFrame('c', new byte[0]);
                writeBackendFrame('C', "COPY 1\0".getBytes(StandardCharsets.US_ASCII));
                assertEquals('S', decoder.nextMessage().type());
                writeBackendFrame('Z', new byte[]{'I'});
            } catch (Throwable failure) {
                backendFailure.compareAndSet(null, failure);
            }
        });

        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage(
                "unload-s", "UNLOAD ('select id from t') TO 's3://b/out/' MANIFEST", List.of());
        ByteArrayOutputStream pipeline = new ByteArrayOutputStream();
        pipeline.write(PostgresWireDecoder.encodeParse(parse, parse.sql()));
        pipeline.write(frame('B', concat(cString("unload-p"), cString("unload-s"), new byte[6])));
        pipeline.write(frame('D', concat(new byte[]{'P'}, cString("unload-p"))));
        pipeline.write(frame('E', concat(cString("unload-p"), new byte[4])));
        pipeline.write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().write(pipeline.toByteArray());
        testClientEnd.getOutputStream().flush();
        testClientEnd.setSoTimeout(3000);

        backend.join(1000);
        if (backendFailure.get() != null) {
            throw new AssertionError("fake backend failed", backendFailure.get());
        }
        PostgresWireDecoder clientDecoder = new PostgresWireDecoder(testClientEnd.getInputStream());
        assertEquals('1', clientDecoder.nextMessage().type());
        assertEquals('2', clientDecoder.nextMessage().type());
        assertEquals('n', clientDecoder.nextMessage().type());
        assertEquals('C', clientDecoder.nextMessage().type());
        assertEquals('Z', clientDecoder.nextMessage().type());
        backend.join();
        if (backendFailure.get() != null) {
            throw new AssertionError("fake backend failed", backendFailure.get());
        }
    }

    private void writeBackendFrame(char type, byte[] body) throws IOException {
        testBackendEnd.getOutputStream().write(frame(type, body));
        testBackendEnd.getOutputStream().flush();
    }

    private static byte[] frame(char type, byte[] body) {
        int length = 4 + body.length;
        byte[] packet = new byte[5 + body.length];
        packet[0] = (byte) type;
        packet[1] = (byte) (length >>> 24);
        packet[2] = (byte) (length >>> 16);
        packet[3] = (byte) (length >>> 8);
        packet[4] = (byte) length;
        System.arraycopy(body, 0, packet, 5, body.length);
        return packet;
    }

    private static byte[] cString(String value) {
        return concat(value.getBytes(StandardCharsets.UTF_8), new byte[]{0});
    }

    private static byte[] concat(byte[]... values) {
        int length = 0;
        for (byte[] value : values) {
            length += value.length;
        }
        byte[] result = new byte[length];
        int offset = 0;
        for (byte[] value : values) {
            System.arraycopy(value, 0, result, offset, value.length);
            offset += value.length;
        }
        return result;
    }

    @Test
    @Timeout(20)
    void locallyHandledQueryInsideTransactionKeepsTheTransactionStatus() throws Exception {
        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        Mockito.when(interceptor.intercept(Mockito.anyString(), Mockito.any(), Mockito.any(Socket.class)))
                .thenReturn(new SpectrumInterceptor.Decision.Forward(), new SpectrumInterceptor.Decision.Handled());
        startBridge(interceptor);

        beginTransaction();

        InputStream fromBridge = testClientEnd.getInputStream();
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("CREATE EXTERNAL TABLE lake.t (id INT)"));
        testClientEnd.getOutputStream().flush();
        assertEquals('C', fromBridge.read());
        skipFrameBody(fromBridge);
        assertEquals('Z', fromBridge.read());
        fromBridge.readNBytes(4);
        assertEquals('T', fromBridge.read());
    }

    @ParameterizedTest
    @CsvSource({"false,23", "true,23", "true,0", "true,-1"})
    @Timeout(20)
    void preparesExternalQueriesWithoutValuesAtParseAndWithEachBindBeforeForwarding(boolean binary, int oid) throws Exception {
        String sql = "SELECT SUM(amount) FROM lake.events WHERE day = $1";
        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        SpectrumQueryPreparation preparation = mock(SpectrumQueryPreparation.class);
        when(interceptor.preparation()).thenReturn(preparation);
        when(preparation.referencesExternal(eq(sql), any())).thenReturn(true);
        startBridge(interceptor);
        testClientEnd.setSoTimeout(5000);
        testBackendEnd.setSoTimeout(5000);
        InputStream response = testClientEnd.getInputStream();
        List<Integer> types = oid < 0 ? List.of() : List.of(oid);
        byte[] parse = PostgresWireDecoder.encodeParse(new PostgresWireDecoder.ParseMessage("s", sql, types), sql);

        testClientEnd.getOutputStream().write(parse);
        testClientEnd.getOutputStream().flush();
        assertEquals('H', nextForwarded().type());
        assertArrayEquals(parse, nextForwarded().toPacketBytes());
        verify(preparation).prepare(eq(sql), any(), any(), isNull());
        writeBackendFrame('1', new byte[0]);
        assertEquals('1', response.read());
        skipFrameBody(response);

        if (oid <= 0) {
            byte[] describe = frame('D', concat(new byte[]{'S'}, cString("s")));
            testClientEnd.getOutputStream().write(describe);
            testClientEnd.getOutputStream().flush();
            assertArrayEquals(describe, nextForwarded().toPacketBytes());
        }

        for (String day : List.of("1", "2")) {
            byte[] value = binary ? ByteBuffer.allocate(4).putInt(Integer.parseInt(day)).array()
                    : day.getBytes(StandardCharsets.UTF_8);
            byte[] formats = binary ? new byte[]{0, 1, 0, 1, 0, 1} : new byte[]{0, 0, 0, 1};
            byte[] bind = frame('B', concat(cString(""), cString("s"), formats,
                    ByteBuffer.allocate(4).putInt(value.length).array(), value, new byte[]{0, 0}));
            testClientEnd.getOutputStream().write(bind);
            testClientEnd.getOutputStream().flush();
            assertEquals('H', nextForwarded().type());
            if (oid <= 0 && day.equals("1")) {
                // Bind is already queued, but the backend has not yet replied to Describe.
                byte[] description = frame('t', concat(new byte[]{0, 1}, ByteBuffer.allocate(4).putInt(23).array()));
                testBackendEnd.getOutputStream().write(description, 0, 7);
                testBackendEnd.getOutputStream().flush();
                testBackendEnd.getOutputStream().write(description, 7, description.length - 7);
                writeBackendFrame('n', new byte[0]);
                assertArrayEquals(description, new PostgresWireDecoder(response).nextMessage().toPacketBytes());
                assertEquals('n', response.read());
                skipFrameBody(response);
            }
            assertArrayEquals(bind, nextForwarded().toPacketBytes());
            verify(preparation).prepare(eq(sql), any(), any(), eq(List.of(day)));
            writeBackendFrame('2', new byte[0]);
            assertEquals('2', response.read());
            skipFrameBody(response);
        }
        verify(preparation, never()).prepare(anyString(), any(), any());
        verify(preparation, times(3)).prepare(eq(sql), any(), any(), any());
        if (binary && oid == 0) {
            byte[] close = frame('C', concat(new byte[]{'S'}, cString("s")));
            testClientEnd.getOutputStream().write(close);
            testClientEnd.getOutputStream().flush();
            assertArrayEquals(close, nextForwarded().toPacketBytes());
            writeBackendFrame('3', new byte[0]);
            assertEquals('3', response.read());
            skipFrameBody(response);
            testClientEnd.getOutputStream().write(parse);
            testClientEnd.getOutputStream().flush();
            assertEquals('H', nextForwarded().type());
            assertArrayEquals(parse, nextForwarded().toPacketBytes());
            writeBackendFrame('1', new byte[0]);
            assertEquals('1', response.read());
            skipFrameBody(response);
            byte[] bind = frame('B', concat(cString(""), cString("s"), new byte[]{0, 1, 0, 1, 0, 1},
                    ByteBuffer.allocate(4).putInt(4).array(), ByteBuffer.allocate(4).putInt(3).array(), new byte[]{0, 0}));
            testClientEnd.getOutputStream().write(bind);
            testClientEnd.getOutputStream().flush();
            assertEquals('H', nextForwarded().type());
            assertArrayEquals(bind, nextForwarded().toPacketBytes());
            verify(preparation).prepare(eq(sql), any(), any(), eq(Collections.singletonList(null)));
            writeBackendFrame('2', new byte[0]);
            assertEquals('2', response.read());
            skipFrameBody(response);
        }
    }

    @Test
    @Timeout(20)
    void parsingAndDescribingExternalDdlDoesNotExecuteCatalogChanges() throws Exception {
        String sql = "ALTER TABLE lake.events ADD PARTITION (dt='today') LOCATION 's3://bucket/today/'";
        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        SpectrumQueryPreparation preparation = Mockito.mock(SpectrumQueryPreparation.class);
        Mockito.when(interceptor.preparation()).thenReturn(preparation);
        Mockito.when(preparation.referencesExternal(Mockito.eq(sql), Mockito.any())).thenReturn(true);
        Mockito.when(interceptor.plan(Mockito.eq(sql), Mockito.any())).thenReturn(new SpectrumInterceptor.Plan.ExternalDdl(
                sql, new SpectrumSession("000000000000", "000000000000:c", "dev", List.of(), false)));
        startBridge(interceptor);
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("ddl", sql, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parse, sql));
        testClientEnd.getOutputStream().write(frame('D', concat(new byte[]{'S'}, cString("ddl"))));
        testClientEnd.getOutputStream().flush();
        InputStream response = testClientEnd.getInputStream();
        assertEquals('1', response.read());
        skipFrameBody(response);
        assertEquals('t', response.read());
        skipFrameBody(response);
        assertEquals('n', response.read());
        skipFrameBody(response);
        Mockito.verify(preparation, Mockito.never()).prepare(Mockito.anyString(), Mockito.any(), Mockito.any());
        Mockito.verify(preparation, Mockito.never()).prepare(Mockito.anyString(), Mockito.any(), Mockito.any(),
                Mockito.any());
        Mockito.verify(interceptor, Mockito.never()).execute(Mockito.any(), Mockito.anyString(), Mockito.anyString(), Mockito.any());
    }

    @Test
    @Timeout(20)
    void aRegisteredDropFunctionIsRefusedNotForwardedWhenTheBackendStaysBusy() throws Exception {
        String sql = "DROP FUNCTION exfunc_sum(INT)";
        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        SpectrumQueryPreparation preparation = Mockito.mock(SpectrumQueryPreparation.class);
        Mockito.when(interceptor.preparation()).thenReturn(preparation);
        Mockito.when(preparation.needsBackendForDdl(Mockito.eq(sql), Mockito.any())).thenReturn(true);
        openSockets();
        ReentrantLock backendLock = new ReentrantLock(true);
        RedshiftInterceptingBridge bridge = new RedshiftInterceptingBridge(
                bridgeClientEnd, bridgeBackendEnd, Mockito.mock(S3Service.class), Mockito.mock(IamService.class),
                "000000000000", interceptor, backendLock, 100);
        AutoCloseable heldLock = holdLock(backendLock);
        bridgeThread = Thread.ofVirtual().name("bridge-under-test").start(bridge::run);
        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("drop", sql, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parse, sql));
        testClientEnd.getOutputStream().flush();

        // the flush the bridge sends to look for the backend's replies is all that reaches it
        assertEquals('H', backendIn.nextMessage().type());

        InputStream response = testClientEnd.getInputStream();
        assertEquals('E', response.read());
        int length = ByteBuffer.wrap(response.readNBytes(4)).getInt();
        String error = new String(response.readNBytes(length - 4), StandardCharsets.UTF_8);

        heldLock.close();
        assertTrue(error.contains("58030"), error);
        assertTrue(error.contains("Unable to prepare external function DDL"), error);
        Mockito.verify(interceptor, Mockito.never()).plan(Mockito.anyString(), Mockito.any(SpectrumSession.class),
                Mockito.any(BackendSql.class));
        // the Parse itself never reaches the backend, so PostgreSQL cannot drop the stub behind the registry
        testBackendEnd.setSoTimeout(500);
        assertThrows(SocketTimeoutException.class, backendIn::nextMessage);
    }

    /**
     * Holds {@code lock} on another thread until the result is closed. A held backend lock stands in for a busy
     * backend; pair it with a short ownership budget so the test does not wait out the default 2 s.
     */
    private static AutoCloseable holdLock(ReentrantLock lock) throws InterruptedException {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = Thread.ofVirtual().start(() -> {
            lock.lock();
            try {
                held.countDown();
                release.await();
            } catch (InterruptedException expected) {
                // Only an interrupt from outside the test ends the wait early; keep its status.
                Thread.currentThread().interrupt();
            } finally {
                lock.unlock();
            }
        });
        assertTrue(held.await(1, TimeUnit.SECONDS));
        return () -> {
            release.countDown();
            holder.join(1000);
        };
    }

    private void completeInternalCopy(PostgresWireDecoder decoder) throws Exception {
        String command = "";
        boolean inTransaction = false;
        while (true) {
            PostgresWireDecoder.FrontendMessage message = decoder.nextMessage();
            switch (message.type()) {
                case 'P' -> {
                    command = decoder.decodeParse(message).sql();
                    writeBackendFrame('1', new byte[0]);
                }
                case 'B' -> writeBackendFrame('2', new byte[0]);
                case 'E' -> {
                    if (command.startsWith("COPY ")) {
                        assertTrue(command.contains("FROM STDIN"));
                        writeBackendFrame('G', new byte[]{0, 0, 0});
                    } else {
                        if (command.startsWith("SELECT a.attname")) {
                            ByteArrayOutputStream row = new ByteArrayOutputStream();
                            row.writeBytes(new byte[]{0, 3});
                            row.writeBytes(new byte[]{0, 0, 0, 2, 'i', 'd'});
                            row.writeBytes(new byte[]{-1, -1, -1, -1});
                            row.writeBytes(new byte[]{0, 0, 0, 2, '2', '3'});
                            writeBackendFrame('D', row.toByteArray());
                        }
                        if (command.equals("BEGIN")) {
                            inTransaction = true;
                        } else if (command.equals("COMMIT")) {
                            inTransaction = false;
                        }
                        writeBackendFrame('C', cString(command.equals("BEGIN") ? "BEGIN" : "OK"));
                    }
                }
                case 'd' -> assertEquals("1|a\n", new String(message.body(), StandardCharsets.US_ASCII));
                case 'c' -> writeBackendFrame('C', cString("COPY 1"));
                case 'C' -> writeBackendFrame('3', new byte[0]);
                case 'S' -> {
                    assertFalse(inTransaction, "Only the client's final Sync may end this cycle");
                    writeBackendFrame('Z', new byte[]{'I'});
                    return;
                }
                case 'H' -> { }
                default -> throw new AssertionError("Unexpected internal COPY message " + message.type());
            }
        }
    }

    private static void skipFrameBody(InputStream in) throws IOException {
        int length = ByteBuffer.wrap(in.readNBytes(4)).getInt();
        in.readNBytes(length - 4);
    }

    @Test
    void pumpsBackendBytesToTheClientUnchanged() throws IOException {
        startBridge();
        byte[] readyForQuery = new byte[]{'Z', 0, 0, 0, 5, 'I'};
        testBackendEnd.getOutputStream().write(readyForQuery);
        testBackendEnd.getOutputStream().flush();

        byte[] got = testClientEnd.getInputStream().readNBytes(readyForQuery.length);
        assertArrayEquals(readyForQuery, got);
    }

    @Test
    void terminateMessageIsForwardedAndEndsTheSession() throws Exception {
        startBridge();
        testClientEnd.getOutputStream().write(new byte[]{'X', 0, 0, 0, 4});
        testClientEnd.getOutputStream().flush();

        PostgresWireDecoder.FrontendMessage forwarded = nextForwarded();
        assertEquals('X', forwarded.type());

        bridgeThread.join(5_000);
        assertFalse(bridgeThread.isAlive(), "bridge did not stop after Terminate");
        assertEquals(-1, testClientEnd.getInputStream().read(), "bridge left the client socket open");
    }

    @Test
    void interceptsCopyFromS3AndDoesNotForwardTheOriginalQuery() throws Exception {
        startBridge();
        Mockito.when(s3Stub.objectExists("wh", "k")).thenReturn(true);
        Mockito.when(s3Stub.getObject("wh", "k")).thenReturn(
                new S3Object("wh", "k", "1|a\n".getBytes(StandardCharsets.US_ASCII), "text/plain"));

        AtomicReference<Throwable> backendFailure = new AtomicReference<>();
        // fake backend: expect a fabricated Query, answer 'G', then after CopyDone answer 'C'+'Z'
        Thread backend = Thread.ofVirtual().start(() -> {
            try {
                PostgresWireDecoder in = new PostgresWireDecoder(testBackendEnd.getInputStream());
                PostgresWireDecoder.FrontendMessage q = in.nextMessage();
                assertEquals('Q', q.type());
                assertTrue(q.getSql().contains("FROM STDIN"), q.getSql());
                OutputStream out = testBackendEnd.getOutputStream();
                out.write(new byte[]{'G', 0, 0, 0, 7, 0, 0, 0});
                out.flush();
                while (true) {
                    PostgresWireDecoder.FrontendMessage m = in.nextMessage();
                    if (m == null || m.type() == 'c') {
                        break;
                    }
                }
                byte[] tag = "COPY 1\0".getBytes(StandardCharsets.US_ASCII);
                out.write('C');
                out.write(new byte[]{0, 0, 0, (byte) (4 + tag.length)});
                out.write(tag);
                out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
                out.flush();
            } catch (Throwable t) {
                backendFailure.compareAndSet(null, t);
            }
        });

        testClientEnd.getOutputStream().write(
                PostgresWireDecoder.encodeQuery("COPY t FROM 's3://wh/k'"));
        testClientEnd.getOutputStream().flush();

        PostgresWireDecoder.FrontendMessage toClient =
                new PostgresWireDecoder(testClientEnd.getInputStream()).nextMessage();
        assertEquals('C', toClient.type());
        backend.join();
        if (backendFailure.get() != null) {
            throw new AssertionError("fake backend failed", backendFailure.get());
        }
    }

    @Test
    void fallsOpenAndForwardsCopyWhenBackendHasAnOutstandingResponse() throws Exception {
        startBridge();
        // send a normal query first and never answer it, so outstandingResponses stays > 0
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("SELECT 1"));
        testClientEnd.getOutputStream().flush();
        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        assertEquals('Q', backendIn.nextMessage().type()); // SELECT 1 arrived, unanswered

        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("COPY t FROM 's3://wh/k'"));
        testClientEnd.getOutputStream().flush();

        // within the ~2s deadline the bridge gives up and forwards the COPY verbatim
        PostgresWireDecoder.FrontendMessage forwarded = backendIn.nextMessage();
        assertEquals('Q', forwarded.type());
        assertTrue(forwarded.getSql().contains("s3://wh/k"), forwarded.getSql());
    }

    @Test
    void unloadQueryIsDispatchedToTheSimulator() throws Exception {
        startBridge();
        Mockito.when(s3Stub.listObjectsWithPrefixes(Mockito.eq("b"), Mockito.eq("out/"),
                        Mockito.isNull(), Mockito.anyInt(), Mockito.any(), Mockito.any()))
                .thenReturn(new S3Service.ListObjectsResult(List.of(), List.of(), false, null));
        AtomicReference<byte[]> put = new AtomicReference<>();
        Mockito.when(s3Stub.putObject(Mockito.eq("b"), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any()))
                .thenAnswer(inv -> {
                    put.compareAndSet(null, inv.getArgument(2));
                    return null;
                });

        // Fake backend: expect the fabricated COPY (...) TO STDOUT and play one row.
        Thread be = Thread.ofVirtual().start(() -> {
            try {
                PostgresWireDecoder in = new PostgresWireDecoder(testBackendEnd.getInputStream());
                PostgresWireDecoder.FrontendMessage q = in.nextMessage();
                assertTrue(q.getSql().contains("TO STDOUT"), q.getSql());
                OutputStream out = testBackendEnd.getOutputStream();
                out.write(new byte[]{'H', 0, 0, 0, 7, 0, 0, 0});
                byte[] row = "1|a\n".getBytes(StandardCharsets.US_ASCII);
                out.write('d');
                out.write(new byte[]{(byte) (0), 0, 0, (byte) (4 + row.length)});
                out.write(row);
                out.write(new byte[]{'c', 0, 0, 0, 4});
                byte[] tag = "COPY 1\0".getBytes(StandardCharsets.US_ASCII);
                out.write('C');
                out.write(new byte[]{0, 0, 0, (byte) (4 + tag.length)});
                out.write(tag);
                out.write(new byte[]{'Z', 0, 0, 0, 5, 'I'});
                out.flush();
            } catch (IOException e) {
                LOG.debugv(e, "fake backend ended");
            }
        });

        OutputStream clientOut = testClientEnd.getOutputStream();
        clientOut.write(PostgresWireDecoder.encodeQuery("UNLOAD ('select a,b from t') TO 's3://b/out/'"));
        clientOut.flush();

        PostgresWireDecoder fromPump = new PostgresWireDecoder(testClientEnd.getInputStream());
        assertEquals('C', fromPump.nextMessage().type());
        assertEquals('Z', fromPump.nextMessage().type());
        be.join();
        assertNotNull(put.get(), "the simulator should have written one S3 object");
    }

    @Test
    @Timeout(10)
    void extendedShowModelRewritesBeforeRegisteringParse() throws Exception {
        String sql = "SHOW MODEL ALL";
        String rewritten = "SELECT v.\"Schema Name\", v.\"Model Name\" FROM (VALUES (E'public', E'm1')) "
                + "AS v(\"Schema Name\", \"Model Name\")";
        startPreparedBridge(3000, (preparation, interceptor) -> {
            when(preparation.isShowModel(sql)).thenReturn(true);
            when(preparation.rewriteShowModel(eq(sql), any(), any()))
                    .thenReturn(Optional.of(rewritten));
        });

        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("s1", sql, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parse, sql));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();

        assertEquals('H', backendIn.nextMessage().type());
        PostgresWireDecoder.FrontendMessage forwarded = backendIn.nextMessage();
        assertEquals('P', forwarded.type());
        assertEquals(rewritten, backendIn.decodeParse(forwarded).sql());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('1', new byte[0]);
        writeBackendFrame('Z', new byte[]{'I'});

        assertEquals('1', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SELECT val FROM v|E|''|I",
            "ROLLBACK TO SAVEPOINT s|C|ROLLBACK|T",
            "UNLOAD (\"select id from t\") TO \"s3://b/out/\"|E|''|I"})
    @Timeout(20)
    void repeatsAnExternalFunctionStateResetThatItsTransactionRolledBack(String sql, char outcome, String body,
                                                                         char status) throws Exception {
        String call = "SELECT predict(1)";
        SpectrumQueryPreparation preparation = startPreparedBridge(5000, (prep, interceptor) -> {
            when(prep.referencesExternal(eq(call), any())).thenReturn(true);
            when(prep.referencesExternalFunction(eq(call), any())).thenReturn(true);
        });

        runExtendedCycle(call, 'C', "SELECT 1", 'I');
        verify(preparation, never()).resetUdfState(any());

        runExtendedCycle(sql.replace('"', '\''), outcome, body, status);
        verify(preparation, times(1)).resetUdfState(any());

        runExtendedCycle("SELECT 2", 'C', "SELECT 1", 'I');
        verify(preparation, times(2)).resetUdfState(any());

        runExtendedCycle("SELECT 3", 'C', "SELECT 1", 'I');
        verify(preparation, times(2)).resetUdfState(any());
    }

    @Test
    @Timeout(20)
    void resetsExternalFunctionStateAfterAFailedEvaluationInsideATransaction() throws Exception {
        String call = "SELECT predict(1)";
        SpectrumQueryPreparation preparation = startPreparedBridge(5000, (prep, interceptor) -> {
            when(prep.referencesExternalFunction(eq(call), any())).thenReturn(true);
            when(interceptor.intercept(anyString(), any(), any(Socket.class)))
                    .thenReturn(new SpectrumInterceptor.Decision.Forward());
            when(interceptor.intercept(eq(call), any(), any(Socket.class)))
                    .thenThrow(new SpectrumSqlException("XX000", "ModelError"));
        });
        beginTransaction();
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());

        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery(call));
        assertEquals('E', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
        verify(preparation, never()).resetUdfState(any());

        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("SELECT 1"));
        assertEquals('Q', nextForwarded().type());
        verify(preparation, times(1)).resetUdfState(any());
    }

    private SpectrumQueryPreparation startPreparedBridge(
            int timeoutMs, BiConsumer<SpectrumQueryPreparation, SpectrumInterceptor> stubber) throws IOException {
        SpectrumQueryPreparation preparation = inlineMock(SpectrumQueryPreparation.class);
        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        when(interceptor.preparation()).thenReturn(preparation);
        stubber.accept(preparation, interceptor);
        startBridge(interceptor);
        testClientEnd.setSoTimeout(timeoutMs);
        testBackendEnd.setSoTimeout(timeoutMs);
        return preparation;
    }

    private void beginTransaction() throws IOException {
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("BEGIN"));
        testClientEnd.getOutputStream().flush();
        assertEquals('Q', nextForwarded().type());
        writeBackendFrame('C', cString("BEGIN"));
        writeBackendFrame('Z', new byte[]{'T'});
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());
        assertEquals('C', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
    }

    /** Sends one unnamed Extended Query and answers its Execute with {@code outcome}, until ReadyForQuery. */
    private void runExtendedCycle(String sql, char outcome, String body, char status) throws Exception {
        sendUnnamedExtendedQuery(sql);
        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        char forwarded;
        do {
            forwarded = backendIn.nextMessage().type();
            switch (forwarded) {
                case 'P' -> writeBackendFrame('1', new byte[0]);
                case 'B' -> writeBackendFrame('2', new byte[0]);
                case 'D' -> writeBackendFrame('n', new byte[0]);
                case 'E' -> writeBackendFrame(outcome, cString(body));
                case 'S' -> writeBackendFrame('Z', new byte[]{(byte) status});
                default -> assertEquals('H', forwarded);
            }
        } while (forwarded != 'S');
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());
        char received;
        do {
            received = clientIn.nextMessage().type();
        } while (received != 'Z');
    }

    @Test
    @Timeout(10)
    void extendedShowModelErrorDoesNotStallSubsequentStatements() throws Exception {
        String sql = "SHOW MODEL missing_model";
        startPreparedBridge(3000, (preparation, interceptor) -> {
            when(preparation.isShowModel(sql)).thenReturn(true);
            when(preparation.rewriteShowModel(eq(sql), any(), any()))
                    .thenThrow(new SpectrumSqlException("42704", "Model \"public.missing_model\" does not exist"));
        });

        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("", sql, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parse, sql));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();

        assertEquals('H', backendIn.nextMessage().type());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('Z', new byte[]{'I'});

        PostgresWireDecoder.FrontendMessage err = clientIn.nextMessage();
        assertEquals('E', err.type());
        assertTrue(new String(err.body(), StandardCharsets.UTF_8).contains("42704"));
        assertEquals('Z', clientIn.nextMessage().type());

        PostgresWireDecoder.ParseMessage next = new PostgresWireDecoder.ParseMessage("", "SELECT 1", List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(next, "SELECT 1"));
        testClientEnd.getOutputStream().flush();
        PostgresWireDecoder.FrontendMessage nextForwarded = backendIn.nextMessage();
        assertEquals('P', nextForwarded.type());
        assertEquals("SELECT 1", backendIn.decodeParse(nextForwarded).sql());
        writeBackendFrame('1', new byte[0]);
        assertEquals('1', clientIn.nextMessage().type());
    }

    @Test
    @Timeout(10)
    void extendedShowModelReturns58030WhenBackendOwnershipTimesOut() throws Exception {
        String sql = "SHOW MODEL ALL";
        SpectrumQueryPreparation preparation = inlineMock(SpectrumQueryPreparation.class);
        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        when(interceptor.preparation()).thenReturn(preparation);
        when(preparation.isShowModel(sql)).thenReturn(true);
        openSockets();
        ReentrantLock backendLock = new ReentrantLock(true);
        RedshiftInterceptingBridge bridge = new RedshiftInterceptingBridge(
                bridgeClientEnd, bridgeBackendEnd, Mockito.mock(S3Service.class), Mockito.mock(IamService.class),
                "000000000000", interceptor, backendLock, 100);
        AutoCloseable heldLock = holdLock(backendLock);
        bridgeThread = Thread.ofVirtual().name("bridge-under-test").start(bridge::run);
        testClientEnd.setSoTimeout(5000);
        testBackendEnd.setSoTimeout(5000);

        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("", sql, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parse, sql));
        testClientEnd.getOutputStream().flush();
        assertEquals('H', backendIn.nextMessage().type());

        PostgresWireDecoder.FrontendMessage err = clientIn.nextMessage();
        heldLock.close();
        assertNotNull(err);
        assertEquals('E', err.type());
        assertTrue(new String(err.body(), StandardCharsets.UTF_8).contains("58030"));
        verify(preparation, never()).rewriteShowModel(any(), any(), any());
    }

    @Test
    @Timeout(10)
    void recordsSimpleAndExtendedQueryHistoryWithReturnedRowsErrorsAndSanitization() throws Exception {
        openSockets();
        RedshiftInterceptingBridge bridge = new RedshiftInterceptingBridge(
                bridgeClientEnd, bridgeBackendEnd, Mockito.mock(S3Service.class), Mockito.mock(IamService.class),
                "000000000000", List.of(), null, "000000000000:c", "dev", null, null, "alice",
                "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/wg-1", null);
        BlockingQueue<QueryHistoryRecord> recorded = new LinkedBlockingQueue<>();
        bridge.queryHistorySink(recorded::add);
        bridgeThread = Thread.ofVirtual().name("bridge-history-test").start(bridge::run);
        testClientEnd.setSoTimeout(5000);
        testBackendEnd.setSoTimeout(5000);

        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());

        // 1. Successful Simple Query returning 2 DataRows
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("SELECT id FROM events"));
        testClientEnd.getOutputStream().flush();
        assertEquals('Q', backendIn.nextMessage().type());
        byte[] row1 = new byte[]{0, 1, 0, 0, 0, 1, '1'};
        byte[] row2 = new byte[]{0, 1, 0, 0, 0, 1, '2'};
        writeBackendFrame('D', row1);
        writeBackendFrame('D', row2);
        writeBackendFrame('C', cString("SELECT 2"));
        writeBackendFrame('Z', new byte[]{'I'});
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('C', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());

        QueryHistoryRecord first = awaitQueryRecord(recorded);
        assertEquals("success", first.status());
        assertEquals("SELECT", first.queryType());
        assertEquals("SELECT id FROM events", first.queryText());
        assertEquals(2L, first.returnedRows());
        assertEquals(14L, first.returnedBytes());
        assertNull(first.errorMessage());
        assertEquals("dev", first.databaseName());
        assertEquals("alice", first.username());
        assertTrue(first.serverless());

        // 2. Failed Simple Query capturing PostgreSQL error message and sanitizing PASSWORD
        String badSql = "ALTER USER bob PASSWORD 'topsecret'";
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery(badSql));
        testClientEnd.getOutputStream().flush();
        assertEquals('Q', backendIn.nextMessage().type());
        writeBackendFrame('E', S3CopySimulator.errorBody("42704", "role \"bob\" does not exist"));
        writeBackendFrame('Z', new byte[]{'I'});
        assertEquals('E', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());

        QueryHistoryRecord second = awaitQueryRecord(recorded);
        assertEquals("failed", second.status());
        assertEquals("DDL", second.queryType());
        assertEquals("role \"bob\" does not exist", second.errorMessage());
        assertFalse(second.queryText().contains("topsecret"));
        assertTrue(second.queryText().contains("[REDACTED]"));

        // 3. Canceled query (SQLSTATE 57014) records status=canceled
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery("SELECT pg_sleep(60)"));
        testClientEnd.getOutputStream().flush();
        assertEquals('Q', backendIn.nextMessage().type());
        writeBackendFrame('E', S3CopySimulator.errorBody("57014", "canceling statement due to user request"));
        writeBackendFrame('Z', new byte[]{'I'});
        assertEquals('E', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());

        QueryHistoryRecord third = awaitQueryRecord(recorded);
        assertEquals("canceled", third.status());
        assertEquals("canceling statement due to user request", third.errorMessage());

        // 4. Failed Simple Query UNLOAD records failed status with error message (not success)
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery(
                "UNLOAD ('SELECT * FROM missing_tbl') TO 's3://b/out/'"));
        testClientEnd.getOutputStream().flush();
        assertEquals('Q', backendIn.nextMessage().type());
        writeBackendFrame('E', S3CopySimulator.errorBody("42P01", "relation missing_tbl does not exist"));
        writeBackendFrame('Z', new byte[]{'I'});
        assertEquals('E', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());

        QueryHistoryRecord fourth = awaitQueryRecord(recorded);
        assertEquals("UNLOAD", fourth.queryType());
        assertEquals("failed", fourth.status());
        assertEquals("relation missing_tbl does not exist", fourth.errorMessage());
        assertTrue(recorded.isEmpty());
    }

    @Test
    @Timeout(10)
    void extendedPortalFetchedInBatchesRecordsOneAggregatedQueryHistoryRow() throws Exception {
        openSockets();
        RedshiftInterceptingBridge bridge = new RedshiftInterceptingBridge(
                bridgeClientEnd, bridgeBackendEnd, Mockito.mock(S3Service.class), Mockito.mock(IamService.class),
                "000000000000", List.of(), null, "000000000000:c", "dev", null, null, "alice", null, null);
        BlockingQueue<QueryHistoryRecord> recorded = new LinkedBlockingQueue<>();
        bridge.queryHistorySink(recorded::add);
        bridgeThread = Thread.ofVirtual().name("bridge-batched-portal-test").start(bridge::run);
        testClientEnd.setSoTimeout(5000);
        testBackendEnd.setSoTimeout(5000);

        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());
        byte[] row = new byte[]{0, 1, 0, 0, 0, 1, '9'};

        // Parse + Bind + first Execute(maxRows=2) inside a transaction ('Z'('T'))
        String sql = "SELECT id FROM big_table WHERE tenant = 7";
        PostgresWireDecoder.ParseMessage parse = new PostgresWireDecoder.ParseMessage("s1", sql, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parse, sql));
        testClientEnd.getOutputStream().write(frame('B', concat(cString("p1"), cString("s1"), new byte[6])));
        testClientEnd.getOutputStream().write(frame('E', concat(cString("p1"), new byte[]{0, 0, 0, 2})));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();

        assertEquals('P', backendIn.nextMessage().type());
        assertEquals('B', backendIn.nextMessage().type());
        assertEquals('E', backendIn.nextMessage().type());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('1', new byte[0]);
        writeBackendFrame('2', new byte[0]);
        writeBackendFrame('D', row);
        writeBackendFrame('D', row);
        writeBackendFrame('s', new byte[0]);
        writeBackendFrame('Z', new byte[]{'T'});
        assertEquals('1', clientIn.nextMessage().type());
        assertEquals('2', clientIn.nextMessage().type());
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('s', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
        assertTrue(recorded.isEmpty(), "Suspended batch must not emit a query history row");

        // Second Execute(maxRows=2) -> 2 more rows + PortalSuspended + Sync ('Z'('T'))
        testClientEnd.getOutputStream().write(frame('E', concat(cString("p1"), new byte[]{0, 0, 0, 2})));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();
        assertEquals('E', backendIn.nextMessage().type());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('D', row);
        writeBackendFrame('D', row);
        writeBackendFrame('s', new byte[0]);
        writeBackendFrame('Z', new byte[]{'T'});
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('s', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
        assertTrue(recorded.isEmpty(), "Second suspended batch must still not emit a query history row");

        // Final Execute(maxRows=2) -> 1 final row + CommandComplete + Sync ('Z'('T'))
        testClientEnd.getOutputStream().write(frame('E', concat(cString("p1"), new byte[]{0, 0, 0, 2})));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();
        assertEquals('E', backendIn.nextMessage().type());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('D', row);
        writeBackendFrame('C', cString("SELECT 1"));
        writeBackendFrame('Z', new byte[]{'T'});
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('C', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());

        QueryHistoryRecord completed = awaitQueryRecord(recorded);
        assertEquals("success", completed.status());
        assertEquals("SELECT", completed.queryType());
        assertEquals(sql, completed.queryText());
        assertEquals(5L, completed.returnedRows());
        assertEquals(35L, completed.returnedBytes());
        assertTrue(recorded.isEmpty());

        // Early Close('P') on a suspended portal flushes one row with partial returned rows
        testClientEnd.getOutputStream().write(frame('B', concat(cString("p2"), cString("s1"), new byte[6])));
        testClientEnd.getOutputStream().write(frame('E', concat(cString("p2"), new byte[]{0, 0, 0, 1})));
        testClientEnd.getOutputStream().write(frame('C', concat(new byte[]{'P'}, cString("p2"))));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();
        assertEquals('B', backendIn.nextMessage().type());
        assertEquals('E', backendIn.nextMessage().type());
        assertEquals('C', backendIn.nextMessage().type());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('2', new byte[0]);
        writeBackendFrame('D', row);
        writeBackendFrame('s', new byte[0]);
        writeBackendFrame('3', new byte[0]);
        writeBackendFrame('Z', new byte[]{'T'});
        assertEquals('2', clientIn.nextMessage().type());
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('s', clientIn.nextMessage().type());
        assertEquals('3', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());

        QueryHistoryRecord closedEarly = awaitQueryRecord(recorded);
        assertEquals("success", closedEarly.status());
        assertEquals(1L, closedEarly.returnedRows());
        assertEquals(7L, closedEarly.returnedBytes());
        assertTrue(recorded.isEmpty());
    }

    @Test
    @Timeout(10)
    void recordsSimpleAndExtendedExternalDdlAndBatchedExtendedSpectrumQueries() throws Exception {
        String simpleDdl = "CREATE EXTERNAL SCHEMA lake FROM DATA CATALOG DATABASE 'db'";
        String failingDdl = "DROP EXTERNAL SCHEMA missing_lake";
        String extDdl = "ALTER TABLE lake.events ADD PARTITION (dt='2026-01-01') LOCATION 's3://b/p/'";
        String extQuery = "SELECT id FROM lake.events WHERE id > 10";
        SpectrumMaterializer.Materialization mat = new SpectrumMaterializer.Materialization("tmp_spec", List.of());

        SpectrumInterceptor interceptor = inlineMock(SpectrumInterceptor.class);
        when(interceptor.intercept(eq(simpleDdl), any(), any()))
                .thenReturn(new SpectrumInterceptor.Decision.Handled("CREATE EXTERNAL SCHEMA"));
        when(interceptor.intercept(eq(failingDdl), any(), any()))
                .thenThrow(new SpectrumSqlException("3F000", "schema \"missing_lake\" does not exist"));
        when(interceptor.plan(eq(extDdl), any())).thenReturn(new SpectrumInterceptor.Plan.ExternalDdl(
                extDdl, new SpectrumSession("000000000000", "000000000000:c", "dev", List.of(), false)));
        when(interceptor.execute(isA(SpectrumInterceptor.Plan.ExternalDdl.class), anyString(), anyString(), any()))
                .thenReturn(new SpectrumInterceptor.Decision.Handled("ALTER TABLE"));
        SpectrumInterceptor.Plan.Query queryPlan = new SpectrumInterceptor.Plan.Query(null, null, null, "tmp_spec");
        when(interceptor.plan(eq(extQuery), any())).thenReturn(queryPlan);
        when(interceptor.execute(eq(queryPlan), anyString(), anyString(), any()))
                .thenReturn(new SpectrumInterceptor.Decision.Rewritten("SELECT id FROM tmp_spec", mat));

        openSockets();
        RedshiftInterceptingBridge bridge = new RedshiftInterceptingBridge(
                bridgeClientEnd, bridgeBackendEnd, Mockito.mock(S3Service.class), Mockito.mock(IamService.class),
                "000000000000", List.of(), interceptor, "000000000000:c", "dev", null, null, "alice", null, null);
        BlockingQueue<QueryHistoryRecord> recorded = new LinkedBlockingQueue<>();
        bridge.queryHistorySink(recorded::add);
        bridgeThread = Thread.ofVirtual().name("bridge-spectrum-history-test").start(bridge::run);
        testClientEnd.setSoTimeout(5000);
        testBackendEnd.setSoTimeout(5000);

        PostgresWireDecoder backendIn = new PostgresWireDecoder(testBackendEnd.getInputStream());
        PostgresWireDecoder clientIn = new PostgresWireDecoder(testClientEnd.getInputStream());

        // 1. Simple External DDL success
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery(simpleDdl));
        testClientEnd.getOutputStream().flush();
        assertEquals('C', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
        QueryHistoryRecord ddlOk = awaitQueryRecord(recorded);
        assertEquals("DDL", ddlOk.queryType());
        assertEquals("success", ddlOk.status());
        assertEquals(simpleDdl, ddlOk.queryText());

        // 2. Simple External DDL failure
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeQuery(failingDdl));
        testClientEnd.getOutputStream().flush();
        assertEquals('E', clientIn.nextMessage().type());
        assertEquals('Z', clientIn.nextMessage().type());
        QueryHistoryRecord ddlErr = awaitQueryRecord(recorded);
        assertEquals("DDL", ddlErr.queryType());
        assertEquals("failed", ddlErr.status());
        assertEquals("schema \"missing_lake\" does not exist", ddlErr.errorMessage());

        // 3. Extended External DDL success
        PostgresWireDecoder.ParseMessage parseDdl = new PostgresWireDecoder.ParseMessage("eddl", extDdl, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parseDdl, extDdl));
        testClientEnd.getOutputStream().write(frame('B', concat(cString("ep1"), cString("eddl"), new byte[6])));
        testClientEnd.getOutputStream().write(frame('E', concat(cString("ep1"), new byte[4])));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();
        assertEquals('1', clientIn.nextMessage().type());
        assertEquals('2', clientIn.nextMessage().type());
        assertEquals('C', clientIn.nextMessage().type());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('Z', new byte[]{'I'});
        assertEquals('Z', clientIn.nextMessage().type());
        QueryHistoryRecord extDdlRec = awaitQueryRecord(recorded);
        assertEquals("DDL", extDdlRec.queryType());
        assertEquals("success", extDdlRec.status());
        assertEquals(extDdl, extDdlRec.queryText());

        // 4. Extended Spectrum SELECT fetched in 2 batches (2 rows + 's', then 1 row + 'C')
        byte[] row = new byte[]{0, 1, 0, 0, 0, 1, '5'};
        PostgresWireDecoder.ParseMessage parseQ = new PostgresWireDecoder.ParseMessage("sq", extQuery, List.of());
        testClientEnd.getOutputStream().write(PostgresWireDecoder.encodeParse(parseQ, extQuery));
        testClientEnd.getOutputStream().write(frame('B', concat(cString("sp1"), cString("sq"), new byte[6])));
        testClientEnd.getOutputStream().write(frame('E', concat(cString("sp1"), new byte[]{0, 0, 0, 2})));
        testClientEnd.getOutputStream().flush();
        assertEquals('1', clientIn.nextMessage().type());
        assertEquals('2', clientIn.nextMessage().type());
        assertEquals('Q', backendIn.nextMessage().type());
        writeBackendFrame('D', row);
        writeBackendFrame('D', row);
        writeBackendFrame('D', row);
        writeBackendFrame('C', cString("SELECT 3"));
        writeBackendFrame('Z', new byte[]{'I'});
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('s', clientIn.nextMessage().type());
        assertTrue(recorded.isEmpty(), "Suspended Spectrum portal must not record a history row yet");

        // Second Execute exhausts the buffered rows -> sends 1 row + 'C' and records 1 aggregated row
        testClientEnd.getOutputStream().write(frame('E', concat(cString("sp1"), new byte[]{0, 0, 0, 2})));
        testClientEnd.getOutputStream().write(frame('S', new byte[0]));
        testClientEnd.getOutputStream().flush();
        assertEquals('D', clientIn.nextMessage().type());
        assertEquals('C', clientIn.nextMessage().type());
        assertEquals('S', backendIn.nextMessage().type());
        writeBackendFrame('Z', new byte[]{'I'});
        assertEquals('Z', clientIn.nextMessage().type());

        QueryHistoryRecord specRec = awaitQueryRecord(recorded);
        assertEquals("SELECT", specRec.queryType());
        assertEquals("success", specRec.status());
        assertEquals(extQuery, specRec.queryText());
        assertEquals(3L, specRec.returnedRows());
        assertEquals(21L, specRec.returnedBytes());
        assertTrue(recorded.isEmpty());
    }

    private static QueryHistoryRecord awaitQueryRecord(BlockingQueue<QueryHistoryRecord> recorded)
            throws InterruptedException {
        QueryHistoryRecord record = recorded.poll(2, TimeUnit.SECONDS);
        assertNotNull(record, "Timed out waiting for query history record");
        return record;
    }
}
