package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.proxy.CopyBulkLoader.Cursor;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
@ResourceLock(ParallelLocks.REDSHIFT_COPY_LIMITS)
class CopyEtlLoaderTest {
    @Test
    void prettyJsonUsesLogicalRecordsWithAndWithoutErrorTolerance() throws Exception {
        String data = "{\n\"id\":1,\n\"name\":\"first}\"\n}\n{\"id\":2,\"name\":\"second\"}";
        for (String options : List.of("", " MAXERROR 5", " IGNOREALLERRORS")) {
            List<CopyLoadError> errors = new ArrayList<>();
            ByteArrayOutputStream copied = loadJson(options, data, 2, false, errors);
            assertEquals("1,first}\n2,second\n", copied.toString(StandardCharsets.UTF_8));
            assertTrue(errors.isEmpty());
        }
    }

    @Test
    void malformedJsonObjectCountsOneErrorAndPreservesFollowingRecord() throws Exception {
        String data = "{\"id\":1,\"name\":\"first\"}\n"
                + "{\n\"id\": invalid\n}\n{\"id\":3,\"name\":\"third\"}\n";
        List<CopyLoadError> errors = new ArrayList<>();
        ByteArrayOutputStream copied = loadJson(" MAXERROR 2", data, 2, false, errors);
        assertEquals("1,first\n3,third\n", copied.toString(StandardCharsets.UTF_8));
        assertEquals(1, errors.size());
        assertEquals(4, errors.getFirst().lineNumber());
        errors.clear();
        loadJson(" MAXERROR 1", data, 0, true, errors);
        assertEquals(1, errors.size());
        assertEquals(4, errors.getFirst().lineNumber());
    }

    @Test
    void incompleteJsonDoesNotConsumeNextObject() throws Exception {
        String data = "{\"id\":1,\"name\":\"first\"}\n"
                + "{\n\"id\":2\n{\"id\":3,\"name\":\"third\"}\n";
        List<CopyLoadError> errors = new ArrayList<>();
        ByteArrayOutputStream copied = loadJson(" MAXERROR 2", data, 2, false, errors);
        assertEquals("1,first\n3,third\n", copied.toString(StandardCharsets.UTF_8));
        assertEquals(1, errors.size());
        assertEquals(3, errors.getFirst().lineNumber());
    }

    @Test
    void truncatedJsonStringDoesNotConsumeNextObject() throws Exception {
        for (String newline : List.of("\n", "\r\n")) {
            String data = "{\"id\":1,\"name\":\"first\"}\n"
                    + "{\"id\":2,\"name\":\"tru" + newline
                    + "{\"id\":3,\"name\":\"third\"}\n";
            for (String options : List.of(" MAXERROR 2", " IGNOREALLERRORS")) {
                List<CopyLoadError> errors = new ArrayList<>();
                ByteArrayOutputStream copied = loadJson(options, data, 2, false, errors);
                assertEquals("1,first\n3,third\n", copied.toString(StandardCharsets.UTF_8));
                assertEquals(1, errors.size());
                assertEquals(2, errors.getFirst().lineNumber());
            }
        }
    }

    @Test
    void truncatedNestedJsonStringDoesNotConsumeNextObject() throws Exception {
        for (String newline : List.of("\n", "\r\n")) {
            String data = "{\"id\":1,\"name\":\"first\"}\n"
                    + "{\"id\":2,\"meta\":{\"k\":\"tru" + newline
                    + "{\"id\":3,\"name\":\"third\"}\n";
            for (String options : List.of(" MAXERROR 2", " IGNOREALLERRORS")) {
                List<CopyLoadError> errors = new ArrayList<>();
                ByteArrayOutputStream copied = loadJson(options, data, 2, false, errors);
                assertEquals("1,first\n3,third\n", copied.toString(StandardCharsets.UTF_8));
                assertEquals(1, errors.size());
                assertEquals(2, errors.getFirst().lineNumber());
            }
        }
    }

