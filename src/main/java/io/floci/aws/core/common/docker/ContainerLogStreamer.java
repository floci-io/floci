package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.LogContainerCmd;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.LogConfig;
import com.github.dockerjava.api.model.StreamType;
import io.floci.aws.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Streams Docker container logs to a {@link ContainerLogSink} (CloudWatch Logs) and, by default, the Floci
 * console logger.
 * Consolidates the log streaming pattern used across container managers.
 */
@ApplicationScoped
public class ContainerLogStreamer {

    private static final Logger LOG = Logger.getLogger(ContainerLogStreamer.class);
    private static final DateTimeFormatter LOG_STREAM_DATE_FMT = DateTimeFormatter.ofPattern("yyyy/MM/dd");

    private static final Duration DEFAULT_POLL_INTERVAL = Duration.ofMillis(1000);

    private final DockerClient dockerClient;
    private final DockerClient pollingDockerClient;
    private final ContainerLogSink logSink;
    private final Duration pollInterval;

    private final GelfLogListener gelfLogListener;

    // Log-follow attaches hold their connection open for the whole container lifetime, so
    // this class is the primary consumer of the streaming pool: sharing the control-plane
    // pool is what starved short create/start/stop calls during an LZA Logging fan-out
    // (see DockerClientProducer / StreamingDocker). A polled attach reads with short
    // control-plane calls instead, and holds no connection between reads.
    @Inject
    public ContainerLogStreamer(@StreamingDocker DockerClient dockerClient, DockerClient pollingDockerClient,
                                ContainerLogSink logSink, EmulatorConfig config,
                                GelfLogListener gelfLogListener) {
        this(dockerClient, pollingDockerClient, logSink,
                Duration.ofMillis(validateLogPollIntervalMillis(config.docker().logPollIntervalMillis())),
                gelfLogListener);
    }

    public ContainerLogStreamer(DockerClient dockerClient, ContainerLogSink logSink) {
        this(dockerClient, dockerClient, logSink, DEFAULT_POLL_INTERVAL);
    }

    ContainerLogStreamer(DockerClient dockerClient, DockerClient pollingDockerClient,
                         ContainerLogSink logSink, Duration pollInterval) {
        this(dockerClient, pollingDockerClient, logSink, pollInterval, GelfLogListener.disabled());
    }

    ContainerLogStreamer(DockerClient dockerClient, DockerClient pollingDockerClient,
                         ContainerLogSink logSink, Duration pollInterval,
                         GelfLogListener gelfLogListener) {
        this.gelfLogListener = gelfLogListener;
        this.dockerClient = dockerClient;
        this.pollingDockerClient = pollingDockerClient;
        this.logSink = logSink;
        this.pollInterval = pollInterval;
    }

    static int validateLogPollIntervalMillis(int millis) {
        if (millis < 100) {
            throw new IllegalArgumentException("floci.docker.log-poll-interval-millis "
                    + "(FLOCI_DOCKER_LOG_POLL_INTERVAL_MILLIS) must be at least 100, got: " + millis);
        }
        return millis;
    }

    /**
     * Attaches a log stream to a container and forwards logs to CloudWatch Logs.
     * Returns a lifecycle handle that should be closed after the container stops. Closing the handle
     * allows Docker's reader a bounded drain period before a non-blocking fallback flushes the tail.
     *
     * @param containerId Docker container ID
     * @param logGroup CloudWatch log group name (e.g., "/aws/lambda/myFunction")
     * @param logStream CloudWatch log stream name (e.g., "2024/01/15/[$LATEST]abc123")
     * @param region AWS region for CloudWatch Logs
     * @param logPrefix prefix for console logging (e.g., "lambda:myFunction")
     * @return Closeable lifecycle handle for the log stream
     */
    public Closeable attach(String containerId, String logGroup, String logStream,
                            String region, String logPrefix) {
        return attachForAccount(
                null, containerId, logGroup, logStream, region, logPrefix);
    }

    /**
     * Like {@link #attach}, but only forwards lines the container emits from now on. Use it for a
     * container that already existed before this process started: following from the beginning
     * replays its whole history (hours of registry access logs after a busy day) into the console
     * and CloudWatch Logs, where it evicts the current Lambda logs.
     */
    public Closeable attachFromNow(String containerId, String logGroup, String logStream,
                                   String region, String logPrefix) {
        return attachFromNowForAccount(null, containerId, logGroup, logStream, region, logPrefix);
    }

    public Closeable attachForAccount(
            String accountId, String containerId, String logGroup, String logStream,
            String region, String logPrefix) {
        return attachForAccount(accountId, containerId, logGroup, logStream, region, logPrefix, null);
    }

