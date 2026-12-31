package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.regex.Pattern;

/**
 * The settings of apps and environments: what each has from the start and what a request changes. The defaults of an
 * environment are those AWS answered in the checks of aws/aws-emulator-evaluation-suite; which environment delivers
 * access logs, and what a connected repository starts, is in the AWS Amplify User Guide.
 */
final class Gen3Settings {

    static final String PRODUCTION = "PRODUCTION";
    static final String PREVIEW = "PREVIEW";
    static final String CUSTOM = "CUSTOM";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DEFAULT_MIGRATIONS_DIRECTORY = "migrations";

    /** What an app or environment is named in the ARNs of AWS's model ({@code BranchArn}). */
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9]([a-zA-Z0-9_-]*[a-zA-Z0-9])?");

    private Gen3Settings() {
    }

    static void checkName(String kind, String name) {
        if (!NAME.matcher(name).matches()) {
            throw invalid("The " + kind + " name '" + name + "' can have only letters, digits, hyphens and"
                    + " underscores, and starts and ends with a letter or digit.");
        }
    }

    static ObjectNode ofNewApp(JsonNode request) {
        ObjectNode settings = MAPPER.createObjectNode();
        updateApp(settings, request);
        return settings;
    }

    /** Applies the members of an {@code UpdateApp} request to {@code settings}. */
    static void updateApp(ObjectNode settings, JsonNode request) {
        JsonNode source = request.path("SourceConfig");
        if (source.has("NoSource")) {
            settings.remove("SourceConfig");
        } else if (source.isObject()) {
            ObjectNode stored = source.deepCopy().asObject();
            // It only sets what the first two environments track.
            stored.forEach(repository -> repository.asObject().remove("ProductionBranch"));
            settings.set("SourceConfig", stored);
        }
        if (request.path("Web").path("BuildConfig").isObject()) {
            merge(settings.withObject("Web"), request.get("Web"));
        }
        if (request.path("Backend").isObject()) {
            String directory = request.get("Backend").path("MigrationsDirectory").stringValue(null);
            ObjectNode backend = settings.withObject("Backend");
            if (directory != null && !directory.isEmpty()) {
                backend.put("MigrationsDirectory", directory);
            } else if (directory != null || !backend.has("MigrationsDirectory")) {
                backend.put("MigrationsDirectory", DEFAULT_MIGRATIONS_DIRECTORY);
            }
        }
    }

    /** The settings of a new environment with no source, network or backend settings of its own yet. */
    static ObjectNode ofNewEnvironment(String type, String roleArn, String permissionMode) {
        ObjectNode settings = MAPPER.createObjectNode();
        settings.put("EnvironmentRoleArn", roleArn);
        settings.put("EnvironmentRolePermissionMode", permissionMode == null ? "SCOPED" : permissionMode);
        settings.putObject("GradualRolloutConfig").putObject("PresetConfig").put("Preset", Gen3Rollouts.ALL_AT_ONCE);
        settings.putObject("NetworkConfig");
        ObjectNode web = settings.putObject("Web");
        ObjectNode logs = web.putObject("AccessLogConfig");
        boolean production = PRODUCTION.equals(type);
        logs.putObject("CloudWatchLogsConfig").put("Status", production ? "ENABLED" : "DISABLED")
                .put("SamplingRate", production ? 5 : 0);
        logs.putObject("S3Config").put("Status", "DISABLED").put("SamplingRate", 0);
        web.putObject("EnvironmentAliasConfig").put("RoutingMode", "AUTO_ROUTE_TO_LATEST");
        web.putObject("SkewProtectionConfig").put("Status", "ENABLED").put("CookieMaxAgeSeconds", 86400);
        return settings;
    }

    /** Applies the members of a {@code CreateEnvironment} or {@code UpdateEnvironment} request to {@code settings}. */
    static void updateEnvironment(ObjectNode settings, JsonNode request, ObjectNode appSettings) {
        for (String member : new String[] {"EnvironmentRoleArn", "EnvironmentRolePermissionMode",
                "GradualRolloutConfig", "WafLogConfigs"}) {
            if (request.hasNonNull(member)) {
                settings.set(member, request.get(member).deepCopy());
            }
        }
        if (request.path("Web").isObject()) {
            merge(settings.withObject("Web"), request.get("Web"));
        }
        for (Map.Entry<String, JsonNode> connector : request.path("NetworkConfig").properties()) {
            if (connector.getValue().isNull()) {
                continue;
            }
            if (connector.getValue().stringValue().isEmpty()) {
                settings.withObject("NetworkConfig").remove(connector.getKey());
            } else {
                settings.withObject("NetworkConfig").set(connector.getKey(), connector.getValue());
            }
        }
        updateSource(settings, request.path("SourceConfig"), appSettings);
        updateBackend(settings, request.path("Backend"), appSettings);
        if (appSettings.has("Backend")) {
            refuseForks(null, settings);
        }
    }

    /**
     * Refuses pull requests from forks beside a backend, which their code would run against (Amplify User Guide,
     * "Security of pull requests from forks").
     *
     * @param name the environment that has the settings, or null for the one of the request
     */
    static void refuseForks(String name, JsonNode settings) {
        if (JsonNodes.asTexts(settings.path("SourceConfig").path("GitSource").path("DeploymentTriggerEvents"))
                .contains("FORK_PULL_REQUEST")) {
            throw invalid((name == null ? "An environment" : "Environment '" + name + "'") + " of an app with a "
                    + "backend cannot deploy pull requests from forks. Turn off FORK_PULL_REQUEST first.");
        }
    }

    static String preset(JsonNode settings) {
        return settings.path("GradualRolloutConfig").path("PresetConfig").path("Preset")
                .stringValue(Gen3Rollouts.ALL_AT_ONCE);
    }

    /** Refuses a gradual rollout for the preview environment (Amplify User Guide, "Gradual deployments"). */
    static void checkRollout(String environmentType, String preset) {
        if (PREVIEW.equals(environmentType) && !Gen3Rollouts.ALL_AT_ONCE.equals(preset)) {
            throw invalid("Gradual rollouts are not supported on the preview environment.");
        }
    }

    private static void updateSource(ObjectNode settings, JsonNode source, ObjectNode appSettings) {
        if (source.has("NoSource")) {
            settings.remove("SourceConfig");
        }
        JsonNode git = source.path("GitSource");
        if (!git.isObject()) {
            return;
        }
        if (!appSettings.has("SourceConfig")) {
            throw invalid("Connect the app to a repository before you set the branches of an environment.");
        }
        JsonNode events = git.has("DeploymentTriggerEvents") ? git.get("DeploymentTriggerEvents")
                : settings.path("SourceConfig").path("GitSource").path("DeploymentTriggerEvents");
        track(settings, git.get("BranchMatchPatterns"),
                events.isArray() ? events : MAPPER.createArrayNode().add("PUSH"));
    }

    private static void updateBackend(ObjectNode settings, JsonNode backend, ObjectNode appSettings) {
        if (!backend.isObject()) {
            return;
        }
        JsonNode logs = backend.path("DatabaseLogConfig");
        boolean onlyTurnsOff = !backend.has("Auth") && !backend.has("Database")
                && logs.valueStream().allMatch(target -> "DISABLED".equals(target.path("Status").stringValue("")));
        if (!appSettings.has("Backend")) {
            if (onlyTurnsOff) {
                return;
            }
            throw invalid("The backend settings of an environment need an app with a backend.");
        }
        ObjectNode stored = settings.withObject("Backend");
        if (backend.hasNonNull("Auth")) {
            stored.set("Auth", backend.get("Auth"));
        }
        if (backend.hasNonNull("Database")) {
            stored.set("Database", backend.get("Database").deepCopy());
        }
        if (logs.isObject()) {
            merge(stored.withObject("DatabaseLogConfig"), logs);
        }
    }

    /** What {@code CreateApp} makes the first two environments track of the app's {@code repository}. */
    static void trackRepository(ObjectNode settings, String type, String productionBranch, boolean backend) {
        ArrayNode patterns = MAPPER.createArrayNode();
        ArrayNode events = MAPPER.createArrayNode().add("PUSH");
        if (PRODUCTION.equals(type)) {
            patterns.add(productionBranch);
        } else {
            patterns.add("*").add("!" + productionBranch);
            events.add("PULL_REQUEST");
            if (!backend) {
                events.add("FORK_PULL_REQUEST");
            }
        }
        track(settings, patterns, events);
    }

    private static void track(ObjectNode settings, JsonNode patterns, JsonNode events) {
        ObjectNode git = MAPPER.createObjectNode();
        git.set("BranchMatchPatterns", patterns.deepCopy());
        git.set("DeploymentTriggerEvents", events.deepCopy());
        settings.putObject("SourceConfig").set("GitSource", git);
    }

    /** Whether access logs go to CloudWatch Logs; the environment has a log group then. */
    static boolean deliversToCloudWatch(ObjectNode settings) {
        return delivers(settings.path("Web").path("AccessLogConfig").path("CloudWatchLogsConfig"));
    }

    /** Whether access logs go to a destination with this {@code config}. */
    static boolean delivers(JsonNode config) {
        return "ENABLED".equals(config.path("Status").stringValue(""));
    }

    static void putAccessLogGroup(ObjectNode settings, String logGroupArn) {
        settings.withObject("Web").withObject("AccessLogConfig").withObject("CloudWatchLogsConfig")
                .put("LogGroupArn", logGroupArn);
    }

    /** Sets each member {@code changes} has, member by member inside the structures both have. */
    private static void merge(ObjectNode stored, JsonNode changes) {
        for (Map.Entry<String, JsonNode> change : changes.properties()) {
            JsonNode value = change.getValue();
            if (value.isNull()) {
                continue;
            }
            if (value.isObject() && stored.path(change.getKey()).isObject()) {
                merge(stored.get(change.getKey()).asObject(), value);
            } else {
                stored.set(change.getKey(), value.deepCopy());
            }
        }
    }

    static AwsException invalid(String message) {
        return new AwsException(AmplifyGen3RequestShapes.INVALID, message, 400);
    }
}
