package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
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

import static io.floci.aws.services.dynamodb.DynamoDbLegacyWriteEntries.invalid;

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
        return response(table(request, region));
    }

    /**
     * Every change is checked, against the request and against the targets that already exist, before
     * any is applied, so a refused request leaves the settings of every replica as they were.
     */
    public ObjectNode update(JsonNode request, String region) {
        DynamoDbReplicaAutoScalingChecks.requireValid(tableName(request, region), request);
        plan(request, region).run();
        return response(table(request, region));
    }

    /** Checks an update and returns what applies it, for a caller with other changes to check first. */
    Runnable plan(JsonNode request, String region) {
        TableDefinition table = table(request, region);
        List<String> replicaRegions = replicaRegions(table);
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
                throw DynamoDbService.replicaNotFound();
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
        return () -> changes.forEach(this::apply);
    }

    private static String tableName(JsonNode request, String region) {
        return DynamoDbTableNames.resolveWithRegion(JsonNodes.asText(request.path("TableName")), region).name();
    }

    /** The global table a request names. A table without replicas is none, and DynamoDB answers as if it were missing. */
    private TableDefinition table(JsonNode request, String region) {
        String name = tableName(request, region);
        TableDefinition table;
        try {
            // As given: describeTable resolves an ARN itself and refuses one naming another account.
            table = dynamoDbService.describeTable(JsonNodes.asText(request.path("TableName")), region);
        } catch (AwsException e) {
            throw "ResourceNotFoundException".equals(e.getErrorCode()) ? missingGlobalTable(name) : e;
        }
        if (replicaRegions(table).isEmpty()) {
            throw missingGlobalTable(name);
        }
        return table;
    }

    private static AwsException missingGlobalTable(String name) {
        return new AwsException("ResourceNotFoundException",
                "Global table with name: '" + name + "' does not exist.", 400);
    }

    /** The regions holding a replica, in name order as AWS lists them: the home region and the replicas it tracks. */
    static List<String> replicaRegions(TableDefinition table) {
        TreeSet<String> regions = new TreeSet<>();
        if (table.getReplicaRegions() != null) {
            regions.addAll(table.getReplicaRegions());
        }
        if (table.getGlobalTableHomeRegion() != null) {
            regions.add(table.getGlobalTableHomeRegion());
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
        if (!update.isObject()) {
            return;
        }
        ScalableTarget existing = target(resourceId, dimension, region).orElse(null);
        // Without a target there is nothing to suspend.
        if (existing != null || !DynamoDbReplicaAutoScalingChecks.onlyDisables(update)) {
            changes.add(new Change(region, resourceId, dimension, metric, update, existing));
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
            config.setTargetValue(JsonNodes.asDouble(configNode.path("TargetValue"), 0));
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
    static Boolean flag(JsonNode node) {
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        return node.isString() ? Boolean.valueOf(node.asString().equalsIgnoreCase("true")) : null;
    }

    private static Integer units(JsonNode node) {
        return node.isNumber() ? (int) node.asLong() : null;
    }

    private ObjectNode response(TableDefinition table) {
        String tableResource = "table/" + table.getTableName();
        ObjectNode description = objectMapper.createObjectNode();
        description.put("TableName", table.getTableName());
        description.put("TableStatus", table.getTableStatus());
        ArrayNode replicas = description.putArray("Replicas");
        for (String replicaRegion : replicaRegions(table)) {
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
    void putSettings(ObjectNode parent, String member, String resourceId, String dimension, String region) {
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

    /** One target's settings update, with the target as it stood before the request. */
    private record Change(String region, String resourceId, String dimension, String metric, JsonNode update,
                          ScalableTarget existing) {

        /**
         * What Application Auto Scaling would refuse once the change is under way, answered as it answers: a target it
         * does not have yet needs both bounds, and a policy name must not be blank, which the model's pattern allows.
         */
        void requireAcceptable() {
            if (DynamoDbReplicaAutoScalingChecks.exceedsCapacityLimit(update)) {
                throw invalid(DynamoDbReplicaAutoScalingChecks.CAPACITY_LIMIT_REFUSAL);
            }
            if (existing == null) {
                ApplicationAutoScalingService.requireCapacityBounds(units(update.path("MinimumUnits")),
                        units(update.path("MaximumUnits")));
            }
            JsonNode policyName = update.path("ScalingPolicyUpdate").path("PolicyName");
            if (policyName.isString()) {
                ApplicationAutoScalingService.requirePolicyName(policyName.asString());
            }
        }
    }
}
