package io.floci.aws.services.redshift.proxy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PushbackInputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.IntConsumer;

/** Reads one logical COPY record, retaining CSV newlines inside quoted fields. */
final class CopyRecordReader {
    private final PushbackInputStream input;
    private final boolean csv;
    private final boolean removeQuotes;
    private final boolean json;
    private final int delimiter;
    private final boolean jsonLines;
    private long nextLine = 1;
    private long recordLine = 1;
    private boolean afterCarriageReturn;
    private byte[] lastRecord = new byte[0];

    CopyRecordReader(InputStream input, CopyStatementParser.S3CopyFrom spec) {
        this(input, spec, false);
    }

    CopyRecordReader(InputStream input, CopyStatementParser.S3CopyFrom spec, boolean wholeJson) {
        this(new PushbackInputStream(input, 1), spec, wholeJson);
    }

    CopyRecordReader(PushbackInputStream input, CopyStatementParser.S3CopyFrom spec, boolean wholeJson) {
        this.input = input;
        csv = spec.csv();
        json = spec.jsonAuto();
        jsonLines = !wholeJson;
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
        ByteArrayOutputStream record = new ByteArrayOutputStream();
        recordLine = nextLine;
        int quote = 0;
        int depth = 0;
        boolean jsonString = false;
        boolean jsonEscape = false;
        boolean fieldStart = true;
        boolean seen = false;
        int value;
        while ((value = input.read()) != -1) {
            if (json && !jsonLines && record.size() == 0 && Character.isWhitespace(value)) {
                trackLine(value);
                recordLine = nextLine;
                continue;
            }
            seen = true;
            append(record, value, memoryTracker, discardHeader);
            if (json) {
                if (jsonLines && value == '\n') {
                    return record.toByteArray();
                }
                if (!jsonLines) {
                    if (jsonEscape) {
                        jsonEscape = false;
                    } else if (jsonString && value == '\\') {
                        jsonEscape = true;
                    } else if (value == '"') {
                        jsonString = !jsonString;
                    } else if (!jsonString) {
                        if (value == '{' || value == '[') {
                            depth++;
                        } else if (value == '}' || value == ']') {
                            depth--;
                            if (depth == 0) {
                                record.write('\n');
                                return record.toByteArray();
                            }
                        } else if (value == '\n' && depth == 0) {
                            return record.toByteArray();
                        }
                    }
                }
                continue;
            }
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
