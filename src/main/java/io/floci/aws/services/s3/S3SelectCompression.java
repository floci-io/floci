package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream;
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream;
import org.jboss.logging.Logger;

import java.io.BufferedInputStream;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PushbackInputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * How a CSV or JSON object S3 Select reads is compressed as a whole: the {@code CompressionType} of the request's
 * {@code InputSerialization}, never the key's extension. Objects are decompressed as they are read, so neither the
 * compressed nor the uncompressed bytes are held.
 */
enum S3SelectCompression {

    NONE, GZIP, BZIP2;

    private static final Logger LOG = Logger.getLogger(S3SelectCompression.class);

    private static final String COMPRESSION_TYPE = "InputSerialization.CompressionType";

    private static final String GZIP_MAGIC = "\u001f\u008b";
    private static final String ZSTANDARD_MAGIC = "\u0028\u00b5\u002f\u00fd";
    // "BZh", the block size, then the magic number of the first block, or of the end of a stream without one. A CSV
    // object can start with "BZh" alone.
    private static final String BZIP2_MAGIC = "(?s)BZh[1-9](1AY&SY|\u0017rE8P\u0090)";
    private static final int MAGIC_LENGTH = 10;

    /**
     * The compression {@code requestXml} names, NONE when it is left out or empty, as the API reference defaults it.
     * The reference lists no error for another value; {@code InvalidCompressionFormat} is the listed code whose text
     * fits.
     */
    static S3SelectCompression of(String requestXml) {
        return switch (S3SelectOutput.valueAt(requestXml, COMPRESSION_TYPE, "NONE")) {
            case "NONE" -> NONE;
            case "GZIP" -> GZIP;
            case "BZIP2" -> BZIP2;
            default -> throw S3SelectSql.error("InvalidCompressionFormat");
        };
    }

    /**
     * The uncompressed bytes of {@code object}. One that does not start as this format is refused here, before any of
     * the response is written; one that is damaged or cut short further on fails with {@code TruncatedInput} where it
     * is read. A failure to read {@code object} itself stays an {@link IOException}. Every member of a gzip object and
     * every stream of a bzip2 object is read.
     */
    InputStream open(InputStream object) throws IOException {
        byte[] start = object.readNBytes(MAGIC_LENGTH);
        S3SelectCompression actual = startingWith(new String(start, StandardCharsets.ISO_8859_1));
        PushbackInputStream whole = new PushbackInputStream(object, MAGIC_LENGTH);
        whole.unread(start);
        if (this == NONE) {
            return whole;
        }
        if (this != actual) {
            // Amazon S3's answer for BZIP2, recorded in https://github.com/minio/mc/issues/2997. GZIP is by analogy.
            throw new AwsException("InvalidCompressionFormat", name() + " is not applicable to the queried object. "
                    + "Please correct the request and try again.", 400);
        }
        InputStream source = new BufferedInputStream(new SourceStream(whole));
        try {
            return new DecompressedStream(this == GZIP
                    ? GzipCompressorInputStream.builder().setInputStream(source).setDecompressConcatenated(true).get()
                    : new BZip2CompressorInputStream(source, true));
        } catch (IOException e) {
            throw truncated(e);
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
    }

    /**
     * Reads {@code object}, of {@code size} bytes, through to its end and returns its uncompressed length. DuckDB
     * returns the rows before the point where a gzip object is cut short as if they were all of it, so an object is
     * checked here before a query over it is handed to floci-duck.
     */
    long checkedLength(InputStream object, long size) throws IOException {
        try (InputStream uncompressed = open(object)) {
            return this == NONE ? size : uncompressed.transferTo(OutputStream.nullOutputStream());
        }
    }

    /**
     * The compression of an object that starts with {@code start}. Compressed bytes are not UTF-8, the only encoding
     * S3 Select reads, so an object the request does not call compressed is refused with S3's error for another
     * encoding. That S3 answers this object so is assumed.
     */
    private S3SelectCompression startingWith(String start) {
        S3SelectCompression actual = NONE;
        if (start.startsWith(GZIP_MAGIC)) {
            actual = GZIP;
        } else if (start.matches(BZIP2_MAGIC)) {
            actual = BZIP2;
        }
        if (this == NONE && (actual != NONE || start.startsWith(ZSTANDARD_MAGIC))) {
            throw S3SelectSql.error("InvalidTextEncoding");
        }
        return actual;
    }

    private static AwsException truncated(IOException e) {
        LOG.debugv("Could not decompress an S3 Select source: {0}", e.getMessage());
        return S3SelectSql.error("TruncatedInput");
    }

    /** The compressed object, whose own read failures pass the decompressor unchecked, apart from its errors. */
    private static final class SourceStream extends FilterInputStream {

        SourceStream(InputStream in) {
            super(in);
        }

        @Override
        public int read() {
            try {
                return super.read();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            try {
                return super.read(buffer, offset, length);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    /** What a decompressor makes of a {@link SourceStream}. */
    private static final class DecompressedStream extends InputStream {

        private final InputStream decompressor;

        DecompressedStream(InputStream decompressor) {
            this.decompressor = decompressor;
        }

        @Override
        public int read() throws IOException {
            byte[] single = new byte[1];
            return read(single, 0, 1) < 0 ? -1 : single[0] & 0xff;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            try {
                return decompressor.read(buffer, offset, length);
            } catch (IOException e) {
                throw truncated(e);
            } catch (UncheckedIOException e) {
                throw e.getCause();
            }
        }

        @Override
        public void close() throws IOException {
            decompressor.close();
        }
    }
}
