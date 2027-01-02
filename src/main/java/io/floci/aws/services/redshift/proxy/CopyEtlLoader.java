package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresWire;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.redshift.proxy.CopyBulkLoader.Cursor;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.ColumnInfo;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.CopyInput;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.S3TransferException;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;

/** Executes COPY transformations and error tolerance on the caller's PostgreSQL 15 session. */
final class CopyEtlLoader {
    private static final Set<String> RECORD_ERRORS = Set.of(
            "22P02", "22003", "22007", "22008", "22001", "22021", "22P04", "23502");

    private CopyEtlLoader() {
    }

    static boolean runSimple(Socket client, Socket socket, CopyStatementParser.S3Statement spec,
                              S3Service s3, IamService iam, RedshiftRoleCaller caller,
                              char status, IntConsumer onStatusChange) throws IOException {
        return runSimple(client, socket, spec, s3, iam, caller, status, onStatusChange, null);
    }

    static boolean runSimple(Socket client, Socket socket, CopyStatementParser.S3Statement spec,
                              S3Service s3, IamService iam, RedshiftRoleCaller caller,
                              char status, IntConsumer onStatusChange, Consumer<CopyLoadError> errorSink) throws IOException {
        return runSimple(client, socket, spec, s3, iam, caller, status, onStatusChange, errorSink, null);
    }

    static boolean runSimple(Socket client, Socket socket, CopyStatementParser.S3Statement spec,
                              S3Service s3, IamService iam, RedshiftRoleCaller caller,
                              char status, IntConsumer onStatusChange, Consumer<CopyLoadError> errorSink,
                              RedshiftParquetWriter parquetWriter) throws IOException {
        return runSimple(client, socket, spec, s3, iam, caller, status, onStatusChange, errorSink,
                null, null, null, null, null, false, parquetWriter, null);
    }

    static boolean runSimple(Socket client, Socket socket, CopyStatementParser.S3Statement spec,
                              S3Service s3, IamService iam, RedshiftRoleCaller caller,
                              char status, IntConsumer onStatusChange, Consumer<CopyLoadError> errorSink,
                              Consumer<CopyLoadHistory> loadHistorySink, Consumer<QueryHistoryRecord> queryHistorySink,
                              String rawSql, String databaseName, String username, boolean serverless,
                              RedshiftParquetWriter parquetWriter) throws IOException {
        return runSimple(client, socket, spec, s3, iam, caller, status, onStatusChange, errorSink,
                loadHistorySink, queryHistorySink, rawSql, databaseName, username, serverless, parquetWriter, null);
    }

    static boolean runSimple(Socket client, Socket socket, CopyStatementParser.S3Statement spec,
                              S3Service s3, IamService iam, RedshiftRoleCaller caller,
                              char status, IntConsumer onStatusChange, Consumer<CopyLoadError> errorSink,
                              Consumer<CopyLoadHistory> loadHistorySink, Consumer<QueryHistoryRecord> queryHistorySink,
                              String rawSql, String databaseName, String username, boolean serverless,
                              RedshiftParquetWriter parquetWriter, LongSupplier queryIdSupplier) throws IOException {
        Instant started = Instant.now();
        CopyBackendSession backend = new CopyBackendSession(socket, response -> {
            client.getOutputStream().write(response.toPacketBytes());
            client.getOutputStream().flush();
        });
        backend.loadErrorSink(errorSink);
        backend.loadHistorySink(loadHistorySink);
        backend.sessionIdentity(databaseName, username);
        backend.queryIdSupplier(queryIdSupplier);
        long accepted = 0;
        S3TransferException failure = null;
        try {
            accepted = execute(backend, spec, s3, iam, caller, status != 'I', parquetWriter);
        } catch (S3TransferException exception) {
            failure = exception;
        } catch (AwsException exception) {
            failure = new S3TransferException("42501", "S3 COPY access denied", exception);
        } catch (RuntimeException exception) {
            failure = new S3TransferException("XX000", "S3 COPY failed", exception);
        }
        backend.recover();
        try {
            backend.finish(failure != null);
        } catch (S3TransferException e) {
            backend.recover();
            if (failure == null) {
                failure = e;
            }
        }
        backend.synchronize();
        String queryStatus = failure == null
                ? QueryHistoryRecord.STATUS_SUCCESS
                : QueryHistoryRecord.statusForError(failure.sqlState());
        QueryHistoryRecord.recordCopyQuery(
                queryHistorySink, backend, rawSql, queryStatus,
                failure == null ? null : failure.getMessage(), started, serverless);
        if (failure == null) {
            client.getOutputStream().write(PostgresWire.frame('C',
                    PostgresWire.cStringBytes("COPY " + accepted)));
        } else {
            client.getOutputStream().write(PostgresWire.frame('E',
                    S3CopySimulator.errorBody(failure.sqlState(), failure.getMessage())));
        }
        client.getOutputStream().write(PostgresWire.frame('Z', new byte[]{(byte) backend.readyStatus()}));
        client.getOutputStream().flush();
        if (onStatusChange != null) {
            onStatusChange.accept(backend.readyStatus());
        }
        return true;
    }

