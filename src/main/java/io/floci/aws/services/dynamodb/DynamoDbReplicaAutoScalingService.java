package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.applicationautoscaling.ApplicationAutoScalingService;
import io.floci.aws.services.applicationautoscaling.model.PredefinedMetricSpecification;
import io.floci.aws.services.applicationautoscaling.model.ScalableTarget;
import io.floci.aws.services.applicationautoscaling.model.ScalingPolicy;
import io.floci.aws.services.applicationautoscaling.model.SuspendedState;
import io.floci.aws.services.applicationautoscaling.model.TargetTrackingConfiguration;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * DescribeTableReplicaAutoScaling and UpdateTableReplicaAutoScaling. DynamoDB keeps no auto scaling
 * settings of its own: they are Application Auto Scaling scalable targets and target tracking policies
 * on {@code table/<name>} and {@code table/<name>/index/<index>}, one set in each replica's region. So
 * the description is read from Application Auto Scaling and an update is written there, which keeps
 * these operations and that service's own APIs answering the same thing.
 *
 * <p>Write capacity is kept the same on every replica, so a table or index write update is applied in
 * every replica's region; read capacity is set per replica, so a read update applies to its region alone.
 */
@ApplicationScoped
public class DynamoDbReplicaAutoScalingService {

    static final String NAMESPACE = "dynamodb";
    static final String TABLE_READ = "dynamodb:table:ReadCapacityUnits";
    static final String TABLE_WRITE = "dynamodb:table:WriteCapacityUnits";
    static final String INDEX_READ = "dynamodb:index:ReadCapacityUnits";
    static final String INDEX_WRITE = "dynamodb:index:WriteCapacityUnits";
    static final String READ_METRIC = "DynamoDBReadCapacityUtilization";
    static final String WRITE_METRIC = "DynamoDBWriteCapacityUtilization";

    private static final String TARGET_TRACKING = "TargetTrackingScaling";
    private static final Pattern NAME_CHARS = Pattern.compile("[a-zA-Z0-9_.-]+");
    private static final String SETTINGS_UPDATE = "provisionedWriteCapacityAutoScalingUpdate";

    private final DynamoDbService dynamoDbService;
    private final ApplicationAutoScalingService autoScaling;
    private final ObjectMapper objectMapper;

    @Inject
    public DynamoDbReplicaAutoScalingService(DynamoDbService dynamoDbService,
                                             ApplicationAutoScalingService autoScaling,
                                             ObjectMapper objectMapper) {
        this.dynamoDbService = dynamoDbService;
        this.autoScaling = autoScaling;
        this.objectMapper = objectMapper;
    }

    public ObjectNode describe(JsonNode request, String region) {
        return response(table(request, region), region);
    }

