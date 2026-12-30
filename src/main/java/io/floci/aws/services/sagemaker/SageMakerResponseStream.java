package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsEventStreamWriter;
import jakarta.ws.rs.core.StreamingOutput;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The event stream of {@code InvokeEndpointWithResponseStream}: a {@code PayloadPart} for each piece of the
 * container's answer as it comes, then a {@code ModelStreamError} when the answer breaks off or takes too long.
 */
final class SageMakerResponseStream implements StreamingOutput {

    private static final Logger LOG = Logger.getLogger(SageMakerResponseStream.class);
    private static final int PART_BYTES = 64 * 1024;

    private final ObjectMapper objectMapper;
    private final InputStream answer;
    private final Duration timeLeft;

    SageMakerResponseStream(ObjectMapper objectMapper, InputStream answer, Duration timeLeft) {
        this.objectMapper = objectMapper;
        this.answer = answer;
        this.timeLeft = timeLeft;
    }

    @Override
    public void write(OutputStream output) throws IOException {
        AtomicBoolean timedOut = new AtomicBoolean();
        CompletableFuture<Void> deadline = closeAfter(answer, timeLeft, () -> timedOut.set(true));
        try {
            byte[] buffer = new byte[PART_BYTES];
            int read = read(output, buffer, timedOut);
            while (read >= 0) {
                if (read > 0) {
                    AwsEventStreamWriter.writeBlobEvent(output, "PayloadPart", Arrays.copyOf(buffer, read));
                }
                read = read(output, buffer, timedOut);
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        } finally {
            deadline.cancel(false);
            close(answer);
        }
    }

    /** Reads the next piece, -1 at the end. A failed read is told to the client as the stream's last event. */
    private int read(OutputStream output, byte[] buffer, AtomicBoolean timedOut) {
        int read;
        String failure = null;
        try {
            read = answer.read(buffer);
        } catch (IOException e) {
            LOG.debugv("The container''s answer broke off: {0}", e.getMessage());
            failure = "The connection to the model was closed before its response ended.";
            read = -1;
        }
        // The deadline closes the answer, which either fails a waiting read or ends it. What was read is still sent.
        if (read < 0 && timedOut.get()) {
            error(output, "ModelInvocationTimeExceeded",
                    "The model did not finish sending its response within "
                            + SageMakerRuntimeInvoker.STREAM_TIMEOUT.toMinutes() + " minutes.");
            return -1;
        }
        if (failure != null) {
            error(output, "StreamBroken", failure);
        }
        return read;
    }

    private void error(OutputStream output, String code, String message) {
        AwsEventStreamWriter.writeException(objectMapper, output, "ModelStreamError",
                objectMapper.createObjectNode().put("Message", message).put("ErrorCode", code));
    }

    /** Closes the stream once the time is up, after {@code before}: that ends a read waiting for the container. */
    static CompletableFuture<Void> closeAfter(InputStream stream, Duration time, Runnable before) {
        return CompletableFuture.runAsync(() -> {
            before.run();
            close(stream);
        }, CompletableFuture.delayedExecutor(time.toMillis(), TimeUnit.MILLISECONDS));
    }

    static void close(InputStream stream) {
        try {
            stream.close();
        } catch (IOException e) {
            LOG.debugv("Could not close the container''s answer: {0}", e.getMessage());
        }
    }
}
