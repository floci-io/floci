package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsEventStreamEncoder;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.floci.duck.FlociDuckClient;
import io.floci.aws.services.s3.model.S3Object;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class S3SelectService {

    private static final Logger LOG = Logger.getLogger(S3SelectService.class);

    // DuckDB reads an S3 key as it is written, with no glob, query parameter or URL character in it expanded.
    static final String KEYS_AS_WRITTEN = "SET s3_url_compatibility_mode = true;";
    // ICU adds an interval to a timestamp with a time zone, as DATE_ADD does. Only a statement that works with
    // timestamps loads it.
    static final String LOAD_ICU = "LOAD icu;";

    // Records are written out in events of about this size, so the response never holds them all.
    private static final int RECORDS_EVENT_SIZE = 64 * 1024;

    private static final String INPUT_FIELD_DELIMITER = "InputSerialization.CSV.FieldDelimiter";

    private final ObjectMapper objectMapper;
    private final FlociDuckClient duckClient;

    @Inject
    public S3SelectService(ObjectMapper objectMapper, FlociDuckClient duckClient) {
        this.objectMapper = objectMapper;
        this.duckClient = duckClient;
    }

    /** A SelectObjectContent response, written as an AWS event stream. */
    @FunctionalInterface
    public interface EventStream {
        void writeTo(OutputStream out) throws IOException;
    }

    /**
     * The credential floci-duck reads an object with: a key S3 verifies, with its secret and session token, or
     * the 12-digit id of an account, which routes the reads to that account's buckets where S3 checks no
     * signature.
     */
    public record DuckCredential(String accessKeyId, String secretAccessKey, String sessionToken) {

        /** Reads as {@code accountId}. */
        public static DuckCredential account(String accountId) {
            return new DuckCredential(accountId, null, null);
        }
    }

    /**
     * Answers a SelectObjectContent request over {@code read}, an object and an open stream over the
     * body that matches it, and takes over closing {@code read}. A query floci-duck runs (Parquet, and, while
     * it is available, JSON, or CSV with {@code FileHeaderInfo} USE unless its {@code FieldDelimiter} is longer
     * than one character, neither of them compressed with BZIP2) reads the object itself, with
     * {@code duckCredential}, so it is answered here. Its expression must keep to S3 Select's grammar, checked
     * before the sidecar is called or started, and a GZIP object must decompress to its end. The others are
     * evaluated as the returned stream is written, a record at a time, so the object is never held in memory.
     * A request that cannot be answered fails here, before any of the response is written; one that fails while
     * it is written, such as on a record over S3 Select's limit, ends the stream with a request-level error
     * message after the records selected so far.
     */
    public EventStream select(S3Service.ObjectRead read, DuckCredential duckCredential, String requestXml) {
        try {
            S3Object object = read.object();
            String expression = XmlParser.extractFirst(requestXml, "Expression", "");
            S3SelectSql.checkLength(expression);
            String fileHeaderInfo = XmlParser.extractFirst(requestXml, "FileHeaderInfo", "NONE");
            String inputType = detectType(requestXml, "InputSerialization");
            String fieldDelimiter = S3SelectOutput.valueAt(requestXml, INPUT_FIELD_DELIMITER, null);
            String detectedOutput = detectType(requestXml, "OutputSerialization");
            S3SelectOutput output = S3SelectOutput.of(detectedOutput != null ? detectedOutput : "CSV", requestXml);
            S3SelectCompression compression = S3SelectCompression.of(requestXml);

            if (isParquet(object)) {
                // S3 Select has no whole-object compression for Parquet; what it answers for one is not documented.
                S3SelectSql.Statement statement = duckStatement(object, expression,
                        "read_parquet(" + objectPath(object) + ")");
                String result = selectViaDuck(statement, duckCredential, output);
                return answered(read, result, output, object.getSize(), object.getSize());
            }
            boolean evaluated = "CSV".equals(inputType) || "JSON".equals(inputType);
            if (evaluated && compression != S3SelectCompression.NONE
                    && !XmlParser.childElementNames(requestXml, "ScanRange").isEmpty()) {
                throw S3SelectSql.error("UnsupportedScanRangeInput");
            }
            if (duckClient.isAvailable() && canUseDuck(inputType, fileHeaderInfo, fieldDelimiter, compression)) {
                S3SelectSql.Statement statement = duckStatement(object, expression,
                        reader(object, inputType, fieldDelimiter, compression));
                long bytesProcessed = compression.checkedLength(read.body(), object.getSize());
                String result = selectViaDuck(statement, duckCredential, output);
                return answered(read, result, output, object.getSize(), bytesProcessed);
            }
            S3SelectEvaluator.Query query = evaluated ? S3SelectEvaluator.parse(expression) : null;
            CountingInputStream scanned = new CountingInputStream(read.body());
            CountingInputStream body = new CountingInputStream(evaluated ? compression.open(scanned) : scanned);
            return out -> {
                try (S3Service.ObjectRead source = read; CountingInputStream opened = body) {
                    RecordsWriter records = new RecordsWriter(out, output.recordDelimiter());
                    try {
                        if (query == null) {
                            // No input format the evaluator reads: the object is returned as it is.
                            records.copy(body);
                        } else {
                            BufferedReader reader = new BufferedReader(
                                    new InputStreamReader(body, StandardCharsets.UTF_8));
                            if ("CSV".equals(inputType)) {
                                S3SelectEvaluator.evaluateCsv(reader, query, fileHeaderInfo,
                                        fieldDelimiter == null ? "," : fieldDelimiter, objectMapper, output,
                                        records::record);
                            } else {
                                S3SelectEvaluator.evaluateJson(reader, query, objectMapper, output,
                                        records::record);
                            }
                        }
                    } catch (AwsException e) {
                        records.fail(e);
                        return;
                    }
                    // A LIMIT can stop the query before the end of the object; what was read is what was scanned.
                    records.finish(scanned.count(), body.count());
                }
            };
        } catch (IOException e) {
            closeQuietly(read);
            throw new UncheckedIOException(e);
        } catch (RuntimeException | Error e) {
            closeQuietly(read);
            throw e;
        }
    }

    /** A response worked out in full already; the object's stream is not needed for it. */
    private static EventStream answered(S3Service.ObjectRead read, String result, S3SelectOutput output,
                                        long bytesScanned, long bytesProcessed) {
        closeQuietly(read);
        try {
            ByteArrayOutputStream events = new ByteArrayOutputStream();
            RecordsWriter records = new RecordsWriter(events, output.recordDelimiter());
            records.copy(new ByteArrayInputStream(result.getBytes(StandardCharsets.UTF_8)));
            records.finish(bytesScanned, bytesProcessed);
            byte[] encoded = events.toByteArray();
            return out -> out.write(encoded);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to encode an S3 Select response", e);
        }
    }

    private static void closeQuietly(S3Service.ObjectRead read) {
        try {
            read.close();
        } catch (IOException e) {
            LOG.debugv("Could not close an S3 Select source: {0}", e.getMessage());
        }
    }

    // ── Duck delegation ────────────────────────────────────────────────────

    /**
     * Duck handles CSV with USE headers (named columns) and all JSON.
     * CSV NONE/IGNORE use _N positional refs that DuckDB doesn't natively support,
     * so those fall back to the Java evaluator, as does a FieldDelimiter of several characters: DuckDB
     * refuses one over 4 bytes and reads a backslash and a t as a tab. DuckDB does not read bzip2 either.
     */
    private static boolean canUseDuck(String inputType, String fileHeaderInfo, String fieldDelimiter,
                                      S3SelectCompression compression) {
        if (compression == S3SelectCompression.BZIP2) {
            return false;
        }
        if ("JSON".equals(inputType)) {
            return true;
        }
        return "CSV".equals(inputType) && "USE".equals(fileHeaderInfo)
                && (fieldDelimiter == null || fieldDelimiter.codePointCount(0, fieldDelimiter.length()) == 1);
    }

    /**
     * The DuckDB table function that reads {@code object}. It detects a CSV delimiter the request does not name. The
     * compression is always named, as DuckDB otherwise takes it from the key's extension.
     */
    private static String reader(S3Object object, String inputType, String fieldDelimiter,
                                 S3SelectCompression compression) {
        String compressed = ", compression="
                + (compression == S3SelectCompression.GZIP ? "'gzip'" : "'uncompressed'");
        if ("JSON".equals(inputType)) {
            return "read_json_auto(" + objectPath(object) + compressed + ")";
        }
        String delimiter = fieldDelimiter == null ? "" : ", delim=" + FlociDuckClient.literal(fieldDelimiter);
        return "read_csv(" + objectPath(object) + ", header=true, null_padding=true" + compressed + delimiter + ")";
    }

    private static String objectPath(S3Object object) {
        return FlociDuckClient.literal("s3://" + object.getBucketName() + "/" + object.getKey());
    }

    /**
     * Whether DuckDB reads {@code key} as this object. It resolves a {@code .} or {@code ..} segment of an S3
     * path as a file path does, so {@code ../other/data.json} would read bucket {@code other}.
     */
    private static boolean duckReadsKey(String key) {
        for (String segment : key.split("/", -1)) {
            if (segment.equals(".") || segment.equals("..")) {
                return false;
            }
        }
        return true;
    }

    private static S3SelectSql.Statement duckStatement(S3Object object, String expression, String reader) {
        S3SelectSql.Statement statement = S3SelectSql.toDuckDb(expression, reader);
        if (!duckReadsKey(object.getKey())) {
            throw new AwsException("NotImplemented", "Floci's S3 Select reads this object through DuckDB, which "
                    + "cannot read a key with a '.' or '..' segment.", 501);
        }
        return statement;
    }

    private String selectViaDuck(S3SelectSql.Statement statement, DuckCredential credential, S3SelectOutput output) {
        String setup = statement.timestamps() ? KEYS_AS_WRITTEN + "\n" + LOAD_ICU : KEYS_AS_WRITTEN;
        List<Map<String, Object>> rows = duckClient.query(statement.sql(), setup, credential.accessKeyId(),
                credential.secretAccessKey(), credential.sessionToken());
        return S3SelectEvaluator.formatDuckRows(rows, output, objectMapper);
    }

    // ── Parquet delegation ─────────────────────────────────────────────────

    private static boolean isParquet(S3Object object) {
        String ct = object.getContentType();
        if (ct != null && ct.toLowerCase().contains("parquet")) return true;
        String key = object.getKey();
        return key != null && key.toLowerCase().endsWith(".parquet");
    }

    // ── Helpers ────────────────────────────────────────────────────────────

    private static String detectType(String requestXml, String sectionTag) {
        List<String> children = XmlParser.childElementNames(requestXml, sectionTag);
        if (children.contains("CSV")) return "CSV";
        if (children.contains("JSON")) return "JSON";
        if (children.contains("Parquet")) return "PARQUET";
        return null;
    }

    /**
     * Writes result records as Records events of about {@link #RECORDS_EVENT_SIZE} bytes, then the
     * Stats and End events. S3 Select may split a record across Records events; records written one
     * at a time are kept whole. A response always carries a Records event, even an empty one.
     */
    private static final class RecordsWriter {

        private final OutputStream out;
        private final String recordDelimiter;
        private final ByteArrayOutputStream pending = new ByteArrayOutputStream();
        private long bytesReturned;
        private boolean recordsWritten;

        RecordsWriter(OutputStream out, String recordDelimiter) {
            this.out = out;
            this.recordDelimiter = recordDelimiter;
        }

        void record(String record) throws IOException {
            if (record.length() > S3SelectEvaluator.MAX_RECORD_CHARS) {
                throw S3SelectEvaluator.overMaxRecordSize();
            }
            pending.writeBytes((record + recordDelimiter).getBytes(StandardCharsets.UTF_8));
            if (pending.size() >= RECORDS_EVENT_SIZE) {
                flush();
            }
        }

        void copy(InputStream body) throws IOException {
            byte[] buffer = new byte[RECORDS_EVENT_SIZE];
            for (int read = body.readNBytes(buffer, 0, buffer.length); read > 0;
                 read = body.readNBytes(buffer, 0, buffer.length)) {
                pending.write(buffer, 0, read);
                flush();
            }
        }

        void finish(long bytesScanned, long bytesProcessed) throws IOException {
            if (pending.size() > 0 || !recordsWritten) {
                flush();
            }
            LinkedHashMap<String, String> statsHeaders = new LinkedHashMap<>();
            statsHeaders.put(":message-type", "event");
            statsHeaders.put(":event-type", "Stats");
            statsHeaders.put(":content-type", "text/xml");
            String statsXml = new XmlBuilder()
                    .start("Stats")
                    .elem("BytesScanned", bytesScanned)
                    .elem("BytesProcessed", bytesProcessed)
                    .elem("BytesReturned", bytesReturned)
                    .end("Stats")
                    .build();
            out.write(AwsEventStreamEncoder.encodeMessage(statsHeaders, statsXml.getBytes(StandardCharsets.UTF_8)));

            LinkedHashMap<String, String> endHeaders = new LinkedHashMap<>();
            endHeaders.put(":message-type", "event");
            endHeaders.put(":event-type", "End");
            out.write(AwsEventStreamEncoder.encodeMessage(endHeaders, new byte[0]));
        }

        /**
         * Ends the stream with a request-level error message, after the records selected so far, as
         * S3 Select reports an error once the response has begun.
         */
        void fail(AwsException error) throws IOException {
            if (pending.size() > 0) {
                flush();
            }
            LinkedHashMap<String, String> errorHeaders = new LinkedHashMap<>();
            errorHeaders.put(":error-code", error.getErrorCode());
            errorHeaders.put(":error-message", error.getMessage());
            errorHeaders.put(":message-type", "error");
            out.write(AwsEventStreamEncoder.encodeMessage(errorHeaders, new byte[0]));
        }

        private void flush() throws IOException {
            byte[] payload = pending.toByteArray();
            pending.reset();
            LinkedHashMap<String, String> recordsHeaders = new LinkedHashMap<>();
            recordsHeaders.put(":message-type", "event");
            recordsHeaders.put(":event-type", "Records");
            recordsHeaders.put(":content-type", "application/octet-stream");
            out.write(AwsEventStreamEncoder.encodeMessage(recordsHeaders, payload));
            bytesReturned += payload.length;
            recordsWritten = true;
        }
    }

    /** Counts the bytes read, compressed or not, so the Stats event reports what the query scanned and processed. */
    private static final class CountingInputStream extends FilterInputStream {

        private long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        long count() {
            return count;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = super.read(buffer, offset, length);
            if (read > 0) {
                count += read;
            }
            return read;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            count += skipped;
            return skipped;
        }
    }
}
