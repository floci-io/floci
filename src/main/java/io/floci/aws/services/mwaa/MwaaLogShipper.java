package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.LoggingConfiguration;
import io.floci.aws.services.mwaa.model.ModuleLoggingConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.Closeable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Sends an environment's Apache Airflow logs to its CloudWatch Logs groups, {@code airflow-<name>-<LogType>}, for each
 * log type its {@code LoggingConfiguration} enables, at the type's level and above.
 *
 * <p>Everything comes from the Airflow container's own log, whose lines {@link MwaaLogOutput} marks with where they are
 * from. The streams are named as Amazon MWAA's images name them ({@code aws/amazon-mwaa-docker-images},
 * {@code mwaa/logging}), and a line's level is read as they read it: one that names none has the level of the line
 * before it, so a traceback goes with its error.
 *
 * <p>Amazon MWAA runs the startup script and installs requirements.txt on the scheduler, the web server and each
 * worker. Floci's one container does both once, and their output goes to all three groups. No other output goes to the
 * Worker group: tasks run in the scheduler's process, with no worker beside it.
 */
@ApplicationScoped
public class MwaaLogShipper {

    private static final Logger LOG = Logger.getLogger(MwaaLogShipper.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    /** Airflow's standard format, {@code [2025-01-01 00:00:00 +0000] {module.py:123} INFO - message}. */
    private static final Pattern STANDARD_LEVEL = Pattern.compile("}\\s*(DEBUG|INFO|WARNING|ERROR|CRITICAL)\\s*[-–]");
    /** Structlog's, {@code 2026-05-06T01:00:14.610844Z [info     ] message}. */
    private static final Pattern STRUCTLOG_LEVEL = Pattern.compile("\\[(debug|info|warning|error|critical)\\s*]");

    /** How many streams an environment's follower remembers the last level of. */
    private static final int REMEMBERED_STREAMS = 1000;
    private static final int CONTAINER_HOSTNAME_LENGTH = 12;
    /** An event takes 256 KB of UTF-8, of which a {@code char} is 3 bytes at most. */
    private static final int MAX_EVENT_CHARACTERS = 80_000;
    private static final String NOT_FOUND = "ResourceNotFoundException";

    /** The log types, by the name their log group ends in. */
    enum LogType {
        DAG_PROCESSING("DAGProcessing", LoggingConfiguration::getDagProcessingLogs),
        SCHEDULER("Scheduler", LoggingConfiguration::getSchedulerLogs),
        TASK("Task", LoggingConfiguration::getTaskLogs),
        WEB_SERVER("WebServer", LoggingConfiguration::getWebserverLogs),
        WORKER("Worker", LoggingConfiguration::getWorkerLogs);

        private final String groupSuffix;
        private final Function<LoggingConfiguration, ModuleLoggingConfiguration> module;

        LogType(String groupSuffix, Function<LoggingConfiguration, ModuleLoggingConfiguration> module) {
            this.groupSuffix = groupSuffix;
            this.module = module;
        }

        String groupOf(String environmentName) {
            return "airflow-" + environmentName + "-" + groupSuffix;
        }
    }

    /** The levels {@code LogLevel} takes, least severe first. */
    private enum Level {
        DEBUG, INFO, WARNING, ERROR, CRITICAL;

        static Level of(String name, Level otherwise) {
            for (Level level : values()) {
                if (level.name().equalsIgnoreCase(name)) {
                    return level;
                }
            }
            return otherwise;
        }
    }

    private final ContainerLogStreamer streamer;
    private final ContainerLogSink sink;
    private final RegionResolver regionResolver;
    /** The enabled log types of each environment and their levels, by its ARN: a change applies to the next line. */
    private final Map<String, Map<LogType, Level>> levelsByEnvironment = new ConcurrentHashMap<>();

    @Inject
    public MwaaLogShipper(ContainerLogStreamer streamer, ContainerLogSink sink, RegionResolver regionResolver) {
        this.streamer = streamer;
        this.sink = sink;
        this.regionResolver = regionResolver;
    }

    /**
     * Applies the environment's {@code LoggingConfiguration}: "Amazon MWAA creates a log group for each Airflow logging
     * option you enable" (user guide), whose ARN the option then names. A disabled option names none, and a group it
     * had stays. A new group is encrypted with the environment's KMS key, if it has one. An option that
     * {@code previous} had enabled already keeps its group, which is not made again if it was deleted.
     */
    public void configure(Environment environment, LoggingConfiguration previous) {
        LoggingConfiguration logging = environment.getLoggingConfiguration();
        Map<LogType, Level> levels = new EnumMap<>(LogType.class);
        for (LogType type : LogType.values()) {
            ModuleLoggingConfiguration module = logging == null ? null : type.module.apply(logging);
            if (module == null) {
                continue;
            }
            if (!Boolean.TRUE.equals(module.getEnabled())) {
                module.setCloudWatchLogGroupArn(null);
                continue;
            }
            ModuleLoggingConfiguration before = previous == null ? null : type.module.apply(previous);
            boolean enabledBefore = before != null && Boolean.TRUE.equals(before.getEnabled());
            String groupArn = enabledBefore ? before.getCloudWatchLogGroupArn() : null;
            module.setCloudWatchLogGroupArn(groupArn != null ? groupArn : createGroup(environment, type));
            levels.put(type, Level.of(module.getLogLevel(), Level.INFO));
        }
        levelsByEnvironment.put(environment.getArn(), levels);
    }

    private String createGroup(Environment environment, LogType type) {
        String group = type.groupOf(environment.getName());
        String account = MwaaEnvironmentManager.environmentAccount(environment);
        String region = regionResolver.regionOf(environment.getArn());
        sink.ensureGroup(account, group, MwaaKmsKey.arnOf(environment), region);
        return AwsArnUtils.Arn.of("logs", region, account, "log-group:" + group + ":*").toString();
    }

    /** Whether a log type is enabled at {@code DEBUG}, which Airflow only logs when told to. */
    static boolean wantsDebug(Environment environment) {
        LoggingConfiguration logging = environment.getLoggingConfiguration();
        if (logging == null) {
            return false;
        }
        for (LogType type : LogType.values()) {
            ModuleLoggingConfiguration module = type.module.apply(logging);
            if (module != null && Boolean.TRUE.equals(module.getEnabled())
                    && Level.of(module.getLogLevel(), Level.INFO) == Level.DEBUG) {
                return true;
            }
        }
        return false;
    }

    /** Sends on what the environment's new Airflow container logs, from its first line, until the handle is closed. */
    Closeable follow(Environment environment, String containerId) {
        configure(environment, environment.getLoggingConfiguration());
        return streamer.observePolled(containerId, new Follower(environment, containerId, null)::accept);
    }

    /**
     * Like {@link #follow}, for a container that outlived Floci: from {@code since} on, as what it logged before may
     * have been sent already. {@code step} is what its unmarked lines were from then.
     */
    Closeable followSince(Environment environment, String containerId, Instant since, String step) {
        configure(environment, environment.getLoggingConfiguration());
        return streamer.observePolledSince(containerId, new Follower(environment, containerId, step)::accept, since);
    }

    /** Sends the output of requirements.txt installed again in a running environment, as at its start. */
    void requirementsInstalled(Environment environment, String output) {
        Follower follower = new Follower(environment, environment.getAirflowContainerId(), MwaaLogOutput.REQUIREMENTS);
        output.lines().forEach(follower::accept);
    }

    /** Forgets a deleted environment. Its log groups stay, as on AWS. */
    public void forget(Environment environment) {
        levelsByEnvironment.remove(environment.getArn());
    }

    /** Sends the lines of one container on. One reader at a time calls it. */
    private final class Follower {
        private final String environmentArn;
        private final String environmentName;
        private final String accountId;
        private final String region;
        /** {@code <hostname>_<epoch>.log}, which ends the name of each component's stream. */
        private final String streamSuffix;
        /** The streams the latest lines are of, by log type and name. */
        private final Map<String, StreamState> streams = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<String, StreamState> eldest) {
                return size() > REMEMBERED_STREAMS;
            }
        };
        /** The parts of a log file's event so far, while more of it is to come. */
        private final StringBuilder fileMessage = new StringBuilder();
        /** What the container's unmarked lines are from. */
        private String step;