    /**
     * Like {@link #attachForAccount}, but only forwards lines the container emits from now on.
     */
    public Closeable attachFromNowForAccount(
            String accountId, String containerId, String logGroup, String logStream,
            String region, String logPrefix) {
        return attachForAccount(accountId, containerId, logGroup, logStream, region, logPrefix, Instant.now());
    }

    /**
     * Like {@link #attachForAccount}, and also hands {@code observer} each line forwarded. It runs on Docker's
     * reader thread, so it must not block.
     */
    public Closeable attachObservedForAccount(
            String accountId, String containerId, String logGroup, String logStream,
            String region, String logPrefix, Consumer<String> observer) {
        ensureLogGroupAndStreamForAccount(accountId, logGroup, logStream, region);
        return follow(containerId, null, lineEmitter(accountId, logGroup, logStream, region, logPrefix, observer));
    }

    /** {@code since} of null follows the container's complete log history. */
    Closeable attachForAccount(
            String accountId, String containerId, String logGroup, String logStream,
            String region, String logPrefix, Instant since) {
        ensureLogGroupAndStreamForAccount(accountId, logGroup, logStream, region);
        return follow(containerId, since, lineEmitter(accountId, logGroup, logStream, region, logPrefix));
    }

    /** Fans each reassembled line that is not blank out to the console logger and CloudWatch Logs. */
    private Consumer<String> lineEmitter(String accountId, String logGroup, String logStream, String region,
                                         String logPrefix) {
        return lineEmitter(accountId, logGroup, logStream, region, logPrefix, line -> { });
    }

    private Consumer<String> lineEmitter(String accountId, String logGroup, String logStream, String region,
                                         String logPrefix, Consumer<String> observer) {
        return line -> {
            String logged = logToConsole(logPrefix, line);
            if (logged != null) {
                forwardToCloudWatchLogs(accountId, logGroup, logStream, region, logged);
                observer.accept(logged);
            }
        };
    }

    /**
     * Like {@link #attach}, but for a long-lived service container (a database, a broker, a registry):
     * the log is read every {@code floci.docker.log-poll-interval-millis} with a short call, so the container
     * holds no streaming connection and no stream thread for its life. Lines arrive up to one interval
     * later. Hand the handle to {@code ContainerLifecycleManager.stopAndRemove}, which reads the last
     * lines between the container's stop and its removal.
     */
    public Closeable attachPolled(String containerId, String logGroup, String logStream,
                                  String region, String logPrefix) {
        return attachPolledForAccount(null, containerId, logGroup, logStream, region, logPrefix);
    }

    /** Like {@link #attachFromNow}, read on a timer as {@link #attachPolled} is. */
    public Closeable attachPolledFromNow(String containerId, String logGroup, String logStream,
                                         String region, String logPrefix) {
        return attachPolledFromNowForAccount(null, containerId, logGroup, logStream, region, logPrefix);
    }

    /** Like {@link #attachForAccount}, read on a timer as {@link #attachPolled} is. */
    public Closeable attachPolledForAccount(String accountId, String containerId, String logGroup,
                                            String logStream, String region, String logPrefix) {
        return attachPolledForAccount(accountId, containerId, logGroup, logStream, region, logPrefix, null);
    }

    /** Like {@link #attachFromNowForAccount}, read on a timer as {@link #attachPolled} is. */
    public Closeable attachPolledFromNowForAccount(String accountId, String containerId, String logGroup,
                                                   String logStream, String region, String logPrefix) {
        return attachPolledForAccount(accountId, containerId, logGroup, logStream, region, logPrefix, Instant.now());
    }

    Closeable attachPolledForAccount(String accountId, String containerId, String logGroup, String logStream,
                                     String region, String logPrefix, Instant since) {
        ensureLogGroupAndStreamForAccount(accountId, logGroup, logStream, region);
        BiConsumer<StreamType, String> sink = (stream, line) -> {
            String logged = logToConsole(logPrefix, line);
            if (logged != null) {
                forwardToCloudWatchLogs(accountId, logGroup, logStream, region, logged);
            }
        };
        Closeable pushed = attachPushed(containerId, sink);
        if (pushed != null) {
            return pushed;
        }
        return new PolledLogHandle(pollingDockerClient, containerId, since, sink).start(pollInterval);
    }

