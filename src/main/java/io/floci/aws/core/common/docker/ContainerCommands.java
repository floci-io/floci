package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Frame;
import org.jboss.logging.Logger;

import java.io.Closeable;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** Runs the commands of a build in a container that is kept alive for them. */
public final class ContainerCommands {

    private static final Logger LOG = Logger.getLogger(ContainerCommands.class);
    private static final int FAILURE_OUTPUT_CHARS = 512;

    private ContainerCommands() {
    }

    /** Whether the commands ended well, failed, took too long or were stopped. */
    public enum Status { SUCCEEDED, FAILED, TIMED_OUT, STOPPED }

    /** How the commands ended, and why when they failed. */
    public record Result(Status status, String errorMessage) {
        public boolean succeeded() {
            return status == Status.SUCCEEDED;
        }

        /** True for commands that took too long too. */
        public boolean failed() {
            return status == Status.FAILED || timedOut();
        }

        public boolean timedOut() {
            return status == Status.TIMED_OUT;
        }

        public boolean stopped() {
            return status == Status.STOPPED;
        }

        public static Result ofSuccess() {
            return new Result(Status.SUCCEEDED, null);
        }

        public static Result ofFailure(String message) {
            return new Result(Status.FAILED, message);
        }

        public static Result ofStopped() {
            return new Result(Status.STOPPED, null);
        }
    }

    /**
     * Runs {@code commands} as one {@code sh -e} script, whose output goes to {@code log} where one is given and whose
     * last {@value #FAILURE_OUTPUT_CHARS} characters go to a failure's message. A command that takes longer than
     * {@code timeout} is left running, so the caller removes the container. {@code stop} is read before the start and
     * after the end: setting it ends nothing by itself, stopping the container does.
     *
     * @param streaming the client that carries the output, a stream open for as long as the commands run
     */
    public static Result run(DockerClient docker, DockerClient streaming, String containerId, String workDir,
                             List<String> env, List<String> commands, Duration timeout, AtomicBoolean stop,
                             ResultCallback.Adapter<Frame> log) {
        if (commands.isEmpty()) {
            return Result.ofSuccess();
        }
        if (stop.get()) {
            return Result.ofStopped();
        }

        String script = String.join("\n", commands);
        String[] cmd = {"sh", "-e", "-c", script};

        Closeable output = null;
        try {
            String execId = docker.execCreateCmd(containerId)
                    .withCmd(cmd)
                    .withWorkingDir(workDir)
                    .withEnv(env)
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .exec()
                    .getId();

            CountDownLatch latch = new CountDownLatch(1);
            OutputTail outputCapture = new OutputTail();

            output = streaming.execStartCmd(execId).exec(new ResultCallback.Adapter<Frame>() {
                @Override
                public void onNext(Frame frame) {
                    if (frame.getPayload() != null) {
                        outputCapture.write(frame.getPayload());
                        if (log != null) {
                            log.onNext(frame);
                        }
                    }
                }
                @Override
                public void onComplete() { latch.countDown(); }
                @Override
                public void onError(Throwable t) { latch.countDown(); }
            });

            boolean completed = latch.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!completed) {
                // Its output would otherwise hold a streaming connection for as long as the command runs on.
                closeOutput(output);
                return new Result(Status.TIMED_OUT, "Phase timed out after " + timeout.toMinutes() + " minutes");
            }
            if (stop.get()) {
                return Result.ofStopped();
            }

            Long exitCode = docker.inspectExecCmd(execId).exec().getExitCodeLong();
            if (exitCode != null && exitCode != 0) {
                String printed = outputCapture.asString().stripTrailing();
                String msg = "Exit code " + exitCode;
                if (!printed.isBlank()) {
                    msg += ": " + printed.substring(Math.max(0, printed.length() - FAILURE_OUTPUT_CHARS));
                }
                return Result.ofFailure(msg);
            }
            return Result.ofSuccess();

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            closeOutput(output);
            return Result.ofStopped();
        } catch (Exception e) {
            if (stop.get()) {
                return Result.ofStopped();
            }
            return Result.ofFailure(e.getMessage());
        }
    }

    private static void closeOutput(Closeable output) {
        if (output == null) {
            return;
        }
        try {
            output.close();
        } catch (IOException e) {
            LOG.debugv(e, "Could not close the output stream of a container's command");
        }
    }

    /**
     * The last bytes the commands printed. Only the tail reaches the failure message, so commands that
     * print gigabytes of logs do not hold them all in the heap. Trailing whitespace is held
     * apart until more output follows it, so a long run of blank lines cannot push the last
     * error out of the tail before the message strips it. The tail keeps eight bytes for every
     * character of the message, so it always decodes to more than {@link #FAILURE_OUTPUT_CHARS}
     * characters and a character cut in half at its start never reaches the message.
     */
    private static final class OutputTail {
        private final ByteTail content = new ByteTail(FAILURE_OUTPUT_CHARS * 8);
        private final ByteTail trailingWhitespace = new ByteTail(FAILURE_OUTPUT_CHARS * 8);

        synchronized void write(byte[] bytes) {
            int contentEnd = bytes.length;
            while (contentEnd > 0 && Character.isWhitespace(bytes[contentEnd - 1])) {
                contentEnd--;
            }
            if (contentEnd > 0) {
                content.append(trailingWhitespace.buffer, 0, trailingWhitespace.length);
                trailingWhitespace.length = 0;
                content.append(bytes, 0, contentEnd);
            }
            trailingWhitespace.append(bytes, contentEnd, bytes.length - contentEnd);
        }

        synchronized String asString() {
            return new String(content.buffer, 0, content.length, StandardCharsets.UTF_8);
        }
    }

    private static final class ByteTail {
        private final byte[] buffer;
        private int length;

        ByteTail(int capacity) {
            buffer = new byte[capacity];
        }

        void append(byte[] bytes, int offset, int count) {
            if (count >= buffer.length) {
                System.arraycopy(bytes, offset + count - buffer.length, buffer, 0, buffer.length);
                length = buffer.length;
                return;
            }
            int overflow = length + count - buffer.length;
            if (overflow > 0) {
                System.arraycopy(buffer, overflow, buffer, 0, length - overflow);
                length -= overflow;
            }
            System.arraycopy(bytes, offset, buffer, length, count);
            length += count;
        }
    }
}
