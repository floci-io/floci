package io.floci.aws.services.bedrockruntime.backend;

import io.floci.aws.core.common.AwsException;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * One run of the configured cli command: starts it with an allowlisted environment in a fresh
 * private working directory, writes the request to stdin and closes it, then hands out stdout one
 * line at a time. stderr is drained continuously and only its tail is kept, for error messages; this
 * class never logs it, since a CLI's stderr may carry account details.
 *
 * <p>A watchdog stops the whole process tree at the request deadline, or as soon as the caller
 * disconnects, even when nobody is reading, and it records the command's descendants while they run, so children are still stopped after the
 * command itself has exited and they were reparented. {@link #close()} stops whatever is left and
 * deletes the working directory. {@code onFinished} runs once, after that cleanup and once the
 * command has exited, so a concurrency slot is not handed on while a stopped command is still running.
 *
 * <p>The request deadline is read against the clock passed to {@link #start}; the grace periods
 * for stopping the tree are waited out on the wall clock, since they wait on real processes.
 */
final class CliProcess implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CliProcess.class);

    static final int MAX_LINE_BYTES = 16 * 1024 * 1024;
    static final int STDERR_TAIL_BYTES = 8 * 1024;
    private static final int MAX_QUEUED_LINES = 1024;
    private static final long POLL_MILLIS = 100;
    private static final long STOP_GRACE_MILLIS = 2_000;

    private static final Set<String> POSIX_ENV = Set.of("PATH", "HOME", "USER", "LOGNAME", "LANG", "TMPDIR", "TZ");
    private static final Set<String> WINDOWS_ENV = Set.of("PATH", "SYSTEMROOT", "USERPROFILE", "APPDATA",
            "LOCALAPPDATA", "TEMP", "TMP", "PATHEXT", "COMSPEC", "USERNAME", "LANG", "TZ");

    /** One stdout line and its 1-based position in the command's output. */
    record Line(int number, String text) {
    }

    /** Marks the end of stdout in the line queue. */
    private static final Object EOF = new Object();

    private final Process process;
    private final Path workDir;
    private final long deadlineNanos;
    private final LongSupplier nanoTime;
    private final BlockingQueue<Object> lines = new LinkedBlockingQueue<>(MAX_QUEUED_LINES);
    private final StderrTail stderr = new StderrTail();
    private final CountDownLatch stderrDrained = new CountDownLatch(1);
    private final CountDownLatch closed = new CountDownLatch(1);
    private final CountDownLatch stdoutFinished = new CountDownLatch(1);
    private final Set<ProcessHandle> seenDescendants = ConcurrentHashMap.newKeySet();
    private final BooleanSupplier cancelled;
    private final Runnable onFinished;
    private final AtomicBoolean finished = new AtomicBoolean();
    private int lineNumber;
    private boolean eof;

    private CliProcess(Process process, Path workDir, long deadlineNanos, LongSupplier nanoTime, byte[] stdin,
            BooleanSupplier cancelled, Runnable onFinished) {
        this.process = process;
        this.workDir = workDir;
        this.deadlineNanos = deadlineNanos;
        this.nanoTime = nanoTime;
        this.cancelled = cancelled;
        this.onFinished = onFinished;
        Thread.ofVirtual().name("bedrock-cli-stdin").start(() -> writeStdin(stdin));
        Thread.ofVirtual().name("bedrock-cli-stdout").start(this::readStdout);
        Thread.ofVirtual().name("bedrock-cli-stderr").start(this::drainStderr);
        Thread.ofVirtual().name("bedrock-cli-watchdog").start(this::watch);
    }

    /**
     * Starts the command; the request is written to its stdin in the background, then stdin is closed.
     * {@code onFinished} runs once the run is cleaned up and the command has exited; it does not run
     * when the command cannot be started. The watchdog stops the run once {@code cancelled} turns true.
     * {@code deadlineNanos} is a reading of {@code nanoTime}.
     */
    static CliProcess start(List<String> command, byte[] stdin, long deadlineNanos, LongSupplier nanoTime,
            BooleanSupplier cancelled, Runnable onFinished) {
        Path workDir = createWorkDir();
        ProcessBuilder builder = new ProcessBuilder(command).directory(workDir.toFile());
        Map<String, String> environment = builder.environment();
        Map<String, String> allowed = allowedEnvironment(System.getenv());
        environment.clear();
        environment.putAll(allowed);
        Process process;
        try {
            process = builder.start();
        } catch (IOException e) {
            deleteQuietly(workDir);
            LOG.warnv("Could not start the bedrock-runtime cli command {0}", command.get(0));
            throw new AwsException("ServiceUnavailableException",
                    "The cli command could not be started: " + command.get(0), 503);
        }
        return new CliProcess(process, workDir, deadlineNanos, nanoTime, stdin, cancelled, onFinished);
    }

    /** The variables Floci passes on: the ones a CLI needs to find its own settings, nothing else. */
    static Map<String, String> allowedEnvironment(Map<String, String> source) {
        boolean windows = CliCommands.isWindows();
        Set<String> names = windows ? WINDOWS_ENV : POSIX_ENV;
        Map<String, String> allowed = new HashMap<>();
        for (Map.Entry<String, String> entry : source.entrySet()) {
            String name = windows ? entry.getKey().toUpperCase(Locale.ROOT) : entry.getKey();
            if (names.contains(name) || (!windows && name.startsWith("LC_"))) {
                allowed.put(entry.getKey(), entry.getValue());
            }
        }
        return allowed;
    }

    /** The 1-based number of the line {@link #nextLine} returned last. */
    int lineNumber() {
        return lineNumber;
    }

    /**
     * Returns the next non-blank stdout line, or null once stdout is closed.
     *
     * @throws AwsException ModelTimeoutException when the request deadline passes first
     * @throws CallerGoneException when {@code cancelled} turns true first
     */
    String nextLine(BooleanSupplier cancelled) {
        if (eof) {
            return null;
        }
        while (true) {
            if (cancelled.getAsBoolean()) {
                throw new CallerGoneException();
            }
            long remaining = deadlineNanos - nanoTime.getAsLong();
            if (remaining <= 0) {
                throw new AwsException("ModelTimeoutException", "The cli command timed out.", 408);
            }
            Object next;
            try {
                next = lines.poll(Math.min(TimeUnit.NANOSECONDS.toMillis(remaining) + 1, POLL_MILLIS),
                        TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new CallerGoneException();
            }
            if (next == null) {
                continue;
            }
            if (next == EOF) {
                eof = true;
                return null;
            }
            if (next instanceof CliProtocol.ProtocolException failure) {
                throw failure;
            }
            Line line = (Line) next;
            lineNumber = line.number();
            return line.text();
        }
    }

    /**
     * The exit code once stdout is closed, or null when the command does not exit within the grace
     * period. The wait never runs past the request deadline.
     *
     * @throws AwsException ModelTimeoutException when the deadline passes before the command exits
     */
    Integer exitCodeAfterEof() {
        long remainingMillis = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nanoTime.getAsLong());
        try {
            if (process.waitFor(Math.max(0, Math.min(STOP_GRACE_MILLIS, remainingMillis)), TimeUnit.MILLISECONDS)) {
                return process.exitValue();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        if (remainingMillis < STOP_GRACE_MILLIS) {
            throw new AwsException("ModelTimeoutException", "The cli command timed out.", 408);
        }
        return null;
    }

    /** How many of the command's descendants the watchdog has recorded so far. */
    int recordedDescendants() {
        return seenDescendants.size();
    }

    /** True once the run is cleaned up and its command has exited. */
    boolean isFinished() {
        return finished.get() && !process.isAlive();
    }

    /** The end of the command's stderr, for error messages only. */
    String stderrTail() {
        try {
            stderrDrained.await(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return stderr.text();
    }

    /** Gives the command a short grace period to exit on its own, then stops whatever is left of its tree. */
    @Override
    public void close() {
        if (closed.getCount() == 0) {
            return;
        }
        try {
            if (!process.waitFor(STOP_GRACE_MILLIS, TimeUnit.MILLISECONDS)) {
                destroyTree();
            } else {
                destroyDescendants(true);
            }
            // A killed child may still be writing in the working directory for a moment.
            treeExitedBy(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_MILLIS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            destroyTree();
        } finally {
            closed.countDown();
            deleteQuietly(workDir);
            finishWhenExited();
        }
    }

    /** Runs {@code onFinished} once, when the command has exited. */
    private void finishWhenExited() {
        if (finished.compareAndSet(false, true)) {
            process.onExit().whenComplete((exited, error) -> onFinished.run());
        }
    }

    /**
     * Stops the process tree now: SIGTERM to the command and every descendant seen, then SIGKILL to
     * whatever is still running when the shared grace period ends. The command is signalled through
     * its {@link ProcessHandle}: {@link Process#destroy()} also closes the pipes, which can block
     * behind a stdin write the command never reads.
     */
    void destroyTree() {
        rememberDescendants();
        destroyDescendants(false);
        process.toHandle().destroy();
        if (treeExitedBy(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_MILLIS))) {
            return;
        }
        destroyDescendants(true);
        process.toHandle().destroyForcibly();
        treeExitedBy(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_MILLIS));
    }

    /** Waits until the command and every descendant seen have exited, or the deadline passes. */
    private boolean treeExitedBy(long deadlineNanos) {
        List<ProcessHandle> tree = new ArrayList<>(seenDescendants);
        tree.add(process.toHandle());
        for (ProcessHandle handle : tree) {
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                return tree.stream().noneMatch(ProcessHandle::isAlive);
            }
            try {
                handle.onExit().get(remaining, TimeUnit.NANOSECONDS);
            } catch (TimeoutException ignored) {
                // Part of the tree is still running at the deadline; the caller decides what comes next.
                return false;
            } catch (ExecutionException e) {
                LOG.debugv("Could not wait for a bedrock-runtime cli process to exit: {0}", e.getMessage());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    private void rememberDescendants() {
        process.descendants().forEach(seenDescendants::add);
    }

    private void destroyDescendants(boolean forcibly) {
        rememberDescendants();
        for (ProcessHandle handle : seenDescendants) {
            if (forcibly) {
                handle.destroyForcibly();
            } else {
                handle.destroy();
            }
        }
    }

    /**
     * Records descendants while the command runs, and stops the tree at the deadline even if no
     * reader is left, for example when a stream response is never written.
     */
    private void watch() {
        try {
            while (!closed.await(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                if (process.isAlive()) {
                    rememberDescendants();
                }
                // Readers time out at the deadline itself; this backstop fires a grace period
                // later, so a request that is still being read reports the timeout, not a crash.
                boolean pastDeadline = nanoTime.getAsLong() - deadlineNanos > TimeUnit.MILLISECONDS.toNanos(STOP_GRACE_MILLIS);
                // A disconnect is seen here too, so a stream response that is never written does
                // not keep the command and its slot until the deadline.
                if (pastDeadline || cancelled.getAsBoolean()) {
                    LOG.debugv("bedrock-runtime cli command {0}; stopping it",
                            pastDeadline ? "passed its deadline" : "lost its caller");
                    destroyTree();
                    // Nobody may ever read or close this run: release the stdout reader and its queue.
                    closed.countDown();
                    lines.clear();
                    deleteQuietly(workDir);
                    finishWhenExited();
                    return;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void writeStdin(byte[] stdin) {
        try (OutputStream in = process.getOutputStream()) {
            in.write(stdin);
        } catch (IOException e) {
            // The command exited or closed stdin without reading the whole request. Its output, or
            // the lack of it, decides how the request fails.
            LOG.debugv("The bedrock-runtime cli command closed stdin early: {0}", e.getMessage());
        }
    }

    private void readStdout() {
        int rawLines = 0;
        try (InputStream out = process.getInputStream()) {
            ByteArrayOutputStream line = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = out.read(buffer)) != -1) {
                int start = 0;
                for (int i = 0; i < read; i++) {
                    if (buffer[i] == '\n') {
                        if (line.size() + (i - start) > MAX_LINE_BYTES) {
                            put(tooLong(rawLines + 1));
                            return;
                        }
                        line.write(buffer, start, i - start);
                        rawLines++;
                        if (!enqueue(line, rawLines)) {
                            return;
                        }
                        start = i + 1;
                    }
                }
                line.write(buffer, start, read - start);
                if (line.size() > MAX_LINE_BYTES) {
                    put(tooLong(rawLines + 1));
                    return;
                }
            }
            if (line.size() > 0) {
                enqueue(line, rawLines + 1);
            }
        } catch (IOException e) {
            // The pipe closes when Floci stops the command; that is the end of its output.
            LOG.debugv("bedrock-runtime cli stdout closed: {0}", e.getMessage());
        } finally {
            put(EOF);
            stdoutFinished.countDown();
        }
    }

    private static CliProtocol.ProtocolException tooLong(int lineNumber) {
        return new CliProtocol.ProtocolException("cli command output line " + lineNumber
                + " is longer than " + MAX_LINE_BYTES + " bytes.");
    }

    /** True once the thread reading stdout has ended, waiting up to {@code timeout} for it. */
    boolean awaitStdoutReader(Duration timeout) throws InterruptedException {
        return stdoutFinished.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
    }

    private boolean enqueue(ByteArrayOutputStream line, int number) {
        String text = line.toString(StandardCharsets.UTF_8);
        line.reset();
        if (text.endsWith("\r")) {
            text = text.substring(0, text.length() - 1);
        }
        return text.isBlank() || put(new Line(number, text));
    }

    /** Waits for room in the queue, which slows a command that prints faster than the caller reads. */
    private boolean put(Object item) {
        try {
            while (closed.getCount() > 0) {
                if (lines.offer(item, POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    return true;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return false;
    }

    private void drainStderr() {
        try (InputStream err = process.getErrorStream()) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = err.read(buffer)) != -1) {
                stderr.append(buffer, read);
            }
        } catch (IOException e) {
            // The pipe closes when Floci stops the command.
            LOG.debugv("bedrock-runtime cli stderr closed: {0}", e.getMessage());
        } finally {
            stderrDrained.countDown();
        }
    }

    private static Path createWorkDir() {
        try {
            if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
                return Files.createTempDirectory("floci-bedrock-cli-",
                        PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
            }
            return Files.createTempDirectory("floci-bedrock-cli-");
        } catch (IOException e) {
            throw new AwsException("InternalServerException",
                    "Could not create a working directory for the cli command.", 500);
        }
    }

    private static void deleteQuietly(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(dir)) {
            List<Path> ordered = new ArrayList<>(paths.sorted(Comparator.reverseOrder()).toList());
            for (Path path : ordered) {
                Files.deleteIfExists(path);
            }
        } catch (IOException e) {
            LOG.debugv("Could not delete the bedrock-runtime cli working directory {0}: {1}", dir, e.getMessage());
        }
    }

    /** The caller disconnected, so nobody reads the response any more. */
    static final class CallerGoneException extends RuntimeException {

        CallerGoneException() {
            super("The caller disconnected.");
        }
    }

    /** Keeps the last {@link #STDERR_TAIL_BYTES} bytes written. */
    private static final class StderrTail {

        private final byte[] ring = new byte[STDERR_TAIL_BYTES];
        private long written;

        synchronized void append(byte[] data, int length) {
            for (int i = 0; i < length; i++) {
                ring[(int) (written++ % STDERR_TAIL_BYTES)] = data[i];
            }
        }

        synchronized String text() {
            int size = (int) Math.min(written, STDERR_TAIL_BYTES);
            byte[] tail = new byte[size];
            int start = (int) ((written - size) % STDERR_TAIL_BYTES);
            for (int i = 0; i < size; i++) {
                tail[i] = ring[(start + i) % STDERR_TAIL_BYTES];
            }
            return new String(tail, StandardCharsets.UTF_8).strip();
        }
    }
}