    static long execute(CopyBackendSession backend, CopyStatementParser.S3Statement spec,
                        S3Service s3, IamService iam, RedshiftRoleCaller caller,
                        boolean callerTransaction) throws IOException {
        return execute(backend, spec, s3, iam, caller, callerTransaction, null);
    }

    static long execute(CopyBackendSession backend, CopyStatementParser.S3Statement spec,
                        S3Service s3, IamService iam, RedshiftRoleCaller caller,
                        boolean callerTransaction, RedshiftParquetWriter parquetWriter) throws IOException {
        backend.begin(callerTransaction);
        String savepoint = "floci_load_" + UUID.randomUUID().toString().replace("-", "");
        backend.execute("SAVEPOINT " + savepoint);
        try {
            long rows = switch (spec) {
                case CopyStatementParser.S3CopyFrom copy -> load(backend, copy, null, null, s3, iam, caller,
                        false, null, parquetWriter, null);
                case CopyStatementParser.S3CopyJobRun run -> CopyJobRunner.load(backend, run.name(), s3, iam, caller,
                        parquetWriter);
                default -> throw new IllegalArgumentException("Expected COPY statement");
            };
            backend.execute("RELEASE SAVEPOINT " + savepoint);
            if (!backend.ownsTransaction()) {
                backend.flushPendingLoadHistories(false);
            }
            return rows;
        } catch (IOException | RuntimeException exception) {
            backend.flushPendingLoadHistories(true);
            try {
                backend.recover();
                backend.execute("ROLLBACK TO SAVEPOINT " + savepoint);
                backend.execute("RELEASE SAVEPOINT " + savepoint);
                backend.failTransaction();
            } catch (IOException | RuntimeException recoveryFailure) {
                IOException failure = new IOException("Unable to recover failed COPY", recoveryFailure);
                failure.addSuppressed(exception);
                throw failure;
            }
            throw exception;
        }
    }

    static long executeObject(CopyBackendSession backend, CopyStatementParser.S3CopyFrom spec,
                              String expectedETag, String versionId,
                              S3Service s3, IamService iam, RedshiftRoleCaller caller,
                              RedshiftParquetWriter parquetWriter,
                              S3CopySimulator.JobJsonPaths jsonPaths,
                              CopyLoadError.Context jobContext) throws IOException {
        return load(backend, spec, expectedETag, versionId, s3, iam, caller, true, jsonPaths, parquetWriter, jobContext);
    }

    static final class LoadStats {
        private long loadedBytes;
        private int sourceFileCount;
        private long sourceFileBytes;
        private long errorCount;

        void addSourceFile(long bytes) {
            sourceFileCount++;
            sourceFileBytes += Math.max(0L, bytes);
        }

        void addLoadedBytes(long bytes) {
            loadedBytes += Math.max(0L, bytes);
        }

        void incrementErrors() {
            errorCount++;
        }

        long loadedBytes() {
            return loadedBytes;
        }

        int sourceFileCount() {
            return sourceFileCount;
        }

        long sourceFileBytes() {
            return sourceFileBytes;
        }

        long errorCount() {
            return errorCount;
        }
    }

