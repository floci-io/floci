package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.CapacityUnits;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputChange;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputSpec;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.TimeToLive;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.WarmUnits;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.KinesisStreamingDestination;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ProvisionedThroughput;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.CreatedServiceLinkedRoles;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::DynamoDB::Table}, {@code AWS::DynamoDB::GlobalTable} and the CDK legacy
 * global-table custom resource {@code Custom::DynamoDBReplica}.
 *
 * <p>Extracted from the former CloudFormation monolith. A global table is provisioned as a
 * plain table and then its {@code Replicas} property is reconciled against the tracked replica
 * regions: declared regions are added and dropped ones removed, so an UpdateStack that changes the
 * Replicas list converges. The deployment region is served by the table itself and is filtered out
 * rather than tracked as a replica. The replica custom resource is the
 * one the CDK legacy global table ({@code dynamodb.Table.replicationRegions}) emits per replica
 * region. Its provider Lambda only calls UpdateTable with a ReplicaUpdates Create, so that call is
 * applied directly against the DynamoDB service rather than through the async CDK Provider
 * framework, and its delete removes the replica the same way instead of invoking the handler.
 * {@code Ref} of a replica follows CDK's {@code <tableName>-<region>} format.
 *
 * <p>A table's {@code TimeToLiveSpecification} is reconciled against what DescribeTimeToLive
 * reports, so UpdateTimeToLive is called only when the setting differs. Its
 * {@code KinesisStreamSpecification} is reconciled against the table's active Kinesis streaming
 * destinations the same way. An in-place update of an {@code AWS::DynamoDB::Table} or
 * {@code AWS::DynamoDB::GlobalTable} keeps the settings it replaces, including a global table's
 * replica and witness regions, so a failed stack update can put them back.
 * {@code PointInTimeRecoverySpecification} is reconciled and restored too; a global table takes it
 * from its replica in the stack's region. A destination a {@code KinesisStreamSpecification} enables
 * has DynamoDB create the service-linked roles of the operation the generated table records the
 * property putting into force ({@link IamAuthorizedActions#stackPropertyAction}) where the account
 * has none yet, as that operation made directly does ({@link CreatedServiceLinkedRoles}).
 */
@ApplicationScoped
public class DynamoDbCfnProvisioner implements CfnResourceProvisioner {

    static final String TABLE = "AWS::DynamoDB::Table";
    static final String GLOBAL_TABLE = "AWS::DynamoDB::GlobalTable";
    static final String REPLICA = "Custom::DynamoDBReplica";

    private static final Logger LOG = Logger.getLogger(DynamoDbCfnProvisioner.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TimeToLive TIME_TO_LIVE_OFF = new TimeToLive(false, null);
    private static final ThroughputSpec NO_THROUGHPUT = new ThroughputSpec(null, null);
    private static final String PAY_PER_REQUEST = "PAY_PER_REQUEST";

    private static final String REPLICA_TABLE_NAME_ATTR = "TableName";
    private static final String REPLICA_REGION_ATTR = "__FlociDynamoDbReplicaRegion";
    private static final String REPLICA_SKIP_DELETION_ATTR = "__FlociDynamoDbReplicaSkipDeletion";
    private static final int TABLE_NAME_MAX_LENGTH = 255;
    private static final String KINESIS_STREAM_SPECIFICATION = "KinesisStreamSpecification";
    private static final String RESOURCE_POLICY = "ResourcePolicy";
    private static final String POINT_IN_TIME_RECOVERY = "PointInTimeRecoverySpecification";
    private static final String DELETION_PROTECTION = "DeletionProtectionEnabled";
    private static final String DISASSOCIATION_PROTECTION = "DisassociationProtectionEnabled";
    private static final String REGIONAL = "Regional";
    private static final Set<String> TABLE_TYPES = Set.of("GlobalTableReplica", REGIONAL);
    private static final String DISASSOCIATED = "disassociated";
    private static final String CONSISTENCY = "MultiRegionConsistency";
    private static final String STRONG = "STRONG";
    private static final Set<String> CONSISTENCY_MODES = Set.of("EVENTUAL", STRONG);
    private static final String WITNESSES = "GlobalTableWitnesses";
    /** The document this resource last attached, so a reference that now resolves differently is written again. */
    static final String APPLIED_POLICY_ATTR = "__FlociDynamoDbAppliedResourcePolicy";
    private static final String DESTINATION_ACTIVE = "ACTIVE";
    private static final int STREAM_ARN_MIN_LENGTH = 37;
    private static final int STREAM_ARN_MAX_LENGTH = 1024;

    /** One Kinesis streaming destination a table should forward to, with its timestamp precision. */
    private record KinesisDestinationSpec(String streamArn, String precision) {
    }

    /** The point-in-time recovery setting a table should have. */
    private record RecoverySpec(boolean enabled, int recoveryPeriodInDays) {
    }

    /** What a global table has outside the stack's Region. */
    private record ReplicaGroup(List<String> regions, boolean strong, String witnessRegion) {

        static ReplicaGroup of(TableDefinition table) {
            return new ReplicaGroup(List.copyOf(table.getReplicaRegions()), table.isStronglyConsistent(),
                    table.getWitnessRegion());
        }

        boolean hasSameRegions(ReplicaGroup other) {
            return Set.copyOf(regions).equals(Set.copyOf(other.regions))
                    && Objects.equals(witnessRegion, other.witnessRegion);
        }
    }

    private final DynamoDbFacade dynamoDb;
    private final CreatedServiceLinkedRoles createdRoles;

    @Inject
    public DynamoDbCfnProvisioner(DynamoDbFacade dynamoDb, CreatedServiceLinkedRoles createdRoles) {
        this.dynamoDb = dynamoDb;
        this.createdRoles = createdRoles;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TABLE, GLOBAL_TABLE, REPLICA);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case "AWS::DynamoDB::Table", "AWS::DynamoDB::GlobalTable" -> provisionTable(r, props, ctx);
            case "Custom::DynamoDBReplica" -> provisionReplica(r, props, ctx);
            default -> throw new IllegalStateException(
                    "DynamoDbCfnProvisioner received an unsupported type: " + r.getResourceType());
        }
    }

    /**
     * A replica's delete needs the table name and region recorded at create time; the physical id
     * alone only carries them in CDK's {@code <tableName>-<region>} form, which is the fallback.
     */
    @Override
    public void delete(StackResource resource, String region) {
        switch (resource.getResourceType()) {
            case "Custom::DynamoDBReplica" -> deleteReplica(resource, region);
            default -> delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case "AWS::DynamoDB::Table", "AWS::DynamoDB::GlobalTable" -> CfnDeletes.safeDelete(
                    "DynamoDB table", physicalId,
                    // Deletes get no ProvisionContext; the engine and Cloud Control run them as the stack account.
                    () -> dynamoDb.tables().deleteTable(dynamoDb.scope(region), physicalId),
                    "ResourceNotFoundException");
            // Nothing to derive from the id alone once the attributes are gone; the replica stays.
            case "Custom::DynamoDBReplica" -> LOG.warnv(
                    "No delete implemented for resource type {0}: {1} is not removed here.",
                    resourceType, physicalId);
            default -> throw new IllegalStateException(
                    "DynamoDbCfnProvisioner received an unsupported type: " + resourceType);
        }
    }

    private void provisionTable(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        // The engine's change decides whether the update replaces the table: TableName and
        // ImportSourceSpecification are create-only in the registry. A named table cannot be
        // replaced under the same name.
        boolean replaces = TABLE.equals(r.getResourceType()) && ctx.isUpdate() && ctx.priorPhysicalId() != null
                && ctx.changes(TABLE, props).requiresReplacement();
        String explicitName = ctx.resolveOptional(props, "TableName");
        // Without a replacement, an update without a TableName keeps the name generated on create
        // rather than minting another: a fresh name here created a second table on every
        // UpdateStack and re-pointed Ref at it. A replacing update gets a fresh generated name.
        String tableName = replaces && (explicitName == null || explicitName.isBlank())
                ? ctx.generatePhysicalName(r.getLogicalId(), TABLE_NAME_MAX_LENGTH, false)
                : ctx.stablePhysicalName(explicitName, r.getLogicalId(), TABLE_NAME_MAX_LENGTH, false);
        if (replaces && ctx.reusesPriorEntity(tableName)) {
            throw CfnExceptions.customNamedReplacement(tableName);
        }
        JsonNode ttlSpec = props != null ? engine.resolveNode(props.get("TimeToLiveSpecification")) : null;
        boolean ttlDeclared = ttlSpec != null && !ttlSpec.isNull();
        if (ttlDeclared) {
            CfnPropertyTypes.requireType("TimeToLiveSpecification", ttlSpec, JsonNodeType.OBJECT);
        }
        // A stack that never declared TTL leaves it alone, as AWS does, so TTL set outside the stack
        // survives an update; removing a block the previous template declared turns TTL off.
        boolean ttlManaged = ttlDeclared || ctx.previouslyDeclared("TimeToLiveSpecification");
        TimeToLive desiredTtl = ttlDeclared ? declaredTimeToLive(ttlSpec, engine) : TIME_TO_LIVE_OFF;
        JsonNode kinesisSpec = props != null ? engine.resolveNode(props.get(KINESIS_STREAM_SPECIFICATION)) : null;
        boolean kinesisDeclared = kinesisSpec != null && !kinesisSpec.isNull();
        if (kinesisDeclared) {
            CfnPropertyTypes.requireType(KINESIS_STREAM_SPECIFICATION, kinesisSpec, JsonNodeType.OBJECT);
        }
        boolean kinesisManaged = kinesisDeclared || ctx.previouslyDeclared(KINESIS_STREAM_SPECIFICATION);
        List<KinesisDestinationSpec> desiredKinesis = kinesisDeclared
                ? List.of(declaredKinesisDestination(kinesisSpec, engine))
                : List.of();

        // GlobalTable and the replica resource carry their own throughput settings, which are not read here.
        boolean plainTable = TABLE.equals(r.getResourceType());
        ReplicaGroup desiredReplicas = plainTable ? null : declaredReplicaGroup(props, ctx);
        String tableType = plainTable ? null : declaredTableType(props, desiredReplicas, ctx);
        // Likewise a global table's policy lives on each replica, so only a plain table's block is read.
        String desiredPolicy = plainTable ? declaredResourcePolicy(props, engine) : null;
        boolean policyManaged = plainTable && (desiredPolicy != null || ctx.previouslyDeclared(RESOURCE_POLICY));
        Boolean declaredProtection = plainTable ? ctx.resolveOptionalBoolean(props, DELETION_PROTECTION) : null;
        // A stack that never declared the property leaves protection alone; removing it the previous template
        // declared returns the table to the default, which is off.
        boolean protectionManaged = declaredProtection != null || plainTable && ctx.previouslyDeclared(DELETION_PROTECTION);
        boolean desiredProtection = Boolean.TRUE.equals(declaredProtection);
        JsonNode recoveryNode = recoveryNode(props, plainTable, engine, region);
        boolean recoveryManaged = recoveryNode != null || ctx.isUpdate()
                && recoveryNode(ctx.priorProperties(), plainTable, ctx.priorEngine(), region) != null;
        RecoverySpec desiredRecovery = declaredRecovery(recoveryNode, ctx);
        ThroughputSpec tableThroughput = plainTable ? declaredThroughput(props, "#", ctx) : NO_THROUGHPUT;
        Map<String, ThroughputSpec> indexThroughput = new LinkedHashMap<>();
        JsonNode sseSpec = props != null ? engine.resolveNode(props.get("SSESpecification")) : null;

        List<KeySchemaElement> keySchema = new ArrayList<>();
        List<AttributeDefinition> attrDefs = new ArrayList<>();
        List<GlobalSecondaryIndex> gsis = new ArrayList<>();
        List<LocalSecondaryIndex> lsis = new ArrayList<>();

        if (props != null && props.has("KeySchema")) {
            for (JsonNode ks : props.get("KeySchema")) {
                String attrName = engine.resolve(ks.get("AttributeName"));
                String keyType = engine.resolve(ks.get("KeyType"));
                keySchema.add(new KeySchemaElement(attrName, keyType));
            }
        }
        if (props != null && props.has("AttributeDefinitions")) {
            for (JsonNode ad : props.get("AttributeDefinitions")) {
                String attrName = engine.resolve(ad.get("AttributeName"));
                String attrType = engine.resolve(ad.get("AttributeType"));
                attrDefs.add(new AttributeDefinition(attrName, attrType));
            }
        }

        if (props != null && props.has("GlobalSecondaryIndexes")) {
            int indexPosition = 0;
            for (JsonNode gsiNode : props.get("GlobalSecondaryIndexes")) {
                String indexName = engine.resolve(gsiNode.get("IndexName"));
                List<KeySchemaElement> gsiKeySchema = new ArrayList<>();
                if (gsiNode.has("KeySchema")) {
                    for (JsonNode ks : gsiNode.get("KeySchema")) {
                        String attrName = engine.resolve(ks.get("AttributeName"));
                        String keyType = engine.resolve(ks.get("KeyType"));
                        gsiKeySchema.add(new KeySchemaElement(attrName, keyType));
                    }
                }
                String projectionType = "ALL";
                JsonNode projection = gsiNode.get("Projection");
                List<String> nonKeyAttributes = new ArrayList<>();
                if (projection != null && projection.has("ProjectionType")) {
                    projectionType = engine.resolve(projection.get("ProjectionType"));
                    JsonNode nonKeyAttrArray = projection.path("NonKeyAttributes");
                    if (!nonKeyAttrArray.isMissingNode() && nonKeyAttrArray.isArray()) {
                        for (JsonNode nonKeyAttr : nonKeyAttrArray) {
                            nonKeyAttributes.add(JsonNodes.asText(nonKeyAttr));
                        }
                    }
                }
                GlobalSecondaryIndex gsi = new GlobalSecondaryIndex(indexName, gsiKeySchema, null, projectionType,
                        nonKeyAttributes);
                if (plainTable) {
                    ThroughputSpec declared = declaredThroughput(gsiNode, "#/GlobalSecondaryIndexes/" + indexPosition, ctx);
                    if (declared.capacity() != null) {
                        gsi.setProvisionedThroughput(new ProvisionedThroughput(
                                declared.capacity().readCapacityUnits(), declared.capacity().writeCapacityUnits()));
                    }
                    if (declared.warm() != null) {
                        gsi.setWarmReadUnitsPerSecond(declared.warm().readUnitsPerSecond());
                        gsi.setWarmWriteUnitsPerSecond(declared.warm().writeUnitsPerSecond());
                    }
                    indexThroughput.put(indexName, declared);
                }
                gsis.add(gsi);
                indexPosition++;
            }
        }

        if (props != null && props.has("LocalSecondaryIndexes")) {
            for (JsonNode lsiNode : props.get("LocalSecondaryIndexes")) {
                String indexName = engine.resolve(lsiNode.get("IndexName"));
                List<KeySchemaElement> lsiKeySchema = new ArrayList<>();
                if (lsiNode.has("KeySchema")) {
                    for (JsonNode ks : lsiNode.get("KeySchema")) {
                        String attrName = engine.resolve(ks.get("AttributeName"));
                        String keyType = engine.resolve(ks.get("KeyType"));
                        lsiKeySchema.add(new KeySchemaElement(attrName, keyType));
                    }
                }
                String projectionType = "ALL";
                JsonNode projection = lsiNode.get("Projection");
                if (projection != null && projection.has("ProjectionType")) {
                    projectionType = engine.resolve(projection.get("ProjectionType"));
                }
                lsis.add(new LocalSecondaryIndex(indexName, lsiKeySchema, null, projectionType));
            }
        }

        if (keySchema.isEmpty()) {
            keySchema.add(new KeySchemaElement("id", "HASH"));
            attrDefs.add(new AttributeDefinition("id", "S"));
        }

        Scope scope = new Scope(ctx.accountId(), region);
        boolean onDemand = PAY_PER_REQUEST.equals(ctx.resolveOptional(props, "BillingMode"));
        boolean declaresCapacity = tableThroughput.capacity() != null
                || indexThroughput.values().stream().anyMatch(spec -> spec.capacity() != null);
        if (onDemand && declaresCapacity) {
            throw new AwsException("InvalidRequest",
                    "Property ProvisionedThroughput can't be used with PAY_PER_REQUEST BillingMode.", 400);
        }
        if (plainTable && !onDemand && (tableThroughput.capacity() == null
                || indexThroughput.values().stream().anyMatch(spec -> spec.capacity() == null))) {
            throw new AwsException("InvalidRequest", "Property ProvisionedThroughput cannot be empty", 400);
        }
        boolean throughputDeclared = isDeclared(tableThroughput) || indexThroughput.values().stream()
                .anyMatch(DynamoDbCfnProvisioner::isDeclared);
        TableDefinition table;
        boolean created = false;
        try {
            if (throughputDeclared) {
                table = dynamoDb.tables().createTable(scope, tableName, keySchema, attrDefs, onDemand,
                        tableThroughput, gsis, lsis);
            } else {
                table = onDemand
                        ? dynamoDb.tables().createOnDemandTable(scope, tableName, keySchema, attrDefs, gsis, lsis)
                        : dynamoDb.tables().createTable(scope, tableName, keySchema, attrDefs, null, null, gsis, lsis);
            }
            created = true;
        } catch (AwsException e) {
            if (!"ResourceInUseException".equals(e.getErrorCode())) {
                throw e;
            }
            table = dynamoDb.tables().describeTable(scope, tableName);
        }

        try {
            // CreateTable takes SSESpecification itself; applied right after it, a refused SSEType
            // still leaves no table, as the failure below deletes the one this attempt created.
            if (created && sseSpec != null && "true".equalsIgnoreCase(ctx.resolveOptional(sseSpec, "SSEEnabled"))) {
                table = dynamoDb.tables().enableServerSideEncryption(scope, tableName,
                        ctx.resolveOptional(sseSpec, "SSEType"), ctx.resolveOptional(sseSpec, "KMSMasterKeyId"));
            }
            // TTL is read when the template declares it, and on an in-place update for the rollback
            // snapshot, so UpdateTimeToLive is called only when something differs. A rename of an
            // enabled TTL attribute fails here, and the snapshot is taken here, before anything changes.
            // A table this attempt created has no prior state to snapshot; a failure deletes it instead.
            boolean inPlaceUpdate = !created && ctx.reusesPriorEntity(tableName);
            TimeToLive currentTtl = null;
            if (ttlDeclared || inPlaceUpdate) {
                currentTtl = dynamoDb.tables().timeToLive(scope, tableName);
                requireTimeToLiveChangeAllowed(currentTtl, desiredTtl);
            }
            Map<String, String> currentTags = dynamoDb.tables().listTagsOfResource(scope, table.getTableArn());
            // The policy is written when the table is new, when the update edited or removed the block, or when the
            // block resolves to another document than the one attached last (a reference to a replaced resource).
            // A policy changed outside the stack survives an update that leaves the document as it was.
            boolean policyApplies = policyManaged
                    && (created || !ctx.isUpdate() || policyEdited(ctx.changes(TABLE, props))
                    || desiredPolicy != null
                    && !desiredPolicy.equals(r.getAttributes().get(APPLIED_POLICY_ATTR)));
            if (inPlaceUpdate) {
                String priorPolicy = policyApplies
                        ? dynamoDb.tables().resourcePolicy(scope, tableName).orElse(null)
                        : null;
                snapshotBeforeUpdate(r, scope, tableName, plainTable, table, currentTags, currentTtl, kinesisManaged,
                        policyApplies, priorPolicy, recoveryManaged);
            }

            reconcileTags(scope, table.getTableArn(), currentTags,
                    parseCfnTags(props != null ? props.get("Tags") : null, engine));

            // A stack that never declared a policy leaves the table's alone; removing a block the previous
            // template declared detaches the policy it attached.
            if (policyApplies) {
                reconcileResourcePolicy(scope, tableName, desiredPolicy);
                recordAppliedPolicy(r, desiredPolicy);
            }

            if (inPlaceUpdate && plainTable) {
                JsonNode priorProperties = ctx.isUpdate() ? ctx.priorProperties() : null;
                Map<String, ThroughputSpec> changedIndexes = new LinkedHashMap<>();
                indexThroughput.forEach((indexName, spec) -> changedIndexes.put(indexName,
                        withChangedWarm(spec, priorIndex(priorProperties, indexName, ctx), ctx)));
                table = reconcileThroughput(scope, tableName, table,
                        withChangedWarm(tableThroughput, priorProperties, ctx), changedIndexes);
            }

            // A template that declares StreamSpecification wants a stream. Unlike the DynamoDB API,
            // the CloudFormation property carries no StreamEnabled flag: declaring the block IS the
            // request, so its presence alone turns the stream on. Without this the table is created
            // streamless and an event source mapping polls its ARN forever.
            //
            // Removing the block on an update is the inverse request: the stream is reconciled off,
            // or a table updated out of streaming would keep emitting records to whatever still holds
            // its ARN.
            JsonNode streamSpec = props != null ? props.path("StreamSpecification") : null;
            if (streamSpec != null && streamSpec.isObject()) {
                String viewType = streamSpec.has("StreamViewType")
                        ? engine.resolve(streamSpec.get("StreamViewType"))
                        : null;
                table = dynamoDb.tables().enableStream(scope, tableName, viewType);
            } else if (table.isStreamEnabled()) {
                table = dynamoDb.tables().disableStream(scope, tableName);
            }

            if (!plainTable && !REGIONAL.equals(tableType)) {
                table = leaveStrongGroup(scope, tableName, table, desiredReplicas);
            }

            // TimeToLiveSpecification is reconciled like the stream: declaring it enabled turns TTL on
            // for the attribute, and Enabled false or a block removed on an update turns it off.
            if (ttlManaged && currentTtl != null) {
                reconcileTimeToLive(scope, tableName, currentTtl, desiredTtl);
            }

            if (recoveryManaged) {
                table = reconcileRecovery(scope, table, tableName, desiredRecovery);
            }

            if (kinesisManaged) {
                table = reconcileKinesisDestinations(scope, r.getResourceType(), tableName, table, desiredKinesis,
                        true);
            }

            if (protectionManaged && table.isDeletionProtectionEnabled() != desiredProtection) {
                table = dynamoDb.tables().setDeletionProtection(scope, tableName, desiredProtection);
            }

            r.setPhysicalId(tableName);
            r.getAttributes().put("Arn", table.getTableArn());
            // Only the global table's registry schema declares TableId read-only; a plain table exposes
            // Arn and StreamArn alone, so publishing it there would accept a Fn::GetAtt CloudFormation
            // rejects. DescribeTable reports the same value, so Fn::GetAtt and the API agree.
            if (GLOBAL_TABLE.equals(r.getResourceType())) {
                r.getAttributes().put("TableId", table.getTableId());
                reconcileGlobalTableReplicas(r, tableName, tableType, desiredReplicas, props, ctx);
            }
            // Only a live stream has an ARN worth handing to Fn::GetAtt. Publishing one unconditionally
            // resolved to nothing on a streamless table; publishing the retained ARN of a stream that
            // has since been switched off would resolve to something no longer running. An update
            // starts from the previous attributes, so the stale entry has to be removed rather than
            // merely left unwritten.
            publishStreamArn(r, table);
            // The table the prior physical id named is deleted once the update commits, and the new
            // one is removed if the update rolls back.
            ReplacementCleanup.record(r, ctx, attributesBefore, replaces, created);
        } catch (RuntimeException failure) {
            // A table this attempt created would outlive the failure otherwise: the create rollback
            // deletes only a resource that carries its physical id, and a replacing update puts the
            // previous resource back. An adopted table, or one an in-place update changes, is kept.
            // DeletionPolicy Retain does not keep it: AWS validates the tags and the stream inside
            // CreateTable, so on AWS such a failure leaves no table to retain.
            if (created) {
                deleteCreatedTable(r, scope, tableName, ctx.isUpdate(), failure);
            }
            throw failure;
        }
    }

    /**
     * Reads the {@code ProvisionedThroughput} and {@code WarmThroughput} of a table or an index. Each
     * object needs its members, as CloudFormation requires: both capacity units, and at least one
     * warm member, so an empty {@code WarmThroughput} object fails.
     */
    private static ThroughputSpec declaredThroughput(JsonNode owner, String pointer, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        CapacityUnits capacity = null;
        JsonNode provisioned = owner == null ? null : engine.resolveNode(owner.get("ProvisionedThroughput"));
        if (provisioned != null && !provisioned.isNull()) {
            CfnPropertyTypes.requireType("ProvisionedThroughput", provisioned, JsonNodeType.OBJECT);
            String capacityPointer = pointer + "/ProvisionedThroughput";
            capacity = new CapacityUnits(requiredUnits(provisioned, "ReadCapacityUnits", capacityPointer, ctx),
                    requiredUnits(provisioned, "WriteCapacityUnits", capacityPointer, ctx));
        }
        WarmUnits warm = null;
        JsonNode warmNode = owner == null ? null : engine.resolveNode(owner.get("WarmThroughput"));
        if (warmNode != null && !warmNode.isNull()) {
            CfnPropertyTypes.requireType("WarmThroughput", warmNode, JsonNodeType.OBJECT);
            String warmPointer = pointer + "/WarmThroughput";
            Long read = optionalUnits(warmNode, "ReadUnitsPerSecond", warmPointer, ctx);
            Long write = optionalUnits(warmNode, "WriteUnitsPerSecond", warmPointer, ctx);
            if (read == null && write == null) {
                throw requiredProperty("ReadUnitsPerSecond");
            }
            warm = new WarmUnits(read, write);
        }
        return new ThroughputSpec(capacity, warm);
    }

    private static long requiredUnits(JsonNode owner, String member, String pointer, ProvisionContext ctx) {
        Long units = optionalUnits(owner, member, pointer, ctx);
        if (units == null) {
            throw requiredProperty(member);
        }
        return units;
    }

    private static AwsException requiredProperty(String member) {
        return new AwsException("InvalidRequest", "Required property [" + member + "] not found", 400);
    }

    /**
     * CloudFormation sends WarmThroughput in an UpdateTable only when the template's value changed
     * from the previous template, so a value the template kept is dropped here even when the table
     * has since grown past it.
     */
    private static ThroughputSpec withChangedWarm(ThroughputSpec desired, JsonNode priorOwner,
                                                  ProvisionContext ctx) {
        if (desired.warm() == null) {
            return desired;
        }
        JsonNode prior = priorOwner == null ? null : ctx.priorEngine().resolveNode(priorOwner.get("WarmThroughput"));
        if (prior == null || !prior.isObject() || !sameUnits(desired.warm().readUnitsPerSecond(),
                prior.get("ReadUnitsPerSecond")) || !sameUnits(desired.warm().writeUnitsPerSecond(),
                prior.get("WriteUnitsPerSecond"))) {
            return desired;
        }
        return new ThroughputSpec(desired.capacity(), null);
    }

    private static boolean sameUnits(Long desired, JsonNode prior) {
        boolean priorDeclared = prior != null && !prior.isNull();
        return desired == null ? !priorDeclared : priorDeclared && JsonNodes.asLong(prior, 0L) == desired;
    }

    private static JsonNode priorIndex(JsonNode priorProperties, String indexName, ProvisionContext ctx) {
        JsonNode indexes = priorProperties == null ? null
                : ctx.priorEngine().resolveNode(priorProperties.get("GlobalSecondaryIndexes"));
        if (indexes == null || !indexes.isArray()) {
            return null;
        }
        for (JsonNode index : indexes) {
            if (indexName.equals(ctx.priorEngine().resolve(index.get("IndexName")))) {
                return index;
            }
        }
        return null;
    }

    private static Long optionalUnits(JsonNode owner, String member, String pointer, ProvisionContext ctx) {
        JsonNode declared = owner.get(member);
        if (declared != null && declared.isArray()) {
            throw CfnPropertyTypes.templateMismatch(member, "Integer", "JSONArray");
        }
        BigInteger units = ctx.resolveOptionalBigInteger(owner, member);
        if (units != null && units.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) > 0) {
            throw CfnPropertyTypes.modelValidation(pointer + "/" + member
                    + ": expected type: Integer, found: String" + CfnPropertyTypes.INTEGER_RANGE_HINT + ")");
        }
        return units == null ? null : units.longValue();
    }

    private static boolean isDeclared(ThroughputSpec spec) {
        return spec.capacity() != null || spec.warm() != null;
    }

    /**
     * Changes the capacity and warm throughput of the table and of its existing indexes that differ
     * from what the template declares, in one UpdateTable. A declared warm value equal to the current
     * one is not sent, and a lower one is left for the API to refuse. An on-demand table has no
     * capacity to change.
     */
    private TableDefinition reconcileThroughput(Scope scope, String tableName, TableDefinition table,
                                                ThroughputSpec tableDesired,
                                                Map<String, ThroughputSpec> indexesDesired) {
        boolean provisioned = !PAY_PER_REQUEST.equals(table.getBillingMode());
        ThroughputSpec tableChange = changedThroughput(tableDesired, table.getProvisionedThroughput(),
                table.getWarmReadUnitsPerSecond(), table.getWarmWriteUnitsPerSecond(), provisioned);
        Map<String, ThroughputSpec> indexChanges = new LinkedHashMap<>();
        for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
            ThroughputSpec desired = indexesDesired.get(gsi.getIndexName());
            if (desired == null) {
                continue;
            }
            ThroughputSpec change = changedThroughput(desired, gsi.getProvisionedThroughput(),
                    table.gsiWarmReadUnits(gsi), table.gsiWarmWriteUnits(gsi), provisioned);
            if (change != null) {
                indexChanges.put(gsi.getIndexName(), change);
            }
        }
        if (tableChange == null && indexChanges.isEmpty()) {
            return table;
        }
        return dynamoDb.tables().updateThroughput(scope, tableName,
                new ThroughputChange(tableChange != null ? tableChange : NO_THROUGHPUT, indexChanges));
    }

    private static ThroughputSpec changedThroughput(ThroughputSpec desired, ProvisionedThroughput current,
                                                    long currentWarmRead, long currentWarmWrite,
                                                    boolean provisioned) {
        CapacityUnits capacity = desired.capacity();
        if (!provisioned || capacity == null || current != null
                && capacity.readCapacityUnits() == current.getReadCapacityUnits()
                && capacity.writeCapacityUnits() == current.getWriteCapacityUnits()) {
            capacity = null;
        }
        WarmUnits warm = desired.warm();
        if (warm != null && (warm.readUnitsPerSecond() == null || warm.readUnitsPerSecond() == currentWarmRead)
                && (warm.writeUnitsPerSecond() == null || warm.writeUnitsPerSecond() == currentWarmWrite)) {
            warm = null;
        }
        return capacity == null && warm == null ? null : new ThroughputSpec(capacity, warm);
    }

    /**
     * Deletes the table a failed provision created. Provisioning turns deletion protection on last,
     * so that table never has it. A delete that fails on create leaves the table
     * owned by the resource, so the stack's create rollback retries it. On a replacing update the
     * engine puts the previous resource back and never learns this table, so the failure is
     * reported as a rollback failure that names it, and the table stays listed for a later commit or
     * the stack delete to remove.
     */
    private void deleteCreatedTable(StackResource r, Scope scope, String tableName, boolean update,
                                    RuntimeException failure) {
        try {
            CfnDeletes.safeDelete("DynamoDB table", tableName,
                    () -> dynamoDb.tables().deleteTable(scope, tableName), "ResourceNotFoundException");
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
            String reason = "Could not delete DynamoDB table " + tableName + ", created for "
                    + r.getLogicalId() + " by a failed provision: " + cleanupFailure.getMessage();
            LOG.warnv("{0}", reason);
            if (update) {
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
                // The table this update created stays listed, so a later commit or the stack delete removes it.
                ReplacementCleanup.recordOrphan(r, tableName, r.getResourceType(), scope.region());
            } else {
                r.setPhysicalId(tableName);
                r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            }
        }
    }

    private static void publishStreamArn(StackResource r, TableDefinition table) {
        if (table.isStreamEnabled() && table.getStreamArn() != null) {
            r.getAttributes().put("StreamArn", table.getStreamArn());
        } else {
            r.getAttributes().remove("StreamArn");
        }
    }

    private void reconcileTags(Scope scope, String tableArn, Map<String, String> current,
                               Map<String, String> desired) {
        List<String> staleTags = ProvisionContext.staleTagKeys(current, desired);
        if (!staleTags.isEmpty()) {
            dynamoDb.tables().untagResource(scope, tableArn, staleTags);
        }
        if (!desired.isEmpty()) {
            dynamoDb.tables().tagResource(scope, tableArn, desired);
        }
    }

    /**
     * {@code Enabled} is required and may arrive as the string {@code "true"}, so it goes through
     * the engine. Both checks run before the table is created, as AWS validates the template
     * before any resource exists. The failures carry the error code AWS CloudFormation reports.
     */
    private static TimeToLive declaredTimeToLive(JsonNode spec, CloudFormationTemplateEngine engine) {
        JsonNode enabledNode = spec.get("Enabled");
        if (enabledNode == null || enabledNode.isNull()) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (#/TimeToLiveSpecification: required key [Enabled] not found)", 400);
        }
        String enabledText = engine.resolve(enabledNode);
        if (!"true".equalsIgnoreCase(enabledText) && !"false".equalsIgnoreCase(enabledText)) {
            throw new AwsException("InvalidRequest", "Model validation failed (#/TimeToLiveSpecification/Enabled:"
                    + " expected type: Boolean, found: String)", 400);
        }
        boolean enabled = Boolean.parseBoolean(enabledText);
        String attributeName = spec.has("AttributeName") ? engine.resolve(spec.get("AttributeName")) : null;
        if (enabled && (attributeName == null || attributeName.isBlank())) {
            throw new AwsException("InvalidRequest", "Invalid request provided: AttributeName property of"
                    + " TimeToLiveSpecification is required when TTL status is enabled or when enabling TTL.", 400);
        }
        return new TimeToLive(enabled, attributeName);
    }

    /**
     * DynamoDB refuses to enable a second attribute while one is enabled, and CloudFormation
     * renames one by disabling TTL in an update and enabling the new attribute in a later one. The
     * failure carries the handler message and error code AWS CloudFormation reports.
     */
    private static void requireTimeToLiveChangeAllowed(TimeToLive current, TimeToLive desired) {
        if (desired.enabled() && current.enabled() && !desired.attributeName().equals(current.attributeName())) {
            throw new AwsException("InvalidRequest", "Invalid request provided: Cannot change time-to-live attribute"
                    + " name. To update this property, you must first disable TTL then enable TTL with the new"
                    + " attribute name.", 400);
        }
    }

    /**
     * The policy document a table's {@code ResourcePolicy} declares, as the JSON text PutResourcePolicy takes, or
     * null when the template declares none. CloudFormation requires the block's {@code PolicyDocument}.
     */
    private static String declaredResourcePolicy(JsonNode props, CloudFormationTemplateEngine engine) {
        JsonNode spec = props != null ? engine.resolveNode(props.get(RESOURCE_POLICY)) : null;
        if (spec == null || spec.isNull()) {
            return null;
        }
        CfnPropertyTypes.requireType(RESOURCE_POLICY, spec, JsonNodeType.OBJECT);
        if (!spec.hasNonNull("PolicyDocument")) {
            throw CfnPropertyTypes.modelValidation("#/ResourcePolicy: required key [PolicyDocument] not found)");
        }
        // The document is resolved here, strictly, from the template's own node: an intrinsic that resolves
        // to nothing would otherwise be stored as text and change what the statements match.
        JsonNode declared = props.get(RESOURCE_POLICY);
        JsonNode document = declared.hasNonNull("PolicyDocument") ? declared.get("PolicyDocument")
                : spec.get("PolicyDocument");
        return engine.resolveJsonAttributeStrict(document);
    }

    private static void recordAppliedPolicy(StackResource r, String policy) {
        if (policy == null) {
            r.getAttributes().remove(APPLIED_POLICY_ATTR);
        } else {
            r.getAttributes().put(APPLIED_POLICY_ATTR, policy);
        }
    }

    private static boolean policyEdited(PropertyChanges changes) {
        PropertyChanges.Kind kind = changes.kindOf(RESOURCE_POLICY);
        return kind != null && kind != PropertyChanges.Kind.UNCHANGED;
    }

    /** Attaches {@code desired}, or detaches the table's policy when it is null; a table without one is left alone. */
    private void reconcileResourcePolicy(Scope scope, String tableName, String desired) {
        if (desired != null) {
            dynamoDb.tables().putResourcePolicy(scope, tableName, desired);
        } else if (dynamoDb.tables().resourcePolicy(scope, tableName).isPresent()) {
            dynamoDb.tables().deleteResourcePolicy(scope, tableName);
        }
    }

    /**
     * The block of a plain table, or the one of the global table's replica in the stack's own region. A stack that
     * never declared it leaves recovery alone, and removing a declared block turns it off, so the previous block is
     * read with the previous template's engine.
     */
    private static JsonNode recoveryNode(JsonNode props, boolean plainTable, CloudFormationTemplateEngine engine,
                                         String region) {
        if (props == null) {
            return null;
        }
        JsonNode owner = plainTable ? props : localReplica(props, engine, region);
        JsonNode spec = owner != null ? engine.resolvePropertyShape(owner.get(POINT_IN_TIME_RECOVERY)) : null;
        return spec == null || spec.isNull() || spec.isMissingNode() ? null : spec;
    }

    /** The replica in the stack's own region, or null when the template declares none. */
    private static JsonNode localReplica(JsonNode props, CloudFormationTemplateEngine engine, String region) {
        JsonNode local = null;
        for (JsonNode replica : declaredReplicas(props, engine)) {
            if (region.equals(engine.resolve(replica.path("Region")))) {
                local = replica;
            }
        }
        return local;
    }

    private static List<JsonNode> declaredReplicas(JsonNode props, CloudFormationTemplateEngine engine) {
        List<JsonNode> declared = new ArrayList<>();
        JsonNode replicas = props != null ? engine.resolvePropertyShape(props.get("Replicas")) : null;
        if (replicas != null && replicas.isArray()) {
            for (JsonNode entry : replicas) {
                JsonNode replica = engine.resolvePropertyShape(entry);
                if (replica != null) {
                    declared.add(replica);
                }
            }
        }
        return declared;
    }

    private static ReplicaGroup declaredReplicaGroup(JsonNode props, ProvisionContext ctx) {
        if (props != null) {
            requireScalar(props, CONSISTENCY, "String", ctx);
        }
        String consistency = ctx.resolveOptionalWritten(props, CONSISTENCY);
        if (consistency != null && !CONSISTENCY_MODES.contains(consistency)) {
            throw CfnPropertyTypes.modelValidation("#/" + CONSISTENCY + ": " + consistency
                    + " is not a valid enum value)");
        }
        boolean strong = STRONG.equals(consistency);
        JsonNode witness = declaredWitness(props, ctx);
        if (witness != null && !strong) {
            throw new AwsException("InvalidRequest",
                    "Witnesses are not supported for global tables with MultiRegionConsistency set to EVENTUAL", 400);
        }
        List<String> regions = otherReplicaRegions(props, ctx);
        if (consistency != null && regions.isEmpty()) {
            throw new AwsException("InvalidRequest", "You cannot specify the MultiRegionConsistency property for a "
                    + "GlobalTable resource with only one region", 400);
        }
        String witnessRegion = witness != null ? ctx.resolveOptionalWritten(witness, "Region") : null;
        if (witness != null && witnessRegion == null) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("globalTableWitnessUpdates.1.member.create.regionName"));
        }
        return new ReplicaGroup(regions, strong, witnessRegion);
    }

    private static JsonNode declaredWitness(JsonNode props, ProvisionContext ctx) {
        JsonNode witnesses = props != null ? ctx.engine().resolvePropertyShape(props.get(WITNESSES)) : null;
        if (witnesses == null || witnesses.isNull()) {
            return null;
        }
        CfnPropertyTypes.requireType(WITNESSES, witnesses, JsonNodeType.ARRAY);
        if (witnesses.size() != 1) {
            throw CfnPropertyTypes.modelValidation("#/" + WITNESSES + ": expected "
                    + (witnesses.isEmpty() ? "minimum" : "maximum") + " item count: 1, found: " + witnesses.size() + ")");
        }
        JsonNode witness = ctx.engine().resolvePropertyShape(witnesses.get(0));
        CfnPropertyTypes.requireType("0", witness, JsonNodeType.OBJECT);
        requireScalar(witness, "Region", "String", ctx);
        return witness;
    }

    private static String declaredTableType(JsonNode props, ReplicaGroup desiredReplicas, ProvisionContext ctx) {
        String tableType = ctx.resolveOptional(props, "TableType");
        if (tableType != null && !TABLE_TYPES.contains(tableType)) {
            throw CfnPropertyTypes.modelValidation("#/TableType: " + tableType + " is not a valid enum value)");
        }
        if (REGIONAL.equals(tableType) && !desiredReplicas.regions().isEmpty()) {
            throw new AwsException("InvalidRequest",
                    "TableType Regional cannot be used with replicas in other Regions", 400);
        }
        return tableType;
    }

    private static RecoverySpec declaredRecovery(JsonNode spec, ProvisionContext ctx) {
        if (spec == null) {
            return new RecoverySpec(false, DynamoDbService.DEFAULT_RECOVERY_PERIOD_DAYS);
        }
        CfnPropertyTypes.requireType(POINT_IN_TIME_RECOVERY, spec, JsonNodeType.OBJECT);
        requireScalar(spec, "PointInTimeRecoveryEnabled", "Boolean", ctx);
        requireScalar(spec, "RecoveryPeriodInDays", "Integer", ctx);
        boolean enabled = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(spec, "PointInTimeRecoveryEnabled"));
        Integer period = ctx.resolveOptionalInt(spec, "RecoveryPeriodInDays");
        if (period != null && (period < 1 || period > DynamoDbService.MAX_RECOVERY_PERIOD_DAYS)) {
            throw CfnPropertyTypes.modelValidation("#/" + POINT_IN_TIME_RECOVERY + "/RecoveryPeriodInDays: " + period
                    + " is not between 1 and " + DynamoDbService.MAX_RECOVERY_PERIOD_DAYS + ")");
        }
        DynamoDbService.requireRecoveryPeriodOnlyWhenEnabled(enabled, period);
        return new RecoverySpec(enabled, period != null ? period : DynamoDbService.DEFAULT_RECOVERY_PERIOD_DAYS);
    }

    /** Refuses a list or an object, which would otherwise resolve to blank and read as an omitted member. */
    private static void requireScalar(JsonNode spec, String member, String type, ProvisionContext ctx) {
        JsonNode value = ctx.engine().resolveNodeOmittingNoValue(spec.get(member));
        if (value != null && value.isContainer()) {
            throw CfnPropertyTypes.templateMismatch(member, type, value.isArray() ? "JSONArray" : "JSONObject");
        }
    }

    /** Calls UpdateContinuousBackups only when the table's setting differs. */
    private TableDefinition reconcileRecovery(Scope scope, TableDefinition table, String tableName,
                                              RecoverySpec desired) {
        boolean current = table.isPointInTimeRecoveryEnabled();
        if (current == desired.enabled()
                && (!current || table.getPointInTimeRecoveryRecoveryPeriodInDays() == desired.recoveryPeriodInDays())) {
            return table;
        }
        return dynamoDb.tables().updatePointInTimeRecovery(scope, tableName, desired.enabled(),
                desired.enabled() ? desired.recoveryPeriodInDays() : null);
    }

    /** Calls UpdateTimeToLive only when the table's setting differs; disabling names the current attribute. */
    private void reconcileTimeToLive(Scope scope, String tableName, TimeToLive current, TimeToLive desired) {
        if (desired.enabled() && !current.enabled()) {
            dynamoDb.tables().updateTimeToLive(scope, tableName, desired.attributeName(), true);
        } else if (!desired.enabled() && current.enabled()) {
            dynamoDb.tables().updateTimeToLive(scope, tableName, current.attributeName(), false);
        }
    }

    /**
     * Runs before the table is created, as AWS validates the template before any resource exists. An
     * empty {@code StreamArn} is present, so it passes here and fails the API's length check later.
     */
    private static KinesisDestinationSpec declaredKinesisDestination(JsonNode spec,
                                                                     CloudFormationTemplateEngine engine) {
        JsonNode streamArnNode = spec.get("StreamArn");
        String streamArn = streamArnNode == null || streamArnNode.isNull() ? null : engine.resolve(streamArnNode);
        if (streamArn == null) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (#/KinesisStreamSpecification: required key [StreamArn] not found)", 400);
        }
        JsonNode precisionNode = spec.get("ApproximateCreationDateTimePrecision");
        String precision = precisionNode == null || precisionNode.isNull()
                ? KinesisStreamingDestination.PRECISION_MILLISECOND
                : engine.resolve(precisionNode);
        if (!KinesisStreamingDestination.PRECISION_MILLISECOND.equals(precision)
                && !KinesisStreamingDestination.PRECISION_MICROSECOND.equals(precision)) {
            throw new AwsException("InvalidRequest", "Model validation failed"
                    + " (#/KinesisStreamSpecification/ApproximateCreationDateTimePrecision:"
                    + " failed validation constraint for keyword [enum])", 400);
        }
        return new KinesisDestinationSpec(streamArn, precision);
    }

    private static List<KinesisDestinationSpec> activeKinesisDestinations(TableDefinition table) {
        List<KinesisDestinationSpec> active = new ArrayList<>();
        for (KinesisStreamingDestination destination : table.getKinesisStreamingDestinations()) {
            if (DESTINATION_ACTIVE.equals(destination.getDestinationStatus())) {
                active.add(new KinesisDestinationSpec(destination.getStreamArn(),
                        destination.getApproximateCreationDateTimePrecision()));
            }
        }
        return active;
    }

    /**
     * Leaves exactly the desired destinations active. A destination whose precision alone differs is
     * updated in place, as CloudFormation does with one UpdateKinesisStreamingDestination call. The
     * active list is copied first: the service may hand back the stored table, whose destination list
     * the calls below change.
     * {@code fromTemplate} checks every declared {@code StreamArn} as the AWS handler does, whether
     * or not the table already forwards to it; a rollback restores destinations the table already had
     * and enables them as they were.
     */
    private TableDefinition reconcileKinesisDestinations(Scope scope, String type, String tableName,
                                                         TableDefinition table, List<KinesisDestinationSpec> desired,
                                                         boolean fromTemplate) {
        if (fromTemplate) {
            for (KinesisDestinationSpec destination : desired) {
                requireUsableStreamArn(tableName, destination.streamArn());
            }
        }
        List<KinesisDestinationSpec> active = activeKinesisDestinations(table);
        for (KinesisDestinationSpec destination : active) {
            if (!containsStream(desired, destination.streamArn())) {
                table = dynamoDb.tables().disableKinesisStreamingDestination(scope, tableName,
                        destination.streamArn());
            }
        }
        for (KinesisDestinationSpec destination : desired) {
            if (active.contains(destination)) {
                continue;
            }
            if (containsStream(active, destination.streamArn())) {
                table = dynamoDb.tables().updateKinesisStreamingDestination(scope, tableName,
                        destination.streamArn(), destination.precision());
            } else if (fromTemplate) {
                table = enableKinesisDestination(scope, tableName, destination);
                createKinesisStreamingRoles(type, tableName, destination);
            } else {
                table = dynamoDb.tables().enableKinesisStreamingDestination(scope, tableName,
                        destination.streamArn(), destination.precision());
                createKinesisStreamingRoles(type, tableName, destination);
            }
        }
        return table;
    }

    /**
     * Has DynamoDB create each service-linked role of the operation the generated table records a
     * {@code KinesisStreamSpecification} of a resource of {@code type} putting into force, where the
     * stack's account has none yet, as that operation's request made directly has it made once it
     * succeeds. Nothing for a type the table records no such operation for.
     */
    private void createKinesisStreamingRoles(String type, String tableName, KinesisDestinationSpec destination) {
        String operation = IamAuthorizedActions.stackPropertyAction(type, KINESIS_STREAM_SPECIFICATION);
        if (operation == null) {
            return;
        }
        ObjectNode request = MAPPER.createObjectNode().put("TableName", tableName)
                .put("StreamArn", destination.streamArn());
        request.putObject("EnableKinesisStreamingConfiguration")
                .put("ApproximateCreationDateTimePrecision", destination.precision());
        createdRoles.create(operation, request);
    }

    /**
     * Fails the way the AWS handler does. A {@code StreamArn} outside the API's 37 to 1024 characters
     * fails EnableKinesisStreamingDestination's own validation. Any other value that is not a Kinesis
     * stream ARN, such as a stream's name from {@code Ref}, never becomes active, so the table does
     * not stabilize.
     */
    private static void requireUsableStreamArn(String tableName, String streamArn) {
        String violation = SmithyValidationErrors.lengthOutOfRange("streamArn", streamArn,
                STREAM_ARN_MIN_LENGTH, STREAM_ARN_MAX_LENGTH);
        if (violation != null) {
            throw SmithyValidationErrors.exception("InvalidRequest", violation);
        }
        if (!AwsArnUtils.isArnFor(streamArn, "kinesis")) {
            throw notStabilized(tableName);
        }
    }

    /** A stream that does not exist, as the table's account and region see it, never becomes active either. */
    private TableDefinition enableKinesisDestination(Scope scope, String tableName,
                                                     KinesisDestinationSpec destination) {
        try {
            return dynamoDb.tables().enableKinesisStreamingDestination(scope, tableName, destination.streamArn(),
                    destination.precision());
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                throw notStabilized(tableName);
            }
            throw e;
        }
    }

    private static AwsException notStabilized(String tableName) {
        return new AwsException("NotStabilized", "Resource of type '" + TABLE + "' with identifier '" + tableName
                + "' did not stabilize.", 400);
    }

    private static boolean containsStream(List<KinesisDestinationSpec> destinations, String streamArn) {
        return destinations.stream().anyMatch(destination -> destination.streamArn().equals(streamArn));
    }

    /**
     * Keeps the tags, stream setting, TTL setting, recovery setting and active Kinesis streaming
     * destinations a table or global table has before an in-place update changes them, plus the
     * deletion protection, capacity and resource policy of a plain table or the replica and witness
     * regions of a global table, with the account and region that address it, so
     * {@link #rollbackUpdate} can put them back. Warm throughput is not kept, as it cannot be lowered.
     */
    private static void snapshotBeforeUpdate(StackResource r, Scope scope, String tableName, boolean plainTable,
                                             TableDefinition table, Map<String, String> tags, TimeToLive ttl,
                                             boolean kinesisManaged, boolean policyApplies, String resourcePolicy,
                                             boolean recoveryManaged) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("accountId", scope.accountId());
        snapshot.put("region", scope.region());
        snapshot.put("tableName", tableName);
        ObjectNode tagsNode = snapshot.putObject("tags");
        tags.forEach(tagsNode::put);
        if (plainTable) {
            snapshot.put(DELETION_PROTECTION, table.isDeletionProtectionEnabled());
        }
        snapshot.put("streamEnabled", table.isStreamEnabled());
        snapshot.put("streamViewType", table.getStreamViewType());
        snapshot.put("streamArn", table.getStreamArn());
        snapshot.put("ttlEnabled", ttl.enabled());
        snapshot.put("ttlAttributeName", ttl.attributeName());
        if (recoveryManaged) {
            snapshot.putObject(POINT_IN_TIME_RECOVERY)
                    .put("enabled", table.isPointInTimeRecoveryEnabled())
                    .put("days", table.getPointInTimeRecoveryRecoveryPeriodInDays());
        }
        if (policyApplies) {
            snapshot.put(RESOURCE_POLICY, resourcePolicy);
            snapshot.put(APPLIED_POLICY_ATTR, r.getAttributes().get(APPLIED_POLICY_ATTR));
        }
        if (plainTable && !PAY_PER_REQUEST.equals(table.getBillingMode()) && table.getProvisionedThroughput() != null) {
            snapshot.set("tableCapacity", capacityNode(table.getProvisionedThroughput()));
            ObjectNode indexCapacities = snapshot.putObject("indexCapacities");
            for (GlobalSecondaryIndex gsi : table.getGlobalSecondaryIndexes()) {
                indexCapacities.set(gsi.getIndexName(), capacityNode(gsi.getProvisionedThroughput()));
            }
        }
        if (kinesisManaged) {
            ArrayNode destinations = snapshot.putArray("kinesisDestinations");
            for (KinesisDestinationSpec destination : activeKinesisDestinations(table)) {
                destinations.addObject()
                        .put("streamArn", destination.streamArn())
                        .put("precision", destination.precision());
            }
        }
        if (!plainTable) {
            ArrayNode replicas = snapshot.putArray("replicaRegions");
            for (String replicaRegion : table.getReplicaRegions()) {
                replicas.add(replicaRegion);
            }
            snapshot.put("stronglyConsistent", table.isStronglyConsistent());
            snapshot.put("witnessRegion", table.getWitnessRegion());
            if (table.getGlobalTableHomeRegion() != null) {
                snapshot.put(DISASSOCIATION_PROTECTION, table.isDisassociationProtectionEnabled());
            }
        }
        r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private static ObjectNode capacityNode(ProvisionedThroughput throughput) {
        return MAPPER.createObjectNode()
                .put("read", throughput.getReadCapacityUnits())
                .put("write", throughput.getWriteCapacityUnits());
    }

    private static CapacityUnits capacityUnits(JsonNode node) {
        return new CapacityUnits(JsonNodes.asLong(node.path("read"), 0L), JsonNodes.asLong(node.path("write"), 0L));
    }

    /**
     * An in-place update that failed after its snapshot may already have changed the table, so the
     * engine keeps this attempt for {@link #rollbackUpdate} instead of putting the previous resource
     * back over it. A failure before the snapshot changed nothing and is left to the engine.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * The engine calls this for every resource once a stack update commits. A committed update is
     * never rolled back, so its snapshot is dropped here: left on the resource, a retried rollback
     * of a later update would put the table back to its state before this one.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    /**
     * Puts back the tags, capacity, deletion protection, stream setting, TTL setting, recovery
     * setting, resource policy, Kinesis streaming destinations, replica and witness regions and disassociation
     * protection an in-place {@code AWS::DynamoDB::Table} or {@code AWS::DynamoDB::GlobalTable}
     * update changed. All of them go back or none is claimed: restoring one alone would report a
     * rollback while the others stayed changed. A disassociated table cannot become a replica again,
     * so its rollback fails, as on AWS. A snapshot without destinations or replica regions leaves
     * them as they are. A replacing update is undone by its recorded replacement. The snapshot is
     * spent only once the restore succeeded: a restore that throws leaves it in place for the next
     * attempt.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String raw = resource.getAttributes().get(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        JsonNode snapshot;
        try {
            snapshot = MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the DynamoDB table update snapshot for "
                    + resource.getLogicalId(), e);
        }
        Scope scope = new Scope(JsonNodes.asText(snapshot.path("accountId")), JsonNodes.asText(snapshot.path("region")));
        String tableName = JsonNodes.asText(snapshot.path("tableName"));
        TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
        ReplicaGroup priorReplicas = snapshot.has("replicaRegions") ? snapshotReplicaGroup(snapshot) : null;
        if (priorReplicas != null) {
            table = leaveStrongGroup(scope, tableName, table, priorReplicas);
        }
        ReplicaGroup currentReplicas = ReplicaGroup.of(table);

        Map<String, String> tags = new LinkedHashMap<>();
        snapshot.path("tags").properties().forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        reconcileTags(scope, table.getTableArn(),
                dynamoDb.tables().listTagsOfResource(scope, table.getTableArn()), tags);

        if (snapshot.has("tableCapacity")) {
            Map<String, ThroughputSpec> priorIndexes = new LinkedHashMap<>();
            snapshot.path("indexCapacities").properties().forEach(index -> priorIndexes.put(index.getKey(),
                    new ThroughputSpec(capacityUnits(index.getValue()), null)));
            table = reconcileThroughput(scope, tableName, table,
                    new ThroughputSpec(capacityUnits(snapshot.get("tableCapacity")), null), priorIndexes);
        }

        if (snapshot.has(DELETION_PROTECTION)) {
            boolean priorProtection = JsonNodes.asBoolean(snapshot.path(DELETION_PROTECTION), false);
            if (priorProtection != table.isDeletionProtectionEnabled()) {
                table = dynamoDb.tables().setDeletionProtection(scope, tableName, priorProtection);
            }
        }

        if (JsonNodes.asBoolean(snapshot.path("streamEnabled"), false)) {
            String priorStream = snapshot.path("streamArn").stringValue(null);
            table = dynamoDb.tables().restoreStream(scope, tableName, priorStream,
                    snapshot.path("streamViewType").stringValue(null));
            if (priorStream != null && !priorStream.equals(table.getStreamArn())) {
                LOG.warnv("The rollback of table {0} left it with stream {1}. A trigger that reads the earlier stream {2} "
                        + "gets no new records until it is replaced", tableName, table.getStreamArn(), priorStream);
            }
        } else if (table.isStreamEnabled()) {
            table = dynamoDb.tables().disableStream(scope, tableName);
        }

        TimeToLive priorTtl = new TimeToLive(JsonNodes.asBoolean(snapshot.path("ttlEnabled"), false),
                snapshot.path("ttlAttributeName").stringValue(null));
        TimeToLive currentTtl = dynamoDb.tables().timeToLive(scope, tableName);
        requireTimeToLiveChangeAllowed(currentTtl, priorTtl);
        reconcileTimeToLive(scope, tableName, currentTtl, priorTtl);

        if (snapshot.has(POINT_IN_TIME_RECOVERY)) {
            JsonNode prior = snapshot.path(POINT_IN_TIME_RECOVERY);
            table = reconcileRecovery(scope, table, tableName, new RecoverySpec(
                    JsonNodes.asBoolean(prior.path("enabled"), false),
                    JsonNodes.asInt(prior.path("days"), DynamoDbService.DEFAULT_RECOVERY_PERIOD_DAYS)));
        }

        if (snapshot.has(RESOURCE_POLICY)) {
            String priorPolicy = snapshot.path(RESOURCE_POLICY).stringValue(null);
            if (priorPolicy != null) {
                dynamoDb.tables().putResourcePolicy(scope, tableName, priorPolicy);
            } else {
                dynamoDb.tables().deleteResourcePolicy(scope, tableName);
            }
            recordAppliedPolicy(resource, snapshot.path(APPLIED_POLICY_ATTR).stringValue(null));
        }

        if (snapshot.has("kinesisDestinations")) {
            List<KinesisDestinationSpec> priorDestinations = new ArrayList<>();
            for (JsonNode destination : snapshot.path("kinesisDestinations")) {
                priorDestinations.add(new KinesisDestinationSpec(JsonNodes.asText(destination.path("streamArn")),
                        JsonNodes.asText(destination.path("precision"))));
            }
            table = reconcileKinesisDestinations(scope, resource.getResourceType(), tableName, table,
                    priorDestinations, false);
        }

        if (snapshot.has(DISASSOCIATED)) {
            throw new AwsException("InvalidRequest", "Table " + tableName + " was disassociated from its global table "
                    + "and cannot be restored as a replica", 400);
        }
        if (priorReplicas != null) {
            reconcileReplicaGroup(scope, tableName, currentReplicas, priorReplicas);
        }
        if (snapshot.has(DISASSOCIATION_PROTECTION)) {
            boolean priorProtection = JsonNodes.asBoolean(snapshot.path(DISASSOCIATION_PROTECTION), true);
            if (priorProtection != dynamoDb.tables().describeTable(scope, tableName).isDisassociationProtectionEnabled()) {
                dynamoDb.tables().setDisassociationProtection(scope, tableName, priorProtection);
            }
        }

        publishStreamArn(resource, table);
        resource.getAttributes().remove(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Reconciles a global table's tracked replica regions to its declared {@code Replicas} property.
     * Serves create and update: declared regions absent from the table are added and tracked regions
     * no longer declared are removed, so an UpdateStack that edits the Replicas list converges rather
     * than only ever growing. The deployment region is served by the table itself and the service
     * rejects a replica there (as the UpdateTable ReplicaUpdates API does), so it is filtered out of
     * the reconcile. A table that declares no other replica is a regional table, as on AWS.
     * {@code TableType} Regional disassociates the table instead, which its protection can refuse. The declared
     * protection is not applied then, as the table is no replica any more.
     */
    private void reconcileGlobalTableReplicas(StackResource r, String tableName, String tableType,
                                              ReplicaGroup desired, JsonNode props, ProvisionContext ctx) {
        Scope scope = new Scope(ctx.accountId(), ctx.region());
        TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
        if (REGIONAL.equals(tableType) && table.getGlobalTableHomeRegion() != null) {
            dynamoDb.tables().disassociateReplica(scope, tableName);
            recordDisassociation(r);
            return;
        }
        reconcileReplicaGroup(scope, tableName, ReplicaGroup.of(table), desired);
        reconcileDisassociationProtection(scope, tableName, props, ctx);
    }

    private static void recordDisassociation(StackResource r) {
        String raw = r.getAttributes().get(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR);
        if (raw != null) {
            ObjectNode snapshot = (ObjectNode) MAPPER.readTree(raw);
            snapshot.put(DISASSOCIATED, true);
            r.getAttributes().put(CfnRollback.DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        }
    }

    private void reconcileDisassociationProtection(Scope scope, String tableName, JsonNode props,
                                                   ProvisionContext ctx) {
        Boolean declared = ctx.resolveOptionalBoolean(localReplica(props, ctx.engine(), scope.region()),
                DISASSOCIATION_PROTECTION);
        if (declared == null) {
            return;
        }
        TableDefinition table = dynamoDb.tables().describeTable(scope, tableName);
        if (declared == table.isDisassociationProtectionEnabled()) {
            return;
        }
        if (table.getGlobalTableHomeRegion() != null) {
            dynamoDb.tables().setDisassociationProtection(scope, tableName, declared);
            return;
        }
        // A value the previous template already had stays without effect on a table that is no replica any more.
        if (!declared.equals(priorDisassociationProtection(scope, ctx))) {
            throw new AwsException("InternalFailure",
                    "Service returned error code InternalFailure (Service: DynamoDb, Status Code: 500)", 500);
        }
    }

    private static Boolean priorDisassociationProtection(Scope scope, ProvisionContext ctx) {
        JsonNode replica = ctx.isUpdate() ? localReplica(ctx.priorProperties(), ctx.priorEngine(), scope.region()) : null;
        return replica == null || !replica.has(DISASSOCIATION_PROTECTION) ? null
                : parseBooleanOrNull(ctx.priorEngine().resolve(replica.get(DISASSOCIATION_PROTECTION)));
    }

    private static List<String> otherReplicaRegions(JsonNode props, ProvisionContext ctx) {
        CloudFormationTemplateEngine engine = ctx.engine();
        String localRegion = ctx.region();
        List<String> declared = new ArrayList<>();
        for (JsonNode replica : declaredReplicas(props, engine)) {
            String replicaRegion = engine.resolve(replica.path("Region"));
            if (replicaRegion != null && !replicaRegion.isBlank()
                    && !replicaRegion.equals(localRegion) && !declared.contains(replicaRegion)) {
                declared.add(replicaRegion);
            }
        }
        return declared;
    }

    private static ReplicaGroup snapshotReplicaGroup(JsonNode snapshot) {
        List<String> regions = new ArrayList<>();
        for (JsonNode replicaRegion : snapshot.path("replicaRegions")) {
            regions.add(JsonNodes.asText(replicaRegion));
        }
        return new ReplicaGroup(regions, JsonNodes.asBoolean(snapshot.path("stronglyConsistent"), false),
                snapshot.path("witnessRegion").stringValue(null));
    }

    /** Runs before TTL is turned on, which a strongly consistent table refuses. */
    private TableDefinition leaveStrongGroup(Scope scope, String tableName, TableDefinition table,
                                             ReplicaGroup desired) {
        return table.isStronglyConsistent() && desired.regions().isEmpty()
                ? dynamoDb.tables().removeStrongReplicas(scope, tableName)
                : table;
    }

    /**
     * A strongly consistent group is added as a whole, and a global table keeps its consistency mode.
     * {@link #leaveStrongGroup} removes one.
     */
    private void reconcileReplicaGroup(Scope scope, String tableName, ReplicaGroup existing, ReplicaGroup desired) {
        if (!existing.strong() && !desired.strong()) {
            reconcileReplicaRegions(scope, tableName, existing.regions(), desired.regions());
        } else if (!existing.regions().isEmpty() && existing.strong() != desired.strong()) {
            throw new AwsException("InvalidRequest",
                    "MultiRegionConsistency of a global table cannot be changed after its creation", 400);
        } else if (!existing.hasSameRegions(desired)) {
            dynamoDb.tables().addStrongReplicas(scope, tableName, desired.regions(), desired.witnessRegion());
        }
    }

    private void reconcileReplicaRegions(Scope scope, String tableName, List<String> existing,
                                         List<String> desired) {
        List<String> toAdd = new ArrayList<>();
        for (String replicaRegion : desired) {
            if (!existing.contains(replicaRegion)) {
                toAdd.add(replicaRegion);
            }
        }
        List<String> toRemove = new ArrayList<>();
        for (String replicaRegion : existing) {
            if (!desired.contains(replicaRegion)) {
                toRemove.add(replicaRegion);
            }
        }
        if (toAdd.isEmpty() && toRemove.isEmpty()) {
            return;
        }
        dynamoDb.tables().applyReplicaUpdates(scope, tableName, toAdd, toRemove);
    }

    private void provisionReplica(StackResource r, JsonNode props, ProvisionContext ctx) {
        String tableName = ctx.resolveOptional(props, "TableName");
        String replicaRegion = ctx.resolveOptional(props, "Region");
        if (tableName == null || tableName.isBlank()) {
            throw new AwsException("ValidationError",
                    "Custom::DynamoDBReplica " + r.getLogicalId() + " is missing TableName", 400);
        }
        if (replicaRegion == null || replicaRegion.isBlank()) {
            throw new AwsException("ValidationError",
                    "Custom::DynamoDBReplica " + r.getLogicalId() + " is missing Region", 400);
        }
        String priorTableName = r.getAttributes().get(REPLICA_TABLE_NAME_ATTR);
        String priorRegion = r.getAttributes().get(REPLICA_REGION_ATTR);
        if (priorRegion == null || priorRegion.isBlank()) {
            priorRegion = replicaRegionFromPhysicalId(
                    r.getPhysicalId(), priorTableName != null ? priorTableName : tableName);
        }
        List<String> removeRegions = priorRegion != null
                && !priorRegion.isBlank()
                && !priorRegion.equals(replicaRegion)
                ? List.of(priorRegion)
                : List.of();
        // Validate and persist replacement as one operation so an old-replica removal failure
        // cannot leave the new replica applied while the resource still points at the old region.
        dynamoDb.tables().applyReplicaUpdates(
                new Scope(ctx.accountId(), ctx.region()), tableName, List.of(replicaRegion), removeRegions);
        r.setPhysicalId(tableName + "-" + replicaRegion);
        r.getAttributes().put(REPLICA_TABLE_NAME_ATTR, tableName);
        r.getAttributes().put(REPLICA_REGION_ATTR, replicaRegion);
        r.getAttributes().put(REPLICA_SKIP_DELETION_ATTR,
                Boolean.toString(Boolean.TRUE.equals(
                        parseBooleanOrNull(ctx.resolveOptional(props, "SkipReplicaDeletion")))));
    }

    private void deleteReplica(StackResource r, String region) {
        Map<String, String> attributes = r.getAttributes() != null ? r.getAttributes() : Map.of();
        if (Boolean.parseBoolean(attributes.get(REPLICA_SKIP_DELETION_ATTR))) {
            LOG.debugv("Keeping replica for retained Custom::DynamoDBReplica {0}", r.getLogicalId());
            return;
        }
        String tableName = attributes.get(REPLICA_TABLE_NAME_ATTR);
        String replicaRegion = attributes.get(REPLICA_REGION_ATTR);
        if (replicaRegion == null || replicaRegion.isBlank()) {
            replicaRegion = replicaRegionFromPhysicalId(r.getPhysicalId(), tableName);
        }
        if (tableName == null || tableName.isBlank() || replicaRegion == null || replicaRegion.isBlank()) {
            return;
        }
        // Removing a replica the table no longer has is already a no-op in the service, so the one
        // "already gone" case is the table itself; anything else must reach the stack as DELETE_FAILED.
        String removedTableName = tableName;
        String removedRegion = replicaRegion;
        CfnDeletes.safeDelete("DynamoDB replica", removedTableName + "-" + removedRegion,
                () -> dynamoDb.tables().applyReplicaUpdates(
                        // Ambient stack account, as in delete(String, String, String).
                        dynamoDb.scope(region), removedTableName, List.of(), List.of(removedRegion)),
                "ResourceNotFoundException");
    }

    private static String replicaRegionFromPhysicalId(String physicalId, String tableName) {
        if (physicalId == null || physicalId.isBlank()) {
            return null;
        }
        String prefix = tableName + "-";
        return tableName != null && !tableName.isBlank() && physicalId.startsWith(prefix)
                ? physicalId.substring(prefix.length())
                : physicalId;
    }

    private static Boolean parseBooleanOrNull(String value) {
        return (value == null || value.isBlank()) ? null : Boolean.valueOf(value);
    }

    private Map<String, String> parseCfnTags(JsonNode tagsNode, CloudFormationTemplateEngine engine) {
        tagsNode = engine.resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = engine.resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }
}