    /**
     * In the log-driver mode, a container created with Floci's {@code gelf} log configuration pushes its
     * log, so it is claimed by its tag instead of read; null when the mode is off or the container was not
     * created for it (one started before the mode was turned on). A container that still sends to the
     * address of a listener this Floci no longer has is read on a timer instead, from the daemon's local copy.
     */
    private Closeable attachPushed(String containerId, BiConsumer<StreamType, String> sink) {
        if (!gelfLogListener.enabled()) {
            return null;
        }
        GelfLogListener listener = gelfLogListener;
        InspectContainerResponse inspect;
        try {
            inspect = pollingDockerClient.inspectContainerCmd(containerId).exec();
        } catch (NotFoundException e) {
            LOG.debugv("Container {0} is gone before its log was attached: {1}", containerId, e.getMessage());
            return null;
        } catch (RuntimeException e) {
            LOG.warnv("Could not read the log tag of container {0}; reading its log on a timer instead, which "
                    + "needs the daemon''s local copy of a pushed log: {1}", containerId, e.getMessage());
            return null;
        }
        Map<String, String> labels = inspect.getConfig() == null ? null : inspect.getConfig().getLabels();
        String token = labels == null ? null : labels.get(GelfLogListener.LOG_TOKEN_LABEL);
        if (token == null) {
            return null;
        }
        LogConfig logConfig = inspect.getHostConfig() == null ? null : inspect.getHostConfig().getLogConfig();
        String gelfAddress = logConfig == null || logConfig.getConfig() == null
                ? null : logConfig.getConfig().get("gelf-address");
        if (!listener.listensAt(gelfAddress)) {
            LOG.warnv("Container {0} sends its log to {1}, where this Floci does not listen; reading its log on a "
                    + "timer instead, from the daemon''s local copy", containerId, gelfAddress);
            return null;
        }
        listener.register(token, sink);
        // The daemon may still be sending the last lines when the container's owner closes the handle.
        return () -> CompletableFuture.delayedExecutor(LogReassemblyCallback.DEFAULT_CLOSE_GRACE_MILLIS,
                TimeUnit.MILLISECONDS).execute(() -> listener.unregister(token, sink));
    }

    /**
     * Like {@link #attachForAccount}, but forwards the container's standard output and standard error to
     * log streams of their own in {@code logGroup}, {@code stdoutStream} and {@code stderrStream}, either
     * of which may be null to forward that output nowhere. A container with a terminal has no standard
     * error of its own: all of its output is standard output. Every line still goes to the console logger.
     */
    public Closeable attachByStreamForAccount(
            String accountId, String containerId, String logGroup, String stdoutStream, String stderrStream,
            String region, String logPrefix) {
        for (String logStream : new String[] {stdoutStream, stderrStream}) {
            if (logStream != null) {
                ensureLogGroupAndStreamForAccount(accountId, logGroup, logStream, region);
            }
        }
        // The lines of one emission, by stream, each sent as the container wrote it, but for a line ending and an empty
        // line, which CloudWatch Logs refuses as an event. One emitter at a time touches it.
        Map<String, List<ContainerLogSink.Event>> batch = new LinkedHashMap<>();
        BiConsumer<StreamType, String> emitter = (stream, line) -> {
            logToConsole(logPrefix, line);
            String logStream = stream == StreamType.STDERR ? stderrStream : stdoutStream;
            String message = line.endsWith("\r") ? line.substring(0, line.length() - 1) : line;
            if (logStream != null && !message.isEmpty()) {
                ContainerLogSink.Event event = new ContainerLogSink.Event(System.currentTimeMillis(), message);
                batch.computeIfAbsent(logStream, ignored -> new ArrayList<>()).add(event);
            }
        };
        // Each stream's lines of one emission in one PutLogEvents, not one call a line.
        Runnable drained = () -> {
            batch.forEach((logStream, events) -> forwardToCloudWatchLogs(accountId, logGroup, logStream, region,
                    events));
            batch.clear();
        };
        return follow(containerId, null,
                new LogReassemblyCallback(LogReassemblyCallback.DEFAULT_CLOSE_GRACE_MILLIS, emitter, drained));
    }

    /**
     * Like {@link #attach}, but sends the output only to the console logger, not to CloudWatch Logs.
     * Use it for a container whose output must stay visible locally but has no CloudWatch
     * destination, such as an ECS container without an {@code awslogs} log configuration.
     */
    public Closeable attachConsoleOnly(String containerId, String logPrefix) {
        return follow(containerId, null, line -> logToConsole(logPrefix, line));
    }

    /** Observes reassembled lines from a newly created container without forwarding or logging them. */
    public Closeable observe(String containerId, Consumer<String> observer) {
        return follow(containerId, null, new LogReassemblyCallback(observer, 0));
    }

    /**
     * Like {@link #observe}, for a long-lived service container whose lines are read rather than forwarded: its
     * complete log, read on a timer as {@link #attachPolled} reads one, or claimed as the log driver pushes it, so no
     * streaming connection is held for the container's life. Hand the handle to
     * {@code ContainerLifecycleManager.stopAndRemoveStrict}, which reads the last lines between the container's stop
     * and its removal.
     */
    public Closeable observePolled(String containerId, Consumer<String> observer) {
        return observePolled(containerId, observer, null);
    }

    /** Like {@link #observePolled}, but only the lines the container emitted from {@code since} on. */
    public Closeable observePolledSince(String containerId, Consumer<String> observer, Instant since) {
        return observePolled(containerId, observer, since);
    }