    /**
     * Every change is checked, against the request and against the targets that already exist, before
     * any is applied, so a refused request leaves the settings of every replica as they were.
     */
    public ObjectNode update(JsonNode request, String region) {
        List<String> violations = new ArrayList<>();
        sizeAtLeastOne(request, "GlobalSecondaryIndexUpdates", "globalSecondaryIndexUpdates", violations);
        sizeAtLeastOne(request, "ReplicaUpdates", "replicaUpdates", violations);
        settingsViolations(request.path("ProvisionedWriteCapacityAutoScalingUpdate"), SETTINGS_UPDATE, violations);
        int position = 0;
        for (JsonNode update : request.path("GlobalSecondaryIndexUpdates")) {
            String path = "globalSecondaryIndexUpdates." + ++position + ".member";
            indexNameViolations(update.path("IndexName"), path + ".indexName", violations);
            settingsViolations(update.path("ProvisionedWriteCapacityAutoScalingUpdate"),
                    path + "." + SETTINGS_UPDATE, violations);
        }
        position = 0;
        for (JsonNode update : request.path("ReplicaUpdates")) {
            String path = "replicaUpdates." + ++position + ".member";
            if (!update.path("RegionName").isString()) {
                violations.add(SmithyValidationErrors.notNull(path + ".regionName"));
            }
            settingsViolations(update.path("ReplicaProvisionedReadCapacityAutoScalingUpdate"),
                    path + ".replicaProvisionedReadCapacityAutoScalingUpdate", violations);
            int indexPosition = 0;
            for (JsonNode indexUpdate : update.path("ReplicaGlobalSecondaryIndexUpdates")) {
                String indexPath = path + ".replicaGlobalSecondaryIndexUpdates." + ++indexPosition + ".member";
                indexNameViolations(indexUpdate.path("IndexName"), indexPath + ".indexName", violations);
                settingsViolations(indexUpdate.path("ProvisionedReadCapacityAutoScalingUpdate"),
                        indexPath + ".provisionedReadCapacityAutoScalingUpdate", violations);
            }
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }

        TableDefinition table = table(request, region);
        List<String> replicaRegions = replicaRegions(table, region);
        String tableResource = "table/" + table.getTableName();
        List<Change> changes = new ArrayList<>();
        JsonNode tableWrite = request.path("ProvisionedWriteCapacityAutoScalingUpdate");
        for (String replicaRegion : replicaRegions) {
            addChange(changes, replicaRegion, tableResource, TABLE_WRITE, WRITE_METRIC, tableWrite);
            for (JsonNode update : request.path("GlobalSecondaryIndexUpdates")) {
                addChange(changes, replicaRegion, indexResource(table, update.path("IndexName")), INDEX_WRITE,
                        WRITE_METRIC, update.path("ProvisionedWriteCapacityAutoScalingUpdate"));
            }
        }
        for (JsonNode update : request.path("ReplicaUpdates")) {
            String replicaRegion = JsonNodes.asText(update.path("RegionName"));
            if (!replicaRegions.contains(replicaRegion)) {
                // The answer UpdateTable gives for a ReplicaUpdates entry naming no replica of the table.
                throw new AwsException("ValidationException", "Replica " + replicaRegion + " does not exist", 400);
            }
            addChange(changes, replicaRegion, tableResource, TABLE_READ, READ_METRIC,
                    update.path("ReplicaProvisionedReadCapacityAutoScalingUpdate"));
            for (JsonNode indexUpdate : update.path("ReplicaGlobalSecondaryIndexUpdates")) {
                addChange(changes, replicaRegion, indexResource(table, indexUpdate.path("IndexName")), INDEX_READ,
                        READ_METRIC, indexUpdate.path("ProvisionedReadCapacityAutoScalingUpdate"));
            }
        }
        for (Change change : changes) {
            change.requireAcceptable();
        }
        for (Change change : changes) {
            apply(change);
        }
        return response(table, region);
    }

    private TableDefinition table(JsonNode request, String region) {
        JsonNode name = request.path("TableName");
        if (name.isMissingNode() || name.isNull()) {
            throw new AwsException("ValidationException",
                    "The parameter 'TableName' is required but was not present in the request", 400);
        }
        // As given: describeTable resolves an ARN itself and refuses one naming another account.
        return dynamoDbService.describeTable(JsonNodes.asText(name), region);
    }

    /**
     * The regions holding a replica, in name order as AWS lists them: a global table's home region and
     * the replicas it tracks. A table with no replicas is its own single replica, in the region it is in.
     */
    static List<String> replicaRegions(TableDefinition table, String region) {
        TreeSet<String> regions = new TreeSet<>();
        if (table.getReplicaRegions() != null) {
            regions.addAll(table.getReplicaRegions());
        }
        if (table.getGlobalTableHomeRegion() != null) {
            regions.add(table.getGlobalTableHomeRegion());
        }
        if (regions.isEmpty()) {
            regions.add(region);
        }
        return List.copyOf(regions);
    }

    private static String indexResource(TableDefinition table, JsonNode indexName) {
        String name = JsonNodes.asText(indexName);
        GlobalSecondaryIndex gsi = table.findGsi(name)
                .orElseThrow(() -> DynamoDbService.missingGsi(name, table.getTableName()));
        return indexResourceId(table.getTableName(), gsi.getIndexName());
    }

    private static String indexResourceId(String tableName, String indexName) {
        return "table/" + tableName + "/index/" + indexName;
    }

    private void addChange(List<Change> changes, String region, String resourceId, String dimension,
                           String metric, JsonNode update) {
        if (update.isObject()) {
            changes.add(new Change(region, resourceId, dimension, metric, update,
                    target(resourceId, dimension, region).orElse(null)));
        }
    }

