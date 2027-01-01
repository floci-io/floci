package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.redshift.proxy.S3CopySimulator.ColumnInfo;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.CopyInput;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.S3TransferException;
import io.floci.aws.services.s3.model.S3Object;
import org.jboss.logging.Logger;

import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Streams ordinary loads with one backend COPY per object, retaining record-sized transformation limits. */
final class CopyBulkLoader {
    private static final Logger LOG = Logger.getLogger(CopyBulkLoader.class);
    private static final Pattern BACKEND_LINE = Pattern.compile("(?:^|\\n)COPY [^\\n]*?, line ([0-9]+)(?:,|\\n|$)");

    private CopyBulkLoader() {
    }

    static long loadParquet(CopyBackendSession backend, CopyInput input, RedshiftParquetWriter parquetWriter,
                            String effectiveAccount) throws IOException {
        return loadParquet(backend, input, parquetWriter, effectiveAccount, null);
    }

    static long loadParquet(CopyBackendSession backend, CopyInput input, RedshiftParquetWriter parquetWriter,
                            String effectiveAccount, CopyEtlLoader.LoadStats stats) throws IOException {
        if (parquetWriter == null) {
            throw new S3TransferException("0A000", "COPY FORMAT AS PARQUET requires floci-duck", null);
        }
        CopyStatementParser.S3CopyFrom spec = input.spec();
        String sql = S3CopySimulator.copyBackendSql(spec);
        long accepted = 0;
        for (String key : input.keys()) {
            S3CopySimulator.authorizeCopyObject(spec, input.s3(), input.iamService(), input.roleSession(), key);
            byte[] parquet = S3CopySimulator.readBoundedParquetObject(input, key);
            if (stats != null) {
                stats.addSourceFile(parquet.length);
            }
            try (RedshiftParquetWriter.StagedCsv csv = parquetWriter.readToCsv(
                    parquet, effectiveAccount, input.roleSession())) {
                if (csv.bytes().length == 0) {
                    continue;
                }
                accepted += backend.copy(sql, output -> {
                    OutputStream buffered = new BufferedOutputStream(output, 8192);
                    S3CopySimulator.writeStreamedBytes(csv.bytes(), buffered);
                    buffered.flush();
                });
                if (stats != null) {
                    stats.addLoadedBytes(csv.bytes().length);
                }
            }
        }
        return accepted;
    }

    static long load(CopyBackendSession backend, CopyInput input, List<String> discovered, List<Integer> widths,
                      List<CopyRecordTransformer.ColumnKind> kinds, List<Integer> scales,
                      List<ColumnInfo> catalog, CopyLoadError.Context context) throws IOException {
        return load(backend, input, discovered, widths, kinds, scales, catalog, context, null);
    }

    static long load(CopyBackendSession backend, CopyInput input, List<String> discovered, List<Integer> widths,
                      List<CopyRecordTransformer.ColumnKind> kinds, List<Integer> scales,
                      List<ColumnInfo> catalog, CopyLoadError.Context context,
                      CopyEtlLoader.LoadStats stats) throws IOException {
        CopyStatementParser.S3CopyFrom spec = input.spec();
        JsonMapping json = spec.jsonAuto() ? JsonMapping.of(input, discovered) : null;
        String sql = S3CopySimulator.copyBackendSql(spec, discovered);
        long accepted = 0;
        for (String key : input.keys()) {
            S3CopySimulator.authorizeCopyObject(spec, input.s3(), input.iamService(), input.roleSession(), key);
            S3Object object = input.readObject(key);
            byte[] data = object != null && object.getData() != null ? object.getData() : new byte[0];
            if (stats != null) {
                stats.addSourceFile(data.length);
            }
            try (Cursor cursor = new Cursor(spec, data, json, widths, kinds, scales)) {
                try {
                    long[] streamedBytes = new long[1];
                    accepted += backend.copy(sql, output -> {
                        // Buffer COPY frames too: a short record must not require its own socket write.
                        OutputStream buffered = new BufferedOutputStream(output, 8192);
                        try {
                            byte[] record;
                            while ((record = cursor.next()) != null) {
                                writeRecord(buffered, record);
                                streamedBytes[0] += record.length;
                            }
                        } catch (IOException | RuntimeException exception) {
                            try {
                                // Finish any buffered frame before CopyBackendSession sends CopyFail.
                                buffered.flush();
                            } catch (IOException flushFailure) {
                                exception.addSuppressed(flushFailure);
                            }
                            throw exception;
                        }
                        buffered.flush();
                    });
                    if (stats != null) {
                        stats.addLoadedBytes(streamedBytes[0]);
                    }
                } catch (S3TransferException exception) {
                    if (CopyEtlLoader.isRecordError(exception)) {
                        if (stats != null) {
                            stats.incrementErrors();
                        }
                        if (context != null) {
                            long backendLine = backendLine(exception);
                            if (backendLine >= 1) {
                                cursor.close();
                                diagnose(backend, context, spec, key, data, json, widths, kinds, scales,
                                        catalog, exception, backendLine);
                            } else {
                                CopyEtlLoader.recordError(backend, context, spec, key, cursor.line(), cursor.raw(), catalog, exception);
                            }
                        }
                    }
                    throw exception;
                }
            }
        }
        return accepted;
    }