    private Closeable observePolled(String containerId, Consumer<String> observer, Instant since) {
        BiConsumer<StreamType, String> sink = (stream, line) -> observer.accept(line);
        Closeable pushed = attachPushed(containerId, sink);
        if (pushed != null) {
            return pushed;
        }
        return new PolledLogHandle(pollingDockerClient, containerId, since, sink).start(pollInterval);
    }

    /**
     * A stream that logs each line written to it to the console logger as it arrives, as the attach methods
     * log a container's: for the output of a command run in a container. A line is held only until its
     * newline, or split at {@link LogLineBuffer}'s cap, so output without a newline holds no more than that.
     * Closing it logs a last line that has no newline.
     */
    public static OutputStream consoleLines(String logPrefix) {
        LogLineBuffer buffer = new LogLineBuffer();
        return new OutputStream() {
            @Override
            public synchronized void write(int b) {
                write(new byte[] {(byte) b}, 0, 1);
            }

            @Override
            public synchronized void write(byte[] bytes, int offset, int length) {
                byte[] payload = offset == 0 && length == bytes.length
                        ? bytes : Arrays.copyOfRange(bytes, offset, offset + length);
                buffer.append(payload).forEach(line -> logToConsole(logPrefix, line));
            }

            @Override
            public synchronized void close() {
                buffer.flush().ifPresent(line -> logToConsole(logPrefix, line));
            }
        };
    }

    // Logs a line of a container's output, prefixed, without its trailing whitespace; returns what it logged,
    // or null for a blank line, which it drops.
    private static String logToConsole(String logPrefix, String line) {
        String trimmed = line.stripTrailing();
        if (trimmed.isEmpty()) {
            return null;
        }
        LOG.infov("[{0}] {1}", logPrefix, trimmed);
        return trimmed;
    }

    private Closeable follow(String containerId, Instant since, Consumer<String> emitter) {
        return follow(containerId, since, new LogReassemblyCallback(emitter));
    }

    private Closeable follow(String containerId, Instant since, LogReassemblyCallback callback) {
        try {
            LogContainerCmd command = dockerClient.logContainerCmd(containerId)
                    .withStdOut(true)
                    .withStdErr(true)
                    .withFollowStream(true)
                    .withTimestamps(false);
            if (since != null) {
                command = command.withSince((int) since.getEpochSecond());
            }
            command.exec(callback);
            return new ContainerLogHandle(callback);
        } catch (Exception e) {
            LOG.warnv("Could not attach log stream for container {0}: {1}", containerId, e.getMessage());
            return null;
        }
    }

    /**
     * Streams the output of a {@code docker exec} to the same destinations as {@link #attach}.
     *
     * <p>Needed because {@code docker logs} (and therefore {@link #attach}, which uses
     * {@code logContainerCmd}) only covers the container's PID 1 stdout/stderr. An exec runs on a
     * separate Docker stream that never reaches that log, so a Lambda extension started via exec
     * would otherwise produce no CloudWatch output at all — the opposite of what an observability
     * extension is for.
     *
     * <p>The returned callback must be handed to {@code execStartCmd(...).exec(...)} by the caller,
     * which owns the exec's lifecycle. Draining it is required regardless of logging: an undrained
     * exec output pipe fills up and stalls the process on the other end.
     *
     * @param logPrefix console-only prefix (e.g. {@code "lambda:myFn:my-extension"}); the message
     *                  forwarded to CloudWatch is left unprefixed so the log stream matches real
     *                  AWS, which interleaves extension output with the function's own.
     */
    public ResultCallback.Adapter<Frame> execLogCallback(String logGroup, String logStream,
                                                        String region, String logPrefix) {
        return execLogCallbackForAccount(null, logGroup, logStream, region, logPrefix);
    }

    public ResultCallback.Adapter<Frame> execLogCallbackForAccount(
            String accountId, String logGroup, String logStream, String region, String logPrefix) {
        return execLogCallbackForAccount(accountId, logGroup, logStream, region, logPrefix, true);
    }

    /**
     * Like {@link #execLogCallback}, but reassembles the exec's stdout and stderr into lines as {@link #attach}
     * does, so each line reaches the console and CloudWatch Logs as one event however Docker splits the output
     * into frames. A last line without a newline goes out when the callback completes, which the caller owning the
     * exec signals with {@code onComplete}. The log group and stream must already exist in {@code accountId}, as
     * {@link #attachForAccount} leaves them.
     */
    public ResultCallback.Adapter<Frame> execLineCallbackForAccount(String accountId, String logGroup, String logStream,
                                                                   String region, String logPrefix) {
        return new LogReassemblyCallback(lineEmitter(accountId, logGroup, logStream, region, logPrefix));
    }

