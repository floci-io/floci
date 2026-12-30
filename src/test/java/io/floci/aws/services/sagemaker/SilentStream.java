package io.floci.aws.services.sagemaker;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;

/** A container's body that sends nothing until it is closed: a waiting read then gets the last piece, if any, or fails. */
final class SilentStream extends InputStream {
    private final CountDownLatch closed = new CountDownLatch(1);
    private String last;

    SilentStream(String last) {
        this.last = last;
    }

    @Override
    public int read() {
        throw new UnsupportedOperationException();
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        try {
            closed.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (last == null) {
            throw new IOException("closed");
        }
        byte[] piece = last.getBytes(StandardCharsets.UTF_8);
        last = null;
        System.arraycopy(piece, 0, buffer, offset, piece.length);
        return piece.length;
    }

    @Override
    public void close() {
        closed.countDown();
    }
}