    static void writeRecord(OutputStream output, byte[] record) throws IOException {
        for (int offset = 0; offset < record.length; offset += 8192) {
            int length = Math.min(8192, record.length - offset);
            byte[] chunk = new byte[length];
            System.arraycopy(record, offset, chunk, 0, length);
            S3CopySimulator.writeCopyData(output, chunk, length);
        }
    }

    private static void diagnose(CopyBackendSession backend, CopyLoadError.Context context,
                                  CopyStatementParser.S3CopyFrom spec, String key, byte[] data,
                                  JsonMapping json, List<Integer> widths,
                                  List<CopyRecordTransformer.ColumnKind> kinds, List<Integer> scales,
                                  List<ColumnInfo> catalog, S3TransferException failure, long targetLine) {
        // Replay only the failed object's immutable input bytes, never re-read a possibly replaced S3 object.
        try (Cursor cursor = new Cursor(spec, data, json, widths, kinds, scales)) {
            BackendLines lines = new BackendLines(spec.csv() || spec.jsonAuto());
            byte[] record;
            while ((record = cursor.next()) != null) {
                if (lines.advance(record) >= targetLine) {
                    CopyEtlLoader.recordError(backend, context, spec, key, cursor.line(), cursor.raw(), catalog, failure);
                    return;
                }
            }
        } catch (IOException | RuntimeException exception) {
            LOG.debugv(exception, "Unable to locate COPY diagnostic in {0}, backend line {1}", key, targetLine);
        }
        CopyEtlLoader.recordError(backend, context, spec, key, -1, new byte[0], catalog, failure);
    }

    private static long backendLine(S3TransferException failure) {
        Matcher match = BACKEND_LINE.matcher(failure.fields().getOrDefault('W', ""));
        if (match.find()) {
            try {
                return Long.parseLong(match.group(1));
            } catch (NumberFormatException ignored) {
                // An unrepresentable backend line cannot be mapped reliably to the input object.
            }
        }
        return -1;
    }

    private static final class BackendLines {
        private final boolean csv;
        private long line;
        private boolean endingKnown;
        private boolean lineFeedEnding;

        BackendLines(boolean csv) {
            this.csv = csv;
        }

        long advance(byte[] record) {
            line++;
            if (!csv) {
                return line;
            }
            boolean quoted = false;
            for (byte value : record) {
                if (value == '"') {
                    quoted = !quoted;
                }
                if (quoted) {
                    // PostgreSQL counts CR until the first record establishes its line-ending convention.
                    if (value == (lineFeedEnding ? '\n' : '\r')) {
                        line++;
                    }
                } else if (value == '\r' || value == '\n') {
                    if (!endingKnown) {
                        endingKnown = true;
                        lineFeedEnding = value == '\n';
                    }
                    break;
                }
            }
            return line;
        }
    }

    static final class Cursor implements AutoCloseable {
        private final CopyStatementParser.S3CopyFrom spec;
        private final InputStream source;
        private final CopyRecordReader records;
        private final JsonMapping json;
        private final List<Integer> widths;
        private final List<CopyRecordTransformer.ColumnKind> kinds;
        private final List<Integer> scales;
        private final int[] heldMib = new int[]{0};
        private byte[] raw = new byte[0];
        private long line;
        private boolean headersSkipped;
        private boolean headerError;

        Cursor(CopyStatementParser.S3CopyFrom spec, byte[] data, JsonMapping json,
                List<Integer> widths, List<CopyRecordTransformer.ColumnKind> kinds, List<Integer> scales) throws IOException {
            this.spec = spec;
            this.json = json;
            this.widths = widths;
            this.kinds = kinds;
            this.scales = scales;
            source = CopySourceInputStream.open(new ByteArrayInputStream(data), spec.gzip());
            try {
                records = new CopyRecordReader(source, spec, !spec.transforms().toleratesErrors());
            } catch (RuntimeException exception) {
                source.close();
                throw exception;
            }
        }

        byte[] next() throws IOException {
            if (!headersSkipped) {
                try {
                    records.skipHeaders(spec.headerLines());
                    headersSkipped = true;
                } catch (S3TransferException exception) {
                    headerError = true;
                    raw = records.lastRecord();
                    line = records.recordLine();
                    throw exception;
                }
            }
            while (true) {
                releaseHeap();
                try {
                    raw = records.next(wanted -> CopyEtlLoader.acquireTransformHeap(heldMib, wanted));
                } catch (S3TransferException exception) {
                    releaseHeap();
                    raw = records.lastRecord();
                    line = records.recordLine();
                    throw exception;
                }
                line = records.recordLine();
                if (raw == null) {
                    raw = new byte[0];
                    return null;
                }
                if (spec.transforms().ignoreBlankLines() && CopyEtlLoader.isBlankLine(raw)) {
                    continue;
                }
                try {
                    CopyEtlLoader.acquireTransformHeap(heldMib, (int) ((raw.length * 2L) / (1024 * 1024)) + 1);
                    return CopyEtlLoader.transform(spec, raw, json, widths, kinds, scales, heldMib);
                } catch (RuntimeException exception) {
                    releaseHeap();
                    throw exception;
                }
            }
        }

        boolean headerError() {
            return headerError;
        }

        byte[] raw() {
            return raw;
        }

        long line() {
            return line;
        }

        @Override
        public void close() throws IOException {
            releaseHeap();
            source.close();
        }

        private void releaseHeap() {
            if (heldMib[0] > 0) {
                S3CopySimulator.COPY_TRANSFORM_HEAP_MIB.release(heldMib[0]);
                heldMib[0] = 0;
            }
        }
    }
}