    /**
     * Like {@link #execLineCallbackForAccount(String, String, String, String, String)}, and also hands
     * {@code observer} each line forwarded, and runs {@code ended} once Docker ends the exec's output, after its last
     * line. Both run on Docker's reader thread, so they must not block for long.
     */
    public ResultCallback.Adapter<Frame> execLineCallbackForAccount(
            String accountId, String logGroup, String logStream, String region, String logPrefix,
            Consumer<String> observer, Runnable ended) {
        Consumer<String> emitter = lineEmitter(accountId, logGroup, logStream, region, logPrefix, observer);
        return new LogReassemblyCallback(LogReassemblyCallback.DEFAULT_CLOSE_GRACE_MILLIS,
                (stream, line) -> emitter.accept(line), () -> { }, ended);
    }

    /**
     * Returns an exec callback that always forwards to CloudWatch Logs.
     *
     * @param logToConsole whether to also write each frame to the Floci console at INFO level
     */
    public ResultCallback.Adapter<Frame> execLogCallbackForAccount(
            String accountId, String logGroup, String logStream, String region, String logPrefix,
            boolean logToConsole) {
        return frameCallback(accountId, logGroup, logStream, region, logPrefix, logToConsole);
    }

    /**
     * Handles frames from Docker exec streams.
     *
     * @param accountId account that owns the destination log stream, or {@code null} for the
     *                  default account
     */
    private ResultCallback.Adapter<Frame> frameCallback(String accountId, String logGroup, String logStream,
                                                        String region, String logPrefix, boolean logToConsole) {
        return new ResultCallback.Adapter<>() {
            @Override
            public void onNext(Frame frame) {
                if (frame == null || frame.getPayload() == null) {
                    return;
                }
                String line = new String(frame.getPayload(), StandardCharsets.UTF_8).stripTrailing();
                if (!line.isEmpty()) {
                    if (logToConsole) {
                        LOG.infov("[{0}] {1}", logPrefix, line);
                    }
                    forwardToCloudWatchLogs(accountId, logGroup, logStream, region, line);
                }
            }
        };
    }

    /**
     * Creates a CloudWatch log group and stream if they don't already exist.
     */
    public void ensureLogGroupAndStream(String logGroup, String logStream, String region) {
        ensureLogGroupAndStreamForAccount(null, logGroup, logStream, region);
    }

    public void ensureLogGroupAndStreamForAccount(
            String accountId, String logGroup, String logStream, String region) {
        try {
            logSink.ensureGroup(accountId, logGroup, region);
        } catch (Exception e) {
            LOG.warnv("Could not create CloudWatch log group {0}: {1}", logGroup, e.getMessage());
        }

        try {
            logSink.ensureStream(accountId, logGroup, logStream, region);
        } catch (Exception e) {
            LOG.warnv("Could not create CloudWatch log stream {0}/{1}: {2}", logGroup, logStream, e.getMessage());
        }
    }

    /**
     * Generates a date-prefixed log stream name in the standard AWS format.
     *
     * @param suffix the suffix to append (e.g., "[$LATEST]abc123" or "containerId")
     * @return log stream name like "2024/01/15/suffix"
     */
    public String generateLogStreamName(String suffix) {
        return LOG_STREAM_DATE_FMT.format(LocalDate.now()) + "/" + suffix;
    }

    public void streamToCloudWatchLogs(String logGroup, String logStream, String region, String line) {
        forwardToCloudWatchLogs(null, logGroup, logStream, region, line);
    }

    public void streamToCloudWatchLogsForAccount(
            String accountId, String logGroup, String logStream, String region, String line) {
        forwardToCloudWatchLogs(accountId, logGroup, logStream, region, line);
    }

    private void forwardToCloudWatchLogs(
            String accountId, String logGroup, String logStream, String region, String line) {
        ContainerLogSink.Event event = new ContainerLogSink.Event(System.currentTimeMillis(), line);
        forwardToCloudWatchLogs(accountId, logGroup, logStream, region, List.of(event));
    }

    private void forwardToCloudWatchLogs(
            String accountId, String logGroup, String logStream, String region, List<ContainerLogSink.Event> events) {
        try {
            logSink.putEvents(accountId, logGroup, logStream, events, region);
        } catch (Exception e) {
            LOG.debugv("Could not forward log lines to CloudWatch Logs: {0}", e.getMessage());
        }
    }

    /**
     * Docker frame callback that reassembles multiplexed stdout/stderr frames into newline-delimited
     * lines and forwards each, with the stream it came from, to {@code lineConsumer}. One logical line can
     * span several frames and one frame can carry several lines, so bytes are buffered per stream and
     * emitted one line at a time (matching real AWS Lambda).
     */
    static final class LogReassemblyCallback extends ResultCallback.Adapter<Frame> {

