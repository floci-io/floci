package io.floci.aws.services.dms.migration;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

/**
 * The members of a replication task's {@code ReplicationTaskSettings} that a full load reads, with the defaults the
 * DMS User Guide gives: {@code MaxFullLoadSubTasks} 8 (at most 49) and {@code CommitRate} 10000 (at most 50000).
 * The guide gives no default for {@code TargetTablePrepMode}; {@code DROP_AND_CREATE} is what the
 * {@code CreateReplicationTask} example in the API reference reports for a task created without settings.
 *
 * @param targetSchema the schema tables are created in, or {@code null} to keep each table's source schema
 * @param lobMaxSizeKb {@code TargetMetadata.LobMaxSize}, the largest LOB a column holds in kilobytes, 32 by default
 *                     and at most 102400; 0 sets no limit of its own
 * @param controlSchema {@code ControlTablesSettings.ControlSchema}, the schema DMS keeps its own tables in on the
 *                      target, or {@code null} for the target's default schema
 */
public record TaskSettings(String targetTablePrepMode, String targetSchema, int maxFullLoadSubTasks,
                           int commitRate, int lobMaxSizeKb, String controlSchema) {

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
                DEFAULT_LOB_MAX_SIZE_KB, null);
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
        return new TaskSettings(prepMode, targetSchema, subTasks, commitRate, lobMaxSizeKb, controlSchema);
    }
}