    @Test
    void literalNewlineInJsonStringCountsAsOneRejectedObject() throws Exception {
        for (String newline : List.of("\n", "\r\n")) {
            String data = "{\"id\":1,\"name\":\"first\"}\n"
                    + "{\"id\":2,\"name\":\"bad}" + newline + "{continuation\"}\n"
                    + "{\"id\":3,\"name\":\"third\"}\n";
            List<CopyLoadError> errors = new ArrayList<>();
            ByteArrayOutputStream copied = loadJson(" MAXERROR 2", data, 2, false, errors);
            assertEquals("1,first\n3,third\n", copied.toString(StandardCharsets.UTF_8));
            assertEquals(1, errors.size());
            assertEquals(3, errors.getFirst().lineNumber());
        }
    }

    private static ByteArrayOutputStream loadJson(String options, String data, long expectedCount, boolean failure,
                                                   List<CopyLoadError> errors) throws Exception {
        CopyRun result = executeCopy("COPY events(id,name) FROM 's3://bucket/data' FORMAT JSON 'auto'" + options,
                data.getBytes(StandardCharsets.UTF_8), "application/json",
                fake -> fake.countRowsWith(rows -> rows.lines().count()), sql -> {
                    if (sql.startsWith("SELECT a.attname")) {
                        return List.of(Arrays.asList("id", null, "23", null),
                                Arrays.asList("name", null, "25", null));
                    }
                    return standardCatalog(sql);
                }, errors, failure);
        if (!failure) {
            assertEquals(expectedCount, result.rows());
        }
        return result.copied();
    }

    private record CopyRun(ByteArrayOutputStream copied, long rows, int copyCommands, int rowSavepoints,
                            S3CopySimulator.S3TransferException error) {
    }

    private static List<List<String>> standardCatalog(String sql) {
        return sql.startsWith("SELECT (SELECT oid") ? List.of(List.of("10", "42", "99")) : List.of();
    }

