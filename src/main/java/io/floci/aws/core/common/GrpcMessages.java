package io.floci.aws.core.common;

import io.vertx.core.buffer.Buffer;

/** gRPC messages as a call's body carries them. */
public final class GrpcMessages {

    /** The prefix every message has: whether it is compressed, in one byte, and its length, in four. */
    private static final int PREFIX_LENGTH = 5;

    private GrpcMessages() {
    }

    /**
     * An empty message, uncompressed. A new buffer for each call: one held in a static field would be built into the
     * native image's heap, which its build refuses.
     */
    public static Buffer empty() {
        return Buffer.buffer(new byte[PREFIX_LENGTH]);
    }
}
