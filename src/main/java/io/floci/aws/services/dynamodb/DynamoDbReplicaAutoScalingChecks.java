package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static io.floci.aws.services.dynamodb.DynamoDbLegacyWriteEntries.invalid;
import static io.floci.aws.services.dynamodb.NativeDynamoDbJsonHandler.decapitalize;

/** The checks UpdateTableReplicaAutoScaling runs on a request before it looks for the table. */
final class DynamoDbReplicaAutoScalingChecks {

    private static final String WRITE = "ProvisionedWriteCapacityAutoScalingUpdate";
    private static final String READ = "ProvisionedReadCapacityAutoScalingUpdate";
    private static final String REPLICA_READ = "ReplicaProvisionedReadCapacityAutoScalingUpdate";
    private static final String INDEXES = "GlobalSecondaryIndexUpdates";
    private static final String REPLICAS = "ReplicaUpdates";
    private static final String REPLICA_INDEXES = "ReplicaGlobalSecondaryIndexUpdates";

    // The order in which DynamoDB names them.
    private static final List<String> SETTINGS = List.of("MaximumUnits", "ScalingPolicyUpdate", "MinimumUnits");
    private static final String NOTHING_GIVEN = " because at least one update parameter must be specified";

    static final String CAPACITY_LIMIT_REFUSAL =
            "Parameters 'MinimumUnits' and 'MaximumUnits' must not exceed 2147483647.";

    private static final int MAX_VIOLATIONS = 10;

    private static final Pattern POLICY_NAME = Pattern.compile("\\p{Print}+");
    private static final Pattern ROLE_ARN = Pattern.compile(
            "[\\u0020-\\uD7FF\\uE000-\\uFFFD\\uD800\\uDC00-\\uDBFF\\uDFFF\\r\\n\\t]*");

    private final String tableName;

    private DynamoDbReplicaAutoScalingChecks(String tableName) {
        this.tableName = tableName;
    }

    static void requireValid(String tableName, JsonNode request) {
        requireModelConstraints(request);
        DynamoDbReplicaAutoScalingChecks checks = new DynamoDbReplicaAutoScalingChecks(tableName);
        checks.requireValidMembers(request);
        checks.requireAnyUpdate(request);
    }

