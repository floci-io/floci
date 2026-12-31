package io.floci.aws.services.redshift.proxy;

import io.floci.core.json.CoreJackson;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.BitSet;
import java.util.function.IntConsumer;

/** Reads one logical COPY record, retaining CSV and JSON multiline records. */
final class CopyRecordReader {
    private final PushbackInputStream input;
    private final boolean csv;
    private final boolean removeQuotes;
    private final boolean json;
    private final int delimiter;
    private final boolean recoverJson;
    private long nextLine = 1;
    private long recordLine = 1;
    private boolean afterCarriageReturn;
    private boolean pendingJsonObjectStart;
    private byte[] lastRecord = new byte[0];

    CopyRecordReader(InputStream input, CopyStatementParser.S3CopyFrom spec) {
        this(input, spec, false);
    }

    CopyRecordReader(InputStream input, CopyStatementParser.S3CopyFrom spec, boolean strictJson) {
        this(new PushbackInputStream(input, 1), spec, strictJson);
    }

    CopyRecordReader(PushbackInputStream input, CopyStatementParser.S3CopyFrom spec, boolean strictJson) {
        this.input = input;
        csv = spec.csv();
        json = spec.jsonAuto();
        recoverJson = !strictJson;
        removeQuotes = spec.transforms().removeQuotes();
        String separator = spec.delimiter() != null ? spec.delimiter() : (csv ? "," : "|");
        delimiter = separator.getBytes(StandardCharsets.UTF_8)[0] & 0xff;
    }

    /** Skip file headers with only bounded CSV diagnostics; non-CSV input keeps its line-based semantics. */
    void skipHeaders(int count) throws IOException {
        if (!csv) {
            S3CopySimulator.skipLines(input, count);
            nextLine += count;
            return;
        }
        for (int i = 0; i < count; i++) {
            if (readRecord(null, true) == null) {
                return;
            }
        }
    }

    byte[] next() throws IOException {
        return next(null);
    }

    byte[] next(IntConsumer memoryTracker) throws IOException {
        return readRecord(memoryTracker, false);
    }

    private byte[] readRecord(IntConsumer memoryTracker, boolean discardHeader) throws IOException {
        if (json && !discardHeader) {
            return readJsonRecord(memoryTracker);
        }
        ByteArrayOutputStream record = new ByteArrayOutputStream();
        recordLine = nextLine;
        int quote = 0;
        boolean fieldStart = true;
        boolean seen = false;
        int value;
        while ((value = input.read()) != -1) {
            seen = true;
            append(record, value, memoryTracker, discardHeader);
            if (!csv && value == '\\') {
                int escaped = input.read();
                if (escaped != -1) {
                    append(record, escaped, memoryTracker, discardHeader);
                }
                fieldStart = false;
                continue;
            }
            if (quote != 0) {
                if (value == quote) {
                    int following = input.read();
                    if (csv && following == quote) {
                        append(record, following, memoryTracker, discardHeader);
                    } else {
                        if (csv || following == -1 || following == delimiter || following == '\n' || following == '\r') {
                            quote = 0;
                        }
                        if (following != -1) {
                            input.unread(following);
                        }
                    }
                }
            } else if ((csv && value == '"')
                    || (fieldStart && removeQuotes && (value == '"' || value == '\''))) {
                quote = value;
                fieldStart = false;
            } else if (value == '\n' || value == '\r') {
                if (value == '\r') {
                    int following = input.read();
                    if (following == '\n') {
                        append(record, following, memoryTracker, discardHeader);
                    } else {
                        if (following != -1) {
                            input.unread(following);
                        }
                        // Redshift reserves LF as its line delimiter. A bare CR in a skipped
                        // header must not expose the remainder as data.
                        if (discardHeader) {
                            fieldStart = false;
                            continue;
                        }
                    }
                }
                return discardHeader ? new byte[0] : record.toByteArray();
            } else {
                fieldStart = value == delimiter;
            }
        }
        if (quote != 0) {
            lastRecord = record.toByteArray();
            throw new S3CopySimulator.S3TransferException("22P04", "COPY quoted field has no closing quote", null);
        }
        if (discardHeader) {
            return seen ? new byte[0] : null;
        }
        if (record.size() == 0) {
            return null;
        }
        append(record, '\n', memoryTracker, false);
        return record.toByteArray();
    }