    private void apply(Change change) {
        JsonNode update = change.update();
        SuspendedState suspended = null;
        Boolean disabled = flag(update.path("AutoScalingDisabled"));
        if (disabled != null) {
            suspended = new SuspendedState();
            suspended.setDynamicScalingInSuspended(disabled);
            suspended.setDynamicScalingOutSuspended(disabled);
            suspended.setScheduledScalingSuspended(change.existing() != null
                    && change.existing().getSuspendedState().isScheduledScalingSuspended());
        }
        autoScaling.registerScalableTarget(NAMESPACE, change.resourceId(), change.dimension(),
                units(update.path("MinimumUnits")), units(update.path("MaximumUnits")),
                JsonNodes.asText(update.path("AutoScalingRoleArn"), null), suspended, null, change.region());

        JsonNode policy = update.path("ScalingPolicyUpdate");
        if (policy.isObject()) {
            JsonNode configNode = policy.path("TargetTrackingScalingPolicyConfiguration");
            PredefinedMetricSpecification metric = new PredefinedMetricSpecification();
            metric.setPredefinedMetricType(change.metric());
            TargetTrackingConfiguration config = new TargetTrackingConfiguration();
            config.setTargetValue(configNode.path("TargetValue").asDouble());
            config.setPredefinedMetricSpecification(metric);
            config.setDisableScaleIn(flag(configNode.path("DisableScaleIn")));
            if (configNode.path("ScaleInCooldown").isNumber()) {
                config.setScaleInCooldown(configNode.path("ScaleInCooldown").asInt());
            }
            if (configNode.path("ScaleOutCooldown").isNumber()) {
                config.setScaleOutCooldown(configNode.path("ScaleOutCooldown").asInt());
            }
            // The name the DynamoDB console and these APIs give the policy when none is supplied.
            String name = JsonNodes.asText(policy.path("PolicyName"), change.metric() + ":" + change.resourceId());
            autoScaling.putScalingPolicy(name, TARGET_TRACKING, NAMESPACE, change.resourceId(), change.dimension(),
                    config, null, change.region());
        }
    }

    private Optional<ScalableTarget> target(String resourceId, String dimension, String region) {
        return autoScaling.describeScalableTargets(NAMESPACE, List.of(resourceId), dimension, region)
                .stream().findFirst();
    }

    /** A boolean member, which the request check also lets through as the quoted word in any case; null if absent. */
    private static Boolean flag(JsonNode node) {
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.isString() ? Boolean.valueOf(node.asString().equalsIgnoreCase("true")) : null;
    }

    private static Integer units(JsonNode node) {
        return node.isNumber() ? (int) node.asLong() : null;
    }

    private ObjectNode response(TableDefinition table, String region) {
        String tableResource = "table/" + table.getTableName();
        ObjectNode description = objectMapper.createObjectNode();
        description.put("TableName", table.getTableName());
        description.put("TableStatus", table.getTableStatus());
        ArrayNode replicas = description.putArray("Replicas");
        for (String replicaRegion : replicaRegions(table, region)) {
            ObjectNode replica = replicas.addObject();
            replica.put("RegionName", replicaRegion);
            ArrayNode indexes = replica.putArray("GlobalSecondaryIndexes");
            if (table.getGlobalSecondaryIndexes() != null) {
                for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                    String indexResource = indexResourceId(table.getTableName(), gsi.getIndexName());
                    ObjectNode index = indexes.addObject();
                    index.put("IndexName", gsi.getIndexName());
                    index.put("IndexStatus", gsi.getIndexStatus() != null ? gsi.getIndexStatus() : "ACTIVE");
                    putSettings(index, "ProvisionedReadCapacityAutoScalingSettings",
                            indexResource, INDEX_READ, replicaRegion);
                    putSettings(index, "ProvisionedWriteCapacityAutoScalingSettings",
                            indexResource, INDEX_WRITE, replicaRegion);
                }
            }
            putSettings(replica, "ReplicaProvisionedReadCapacityAutoScalingSettings",
                    tableResource, TABLE_READ, replicaRegion);
            putSettings(replica, "ReplicaProvisionedWriteCapacityAutoScalingSettings",
                    tableResource, TABLE_WRITE, replicaRegion);
            replica.put("ReplicaStatus", "ACTIVE");
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TableAutoScalingDescription", description);
        return response;
    }

    /** The settings of one scalable target, left out when nothing is registered for it. */
    private void putSettings(ObjectNode parent, String member, String resourceId, String dimension, String region) {
        Optional<ScalableTarget> found = target(resourceId, dimension, region);
        if (found.isEmpty()) {
            return;
        }
        ScalableTarget target = found.get();
        ObjectNode settings = parent.putObject(member);
        settings.put("MinimumUnits", target.getMinCapacity());
        settings.put("MaximumUnits", target.getMaxCapacity());
        SuspendedState suspended = target.getSuspendedState();
        if (suspended != null && suspended.isDynamicScalingInSuspended() && suspended.isDynamicScalingOutSuspended()) {
            settings.put("AutoScalingDisabled", true);
        }
        if (target.getRoleArn() != null) {
            settings.put("AutoScalingRoleArn", target.getRoleArn());
        }
        ArrayNode policies = settings.putArray("ScalingPolicies");
        for (ScalingPolicy policy : autoScaling.describeScalingPolicies(NAMESPACE, resourceId, dimension, null, region)) {
            TargetTrackingConfiguration config = policy.getTargetTrackingConfiguration();
            if (!TARGET_TRACKING.equals(policy.getPolicyType()) || config == null) {
                continue;
            }
            ObjectNode node = policies.addObject();
            node.put("PolicyName", policy.getPolicyName());
            ObjectNode configNode = node.putObject("TargetTrackingScalingPolicyConfiguration");
            if (config.getDisableScaleIn() != null) {
                configNode.put("DisableScaleIn", config.getDisableScaleIn());
            }
            if (config.getScaleInCooldown() != null) {
                configNode.put("ScaleInCooldown", config.getScaleInCooldown());
            }
            if (config.getScaleOutCooldown() != null) {
                configNode.put("ScaleOutCooldown", config.getScaleOutCooldown());
            }
            configNode.put("TargetValue", config.getTargetValue());
        }
    }

