package io.floci.aws.core.common;

import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;

import java.io.IOException;
import java.io.InputStream;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;
import java.util.zip.ZipEntry;

/**
 * The content of an entry of a zip archive that stores or deflates its entries, the two methods ordinary zips use:
 * CodePipeline's GitHub source archives, and Apache Livy's binary distribution for an EMR cluster's image. ZipFile's
 * own decoding stream accessor dispatches on the entry's method through a switch that also covers BZIP2, DEFLATE64, XZ
 * and ZSTD, instantiating the matching CompressorInputStream inline; GraalVM's static analysis resolves every branch of
 * that switch because the method itself is reachable, not just the branch a given entry happens to take, and XZ and
 * ZSTD need org.tukaani:xz and com.github.luben:zstd-jni on the classpath at native link time to do so. Decoding those
 * two methods off the entry's raw bytes avoids the dispatch method and the optional codecs.
 */
public final class ZipEntryStreams {

    private ZipEntryStreams() {
    }

    /**
     * The decoded content of {@code entry} of {@code zipFile}, which the caller closes; an entry compressed with any
     * other method is refused.
     */
    public static InputStream open(ZipFile zipFile, ZipArchiveEntry entry) throws IOException {
        InputStream raw = zipFile.getRawInputStream(entry);
        return switch (entry.getMethod()) {
            case ZipEntry.STORED -> raw;
            case ZipEntry.DEFLATED -> new EndingInflaterInputStream(raw);
            default -> throw new IOException(
                    "Unsupported zip compression method " + entry.getMethod() + " for entry " + entry.getName());
        };
    }

    /** Ends the Inflater when the stream closes; InflaterInputStream leaves a caller-supplied one open. */
    private static final class EndingInflaterInputStream extends InflaterInputStream {

        private EndingInflaterInputStream(InputStream in) {
            super(in, new Inflater(true));
        }

        @Override
        public void close() throws IOException {
            try {
                super.close();
            } finally {
                inf.end();
            }
        }
    }
}
