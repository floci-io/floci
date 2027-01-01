package io.floci.aws.services.sagemaker;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.SequenceInputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Splits an input object of a transform job in request bodies, and joins the answers to them. */
final class SageMakerTransformBatches {

    static final long BYTES_PER_MB = 1024L * 1024L;
    private static final int BUFFER_SIZE = 8192;

    enum SplitMode {
        NONE,
        LINE
    }

    enum Strategy {
        SINGLE_RECORD,
        MULTI_RECORD
    }

    enum AssembleMode {
        NONE,
        LINE
    }

    static final class PayloadTooLargeException extends IOException {
        PayloadTooLargeException(String message) {
            super(message);
        }
    }

    private SageMakerTransformBatches() {
    }

    static BatchReader reader(InputStream input, SplitMode splitMode, Strategy strategy, long maxPayloadBytes) {
        if (maxPayloadBytes < 0) {
            throw new IllegalArgumentException("maxPayloadBytes must be non-negative");
        }
        return new BatchReader(input, splitMode, strategy, maxPayloadBytes);
    }

    /**
     * The answers one after the other. With {@code LINE} each ends with a newline, which is not added to one that has
     * it already.
     */
    static InputStream assemble(List<byte[]> answers, AssembleMode mode) {
        List<InputStream> parts = new ArrayList<>();
        for (byte[] answer : answers) {
            parts.add(new ByteArrayInputStream(answer));
            if (mode == AssembleMode.LINE && answer.length > 0 && answer[answer.length - 1] != '\n') {
                parts.add(new ByteArrayInputStream(new byte[] {'\n'}));
            }
        }
        return new SequenceInputStream(Collections.enumeration(parts));
    }

    /** Reads an object as the request bodies it is sent in. */
    static final class BatchReader {
        private final InputStream input;
        private final SplitMode splitMode;
        private final Strategy strategy;
        private final long maxPayloadBytes;
        private boolean finished;
        private byte[] pendingLine;

        private BatchReader(InputStream input, SplitMode splitMode, Strategy strategy, long maxPayloadBytes) {
            this.input = splitMode == SplitMode.LINE && !(input instanceof BufferedInputStream)
                    ? new BufferedInputStream(input, BUFFER_SIZE) : input;
            this.splitMode = splitMode;
            this.strategy = strategy;
            this.maxPayloadBytes = maxPayloadBytes;
        }

        /** The next request body, or null at the end of the object. */
        byte[] nextBatch() throws IOException {
            if (finished) {
                return null;
            }
            if (splitMode == SplitMode.NONE) {
                return readWholeObject();
            }
            if (strategy == Strategy.SINGLE_RECORD) {
                byte[] line = readLine();
                if (line == null) {
                    finished = true;
                }
                return line;
            }
            return readMultiRecordBatch();
        }

        private byte[] readWholeObject() throws IOException {
            finished = true;
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[BUFFER_SIZE];
            long total = 0;
            int read;
            while ((read = input.read(buffer)) != -1) {
                total += read;
                if (maxPayloadBytes > 0 && total > maxPayloadBytes) {
                    throw new PayloadTooLargeException(
                            "Input object exceeds MaxPayloadInMB limit of " + maxPayloadBytes + " bytes.");
                }
                out.write(buffer, 0, read);
            }
            return total == 0 ? null : out.toByteArray();
        }

        private byte[] readMultiRecordBatch() throws IOException {
            byte[] first;
            if (pendingLine != null) {
                first = pendingLine;
                pendingLine = null;
            } else {
                first = readLine();
            }
            if (first == null) {
                finished = true;
                return null;
            }
            ByteArrayOutputStream batch = new ByteArrayOutputStream(first.length);
            batch.write(first);
            while (true) {
                byte[] next = readLine();
                if (next == null) {
                    finished = true;
                    return batch.toByteArray();
                }
                if (maxPayloadBytes > 0 && (long) batch.size() + next.length > maxPayloadBytes) {
                    pendingLine = next;
                    return batch.toByteArray();
                }
                batch.write(next);
            }
        }

        private byte[] readLine() throws IOException {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            long length = 0;
            int b;
            while ((b = input.read()) != -1) {
                length++;
                if (maxPayloadBytes > 0 && length > maxPayloadBytes) {
                    throw new PayloadTooLargeException(
                            "Record exceeds MaxPayloadInMB limit of " + maxPayloadBytes + " bytes.");
                }
                line.write(b);
                if (b == '\n') {
                    return line.toByteArray();
                }
            }
            return length == 0 ? null : line.toByteArray();
        }
    }
}