    private static long load(CopyBackendSession backend, CopyStatementParser.S3CopyFrom spec,
                             String expectedETag, String versionId,
                             S3Service s3, IamService iam, RedshiftRoleCaller caller,
                             boolean exactObject, S3CopySimulator.JobJsonPaths jsonPaths,
                             RedshiftParquetWriter parquetWriter,
                             CopyLoadError.Context jobContext) throws IOException {
        boolean collectMonitoring = backend.loadErrorSink() != null || backend.loadHistorySink() != null;
        CopyLoadError.Context context = jobContext != null ? jobContext.withStarted(Instant.now()) : null;
        LoadStats stats = backend.loadHistorySink() != null ? new LoadStats() : null;
        long accepted = 0L;
        boolean aborted = true;
        try {
            List<ColumnInfo> catalog = columns(backend, spec);
            List<String> discovered = spec.jsonAuto() && (spec.columns() == null || spec.columns().isEmpty())
                    ? catalog.stream().map(ColumnInfo::name).toList() : null;
            List<Integer> widths = spec.transforms().truncateColumns() ? S3CopySimulator.alignMaxBytes(spec, catalog) : null;
            List<CopyRecordTransformer.ColumnKind> kinds = spec.transforms().needsColumnTypes()
                    ? S3CopySimulator.alignKinds(spec, catalog) : null;
            List<Integer> scales = S3CopySimulator.alignScales(spec, catalog);
            if (collectMonitoring && context == null) {
                context = CopyLoadError.Context.create(
                        backend.query("SELECT (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = session_user), "
                                + "pg_catalog.pg_backend_pid(), "
                                + "COALESCE(pg_catalog.to_regclass(" + PostgresWire.quoteLiteral(spec.targetTable()) + ")::oid, 0)"),
                        backend.nextQueryId(), Instant.now(), 0L);
                backend.lastCopyContext(context);
            }
            CopyInput input = exactObject
                    ? S3CopySimulator.prepareObjectCopy(spec, s3, iam, caller, expectedETag, versionId, jsonPaths)
                    : S3CopySimulator.prepareCopy(spec, s3, iam, caller);
            try {
                try {
                    String keyAccount = S3CopySimulator.keyAccount(spec.iamRoleArn(), spec.accessKeys(), s3, iam);
                    String effectiveAccount = keyAccount != null ? keyAccount : caller.accountId();
                    CopyLoadError.Context loadContext = context;
                    accepted = RequestScopes.callAsChecked(keyAccount, () -> {
                        if (spec.parquet()) {
                            return CopyBulkLoader.loadParquet(backend, input, parquetWriter, effectiveAccount, stats);
                        }
                        return spec.transforms().toleratesErrors()
                                ? loadRecords(backend, input, discovered, widths, kinds, scales, catalog, loadContext, stats)
                                : CopyBulkLoader.load(backend, input, discovered, widths, kinds, scales, catalog, loadContext, stats);
                    });
                    aborted = false;
                    return accepted;
                } catch (IOException | RuntimeException exception) {
                    throw exception;
                } catch (Exception exception) {
                    throw new IOException("Unable to read COPY input", exception);
                }
            } finally {
                S3CopySimulator.releaseCopySession(input);
            }
        } finally {
            if (backend.loadHistorySink() != null) {
                CopyLoadError.Context historyContext = context != null ? context
                        : new CopyLoadError.Context(0, 0, 0L, backend.nextQueryId(), Instant.now());
                if (context == null && jobContext == null) {
                    backend.lastCopyContext(historyContext);
                }
                CopyLoadHistory history = CopyLoadHistory.of(
                        historyContext, spec, backend.databaseName(), backend.username(),
                        aborted, Instant.now(), accepted,
                        stats != null ? stats.loadedBytes() : 0L,
                        stats != null ? stats.sourceFileCount() : 0,
                        stats != null ? stats.sourceFileBytes() : 0L,
                        stats != null ? stats.errorCount() : 0L);
                if (aborted) {
                    backend.loadHistorySink().accept(history);
                } else {
                    backend.stagePendingLoadHistory(history);
                }
            }
        }
    }

    private static List<ColumnInfo> columns(CopyBackendSession backend, CopyStatementParser.S3CopyFrom spec)
            throws IOException {
        List<ColumnInfo> catalog = new ArrayList<>();
        for (List<String> row : backend.query(S3CopySimulator.columnInfoQuery(spec))) {
            catalog.add(S3CopySimulator.columnInfo(row));
        }
        if (catalog.isEmpty()) {
            throw new S3TransferException("42P01", "COPY target has no loadable columns", null);
        }
        return catalog;
    }

    static void acquireTransformHeap(int[] heldMib, int wantedMib) {
        while (heldMib[0] < wantedMib) {
            if (!S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.tryAcquire(1)) {
                throw new S3TransferException("53400", "COPY memory budget exhausted; retry shortly", null);
            }
            heldMib[0]++;
        }
    }