    private static void requireModelConstraints(JsonNode request) {
        List<String> violations = new ArrayList<>();
        sizeViolation(request, INDEXES, violations);
        indexViolations(request, INDEXES, WRITE, "", violations);
        sizeViolation(request, REPLICAS, violations);
        int position = 0;
        for (JsonNode replica : request.path(REPLICAS)) {
            String path = "replicaUpdates." + ++position + ".member.";
            if (replica.isNull()) {
                continue;
            }
            indexViolations(replica, REPLICA_INDEXES, READ, path, violations);
            if (!replica.hasNonNull("RegionName")) {
                violations.add(SmithyValidationErrors.notNull(path + "regionName"));
            }
            settingsViolations(replica.path(REPLICA_READ), path + decapitalize(REPLICA_READ), violations);
        }
        settingsViolations(request.path(WRITE), decapitalize(WRITE), violations);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(reported(violations));
        }
    }

    /** DynamoDB stops at the member that brings the tenth violation, after all violations of that member. */
    private static List<String> reported(List<String> violations) {
        int end = Math.min(violations.size(), MAX_VIOLATIONS);
        while (end < violations.size() && path(violations.get(end)).equals(path(violations.get(end - 1)))) {
            end++;
        }
        return violations.subList(0, end);
    }

    private static String path(String violation) {
        return violation.substring(violation.lastIndexOf(" at '"), violation.lastIndexOf(" failed to satisfy"));
    }

    private static void indexViolations(JsonNode parent, String member, String settings, String parentPath,
                                       List<String> violations) {
        int position = 0;
        for (JsonNode index : parent.path(member)) {
            String path = parentPath + decapitalize(member) + "." + ++position + ".member.";
            settingsViolations(index.path(settings), path + decapitalize(settings), violations);
            if (index.path("IndexName").isString()) {
                violations.addAll(DynamoDbTableNames.nameViolations(
                        JsonNodes.asText(index.get("IndexName")), path + "indexName"));
            }
        }
    }

    private static void sizeViolation(JsonNode request, String member, List<String> violations) {
        JsonNode list = request.path(member);
        if (list.isArray() && list.isEmpty()) {
            violations.add(SmithyValidationErrors.lengthTooShort(decapitalize(member), "[]", 1));
        }
    }

    /** The constraints the model puts on an AutoScalingSettingsUpdate. */
    static void settingsViolations(JsonNode update, String path, List<String> violations) {
        JsonNode policy = update.path("ScalingPolicyUpdate");
        if (policy.isObject()) {
            String policyPath = path + ".scalingPolicyUpdate";
            JsonNode config = policy.path("TargetTrackingScalingPolicyConfiguration");
            String configPath = policyPath + ".targetTrackingScalingPolicyConfiguration";
            if (!config.isObject()) {
                violations.add(SmithyValidationErrors.notNull(configPath));
            } else if (!config.path("TargetValue").isNumber()) {
                violations.add(SmithyValidationErrors.notNull(configPath + ".targetValue"));
            }
            textViolations(policy.path("PolicyName"), policyPath + ".policyName", 256, POLICY_NAME,
                    violations);
        }
        textViolations(update.path("AutoScalingRoleArn"), path + ".autoScalingRoleArn", 1600, ROLE_ARN,
                violations);
        for (String member : List.of("MinimumUnits", "MaximumUnits")) {
            JsonNode units = update.path(member);
            if (units.isNumber() && units.asLong() < 1) {
                violations.add(SmithyValidationErrors.valueTooSmall(
                        path + "." + decapitalize(member), units.asString(), 1));
            }
        }
    }

    private static void textViolations(JsonNode node, String path, int maxLength, Pattern allowed,
                                       List<String> violations) {
        if (!node.isString()) {
            return;
        }
        String text = JsonNodes.asText(node);
        if (!allowed.matcher(text).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, text, allowed.pattern()));
        }
        String length = SmithyValidationErrors.lengthOutOfRange(path, text, 1, maxLength);
        if (length != null) {
            violations.add(length);
        }
    }

    private void requireValidMembers(JsonNode request) {
        requireValidIndexes(request, INDEXES, WRITE);
        requireValidSettings(request.path(WRITE));
        for (JsonNode replica : request.path(REPLICAS)) {
            requireEntry(replica, REPLICAS);
            if (JsonNodes.asText(replica.path("RegionName")).isEmpty()) {
                throw failure(": Parameter 'RegionName' is required for each entry in 'ReplicaUpdates'.");
            }
            requireValidSettings(replica.path(REPLICA_READ));
            requireValidIndexes(replica, REPLICA_INDEXES, READ);
        }
    }

    private void requireValidIndexes(JsonNode parent, String member, String settings) {
        for (JsonNode index : parent.path(member)) {
            requireEntry(index, member);
            if (!index.hasNonNull("IndexName")) {
                throw failure(": Parameter 'IndexName' is required for every entry in " + member + ".");
            }
            requireValidSettings(index.path(settings));
        }
    }

    private void requireEntry(JsonNode entry, String member) {
        if (entry.isNull()) {
            throw failure(": Parameter '" + member + "' must not contain null entries.");
        }
    }

    private void requireValidSettings(JsonNode update) {
        if (!update.isObject()) {
            return;
        }
        List<String> given = given(update);
        if (disables(update)) {
            if (!given.isEmpty()) {
                // DynamoDB leaves the colon after "name" out of this text alone.
                throw invalid("Failed to update settings for global table with name ‘" + tableName + "’: Parameters "
                        + quoted(given) + " must be left blank when disabling auto scaling.");
            }
            return;
        }
        if (exceedsCapacityLimit(update)) {
            throw failure(": " + CAPACITY_LIMIT_REFUSAL);
        }
        JsonNode policy = update.path("ScalingPolicyUpdate");
        if (JsonNodes.asText(policy.path("PolicyName")).contains("|")) {
            throw failure(": Parameter 'PolicyName' must not contain '|'.");
        }
        if (policy.isObject()) {
            requireValidTarget(JsonNodes.asDouble(
                    policy.path("TargetTrackingScalingPolicyConfiguration").path("TargetValue"), 0));
        }
        if (given.size() < SETTINGS.size()) {
            throw failure(": Parameters " + quoted(SETTINGS.stream().filter(member -> !given.contains(member)).toList())
                    + " are required unless auto scaling is being disabled.");
        }
    }

    /** Whether settings turn auto scaling off and hold nothing to register a target with. */
    static boolean onlyDisables(JsonNode update) {
        return disables(update) && given(update).isEmpty();
    }

    private static boolean disables(JsonNode update) {
        return Boolean.TRUE.equals(DynamoDbReplicaAutoScalingService.flag(update.path("AutoScalingDisabled")));
    }

    private static List<String> given(JsonNode update) {
        return SETTINGS.stream().filter(update::hasNonNull).toList();
    }

    /** Application Auto Scaling holds a capacity as a 32-bit integer. */
    static boolean exceedsCapacityLimit(JsonNode update) {
        return Integer.MAX_VALUE < Math.max(
                update.path("MinimumUnits").asLong(0), update.path("MaximumUnits").asLong(0));
    }

    private void requireValidTarget(double target) {
        if (target <= 0) {
            throw failure(": Parameter 'TargetValue' must be greater than 0.");
        }
        // False for NaN too, which a CBOR request can hold.
        if (!(10 <= target && target <= 90)) {
            throw failure(": Parameter 'TargetValue' must be between 10.0 and 90.0.");
        }
    }

    /** Settings for the table let entries without any pass, and entries for indexes let replicas without any pass. */
    private void requireAnyUpdate(JsonNode request) {
        if (request.hasNonNull(WRITE)) {
            return;
        }
        if (!request.path(INDEXES).isEmpty()) {
            requireIndexSettings(request.path(INDEXES), WRITE, "");
            return;
        }
        if (request.path(REPLICAS).isEmpty()) {
            throw failure(NOTHING_GIVEN + ".");
        }
        for (JsonNode replica : request.path(REPLICAS)) {
            String region = "region: ‘" + JsonNodes.asText(replica.path("RegionName")) + "’";
            if (!replica.hasNonNull(REPLICA_READ) && replica.path(REPLICA_INDEXES).isEmpty()) {
                throw failure(NOTHING_GIVEN + " for " + region + ".");
            }
            requireIndexSettings(replica.path(REPLICA_INDEXES), READ, " in " + region);
        }
    }

    private void requireIndexSettings(JsonNode indexes, String settings, String where) {
        for (JsonNode index : indexes) {
            if (!index.hasNonNull(settings)) {
                throw failure(NOTHING_GIVEN + " for global secondary index with name: ‘"
                        + JsonNodes.asText(index.path("IndexName")) + "’" + where + ".");
            }
        }
    }

    private AwsException failure(String problem) {
        return invalid("Failed to update settings for global table with name: ‘" + tableName + "’" + problem);
    }

    private static String quoted(List<String> members) {
        return members.stream().map(member -> "'" + member + "'").collect(Collectors.joining(", "));
    }
}