    private byte[] readJsonRecord(IntConsumer memoryTracker) throws IOException {
        JsonRecord record = new JsonRecord();
        BitSet arrays = new BitSet();
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        long lastContentLine = nextLine;
        int lastContentLength = 0;
        int previous = 0;
        int lastContentByte = 0;
        int value;
        recordLine = nextLine;
        while ((value = readJsonByte()) != -1) {
            boolean whitespace = value == ' ' || value == '\t' || value == '\r' || value == '\n';
            if (record.size() == 0 && whitespace) {
                trackLine(value);
                recordLine = nextLine;
                continue;
            }
            if (recoverJson && inString && depth == 1 && value == '{'
                    && nextLine > lastContentLine && lastContentByte == '}') {
                // A broken string ending with an apparent object close can precede another
                // object. Probe only the opening byte after '{' to avoid splitting a plain
                // string continuation such as "{continuation".
                int following = input.read();
                if (following != -1) {
                    input.unread(following);
                }
                if (following == '"' || following == '}' || following == ' ' || following == '\t'
                        || following == '\r' || following == '\n') {
                    pendingJsonObjectStart = true;
                    return record.terminatedAt(lastContentLength);
                }
            }
            if (recoverJson && !inString && (value == '{' || value == '[') && record.size() > 0
                    && (depth == 0 || (depth <= CoreJackson.JACKSON2_MAX_NESTING_DEPTH
                            && nextLine > lastContentLine && !acceptsNestedJsonValue(arrays.get(depth - 1), previous)))) {
                // A new container cannot follow a completed value or substitute for an object key.
                // Preserve the next candidate rather than absorbing it into an unterminated record.
                // When a nested value is legal, retain it: that boundary is ambiguous in malformed input.
                input.unread(value);
                return record.terminatedAt(lastContentLength);
            }
            if (!whitespace) {
                lastContentLine = nextLine;
                lastContentLength = record.size() + 1;
                lastContentByte = value;
            }
            append(record, value, memoryTracker, false);
            if (inString) {
                // Keep framing through the closing string and object even if a literal newline
                // makes the string invalid. The JSON parser must reject the whole record once.
                if (escaped) {
                    escaped = false;
                } else if (value == '\\') {
                    escaped = true;
                } else if (value == '"') {
                    inString = false;
                    previous = value;
                }
                continue;
            }
            if (value == '"') {
                inString = true;
            } else if (value == '{' || value == '[') {
                // Above Jackson's own nesting limit the record is already invalid. Keep counting
                // depth, but do not allocate unbounded recovery state or guess the parent container.
                if (recoverJson && depth < CoreJackson.JACKSON2_MAX_NESTING_DEPTH) {
                    arrays.set(depth, value == '[');
                }
                depth++;
            } else if (value == '}' || value == ']') {
                if (depth > 0) {
                    depth--;
                }
                if (depth == 0) {
                    record.write('\n');
                    return record.toByteArray();
                }
            } else if (value == '\n' && depth == 0) {
                return record.toByteArray();
            }
            if (!whitespace) {
                previous = value;
            }
        }
        if (record.size() == 0) {
            return null;
        }
        record.write('\n');
        return record.toByteArray();
    }

    private int readJsonByte() throws IOException {
        if (pendingJsonObjectStart) {
            pendingJsonObjectStart = false;
            return '{';
        }
        return input.read();
    }

    private static final class JsonRecord extends ByteArrayOutputStream {
        byte[] terminatedAt(int length) {
            // Drop only the whitespace between records without copying the whole buffer twice.
            byte[] result = Arrays.copyOf(buf, length + 1);
            result[length] = '\n';
            return result;
        }
    }

    private static boolean acceptsNestedJsonValue(boolean array, int previous) {
        return array ? previous == '[' || previous == ',' : previous == ':';
    }

    long recordLine() {
        return recordLine;
    }

    byte[] lastRecord() {
        return lastRecord;
    }

    private void trackLine(int value) {
        if (value == '\r' || (value == '\n' && !afterCarriageReturn)) {
            nextLine++;
        }
        afterCarriageReturn = value == '\r';
    }

    private void append(ByteArrayOutputStream record, int value, IntConsumer memoryTracker, boolean discardHeader) {
        if (discardHeader) {
            // Match the diagnostic's byte limit without claiming transform heap. Keep one
            // extra non-newline byte, if present, so trimming trailing CR/LF in CopyLoadError
            // does not incorrectly strip an interior newline at the prefix boundary.
            if (record.size() < CopyLoadError.RAW_LINE_BYTES
                    || (record.size() == CopyLoadError.RAW_LINE_BYTES && value != '\r' && value != '\n')) {
                record.write(value);
            }
            if (value == '\n') {
                nextLine++;
            }
            afterCarriageReturn = false;
            return;
        }
        if (record.size() >= S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES) {
            throw new S3CopySimulator.S3TransferException("54000", "COPY record exceeds the transform size limit", null);
        }
        if (memoryTracker != null && (record.size() % (1024 * 1024) == 0)) {
            memoryTracker.accept((record.size() / (1024 * 1024)) + 1);
        }
        record.write(value);
        trackLine(value);
    }
}