        // The idle core thread must time out. A permanent thread would keep executing-class
        // references alive and pin the whole application classloader after shutdown, which
        // accumulates across the many app restarts of a profile-switching test run.
        private static final ScheduledExecutorService CLOSE_DRAIN_SCHEDULER = closeDrainScheduler();

        private static ScheduledExecutorService closeDrainScheduler() {
            ScheduledThreadPoolExecutor scheduler = new ScheduledThreadPoolExecutor(1, runnable -> {
                Thread thread = new Thread(runnable, "floci-container-log-close");
                thread.setDaemon(true);
                return thread;
            });
            scheduler.setKeepAliveTime(5, TimeUnit.SECONDS);
            scheduler.allowCoreThreadTimeOut(true);
            return scheduler;
        }
        private static final long DEFAULT_CLOSE_GRACE_MILLIS = 2_000;

        private final Map<StreamType, LogLineBuffer> buffers = new EnumMap<>(StreamType.class);
        private final Map<StreamType, Long> tailSequences = new EnumMap<>(StreamType.class);
        private final Deque<PendingLine> pendingLines = new ArrayDeque<>();
        private final Object emissionLock = new Object();
        // A fair write lock makes fallback finalization wait for callbacks already in progress, then blocks
        // any later callback until the transport has been closed and the final tail has been flushed.
        private final ReentrantReadWriteLock callbackGate = new ReentrantReadWriteLock(true);
        private final BiConsumer<StreamType, String> lineConsumer;
        // Runs once the lines pending at a time have all gone to lineConsumer, on the thread that emitted them, which
        // is still the only one emitting; a consumer that gathers lines sends them on from here.
        private final Runnable drained;
        /** Runs when Docker ends the stream, once its last line went to {@code lineConsumer}. */
        private final Runnable ended;
        private final long closeGraceMillis;
        // Guarded by 'buffers'. Set only by the Docker transport terminal callback; afterwards onNext
        // refuses to append, so nothing is ever buffered past the final flush.
        private boolean terminated;
        // Guarded by 'buffers'. The most recent callback with an unfinished tail gets the largest value.
        private long nextTailSequence;
        // Guarded by 'buffers'. Cancels when Docker supplies its terminal callback before the fallback.
        private ScheduledFuture<?> fallbackFinalization;
        // Guarded by 'emissionLock'. Exactly one caller drains pendingLines at a time, preserving Docker
        // callback order even when a terminal callback and onNext run on different threads.
        private boolean emitting;

        LogReassemblyCallback(Consumer<String> lineConsumer) {
            this(lineConsumer, DEFAULT_CLOSE_GRACE_MILLIS);
        }

        LogReassemblyCallback(Consumer<String> lineConsumer, long closeGraceMillis) {
            this(closeGraceMillis, (stream, line) -> lineConsumer.accept(line));
        }

        LogReassemblyCallback(long closeGraceMillis, BiConsumer<StreamType, String> lineConsumer) {
            this(closeGraceMillis, lineConsumer, () -> { });
        }

        LogReassemblyCallback(long closeGraceMillis, BiConsumer<StreamType, String> lineConsumer, Runnable drained) {
            this(closeGraceMillis, lineConsumer, drained, () -> { });
        }

        LogReassemblyCallback(long closeGraceMillis, BiConsumer<StreamType, String> lineConsumer, Runnable drained,
                              Runnable ended) {
            this.lineConsumer = lineConsumer;
            this.drained = drained;
            this.ended = ended;
            this.closeGraceMillis = closeGraceMillis;
        }

        @Override
        public void onNext(Frame frame) {
            callbackGate.readLock().lock();
            try {
                boolean emit;
                synchronized (emissionLock) {
                    synchronized (buffers) {
                        if (terminated) {
                            return; // the final drain has run; never append into a buffer that won't be flushed
                        }
                        LogLineBuffer buffer = buffers.computeIfAbsent(frame.getStreamType(), t -> new LogLineBuffer());
                        for (String line : buffer.append(frame.getPayload())) {
                            pendingLines.addLast(new PendingLine(frame.getStreamType(), line));
                        }
                        if (buffer.hasPendingBytes()) {
                            tailSequences.put(frame.getStreamType(), nextTailSequence++);
                        } else {
                            tailSequences.remove(frame.getStreamType());
                        }
                    }
                    emit = startEmissionIfNeeded();
                }
                if (emit) {
                    emitPendingLines();
                }
            } finally {
                callbackGate.readLock().unlock();
            }
        }

        @Override
        public void onComplete() {
            callbackGate.readLock().lock();
            try {
                flush();
                super.onComplete();
                ended.run();
            } finally {
                callbackGate.readLock().unlock();
            }
        }

        @Override
        public void onError(Throwable throwable) {
            callbackGate.readLock().lock();
            try {
                flush();
                super.onError(throwable);
                ended.run();
            } finally {
                callbackGate.readLock().unlock();
            }
        }

