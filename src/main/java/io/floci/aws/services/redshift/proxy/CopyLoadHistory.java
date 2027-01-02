package io.floci.aws.services.redshift.proxy;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

/** Summary of one COPY load for {@code pg_catalog.sys_load_history}, retained across rollbacks. */
record CopyLoadHistory(int userId, long queryId, int sessionId, String databaseName, String username,
                       String status, String tableName, Instant startTime, Instant endTime, long durationMicros,
                       String dataSource, String fileFormat, long loadedRows, long loadedBytes,
                       int sourceFileCount, long sourceFileBytes, long errorCount, long copyJobId) {

    static final String STATUS_COMPLETED = "completed";
    static final String STATUS_ABORTED = "aborted";

    static CopyLoadHistory of(CopyLoadError.Context context, CopyStatementParser.S3CopyFrom spec,
                              String databaseName, String username, boolean aborted, Instant endTime,
                              long loadedRows, long loadedBytes, int sourceFileCount,
                              long sourceFileBytes, long errorCount) {
        Instant started = context.started() != null ? context.started() : Instant.now();
        Instant ended = endTime != null ? endTime : Instant.now();
        long durationMicros = Math.max(0L, ChronoUnit.MICROS.between(started, ended));
        String status = aborted ? STATUS_ABORTED : STATUS_COMPLETED;
        String dataSource = "s3://" + spec.bucket() + "/" + spec.keyOrPrefix();
        return new CopyLoadHistory(
                context.userId(),
                context.queryId(),
                context.sessionId(),
                databaseName == null ? "" : databaseName,
                username == null ? "" : username,
                status,
                spec.targetTable() == null ? "" : spec.targetTable(),
                started,
                ended,
                durationMicros,
                dataSource,
                fileFormat(spec),
                aborted ? 0L : Math.max(0L, loadedRows),
                aborted ? 0L : Math.max(0L, loadedBytes),
                Math.max(0, sourceFileCount),
                Math.max(0L, sourceFileBytes),
                Math.max(0L, errorCount),
                Math.max(0L, context.copyJobId()));
    }

    CopyLoadHistory withAborted(Instant abortedAt) {
        Instant ended = abortedAt != null ? abortedAt : Instant.now();
        long updatedDuration = Math.max(0L, ChronoUnit.MICROS.between(startTime, ended));
        return new CopyLoadHistory(
                userId, queryId, sessionId, databaseName, username,
                STATUS_ABORTED, tableName, startTime, ended, updatedDuration,
                dataSource, fileFormat, 0L, 0L,
                sourceFileCount, sourceFileBytes, errorCount, copyJobId);
    }

    static String fileFormat(CopyStatementParser.S3CopyFrom spec) {
        if (spec.parquet()) {
            return "parquet";
        }
        if (spec.jsonAuto()) {
            return "json";
        }
        if (spec.csv()) {
            return "csv";
        }
        return "txt";
    }
}
