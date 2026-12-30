package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.Optional;
import java.util.Set;

/**
 * The members of a replication task's {@code ReplicationTaskSettings} that a run reads, with the defaults the
 * DMS User Guide gives: {@code MaxFullLoadSubTasks} 8 (at most 49) and {@code CommitRate} 10000 (at most 50000).
 * The guide gives no default for {@code TargetTablePrepMode}; {@code DROP_AND_CREATE} is what the
 * {@code CreateReplicationTask} example in the API reference reports for a task created without settings.
 *
 * @param targetSchema the schema tables are created in, or {@code null} to keep each table's source schema
 * @param lobMaxSizeKb {@code TargetMetadata.LobMaxSize}, the largest LOB a column holds in kilobytes, 32 by default
 *                     and at most 102400; 0 sets no limit of its own
 * @param controlSchema {@code ControlTablesSettings.ControlSchema}, the schema DMS keeps its own tables in on the
 *                      target, or {@code null} for the target's default schema
 * @param recoverableErrors the {@code ErrorBehavior} members on trying again after a recoverable error
 */
public record TaskSettings(String targetTablePrepMode, String targetSchema, int maxFullLoadSubTasks,
                           int commitRate, int lobMaxSizeKb, String controlSchema,
                           RecoverableErrors recoverableErrors) {

    /**
     * How often and after what pause a task tries again after a recoverable error such as a lost connection.
     *
     * @param count                  {@code RecoverableErrorCount}, the most attempts; -1, the default, leaves it to
     *                               DMS, which makes nine for a running task that lost a connection
     * @param intervalSeconds        {@code RecoverableErrorInterval}, the pause before the first attempt, 5 by default
     * @param throttling             {@code RecoverableErrorThrottling}, whether each pause is twice the one before
     * @param throttlingMaxSeconds   {@code RecoverableErrorThrottlingMax}, the longest pause of a throttled series,
     *                               1800 by default
     * @param stopAfterThrottlingMax {@code RecoverableErrorStopRetryAfterThrottlingMax}, whether the attempt after the
     *                               longest pause is the last one, true by default
     */
    public record RecoverableErrors(int count, int intervalSeconds, boolean throttling, int throttlingMaxSeconds,
                                    boolean stopAfterThrottlingMax) {

        private static final int RUNNING_TASK_ATTEMPTS = 9;

        static RecoverableErrors defaults() {
            return new RecoverableErrors(-1, 5, true, 1800, true);
        }

        /** The pause before {@code attempt}, counted from 1, or empty when the task fails instead. */
        Optional<Duration> pauseBefore(int attempt) {
            if (attempt > (count < 0 ? RUNNING_TASK_ATTEMPTS : count)) {
                return Optional.empty();
            }
            if (!throttling) {
                return Optional.of(Duration.ofSeconds(intervalSeconds));
            }
            if (stopAfterThrottlingMax && attempt > 1 && throttledSeconds(attempt - 1) >= throttlingMaxSeconds) {
                return Optional.empty();
            }
            return Optional.of(Duration.ofSeconds(throttledSeconds(attempt)));
        }

        private long throttledSeconds(int attempt) {
            long seconds = intervalSeconds;
            for (int i = 1; i < attempt && seconds > 0 && seconds < throttlingMaxSeconds; i++) {
                seconds *= 2;
            }
            return Math.min(seconds, throttlingMaxSeconds);
        }
    }

    public static final String DROP_AND_CREATE = "DROP_AND_CREATE";
    public static final String TRUNCATE_BEFORE_LOAD = "TRUNCATE_BEFORE_LOAD";
    public static final String DO_NOTHING = "DO_NOTHING";

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final Set<String> PREP_MODES = Set.of(DROP_AND_CREATE, TRUNCATE_BEFORE_LOAD, DO_NOTHING);
    private static final int DEFAULT_MAX_FULL_LOAD_SUB_TASKS = 8;
    private static final int MAX_FULL_LOAD_SUB_TASKS = 49;
    private static final int DEFAULT_COMMIT_RATE = 10_000;
    private static final int MAX_COMMIT_RATE = 50_000;
    private static final int DEFAULT_LOB_MAX_SIZE_KB = 32;
    private static final int MAX_LOB_MAX_SIZE_KB = 102_400;

    public static TaskSettings defaults() {
        return new TaskSettings(DROP_AND_CREATE, null, DEFAULT_MAX_FULL_LOAD_SUB_TASKS, DEFAULT_COMMIT_RATE,
                DEFAULT_LOB_MAX_SIZE_KB, null, RecoverableErrors.defaults());
    }

    /**
     * Reads a {@code ReplicationTaskSettings} document; {@code null} or blank gives {@link #defaults()}.
     *
     * @throws IllegalArgumentException naming what is wrong, for settings a task cannot run with
     */
    public static TaskSettings parse(String document) {
        if (document == null || document.isBlank()) {
            return defaults();
        }
        JsonNode root;
        try {
            root = JSON.readTree(document);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("Replication task settings are not valid JSON.", e);
        }
        if (root == null || !root.isObject()) {
            throw new IllegalArgumentException("Replication task settings must be a JSON object.");
        }
        JsonNode fullLoad = JsonMembers.optionalObject(root, "FullLoadSettings", "ReplicationTaskSettings");
        JsonNode targetMetadata = JsonMembers.optionalObject(root, "TargetMetadata", "ReplicationTaskSettings");
        JsonNode controlTables = JsonMembers.optionalObject(root, "ControlTablesSettings", "ReplicationTaskSettings");

        String prepMode = fullLoad == null ? null
                : JsonMembers.optionalText(fullLoad, "TargetTablePrepMode", "FullLoadSettings");
        if (prepMode == null) {
            prepMode = DROP_AND_CREATE;
        } else if (!PREP_MODES.contains(prepMode)) {
            throw new IllegalArgumentException("FullLoadSettings.TargetTablePrepMode \"" + prepMode
                    + "\" must be DROP_AND_CREATE, TRUNCATE_BEFORE_LOAD or DO_NOTHING.");
        }
        String targetSchema = targetMetadata == null ? null
                : JsonMembers.optionalText(targetMetadata, "TargetSchema", "TargetMetadata");
        if (targetSchema != null && targetSchema.isEmpty()) {
            targetSchema = null;
        }
        int subTasks = fullLoad == null ? DEFAULT_MAX_FULL_LOAD_SUB_TASKS
                : JsonMembers.boundedInt(fullLoad, "MaxFullLoadSubTasks", DEFAULT_MAX_FULL_LOAD_SUB_TASKS, 1,
                        MAX_FULL_LOAD_SUB_TASKS, "FullLoadSettings");
        int commitRate = fullLoad == null ? DEFAULT_COMMIT_RATE
                : JsonMembers.boundedInt(fullLoad, "CommitRate", DEFAULT_COMMIT_RATE, 1, MAX_COMMIT_RATE,
                        "FullLoadSettings");
        int lobMaxSizeKb = targetMetadata == null ? DEFAULT_LOB_MAX_SIZE_KB
                : JsonMembers.boundedInt(targetMetadata, "LobMaxSize", DEFAULT_LOB_MAX_SIZE_KB, 0, MAX_LOB_MAX_SIZE_KB,
                        "TargetMetadata");
        String controlSchema = controlTables == null ? null
                : JsonMembers.optionalText(controlTables, "ControlSchema", "ControlTablesSettings");
        if (controlSchema != null && controlSchema.isEmpty()) {
            controlSchema = null;
        }
        return new TaskSettings(prepMode, targetSchema, subTasks, commitRate, lobMaxSizeKb, controlSchema,
                recoverableErrors(root));
    }

    private static RecoverableErrors recoverableErrors(JsonNode root) {
        RecoverableErrors defaults = RecoverableErrors.defaults();
        String owner = "ErrorBehavior";
        JsonNode errors = JsonMembers.optionalObject(root, owner, "ReplicationTaskSettings");
        if (errors == null) {
            return defaults;
        }
        return new RecoverableErrors(
                JsonMembers.boundedInt(errors, "RecoverableErrorCount", defaults.count(), -1, Integer.MAX_VALUE, owner),
                JsonMembers.boundedInt(errors, "RecoverableErrorInterval", defaults.intervalSeconds(), 0,
                        Integer.MAX_VALUE, owner),
                JsonMembers.optionalBoolean(errors, "RecoverableErrorThrottling", defaults.throttling(), owner),
                JsonMembers.boundedInt(errors, "RecoverableErrorThrottlingMax", defaults.throttlingMaxSeconds(), 0,
                        Integer.MAX_VALUE, owner),
                JsonMembers.optionalBoolean(errors, "RecoverableErrorStopRetryAfterThrottlingMax",
                        defaults.stopAfterThrottlingMax(), owner));
    }
}
