package io.floci.aws.services.dynamodb.v2;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;

/**
 * One file with records, which several threads can read at once. Nobody closes it: a deleted file stays readable for
 * the items that are still in it, and closes when the garbage collector finds that there are none. Only an interrupted
 * reader closes it earlier, and a file that is deleted cannot be opened again.
 *
 * <p>Every record starts at a multiple of {@link #STEP} bytes, and the file starts with one bit for each such place:
 * set when the record there has left the table. These 8 KB are mapped into memory. So a write that replaces an item
 * changes one bit of memory. A mark in the old record itself would read its page from the disk first.
 */
final class DynamoDbItemFile {

    /** Runs before each access, so that a test can count reads, be a slow disk, or a broken one. */
    @FunctionalInterface
    interface Before {
        void run() throws IOException;
    }

    private interface Access {
        int run(FileChannel channel) throws IOException;
    }

    static final int STEP = 64;
    /** A place is a number of 16 bits. */
    static final int STEPS = 1 << 16;
    /** Where the records start, behind the bits. */
    static final int FIRST = STEPS / Byte.SIZE;

    private final Path path;
    private final Before beforeRead;
    private final Before beforeWrite;
    private final MappedByteBuffer left;
    private volatile FileChannel channel;
    // Only for the writer: where the next record goes, and the bytes of the records that are in the table.
    private int end;
    private int living;

    DynamoDbItemFile(Path path, Before beforeRead, Before beforeWrite) throws IOException {
        this.path = path;
        this.beforeRead = beforeRead;
        this.beforeWrite = beforeWrite;
        this.channel = open(StandardOpenOption.CREATE);
        try {
            if (channel.size() < FIRST) {
                // Written, not only made longer: a full disk is an error here, and would end the process at a mapped bit.
                write(ByteBuffer.allocate(FIRST), 0);
            }
            this.left = channel.map(FileChannel.MapMode.READ_WRITE, 0, FIRST);
            this.end = Math.toIntExact(channel.size());
        } catch (IOException e) {
            channel.close();
            throw e;
        }
    }

    private FileChannel open(StandardOpenOption... more) throws IOException {
        StandardOpenOption[] options = Arrays.copyOf(more, more.length + 2);
        options[more.length] = StandardOpenOption.READ;
        options[more.length + 1] = StandardOpenOption.WRITE;
        return FileChannel.open(path, options);
    }

    boolean hasLeft(int step) {
        return (left.get(step / Byte.SIZE) >> step % Byte.SIZE & 1) == 1;
    }

    /** Only the bit, for a record that was never counted. */
    void markLeft(int step) {
        left.put(step / Byte.SIZE, (byte) (left.get(step / Byte.SIZE) | 1 << step % Byte.SIZE));
    }

    /** The record there is not in the table any more. */
    void leave(int step, int length) {
        markLeft(step);
        living -= length;
    }

    /** A record that was there when the file was opened is in the table. */
    void count(int length) {
        living += length;
    }

    int end() {
        return end;
    }

    /** Whether all its records have left. */
    boolean isEmpty() {
        return living == 0;
    }

    /** The bytes of records that are not in the table any more. */
    int holes() {
        return end - FIRST - living;
    }

    byte[] read(int offset, int length) {
        ByteBuffer bytes = ByteBuffer.allocate(length);
        try {
            beforeRead.run();
            while (bytes.hasRemaining()) {
                if (access(open -> open.read(bytes, offset + bytes.position())) < 0) {
                    throw new IOException(path + " ends before " + (offset + length));
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read an item", e);
        }
        return bytes.array();
    }

    /** Adds a record. One that was written only in part, for example to a full disk, leaves nothing behind. */
    void append(ByteBuffer record) throws IOException {
        int length = record.remaining();
        try {
            write(record, end);
        } catch (IOException e) {
            try {
                truncate(end);
            } catch (IOException again) {
                e.addSuppressed(again);
            }
            throw e;
        }
        end += length;
        living += length;
    }

    private void write(ByteBuffer bytes, int offset) throws IOException {
        int start = bytes.position();
        while (bytes.hasRemaining()) {
            beforeWrite.run();
            access(open -> open.write(bytes, offset + bytes.position() - start));
        }
    }

    /** An interrupt of one thread closes the channel for all of them, so whoever finds it closed opens it again. */
    private int access(Access access) throws IOException {
        boolean interrupted = false;
        try {
            while (true) {
                FileChannel open = channel;
                try {
                    return access.run(open);
                } catch (ClosedByInterruptException e) {
                    interrupted |= Thread.interrupted();
                    reopen(open);
                } catch (ClosedChannelException e) {
                    reopen(open);
                }
            }
        } finally {
            if (interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private synchronized void reopen(FileChannel closed) throws IOException {
        if (channel == closed) {
            channel = open();
        }
    }

    /**
     * Cuts off what is behind the last record, which ends here. After a power failure, bits of records can be there
     * that are not. They would count for the next records at these places.
     */
    void truncate(int newEnd) throws IOException {
        end = newEnd;
        for (int step = end / STEP; step < STEPS; step++) {
            if (hasLeft(step)) {
                left.put(step / Byte.SIZE, (byte) (left.get(step / Byte.SIZE) & ~(1 << step % Byte.SIZE)));
            }
        }
        access(open -> {
            open.truncate(end);
            return 0;
        });
    }

    void delete() throws IOException {
        Files.deleteIfExists(path);
    }
}