    private static long loadRecords(CopyBackendSession backend, CopyInput input, List<String> discovered,
                                     List<Integer> widths, List<CopyRecordTransformer.ColumnKind> kinds,
                                     List<Integer> scales, List<ColumnInfo> catalog, CopyLoadError.Context context,
                                     LoadStats stats)
            throws IOException {
        CopyStatementParser.S3CopyFrom spec = input.spec();
        JsonMapping json = spec.jsonAuto() ? JsonMapping.of(input, discovered) : null;
        String sql = S3CopySimulator.copyBackendSql(spec, discovered);
        String rowSavepoint = "floci_row_" + UUID.randomUUID().toString().replace("-", "");
        long accepted = 0;
        int rejected = 0;
        for (String key : input.keys()) {
            S3CopySimulator.authorizeCopyObject(spec, input.s3(), input.iamService(), input.roleSession(), key);
            S3Object object = input.readObject(key);
            byte[] data = object != null && object.getData() != null ? object.getData() : new byte[0];
            if (stats != null) {
                stats.addSourceFile(data.length);
            }
            try (Cursor cursor = new Cursor(spec, data, json, widths, kinds, scales)) {
                while (true) {
                    byte[] record;
                    try {
                        record = cursor.next();
                    } catch (S3TransferException exception) {
                        if (isRecordError(exception) && stats != null) {
                            stats.incrementErrors();
                        }
                        recordError(backend, context, spec, key, cursor.line(), cursor.raw(), catalog, exception);
                        if (!cursor.headerError() && isRecordError(exception) && (spec.transforms().ignoreAllErrors()
                                || ++rejected < spec.transforms().maxError())) {
                            continue;
                        }
                        throw exception;
                    }
                    if (record == null) {
                        break;
                    }
                    backend.execute("SAVEPOINT " + rowSavepoint);
                    try {
                        accepted += backend.copy(sql, output -> CopyBulkLoader.writeRecord(output, record));
                        if (stats != null) {
                            stats.addLoadedBytes(record.length);
                        }
                    } catch (S3TransferException exception) {
                        backend.recover();
                        backend.execute("ROLLBACK TO SAVEPOINT " + rowSavepoint);
                        if (isRecordError(exception) && stats != null) {
                            stats.incrementErrors();
                        }
                        recordError(backend, context, spec, key, cursor.line(), cursor.raw(), catalog, exception);
                        if (!isRecordError(exception) || (!spec.transforms().ignoreAllErrors()
                                && ++rejected >= spec.transforms().maxError())) {
                            throw exception;
                        }
                    }
                    backend.execute("RELEASE SAVEPOINT " + rowSavepoint);
                }
            }
        }
        return accepted;
    }

    static byte[] transform(CopyStatementParser.S3CopyFrom spec, byte[] record, JsonMapping json,
                                    List<Integer> widths, List<CopyRecordTransformer.ColumnKind> kinds,
                                    List<Integer> scales, int[] heldMib) throws IOException {
        if (!spec.jsonAuto() && isBlankLine(record)) {
            throw new S3TransferException("22P04", "COPY input line contained no data", null);
        }
        if (spec.jsonAuto()) {
            ByteArrayOutputStream csv = new ByteArrayOutputStream();
            OutputStream bounded = new OutputStream() {
                private long count = 0;

                @Override
                public void write(int b) throws IOException {
                    count++;
                    check();
                    csv.write(b);
                }

                @Override
                public void write(byte[] b, int off, int len) throws IOException {
                    count += len;
                    check();
                    csv.write(b, off, len);
                }

                private void check() {
                    if (count > S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES) {
                        throw S3CopySimulator.transformedRecordTooLarge();
                    }
                    if (heldMib != null) {
                        acquireTransformHeap(heldMib, (int) ((record.length + 2L * count) / (1024 * 1024)) + 1);
                    }
                }
            };
            JsonLinesToCsvConverter.convert(new ByteArrayInputStream(record), json, bounded);
            CopyStatementParser.S3CopyFrom csvSpec = new CopyStatementParser.S3CopyFrom(spec.targetTable(),
                    spec.columns(), spec.bucket(), spec.keyOrPrefix(), ",", 0, false, true, null, null,
                    false, false, false, spec.transforms());
            return new CopyRecordTransformer(csvSpec, widths, kinds, scales).apply(csv.toByteArray(), bytes -> {
                checkOutputBudget(bytes, record.length + 2L * csv.size(), heldMib);
            });
        }
        return new CopyRecordTransformer(spec, widths, kinds, scales).apply(record, bytes -> {
            checkOutputBudget(bytes, record.length, heldMib);
        });
    }

    private static void checkOutputBudget(int bytes, long inputBytes, int[] heldMib) {
        if (bytes > S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES) {
            throw S3CopySimulator.transformedRecordTooLarge();
        }
        if (heldMib != null) {
            acquireTransformHeap(heldMib, (int) ((inputBytes + 2L * bytes) / (1024 * 1024)) + 1);
        }
    }

    static boolean isBlankLine(byte[] record) {
        return record.length == 1 && (record[0] == '\n' || record[0] == '\r')
                || record.length == 2 && record[0] == '\r' && record[1] == '\n';
    }

    static boolean isRecordError(S3TransferException exception) {
        return RECORD_ERRORS.contains(exception.sqlState());
    }

    static void recordError(CopyBackendSession backend, CopyLoadError.Context context,
                                     CopyStatementParser.S3CopyFrom spec, String key, long line, byte[] record,
                                     List<ColumnInfo> catalog, S3TransferException exception) {
        if (context != null && backend.loadErrorSink() != null && RECORD_ERRORS.contains(exception.sqlState())) {
            backend.loadErrorSink().accept(CopyLoadError.from(context, spec, key, line, record, catalog, exception));
        }
    }

}