        // Close after container shutdown or when an observation ends while the container still runs.
        // Give the follow-log reader a bounded chance to deliver queued frames and a terminal callback
        // without blocking the caller. If no terminal arrives, close that reader before
        // flushing so frames cannot continue after the fallback finalization boundary.
        void closeWithDrainGrace() {
            synchronized (emissionLock) {
                synchronized (buffers) {
                    if (terminated || fallbackFinalization != null) {
                        return;
                    }
                    fallbackFinalization = CLOSE_DRAIN_SCHEDULER.schedule(
                            this::closeTransportAndFlush, closeGraceMillis, TimeUnit.MILLISECONDS);
                }
            }
        }

        // Flush trailing content never terminated by a newline once Docker has signalled the definitive
        // end of its transport input.
        private void flush() {
            boolean emit;
            synchronized (emissionLock) {
                synchronized (buffers) {
                    if (terminated) {
                        return;
                    }
                    terminated = true;
                    cancelFallbackFinalization();
                    buffers.entrySet().stream()
                            .sorted(Comparator.comparingLong(entry -> tailSequences.getOrDefault(
                                    entry.getKey(), Long.MAX_VALUE)))
                            .forEach(entry -> entry.getValue().flush()
                                    .ifPresent(line -> pendingLines.addLast(new PendingLine(entry.getKey(), line))));
                    tailSequences.clear();
                }
                emit = startEmissionIfNeeded();
            }
            if (emit) {
                emitPendingLines();
            }
        }

        private void closeTransportAndFlush() {
            callbackGate.writeLock().lock();
            try {
                try {
                    super.close();
                } catch (IOException e) {
                    LOG.debugv("Could not close container log transport: {0}", e.getMessage());
                } finally {
                    flush();
                }
            } finally {
                callbackGate.writeLock().unlock();
            }
        }

        private void cancelFallbackFinalization() {
            if (fallbackFinalization != null) {
                fallbackFinalization.cancel(false);
                fallbackFinalization = null;
            }
        }

        private boolean startEmissionIfNeeded() {
            if (emitting) {
                return false;
            }
            synchronized (buffers) {
                if (pendingLines.isEmpty()) {
                    return false;
                }
            }
            emitting = true;
            return true;
        }

        private void emitPendingLines() {
            while (true) {
                PendingLine pending;
                synchronized (emissionLock) {
                    synchronized (buffers) {
                        pending = pendingLines.pollFirst();
                    }
                }
                if (pending != null) {
                    lineConsumer.accept(pending.stream(), pending.line());
                    continue;
                }
                // Still the only emitter here, so drained never runs beside lineConsumer; lines that came while it
                // ran are emitted before this emission ends.
                try {
                    drained.run();
                } catch (RuntimeException e) {
                    LOG.debugv("Could not send on a container''s log lines: {0}", e.getMessage());
                }
                synchronized (emissionLock) {
                    synchronized (buffers) {
                        if (pendingLines.isEmpty()) {
                            emitting = false;
                            return;
                        }
                    }
                }
            }
        }

        /** A reassembled line waiting to be emitted, and the stream it came from. */
        private record PendingLine(StreamType stream, String line) {
        }
    }

    /**
     * A log-stream handle for lifecycle forwarding or temporary observation. It can close after the
     * container stops or end an observation while the container continues running. Closing gives Docker
     * a bounded chance to deliver its terminal callback before a non-blocking fallback closes only the
     * log reader and finalizes any tail.
     */
    static final class ContainerLogHandle implements Closeable {

        private final LogReassemblyCallback callback;

        ContainerLogHandle(LogReassemblyCallback callback) {
            this.callback = callback;
        }

        @Override
        public void close() throws IOException {
            callback.closeWithDrainGrace();
        }
    }

    /**
     * Reassembles newline-delimited log lines from Docker multiplexed frame payloads.
     * A single logical line can be split across several frames (Docker chunks large
     * writes) and a single frame can carry several lines, so buffering bytes and
     * emitting exactly one line per {@code '\n'} avoids both splitting long lines and
     * merging short ones. Bytes are buffered and each complete line decoded as UTF-8,
     * so a multibyte character straddling a frame boundary is not corrupted.
     */
    static final class LogLineBuffer {

        /**
         * Cap on a single reconstructed line, matching CloudWatch Logs' maximum event size
         * (256 KB). A longer run with no newline is force-split at the cap, so a container
         * emitting unbounded output without a newline cannot grow the buffer until the heap
         * is exhausted. A valid UTF-8 event is split at the limit without cutting a character.
         */
        private static final int MAX_LINE_BYTES = 256 * 1024;

        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();

        /** Continuation bytes still needed to complete the character at the buffer's tail; 0 means the
         *  buffer currently ends on a UTF-8 character boundary. */
        private int pendingContinuation;