    private static void sizeAtLeastOne(JsonNode request, String member, String path, List<String> violations) {
        JsonNode list = request.path(member);
        if (list.isArray()) {
            String violation = SmithyValidationErrors.sizeOutOfRange(path, list.size(), 1, Integer.MAX_VALUE);
            if (violation != null) {
                violations.add(violation);
            }
        }
    }

    private static void indexNameViolations(JsonNode node, String path, List<String> violations) {
        if (!node.isString()) {
            return;
        }
        String name = node.asString();
        if (!NAME_CHARS.matcher(name).matches()) {
            violations.add(SmithyValidationErrors.pattern(path, name, "[a-zA-Z0-9_.-]+"));
        }
        String length = SmithyValidationErrors.lengthOutOfRange(path, name, 3, 255);
        if (length != null) {
            violations.add(length);
        }
    }

    /** The constraints the model puts on an AutoScalingSettingsUpdate. */
    private static void settingsViolations(JsonNode update, String path, List<String> violations) {
        if (!update.isObject()) {
            return;
        }
        for (String member : List.of("MinimumUnits", "MaximumUnits")) {
            JsonNode units = update.path(member);
            String unitsPath = path + "." + Character.toLowerCase(member.charAt(0)) + member.substring(1);
            if (units.isNumber() && units.asLong() < 1) {
                violations.add(SmithyValidationErrors.valueTooSmall(unitsPath, units.asString(), 1));
            } else if (units.isNumber() && units.asLong() > Integer.MAX_VALUE) {
                // Application Auto Scaling holds a capacity as a 32-bit integer.
                violations.add(SmithyValidationErrors.valueTooLarge(unitsPath, units.asString(), Integer.MAX_VALUE));
            }
        }
        JsonNode role = update.path("AutoScalingRoleArn");
        if (role.isString()) {
            String length = SmithyValidationErrors.lengthOutOfRange(path + ".autoScalingRoleArn",
                    role.asString(), 1, 1600);
            if (length != null) {
                violations.add(length);
            }
        }
        JsonNode policy = update.path("ScalingPolicyUpdate");
        if (!policy.isObject()) {
            return;
        }
        String policyPath = path + ".scalingPolicyUpdate";
        JsonNode name = policy.path("PolicyName");
        if (name.isString()) {
            String length = SmithyValidationErrors.lengthOutOfRange(policyPath + ".policyName", name.asString(), 1, 256);
            if (length != null) {
                violations.add(length);
            }
        }
        JsonNode config = policy.path("TargetTrackingScalingPolicyConfiguration");
        String configPath = policyPath + ".targetTrackingScalingPolicyConfiguration";
        if (!config.isObject()) {
            violations.add(SmithyValidationErrors.notNull(configPath));
        } else if (!config.path("TargetValue").isNumber()) {
            violations.add(SmithyValidationErrors.notNull(configPath + ".targetValue"));
        }
    }

    /** One target's settings update, with the target as it stood before the request. */
    private record Change(String region, String resourceId, String dimension, String metric, JsonNode update,
                          ScalableTarget existing) {

        /**
         * What Application Auto Scaling would refuse once the change is under way, answered as it answers: a target it
         * does not have yet needs both bounds, and a policy name must not be blank, which the model's pattern allows.
         */
        void requireAcceptable() {
            if (existing == null && !update.path("MinimumUnits").isNumber()) {
                throw new AwsException("ValidationException", "Minimum capacity must be specified", 400);
            }
            if (existing == null && !update.path("MaximumUnits").isNumber()) {
                throw new AwsException("ValidationException", "Maximum capacity must be specified", 400);
            }
            JsonNode policyName = update.path("ScalingPolicyUpdate").path("PolicyName");
            if (policyName.isString() && policyName.asString().isBlank()) {
                throw new AwsException("ValidationException", "PolicyName is required.", 400);
            }
        }
    }
}
