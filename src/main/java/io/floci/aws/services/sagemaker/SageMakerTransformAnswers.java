package io.floci.aws.services.sagemaker;

import io.floci.aws.services.sagemaker.SageMakerTransformBatches.AssembleMode;

import java.io.Closeable;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The answers to the batches of an input object, in the order they came in. They are kept in a temporary file, which
 * closing this removes, because an output is only stored once every batch is answered and can be of any size.
 */
final class SageMakerTransformAnswers implements Closeable {

    private record Answer(long start, int length, boolean endsLine) {
    }

    private final FileChannel file;
    private final Map<Integer, Answer> answers = new ConcurrentHashMap<>();
    private long size;

    private SageMakerTransformAnswers(FileChannel file) {
        this.file = file;
    }

    static SageMakerTransformAnswers open() throws IOException {
        Path path = Files.createTempFile("floci-sagemaker-transform-", ".out");
        return new SageMakerTransformAnswers(FileChannel.open(path, StandardOpenOption.READ,
                StandardOpenOption.WRITE, StandardOpenOption.DELETE_ON_CLOSE));
    }

    /** Keeps the answer to the batch at {@code position}. Several threads may add theirs at the same time. */
    void add(int position, byte[] answer) throws IOException {
        long start = reserve(answer.length);
        ByteBuffer left = ByteBuffer.wrap(answer);
        while (left.hasRemaining()) {
            file.write(left, start + left.position());
        }
        answers.put(position, new Answer(start, answer.length,
                answer.length == 0 || answer[answer.length - 1] == '\n'));
    }

    private synchronized long reserve(int length) {
        long start = size;
        size += length;
        return start;
    }

    /**
     * The first {@code count} answers one after the other by their position. With {@code LINE} each ends with a
     * newline, which is not added to one that is empty or has it already.
     */
    InputStream inOrder(int count, AssembleMode mode) {
        return new InputStream() {
            private int position;
            private int offset;

            @Override
            public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override
            public int read(byte[] buffer, int from, int length) throws IOException {
                if (length == 0) {
                    return 0;
                }
                while (position < count) {
                    Answer answer = answers.get(position);
                    if (offset < answer.length()) {
                        int read = file.read(ByteBuffer.wrap(buffer, from,
                                Math.min(length, answer.length() - offset)), answer.start() + offset);
                        if (read < 0) {
                            throw new EOFException("The answer to batch " + position + " is cut short");
                        }
                        offset += read;
                        return read;
                    }
                    position++;
                    offset = 0;
                    if (mode == AssembleMode.LINE && !answer.endsLine()) {
                        buffer[from] = '\n';
                        return 1;
                    }
                }
                return -1;
            }
        };
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