        /** Appends a frame payload and returns the complete lines it produced (possibly none). */
        List<String> append(byte[] payload) {
            int size = buffer.size();
            boolean fitsWithinLimit = payload.length <= MAX_LINE_BYTES - 3 - size;
            // A complete frame safely below the cap needs no byte-level reassembly or UTF-8 tracking.
            // Keep empty lines, including the one before a final newline, for the emitter to handle.
            if (size == 0 && payload.length > 0 && fitsWithinLimit && payload[payload.length - 1] == '\n') {
                return Arrays.asList(new String(payload, 0, payload.length - 1, StandardCharsets.UTF_8)
                        .split("\n", -1));
            }
            List<String> lines = new ArrayList<>();
            int start = 0;
            for (int i = 0; i < payload.length; i++) {
                byte b = payload[i];
                if (b == '\n') {
                    lines.add(takeLine(payload, start, i));
                    start = i + 1;
                    size = 0;
                    continue;
                }
                // Away from the cap, only the final four bytes can affect the next frame's UTF-8 state.
                if (fitsWithinLimit) {
                    if (i >= payload.length - 4) {
                        trackUtf8(b);
                    }
                    continue;
                }
                // Force-split BEFORE a character that would push the buffer past the cap, so the emitted
                // event never exceeds MAX_LINE_BYTES and a multibyte character straddling the limit starts
                // the next event whole instead of inflating this one. Only at a character boundary, and
                // only for a real character start (not a continuation byte).
                if (pendingContinuation == 0 && (b & 0xC0) != 0x80
                        && size > 0
                        && size + utf8CharLength(b) > MAX_LINE_BYTES) {
                    lines.add(takeLine(payload, start, i));
                    start = i;
                    size = 0;
                }
                size++;
                trackUtf8(b);
                if ((size >= MAX_LINE_BYTES && pendingContinuation == 0)
                        || size >= MAX_LINE_BYTES + 3) {
                    // Do not split a valid character whose continuation bytes arrive in a later frame.
                    // Malformed input may never reach a boundary, so allow at most the three continuation
                    // bytes a valid UTF-8 character could need before forcing the buffer to drain.
                    lines.add(takeLine(payload, start, i + 1));
                    start = i + 1;
                    size = 0;
                }
            }
            if (start < payload.length) {
                buffer.write(payload, start, payload.length - start);
            }
            return lines;
        }

        /** Byte length of the UTF-8 character starting with {@code b} (1 for ASCII or an invalid lead byte). */
        private static int utf8CharLength(byte b) {
            int v = b & 0xFF;
            if ((v & 0x80) == 0x00) return 1;   // 0xxxxxxx — ASCII
            if ((v & 0xE0) == 0xC0) return 2;   // 110xxxxx
            if ((v & 0xF0) == 0xE0) return 3;   // 1110xxxx
            if ((v & 0xF8) == 0xF0) return 4;   // 11110xxx
            return 1;                            // invalid lead byte
        }

        /** Returns any buffered content not yet terminated by a newline, clearing the buffer. */
        Optional<String> flush() {
            return buffer.size() == 0 ? Optional.empty() : Optional.of(takeLine());
        }

        boolean hasPendingBytes() {
            return buffer.size() > 0;
        }

        /** Updates how many UTF-8 continuation bytes are still expected after appending byte {@code b}. */
        private void trackUtf8(byte b) {
            int v = b & 0xFF;
            if ((v & 0x80) == 0x00) {          // 0xxxxxxx — ASCII, self-contained
                pendingContinuation = 0;
            } else if ((v & 0xC0) == 0x80) {   // 10xxxxxx — continuation byte
                if (pendingContinuation > 0) {
                    pendingContinuation--;
                }
                // a stray continuation (no preceding lead) leaves the tail on a boundary
            } else if ((v & 0xE0) == 0xC0) {   // 110xxxxx — 2-byte lead
                pendingContinuation = 1;
            } else if ((v & 0xF0) == 0xE0) {   // 1110xxxx — 3-byte lead
                pendingContinuation = 2;
            } else if ((v & 0xF8) == 0xF0) {   // 11110xxx — 4-byte lead
                pendingContinuation = 3;
            } else {                            // 0xF8-0xFF — invalid lead byte
                pendingContinuation = 0;
            }
        }

        private String takeLine(byte[] payload, int start, int end) {
            if (!hasPendingBytes()) {
                pendingContinuation = 0;
                return new String(payload, start, end - start, StandardCharsets.UTF_8);
            }
            buffer.write(payload, start, end - start);
            return takeLine();
        }

        private String takeLine() {
            String line = buffer.toString(StandardCharsets.UTF_8);
            buffer.reset();
            pendingContinuation = 0;
            return line;
        }
    }
}