    private static CopyRun executeCopy(String statement, byte[] data, String contentType,
                                       Consumer<FakeCopyBackend> configure, Function<String, List<List<String>>> catalog,
                                       List<CopyLoadError> errors, boolean failure) throws Exception {
        S3Service s3 = mock(S3Service.class);
        when(s3.objectExists("bucket", "data")).thenReturn(true);
        when(s3.getObject("bucket", "data")).thenReturn(new S3Object("bucket", "data", data, contentType));
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(statement);
        ByteArrayOutputStream copied = new ByteArrayOutputStream();
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Socket client = new Socket("localhost", listener.getLocalPort()); Socket server = listener.accept()) {
            client.setSoTimeout(5000);
            server.setSoTimeout(5000);
            client.setTcpNoDelay(true);
            FakeCopyBackend fake = new FakeCopyBackend(server);
            configure.accept(fake);
            CompletableFuture<Void> serving = CompletableFuture.runAsync(() -> {
                try {
                    fake.serveUntilSync(copied, sql -> { }, catalog);
                } catch (Exception exception) {
                    throw new AssertionError(exception);
                }
            });
            CopyBackendSession backend = new CopyBackendSession(client, frame -> { });
            if (errors != null) {
                backend.loadErrorSink(errors::add);
            }
            S3CopySimulator.S3TransferException error = null;
            long rows = 0;
            if (failure) {
                error = assertThrows(S3CopySimulator.S3TransferException.class,
                        () -> CopyEtlLoader.execute(backend, spec, s3, null, new RedshiftRoleCaller(null, List.of()), false));
            } else {
                rows = CopyEtlLoader.execute(backend, spec, s3, null, new RedshiftRoleCaller(null, List.of()), false);
            }
            backend.finish(failure);
            backend.synchronize();
            serving.get(5, TimeUnit.SECONDS);
            return new CopyRun(copied, rows, fake.copyCommands(), fake.rowSavepoints(), error);
        }
    }

    @Test
    void bulkLoadingDecodesEscapedDecimalsUsingCatalogScales() throws Exception {
        CopyRun result = executeCopy("COPY events FROM 's3://bucket/data'",
                "12\\.345\n\\0612.345\n12\\056345\n".getBytes(StandardCharsets.UTF_8), "text/plain",
                fake -> fake.countRowsWith(rows -> rows.lines().count()),
                sql -> sql.startsWith("SELECT a.attname")
                        ? List.of(Arrays.asList("amount", null, "1700", "2")) : List.of(), null, false);
        assertEquals(3, result.rows());
        assertEquals("12.34\n12.34\n12.34\n", result.copied().toString(StandardCharsets.UTF_8));
        assertEquals(1, result.copyCommands());
    }

    @Test
    void bulkDiagnosticsMapPastSkippedHeadersAndBlankLines() throws Exception {
        runLoad("IGNOREHEADER 1 IGNOREBLANKLINES", "header\n\n1\nbad\n2\n", 0, 1, true);
    }

    @Test
    void bulkDiagnosticsMapPastMultilineCsvHeaders() throws Exception {
        runLoad("CSV IGNOREHEADER 1", "\"col\n1\",col2\n1,hello\nbad,value\n",
                0, 1, true, 1207, "bad,value", 4, 2);
    }

    @Test
    void cursorSkipsLogicalCsvHeadersAndKeepsPhysicalLineNumbers() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data' CSV IGNOREHEADER 2");
        byte[] data = "\"first\r\nline\",h2\r\nsecond,h2\r\n1,hello\n".getBytes(StandardCharsets.UTF_8);
        try (Cursor cursor = new Cursor(spec, data, null, null, null, null)) {
            assertEquals("1,hello\n", new String(cursor.next(), StandardCharsets.UTF_8));
            assertEquals(4, cursor.line());
            assertNull(cursor.next());
        }
    }

    @Test
    void cursorSkipsCompressedCsvHeaderAndStopsAtEndOfFile() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data' CSV GZIP IGNOREHEADER 1");
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write("\"first\nline\",h2\n1,hello".getBytes(StandardCharsets.UTF_8));
        }
        try (Cursor cursor = new Cursor(spec, compressed.toByteArray(), null, null, null, null)) {
            assertEquals("1,hello\n", new String(cursor.next(), StandardCharsets.UTF_8));
            assertEquals(3, cursor.line());
            assertNull(cursor.next());
        }

        compressed.reset();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write("\"first\nline\",h2".getBytes(StandardCharsets.UTF_8));
        }
        try (Cursor cursor = new Cursor(spec, compressed.toByteArray(), null, null, null, null)) {
            assertNull(cursor.next());
        }
    }

    @Test
    void malformedCsvHeaderDoesNotLeakTheTransformMemoryBudget() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data' CSV IGNOREHEADER 1");
        int available = S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits();
        byte[] data = "\"unterminated\n1,hello\n".getBytes(StandardCharsets.UTF_8);
        try (Cursor cursor = new Cursor(spec, data, null, null, null, null)) {
            S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                    cursor::next);
            assertEquals("22P04", error.sqlState());
            assertEquals(available, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
        }
    }

    @Test
    void malformedHeaderDiagnosticDoesNotRequireTransformPermitsOrRecordSizeLimit() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data' CSV IGNOREHEADER 1");
        int permits = S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.drainPermits();
        long originalLimit = S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES;
        S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = 32;
        try {
            byte[] data = ("\"" + "a".repeat(1024 * 1024)).getBytes(StandardCharsets.UTF_8);
            try (Cursor cursor = new Cursor(spec, data, null, null, null, null)) {
                S3CopySimulator.S3TransferException error = assertThrows(S3CopySimulator.S3TransferException.class,
                        cursor::next);
                assertEquals("22P04", error.sqlState());
                assertEquals(1025, cursor.raw().length);
                assertEquals(0, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
            }
        } finally {
            S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES = originalLimit;
            S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.release(permits);
        }
    }

    @Test
    void cursorDoesNotTreatBareCrAsAHeaderDelimiter() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data' CSV IGNOREHEADER 1");
        byte[] data = "name\rAlice\r".getBytes(StandardCharsets.UTF_8);
        try (Cursor cursor = new Cursor(spec, data, null, null, null, null)) {
            assertNull(cursor.next());
        }
    }

    @Test
    void malformedCsvHeadersAreRecordedInBulkAndTolerantLoads() throws Exception {
        for (String options : List.of("CSV IGNOREHEADER 2", "CSV IGNOREHEADER 2 MAXERROR 5")) {
            runLoad(options, "first,header\n\"unterminated\nAlice\n", 0, 1, true, 1200, "\"unterminated\nAlice", 2);
        }
    }

    @Test
    void malformedLongCsvHeaderKeepsBoundedDiagnostic() throws Exception {
        String prefix = "\"" + "a".repeat(1022) + "\n";
        String malformed = prefix + "b".repeat(1024 * 1024) + "\n";
        for (String options : List.of("CSV IGNOREHEADER 1", "CSV IGNOREHEADER 1 MAXERROR 5")) {
            runLoad(options, malformed, 0, 1, true, 1200, prefix, 1);
        }
    }

    @Test
    void bulkDiagnosticsMapPastQuotedCsvNewlines() throws Exception {
        // PostgreSQL does not count a quoted LF before the first record establishes its line-ending mode.
        runLoad("CSV", "1,\"first\nsecond\"\nbad,value\n", 0, 1, true, 1207, "bad,value", 3, 2);
    }

    @Test
    void bulkDiagnosticsMapQuotedNewlinesAfterTheFirstCsvRecord() throws Exception {
        runLoad("CSV", "0,simple\n1,\"first\nsecond\"\nbad,value\n", 0, 1, true, 1207, "bad,value", 4);
    }

    @Test
    void bulkDiagnosticsMapQuotedCsvCarriageReturns() throws Exception {
        runLoad("CSV", "1,\"first\r\nsecond\"\r\nbad,value\r\n", 0, 1, true, 1207, "bad,value", 3);
    }

    @Test
    void bulkBackendFailurePrecedesALaterLocalRecordError() throws Exception {
        runLoad("", "bad\n" + "1\n".repeat(5000) + "\n", 0, 1, true, 1207, "bad", 1);
    }

    @Test
    void bulkDiagnosticsMapPastEscapedTextNewlines() throws Exception {
        runLoad("", "1|first\\\nsecond\nbad|value\n", 0, 1, true, 1207, "bad|value", 3);
    }
    @Test
    void diagnosticsDoNotTurnAnOrdinaryLoadIntoPerRowBackendCommands() throws Exception {
        List<CopyLoadError> errors = new ArrayList<>();
        CopyRun result = executeCopy("COPY events FROM 's3://bucket/data'",
                "1\n2\n3\n".getBytes(StandardCharsets.UTF_8), "text/plain",
                fake -> fake.countRowsWith(rows -> rows.lines().count()), CopyEtlLoaderTest::standardCatalog, errors, false);
        assertEquals(3, result.rows());
        assertEquals(1, result.copyCommands());
        assertEquals(0, result.rowSavepoints());
        assertTrue(errors.isEmpty());
    }

    @Test
    void ignoreAllErrorsLoadsGoodRecordsAndLogsRejectedRows() throws Exception {
        runLoad("IGNOREHEADER 1 IGNOREALLERRORS", "header\n1\nbad\n2\nbad\n3\n", 3, 2, false);
    }

    @Test
    void firstErrorIsLoggedEvenWhenTheWholeLoadFails() throws Exception {
        runLoad("", "1\nbad\n2\n", 0, 1, true);
    }

    @Test
    void maxErrorStillFailsAtItsThreshold() throws Exception {
        runLoad("MAXERROR 2", "1\nbad\n2\nbad\n", 0, 2, true);
    }

    @Test
    void ignoreBlankLinesKeepsPhysicalErrorLineNumbers() throws Exception {
        runLoad("IGNOREBLANKLINES IGNOREALLERRORS", "\n1\n\r\nbad\n2\n", 2, 1, false);
    }

    @Test
    void blankLinesFailByDefaultAndAreLogged() throws Exception {
        runLoad("", "1\n\n2\n", 0, 1, true, 1211);
    }

    @Test
    void ignoreAllErrorsToleratesBlankLinesWhenNotBlankSkipped() throws Exception {
        runLoad("IGNOREALLERRORS", "1\n\n2\n", 2, 1, false, 1211, "", 2);
    }

    @Test
    void ignoreAllErrorsDecompressesGzipThroughCursor() throws Exception {
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write("1\nbad\n2\n".getBytes(StandardCharsets.UTF_8));
        }
        List<CopyLoadError> errors = new ArrayList<>();
        CopyRun result = executeCopy("COPY events FROM 's3://bucket/data' GZIP IGNOREALLERRORS",
                compressed.toByteArray(), "application/gzip", fake -> fake.rejectRows(row -> row.startsWith("bad")),
                CopyEtlLoaderTest::standardCatalog, errors, false);
        assertEquals(2, result.rows());
        assertEquals(1, errors.size());
        assertEquals("bad", errors.getFirst().rawLine());
        assertEquals(2, errors.getFirst().lineNumber());
    }

    @Test
    void cursorReleasesHeapPermitsEvenWhenRecordParsingFails() throws Exception {
        int permitsBefore = S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits();
        try {
            runLoad("", "1\n\n2\n", 0, 1, true, 1211);
        } finally {
            assertEquals(permitsBefore, S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.availablePermits());
        }
    }

    @Test
    void writeRecordChunksLongRowsAcrossPostgresCopyDataFrames() throws Exception {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] longRecord = "a".repeat(20000).getBytes(StandardCharsets.UTF_8);
        CopyBulkLoader.writeRecord(output, longRecord);
        byte[] bytes = output.toByteArray();
        assertEquals(20015, bytes.length);
        assertEquals('d', bytes[0]);
        assertEquals('d', bytes[8197]);
        assertEquals('d', bytes[8197 * 2]);
    }

    @Test
    void cursorIteratesTransformedRecordsAndTracksLineAndRaw() throws Exception {
        CopyStatementParser.S3CopyFrom spec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data' CSV IGNOREHEADER 1");
        byte[] data = "h1,h2\n1,first\n2,second\n".getBytes(StandardCharsets.UTF_8);
        try (Cursor cursor = new Cursor(spec, data, null, null, null, null)) {
            byte[] first = cursor.next();
            assertNotNull(first);
            assertEquals("1,first\n", new String(first, StandardCharsets.UTF_8));
            assertEquals(2, cursor.line());
            assertEquals("1,first\n", new String(cursor.raw(), StandardCharsets.UTF_8));

            byte[] second = cursor.next();
            assertNotNull(second);
            assertEquals("2,second\n", new String(second, StandardCharsets.UTF_8));
            assertEquals(3, cursor.line());
            assertEquals("2,second\n", new String(cursor.raw(), StandardCharsets.UTF_8));

            assertNull(cursor.next());
        }
    }

    private static void runLoad(String options, String data, long expectedCount, int expectedErrors, boolean failure)
            throws Exception {
        runLoad(options, data, expectedCount, expectedErrors, failure, 1207);
    }

    private static void runLoad(String options, String data, long expectedCount, int expectedErrors, boolean failure, int code)
            throws Exception {
        runLoad(options, data, expectedCount, expectedErrors, failure, code, code == 1211 ? "" : "bad",
                options.contains("IGNOREBLANKLINES") ? 4 : options.contains("IGNOREHEADER") ? 3 : 2);
    }

    private static void runLoad(String options, String data, long expectedCount, int expectedErrors, boolean failure,
                                 int code, String expectedRaw, long expectedLine) throws Exception {
        runLoad(options, data, expectedCount, expectedErrors, failure, code, expectedRaw, expectedLine, 0);
    }

    private static void runLoad(String options, String data, long expectedCount, int expectedErrors, boolean failure,
                                 int code, String expectedRaw, long expectedLine, int backendLine) throws Exception {
        List<CopyLoadError> errors = new ArrayList<>();
        CopyRun result = executeCopy("COPY events FROM 's3://bucket/data' " + options,
                data.getBytes(StandardCharsets.UTF_8), "text/plain", fake -> {
                    fake.rejectRows(row -> row.startsWith("bad"));
                    fake.reportedErrorLine(backendLine);
                }, CopyEtlLoaderTest::standardCatalog, errors, failure);
        if (failure) {
            assertEquals((code == 1211 || code == 1200) ? "22P04" : "22P02", result.error().sqlState());
        } else {
            assertEquals(expectedCount, result.rows());
        }
        assertEquals(expectedErrors, errors.size());
        for (CopyLoadError error : errors) {
            assertEquals("s3://bucket/data", error.filename());
            assertEquals((code == 1211 || code == 1200) ? "" : "id", error.column());
            assertEquals(expectedRaw, error.rawLine());
            assertEquals((code == 1211 || code == 1200) ? "" : "bad", error.rawFieldValue());
            assertEquals(code, error.code());
            assertEquals(42, error.context().sessionId());
            assertEquals(99, error.context().tableId());
        }
        assertEquals(expectedLine, errors.getFirst().lineNumber());
    }

    @Test
    void recordsCompletedAndAbortedCopyLoadHistorySharingQueryIdWithErrors() throws Exception {
        S3Service s3 = mock(S3Service.class);
        byte[] payload = "1\nbad\n2\n".getBytes(StandardCharsets.UTF_8);
        when(s3.objectExists("bucket", "data.csv")).thenReturn(true);
        when(s3.getObject("bucket", "data.csv")).thenReturn(new S3Object("bucket", "data.csv", payload, "text/csv"));

        // 1. Tolerant COPY succeeds with 2 loaded rows and 1 error, sharing the exact same query_id
        List<CopyLoadError> tolerantErrors = new ArrayList<>();
        List<CopyLoadHistory> tolerantLoads = new ArrayList<>();
        CopyStatementParser.S3CopyFrom tolerantSpec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.csv' CSV MAXERROR 5");
        runCopyWithMonitoring(false, fake -> fake.rejectRows(row -> row.startsWith("bad")),
                tolerantErrors, tolerantLoads, backend -> {
                    long rows = CopyEtlLoader.execute(backend, tolerantSpec, s3, null,
                            new RedshiftRoleCaller(null, List.of()), false);
                    assertEquals(2, rows);
                    assertTrue(tolerantLoads.isEmpty(), "load history must wait for proxy-owned COMMIT");
                    backend.finish(false);
                });
        assertEquals(1, tolerantLoads.size());
        assertEquals(1, tolerantErrors.size());
        CopyLoadHistory completed = tolerantLoads.getFirst();
        assertEquals("completed", completed.status());
        assertEquals("csv", completed.fileFormat());
        assertEquals("events", completed.tableName());
        assertEquals("s3://bucket/data.csv", completed.dataSource());
        assertEquals("dev", completed.databaseName());
        assertEquals(2L, completed.loadedRows());
        assertTrue(completed.loadedBytes() > 0);
        assertEquals(1, completed.sourceFileCount());
        assertEquals(payload.length, completed.sourceFileBytes());
        assertEquals(1L, completed.errorCount());
        assertEquals(tolerantErrors.getFirst().context().queryId(), completed.queryId());

        // 2. Strict COPY aborts with loaded_rows=0, error_count=1, still sharing query_id
        List<CopyLoadError> abortedErrors = new ArrayList<>();
        List<CopyLoadHistory> abortedLoads = new ArrayList<>();
        CopyStatementParser.S3CopyFrom strictSpec = (CopyStatementParser.S3CopyFrom) CopyStatementParser.parse(
                "COPY events FROM 's3://bucket/data.csv' CSV");
        runCopyWithMonitoring(false, fake -> fake.rejectRows(row -> row.startsWith("bad")),
                abortedErrors, abortedLoads, backend -> {
                    assertThrows(S3CopySimulator.S3TransferException.class,
                            () -> CopyEtlLoader.execute(backend, strictSpec, s3, null,
                                    new RedshiftRoleCaller(null, List.of()), false));
                    backend.finish(true);
                });
        assertEquals(1, abortedLoads.size());
        assertEquals(1, abortedErrors.size());
        CopyLoadHistory aborted = abortedLoads.getFirst();
        assertEquals("aborted", aborted.status());
        assertEquals(0L, aborted.loadedRows());
        assertEquals(0L, aborted.loadedBytes());
        assertEquals(1L, aborted.errorCount());
        assertEquals(abortedErrors.getFirst().context().queryId(), aborted.queryId());

        // 3. Deferred COMMIT failure records aborted load history with zero loaded rows
        List<CopyLoadError> commitFailErrors = new ArrayList<>();
        List<CopyLoadHistory> commitFailLoads = new ArrayList<>();
        byte[] cleanPayload = "1\n2\n".getBytes(StandardCharsets.UTF_8);
        when(s3.getObject("bucket", "data.csv")).thenReturn(new S3Object("bucket", "data.csv", cleanPayload, "text/csv"));
        runCopyWithMonitoring(true, fake -> { }, commitFailErrors, commitFailLoads, backend -> {
            long rows = CopyEtlLoader.execute(backend, strictSpec, s3, null,
                    new RedshiftRoleCaller(null, List.of()), false);
            assertTrue(rows >= 1);
            assertTrue(commitFailLoads.isEmpty());
            assertThrows(S3CopySimulator.S3TransferException.class, () -> backend.finish(false));
            backend.recover();
        });
        assertEquals(1, commitFailLoads.size());
        assertEquals("aborted", commitFailLoads.getFirst().status());
        assertEquals(0L, commitFailLoads.getFirst().loadedRows());
        assertEquals(0L, commitFailLoads.getFirst().loadedBytes());
    }

    @FunctionalInterface
    private interface MonitoringRun {
        void run(CopyBackendSession backend) throws Exception;
    }

    private static void runCopyWithMonitoring(boolean failCommit,
                                              Consumer<FakeCopyBackend> configure,
                                              List<CopyLoadError> errors,
                                              List<CopyLoadHistory> loads,
                                              MonitoringRun action) throws Exception {
        try (ServerSocket listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
                Socket client = new Socket("localhost", listener.getLocalPort()); Socket server = listener.accept()) {
            client.setSoTimeout(5000);
            server.setSoTimeout(5000);
            FakeCopyBackend fake = new FakeCopyBackend(server);
            configure.accept(fake);
            CompletableFuture<Void> serving = CompletableFuture.runAsync(() -> {
                try {
                    fake.serveUntilSync(new ByteArrayOutputStream(), failCommit, sql -> { }, CopyEtlLoaderTest::standardCatalog);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            });
            CopyBackendSession backend = new CopyBackendSession(client, frame -> { });
            backend.loadErrorSink(errors::add);
            backend.loadHistorySink(loads::add);
            backend.sessionIdentity("dev", "alice");
            action.run(backend);
            backend.synchronize();
            serving.get(5, TimeUnit.SECONDS);
        }
    }
}