        private Follower(Environment environment, String containerId, String step) {
            this.environmentArn = environment.getArn();
            this.environmentName = environment.getName();
            this.accountId = MwaaEnvironmentManager.environmentAccount(environment);
            this.region = regionResolver.regionOf(environment.getArn());
            String hostname = containerId.substring(0, Math.min(CONTAINER_HOSTNAME_LENGTH, containerId.length()));
            this.streamSuffix = "_" + hostname + "_" + Instant.now().getEpochSecond() + ".log";
            this.step = step;
        }

        private void accept(String line) {
            try {
                route(line);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Dropped a log line of MWAA environment {0}", environmentName);
            }
        }

        private void route(String line) {
            if (line.startsWith(MwaaLogOutput.STEP_MARK)) {
                step = line.substring(MwaaLogOutput.STEP_MARK.length()).strip();
            } else if (line.startsWith(MwaaLogOutput.FILE_MARK)) {
                fileEvent(line.substring(MwaaLogOutput.FILE_MARK.length()));
            } else if (line.startsWith(MwaaLogOutput.SCHEDULER_MARK)) {
                send(LogType.SCHEDULER, "scheduler" + streamSuffix,
                        line.substring(MwaaLogOutput.SCHEDULER_MARK.length()));
            } else if (line.startsWith(MwaaLogOutput.TRIGGERER_MARK)) {
                // It has no log type of its own, and "runs alongside the scheduler" on Amazon MWAA.
                send(LogType.SCHEDULER, "triggerer" + streamSuffix,
                        line.substring(MwaaLogOutput.TRIGGERER_MARK.length()));
            } else if (line.startsWith(MwaaLogOutput.DAG_PROCESSOR_MARK)) {
                send(LogType.DAG_PROCESSING, "dag-processor-manager.log",
                        line.substring(MwaaLogOutput.DAG_PROCESSOR_MARK.length()));
            } else if (MwaaLogOutput.WEB_SERVER.equals(step)) {
                send(LogType.WEB_SERVER, "webserver" + streamSuffix, line);
            } else if (MwaaLogOutput.STARTUP_SCRIPT.equals(step)) {
                sendWhateverItsLevel("startup_script_execution", line);
            } else if (MwaaLogOutput.REQUIREMENTS.equals(step)) {
                sendWhateverItsLevel("requirements_install", line);
            }
        }

