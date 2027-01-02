package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.zip.GZIPInputStream;

/**
 * Reads the DynamoDB JSON input ImportTable and StartBulkPutItems take from S3: the objects under a prefix of a bucket
 * the caller owns, each read from one snapshot of it, gunzipped when asked, and split into lines.
 */
final class DynamoDbS3InputReader {

    // Floci's bound on one input line, so a malformed object cannot fill the heap. A DynamoDB item holds at most
    // 400 KB, which its DynamoDB JSON with a condition stays well within.
    static final int MAX_RECORD_BYTES = 2 * 1024 * 1024;
    static final String ACCESS_DENIED = "Access Denied (Service: Amazon S3; Status Code: 403; Error Code: AccessDenied)";

    /** The failure code and message ImportTable and bulk operations report for a bucket-level S3 error. */
    record Failure(String code, String message) {}

    private final S3Service s3Service;

    DynamoDbS3InputReader(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    /**
     * The objects under {@code prefix}, without folder markers. A bucket the expected owner does not own
     * ({@link #ownedByExpectedOwner}) throws {@code AccessDenied}, and a missing one {@code NoSuchBucket}.
     */
    List<S3Object> list(String bucket, String prefix, String expectedOwner, String accountId) {
        if (!ownedByExpectedOwner(bucket, expectedOwner, accountId)) {
            throw new AwsException("AccessDenied", ACCESS_DENIED, 403);
        }
        return s3Service.listObjects(bucket, prefix, null, Integer.MAX_VALUE).stream()
                .filter(object -> !object.getKey().endsWith("/"))
                .toList();
    }

    /**
     * Whether the bucket belongs to the account the request expects to own it: {@code expectedOwner}, the request's
     * {@code S3BucketOwner}, and the caller's account {@code accountId} where it names none. The bulk page: "DynamoDB
     * sends x-amz-expected-bucket-owner, which defaults to the caller's account", and S3AccessDenied "also occurs when
     * S3BucketOwner does not match the bucket owner". Another account's bucket, which a bucket name resolves to with
     * {@code global-bucket-namespace} on, is read and written once the request names its owner, each request made on
     * it as the caller decided across accounts, by the caller's policies and the bucket's ("If another account owns a
     * bucket, the caller's identity policy and the bucket policy must both allow the access"): the bucket's account
     * owns it even without a policy, which then grants the caller nothing. A missing bucket throws
     * {@code NoSuchBucket}.
     */
    boolean ownedByExpectedOwner(String bucket, String expectedOwner, String accountId) {
        return (expectedOwner == null ? accountId : expectedOwner).equals(s3Service.getBucketOwnerAccountId(bucket));
    }

    /**
     * Opens one snapshot of the object, refusing what an ordinary GetObject without extra headers would refuse: an
     * archived or SSE-C object.
     */
    ObjectLines open(String bucket, String key, boolean gzip) throws IOException {
        return open(bucket, key, gzip, object -> { });
    }

    /**
     * {@link #open(String, String, boolean)}, {@code readable} deciding the snapshot before anything else is read of
     * it, as S3's GetObject decides the KMS key of the version it serves: one a concurrent overwrite cannot swap for
     * another's. What it throws closes the snapshot and is thrown.
     */
    ObjectLines open(String bucket, String key, boolean gzip, Consumer<S3Object> readable) throws IOException {
        S3Service.ObjectRead read = s3Service.openObject(bucket, key, null);
        try {
            S3Object object = read.object();
            readable.accept(object);
            s3Service.requireArchivedObjectReadable(object);
            if (object.getSseCustomerAlgorithm() != null) {
                throw new AwsException("InvalidRequest",
                        "The object is encrypted with a customer-provided key, which the reader cannot supply", 400);
            }
            return new ObjectLines(read, gzip);
        } catch (IOException | RuntimeException e) {
            try {
                read.close();
            } catch (IOException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }

    /** The failure for an S3 error that concerns the whole bucket, or empty for one that concerns an object. */
    static Optional<Failure> bucketFailure(AwsException e, String bucket) {
        return switch (e.getErrorCode()) {
            case "NoSuchBucket" -> Optional.of(new Failure("S3NoSuchBucket",
                    "The specified bucket does not exist: " + bucket));
            case "AccessDenied" -> Optional.of(new Failure("S3AccessDenied", e.getMessage()));
            default -> Optional.empty();
        };
    }

    /**
     * One object's lines. Lines are split as bytes and each is decoded on its own, so a line that is not UTF-8 throws
     * {@link CharacterCodingException} for that line alone: the lines before it have been read, and the next call
     * reads the line after it.
     */
    static final class ObjectLines implements AutoCloseable {
        private final S3Service.ObjectRead read;
        private final CountingInputStream counted;
        private final InputStream in;
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT);

        ObjectLines(S3Service.ObjectRead read, boolean gzip) throws IOException {
            this.read = read;
            this.counted = new CountingInputStream(read.body());
            this.in = new BufferedInputStream(gzip ? new GZIPInputStream(counted) : counted);
        }

        /** The object as it was when opened; its ETag and size are those of the bytes read. */
        S3Object object() {
            return read.object();
        }

        /** The bytes read from S3 so far, before decompression, at most the object's size. */
        long consumed() {
            return Math.min(counted.count(), read.object().getSize());
        }

        /**
         * The next line without its terminator, or null at the end of the object. A line longer than
         * {@link #MAX_RECORD_BYTES} throws {@link IOException} before it is held whole.
         */
        String next() throws IOException {
            return readLine(in, line, decoder);
        }

        /** Closes the decompressor with the stream, so its native memory is released now rather than at GC. */
        @Override
        public void close() throws IOException {
            try {
                in.close();
            } finally {
                read.close();
            }
        }
    }

    static String readLine(InputStream in, ByteArrayOutputStream line, CharsetDecoder decoder) throws IOException {
        line.reset();
        int b = in.read();
        if (b == -1) {
            return null;
        }
        while (b != -1 && b != '\n') {
            // A CR ending the line is not part of the record, so it does not count against the bound.
            if (line.size() >= MAX_RECORD_BYTES && (b != '\r' || line.size() > MAX_RECORD_BYTES)) {
                throw new IOException("Record exceeds the maximum record size of " + MAX_RECORD_BYTES + " bytes");
            }
            line.write(b);
            b = in.read();
        }
        byte[] bytes = line.toByteArray();
        int length = bytes.length;
        if (length > 0 && bytes[length - 1] == '\r') {
            length--;
        }
        return decoder.decode(ByteBuffer.wrap(bytes, 0, length)).toString();
    }

    /** Counts the bytes read from an object, before decompression. */
    private static final class CountingInputStream extends FilterInputStream {
        private long count;

        CountingInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b != -1) {
                count++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                count += n;
            }
            return n;
        }

        long count() {
            return count;
        }
    }
}
