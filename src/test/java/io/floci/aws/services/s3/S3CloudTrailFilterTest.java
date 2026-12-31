package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

class S3CloudTrailFilterTest {

    private static final int LIMIT = 64 * 1024;

    /** A body whose bytes are read as the handler would read them, counting how many were read. */
    private static final class CountingStream extends InputStream {
        private final ByteArrayInputStream body;
        private long read;

        CountingStream(byte[] body) {
            this.body = new ByteArrayInputStream(body);
        }

        @Override
        public int read() {
            int b = body.read();
            if (b >= 0) {
                read++;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) {
            int n = body.read(buffer, offset, length);
            if (n > 0) {
                read += n;
            }
            return n;
        }
    }

    private static byte[] body(int size) {
        byte[] body = new byte[size];
        for (int i = 0; i < size; i++) {
            body[i] = (byte) ('a' + i % 26);
        }
        return body;
    }

    @Test
    void aBodyOverTheLimitIsNotReadAheadOfTheHandler() throws IOException {
        byte[] body = body(LIMIT * 4);
        CountingStream entity = new CountingStream(body);

        S3CloudTrailFilter.HeldBody held = S3CloudTrailFilter.hold(entity, LIMIT);

        assertThat(held.recorded(), nullValue());
        assertThat(entity.read, equalTo((long) LIMIT + 1));
        assertThat(Arrays.equals(held.stream().readAllBytes(), body), equalTo(true));
    }

    @Test
    void aBodyWithinTheLimitIsHeldWholeAndReadAgain() throws IOException {
        byte[] body = body(LIMIT);

        S3CloudTrailFilter.HeldBody held = S3CloudTrailFilter.hold(new CountingStream(body), LIMIT);

        assertThat(Arrays.equals(held.recorded(), body), equalTo(true));
        assertThat(Arrays.equals(held.stream().readAllBytes(), body), equalTo(true));
    }
}
