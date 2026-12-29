package io.floci.aws.core.storage;

import io.floci.core.storage.StorageException;
import tools.jackson.core.JacksonException;

import java.io.BufferedInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** Tells a record that a power failure left at the end of an append-only journal from any other unreadable one. */
final class JournalTail {

    private JournalTail() {
    }

    /** A record whose bytes are all there and make no sense. */
    static final class UnreadableRecordException extends IOException {
        UnreadableRecordException(String reason) {
            super(reason);
        }
    }

    /**
     * Returns when the unreadable record from {@code offset} to {@code recordEnd} may be cut off, and fails the load
     * of {@code store} otherwise: good records may follow it, and a store that went on without them would write its
     * files and delete the journal.
     */
    static void requireUnwritten(String store, Path journal, long offset, long recordEnd, Exception unreadable) {
        try {
            if (isUnwritten(journal, offset, recordEnd)) {
                return;
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the journal " + journal + " from offset " + offset, e);
        }
        String reason = unreadable instanceof JacksonException undecodable ? undecodable.getOriginalMessage()
                : unreadable.getMessage();
        throw new StorageException("Cannot load the store " + store + ": the record at offset " + offset
                + " of its journal " + journal + " cannot be read (" + reason + "). The journal was left as it is. "
                + "Start the newer version of Floci again if one wrote it, or stop Floci and move the journal away "
                + "to go on without the changes in it", unreadable);
    }

    /**
     * Whether zero bytes begin in the record and reach the end of the file. After a power failure the file can have
     * its new size while the last blocks of an append were not written, and those read as zero. Nothing follows them,
     * and a whole record of a map or a model never ends in zero.
     */
    private static boolean isUnwritten(Path journal, long offset, long recordEnd) throws IOException {
        long zerosFrom = offset;
        try (InputStream in = new BufferedInputStream(Files.newInputStream(journal))) {
            in.skipNBytes(offset);
            long position = offset;
            for (int next = in.read(); next >= 0; next = in.read()) {
                position++;
                if (next != 0) {
                    zerosFrom = position;
                }
            }
        }
        return zerosFrom < recordEnd;
    }
}
