package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.Gzip;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.Deflater;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

/**
 * How a block of changes or records is compressed. To compress in another way, pass another implementation to
 * {@link PointInTimeStore}. A block does not say how it was compressed, so one saved to disk can be read only with the
 * compression that wrote it.
 *
 * <p>The shared {@link Gzip} does not fit here: it always compresses at the default level, and does not decompress.
 */
interface BlockCompression {

    /** Closing the returned stream finishes the block. */
    OutputStream compress(OutputStream block) throws IOException;

    InputStream decompress(InputStream block) throws IOException;

    /** @param level {@link Deflater#BEST_SPEED} to {@link Deflater#BEST_COMPRESSION}, or the default level */
    static BlockCompression gzip(int level) {
        return new BlockCompression() {
            @Override
            public OutputStream compress(OutputStream block) throws IOException {
                return new GZIPOutputStream(block) {
                    {
                        // The only way to set it: no constructor takes a level.
                        def.setLevel(level);
                    }
                };
            }

            @Override
            public InputStream decompress(InputStream block) throws IOException {
                return new GZIPInputStream(block);
            }
        };
    }
}