        private void fileEvent(String json) {
            JsonNode event;
            try {
                event = JSON.readTree(json);
            } catch (JacksonException e) {
                LOG.debugv("Not a log file''s event in the log of MWAA environment {0}: {1}", environmentName,
                        e.getMessage());
                return;
            }
            if (event.path("first").asBoolean()) {
                // The parts of an event whose reader stopped halfway are of no use.
                fileMessage.setLength(0);
            }
            fileMessage.append(event.path("message").asString());
            if (event.path("more").asBoolean()) {
                return;
            }
            String message = fileMessage.toString();
            fileMessage.setLength(0);
            LogType type = event.path("task").asBoolean() ? LogType.TASK : LogType.DAG_PROCESSING;
            send(type, event.path("stream").asString(), message);
        }

        private void send(LogType type, String stream, String message) {
            Level configured = levels().get(type);
            if (configured == null) {
                return;
            }
            StreamState state = stateOf(type, stream);
            state.lastLevel = levelOf(message, state.lastLevel);
            if (state.lastLevel.compareTo(configured) >= 0) {
                put(type, stream, state, message);
            }
        }

        /** "We always want to publish" these, says Amazon MWAA's logging module. */
        private void sendWhateverItsLevel(String streamPrefix, String message) {
            for (LogType type : List.of(LogType.SCHEDULER, LogType.WEB_SERVER, LogType.WORKER)) {
                if (levels().containsKey(type)) {
                    String stream = streamPrefix + streamSuffix;
                    put(type, stream, stateOf(type, stream), message);
                }
            }
        }

        private StreamState stateOf(LogType type, String stream) {
            return streams.computeIfAbsent(type + "/" + stream, ignored -> new StreamState());
        }

        private void put(LogType type, String stream, StreamState state, String message) {
            if (message.isBlank()) {
                return;
            }
            String group = type.groupOf(environmentName);
            List<ContainerLogSink.Event> events = eventsOf(message);
            if (state.created) {
                try {
                    sink.putEvents(accountId, group, stream, events, region);
                    return;
                } catch (AwsException e) {
                    if (!NOT_FOUND.equals(e.getErrorCode())) {
                        throw e;
                    }
                    // The stream was deleted: it is made again below.
                }
            }
            sink.ensureStream(accountId, group, stream, region);
            try {
                sink.putEvents(accountId, group, stream, events, region);
                state.created = true;
            } catch (AwsException e) {
                if (!NOT_FOUND.equals(e.getErrorCode())) {
                    throw e;
                }
                // The group was deleted, which Amazon MWAA does not create again either.
                state.created = false;
                LOG.debugv("Log group {0} of MWAA environment {1} does not exist", group, environmentName);
            }
        }

        /** The message as one event, or as several when it is longer than CloudWatch Logs takes. */
        private static List<ContainerLogSink.Event> eventsOf(String message) {
            long now = System.currentTimeMillis();
            List<ContainerLogSink.Event> events = new ArrayList<>();
            int start = 0;
            while (start < message.length()) {
                int end = Math.min(start + MAX_EVENT_CHARACTERS, message.length());
                if (end < message.length() && Character.isHighSurrogate(message.charAt(end - 1))) {
                    end--;
                }
                events.add(new ContainerLogSink.Event(now, message.substring(start, end)));
                start = end;
            }
            return events;
        }

        private Map<LogType, Level> levels() {
            return levelsByEnvironment.getOrDefault(environmentArn, Map.of());
        }
    }

    /** Whether a stream was created, and the level of its last line, sent or not. */
    private static final class StreamState {
        private boolean created;
        private Level lastLevel = Level.INFO;
    }

    /** The level {@code message} names, in Airflow's formats or as an Airflow 3 task's JSON, or {@code otherwise}. */
    private static Level levelOf(String message, Level otherwise) {
        if (message.startsWith("{")) {
            try {
                return Level.of(JSON.readTree(message).path("level").asString(""), otherwise);
            } catch (JacksonException expected) {
                // Not JSON after all: read as any other line.
            }
        }
        Matcher structlog = STRUCTLOG_LEVEL.matcher(message);
        if (structlog.find()) {
            return Level.of(structlog.group(1), otherwise);
        }
        Matcher standard = STANDARD_LEVEL.matcher(message);
        return standard.find() ? Level.of(standard.group(1), otherwise) : otherwise;
    }
}
