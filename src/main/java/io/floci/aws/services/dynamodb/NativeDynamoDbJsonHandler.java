package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.ConsistencyChange;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.CreateTableRequest;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.GsiThroughputUpdate;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.IndexOverride;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.KinesisDestination;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.OnDemandThroughput;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.RestoreOverrides;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.TableSettings;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.Throughput;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.UpdateTableRequest;
import io.floci.aws.services.dynamodb.NativeDynamoDbTableService.WarmThroughput;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.BulkOperationDescription;
import io.floci.aws.services.dynamodb.model.ConditionalCheckFailedException;
import io.floci.aws.services.dynamodb.model.ContributorInsights;
import io.floci.aws.services.dynamodb.model.ExportDescription;
import io.floci.aws.services.dynamodb.model.ExportSummary;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.ImportSummary;
import io.floci.aws.services.dynamodb.model.ImportTableDescription;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.KinesisStreamingDestination;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.RestoreSummary;
import io.floci.aws.services.dynamodb.model.SearchSchemaElement;
import io.floci.aws.services.dynamodb.model.TableBackup;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import io.floci.aws.services.kinesis.KinesisService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigDecimal;
import java.net.URI;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.floci.aws.services.dynamodb.DynamoDbCapacityQuotas.capacityUnits;
import static io.floci.aws.services.dynamodb.DynamoDbTimestamps.epochSeconds;

/**
 * DynamoDB JSON protocol handler of the native engine, reached through the native backend
 * behind the DynamoDB operation seam rather than directly from the controllers.
 */
@ApplicationScoped
public class NativeDynamoDbJsonHandler {

    private static final String SSE_TYPE_KMS = "KMS";
    // The order AWS prints the enum constraint in.
    private static final List<String> BACKUP_TYPE_FILTERS = List.of("ALL", "AWS_BACKUP", "USER", "SYSTEM");
    private static final int MAX_LIST_BACKUPS_LIMIT = 100;
    private static final int MIN_BACKUP_ARN_LENGTH = 37;
    private static final int MAX_BACKUP_ARN_LENGTH = 1024;
    private static final Instant MAX_TIME_RANGE_BOUND = Instant.ofEpochMilli(99_999_999_999_999L);
    private static final List<String> CONTRIBUTOR_INSIGHTS_ACTIONS = List.of("ENABLE", "DISABLE");
    // The order AWS prints the enum constraint in.
    private static final List<String> CONTRIBUTOR_INSIGHTS_MODES = List.of("THROTTLED_KEYS", "ACCESSED_AND_THROTTLED_KEYS");
    // The orders AWS prints the enum constraints in.
    private static final List<String> KEY_TYPES = List.of("HASH", "RANGE");
    private static final List<String> STREAM_VIEW_TYPES =
            List.of("OLD_IMAGE", "KEYS_ONLY", "NEW_AND_OLD_IMAGES", "NEW_IMAGE");
    private static final List<String> ATTRIBUTE_TYPES = List.of("B", "N", "S");
    private static final List<String> PROJECTION_TYPES = List.of("ALL", "INCLUDE", "KEYS_ONLY");
    private static final List<String> SEARCH_SCHEMA_ELEMENT_TYPES = List.of("HASH", "INLINE_FILTER");
    private static final List<String> TABLE_CLASSES = List.of("STANDARD", "STANDARD_INFREQUENT_ACCESS");
    private static final List<String> REPLICA_SETTING_ACTIONS = List.of("Create", "Update");

    private final DynamoDbService dynamoDbService;
    private final NativeDynamoDbTableService tableService;
    private final ObjectMapper objectMapper;
    private final EmulatorConfig config;
    private final boolean randomizeOrder;
    private final DynamoDbPartiQLHandler partiQLHandler;
    private final DynamoDbBulkOperationService bulkOperations;
    private final DynamoDbReplicaAutoScalingService replicaAutoScaling;
    private final DynamoDbGlobalTableSettings globalTableSettings;
    private final DynamoDbCallerAccess callerAccess;
    private final Object importLock = new Object();

    @Inject
    public NativeDynamoDbJsonHandler(DynamoDbService dynamoDbService, NativeDynamoDbTableService tableService,
                                     ObjectMapper objectMapper, EmulatorConfig config,
                                     DynamoDbBulkOperationService bulkOperations,
                                     DynamoDbReplicaAutoScalingService replicaAutoScaling,
                                     DynamoDbCallerAccess callerAccess) {
        this(dynamoDbService, tableService, objectMapper, config,
                config.services().dynamodb().randomizeAttributeOrder(), bulkOperations, replicaAutoScaling,
                callerAccess);
    }

    private NativeDynamoDbJsonHandler(DynamoDbService dynamoDbService, NativeDynamoDbTableService tableService,
                                      ObjectMapper objectMapper, EmulatorConfig config, boolean randomizeOrder,
                                      DynamoDbBulkOperationService bulkOperations,
                                      DynamoDbReplicaAutoScalingService replicaAutoScaling,
                                      DynamoDbCallerAccess callerAccess) {
        this.dynamoDbService = dynamoDbService;
        this.tableService = tableService;
        this.objectMapper = objectMapper;
        this.config = config;
        this.randomizeOrder = randomizeOrder;
        this.partiQLHandler = new DynamoDbPartiQLHandler(dynamoDbService, objectMapper);
        this.bulkOperations = bulkOperations;
        this.replicaAutoScaling = replicaAutoScaling;
        this.globalTableSettings = new DynamoDbGlobalTableSettings(replicaAutoScaling, objectMapper);
        this.callerAccess = callerAccess;
    }

    /** Package-private constructor for testing. */
    NativeDynamoDbJsonHandler(DynamoDbService dynamoDbService, DynamoDbStreamService dynamoDbStreamService,
                              KinesisService kinesisService, ObjectMapper objectMapper) {
        this(dynamoDbService,
                new NativeDynamoDbTableService(dynamoDbService, dynamoDbStreamService, kinesisService, null),
                objectMapper, null, false, null, null, null);
    }

    /** Runs the write of one item. A failed condition counts for the key too. */
    private <T> T writeItem(String tableName, String region, JsonNode key, Supplier<T> call) {
        try {
            return call.get();
        } catch (ConditionalCheckFailedException e) {
            dynamoDbService.findTableWithCountedKeys(tableName, region).ifPresent(table -> dynamoDbService.keyUsage()
                    .count(List.of(DynamoDbKeyCharge.ofFailedCondition(table, key, e.getExistingItem()))));
            if (e.getItem() == null || !randomizeOrder) {
                throw e;
            }
            throw new ConditionalCheckFailedException(DynamoDbAttributeOrder.shuffled(e.getItem(), true),
                    e.getExistingItem());
        }
    }

    public Response handle(String action, JsonNode body, String region) throws Exception {
        JsonNode request = DynamoDbRequestShapes.withoutNullMembers(action, body);
        return switch (action) {
            case "CreateTable" -> handleCreateTable(request, region);
            case "DeleteTable" -> handleDeleteTable(request, region);
            case "DescribeTable" -> handleDescribeTable(request, region);
            case "ListTables" -> handleListTables(request, region);
            case "DescribeLimits" -> handleDescribeLimits();
            case "DescribeEndpoints" -> handleDescribeEndpoints();
            case "PutItem" -> handlePutItem(request, region);
            case "GetItem" -> handleGetItem(request, region);
            case "DeleteItem" -> handleDeleteItem(request, region);
            case "UpdateItem" -> handleUpdateItem(request, region);
            case "Query" -> handleQuery(request, region);
            case "Scan" -> handleScan(request, region);
            case "SearchVectors" -> handleSearchVectors(request, region);
            case "BatchWriteItem" -> handleBatchWriteItem(request, region);
            case "BatchGetItem" -> handleBatchGetItem(request, region);
            case "UpdateTable" -> handleUpdateTable(request, true, region);
            case "DescribeTimeToLive" -> handleDescribeTimeToLive(request, region);
            case "UpdateTimeToLive" -> handleUpdateTimeToLive(request, region);
            case "DescribeContinuousBackups" -> handleDescribeContinuousBackups(request, region);
            case "UpdateContinuousBackups" -> handleUpdateContinuousBackups(request, region);
            case "UpdateContributorInsights" -> handleUpdateContributorInsights(request, region);
            case "DescribeContributorInsights" -> handleDescribeContributorInsights(request, region);
            case "ListContributorInsights" -> handleListContributorInsights(request, region);
            case "CreateBackup" -> handleCreateBackup(request, region);
            case "DescribeBackup" -> handleDescribeBackup(request, region);
            case "ListBackups" -> handleListBackups(request, region);
            case "DeleteBackup" -> handleDeleteBackup(request, region);
            case "RestoreTableFromBackup" -> handleRestoreTableFromBackup(request, region);
            case "RestoreTableToPointInTime" -> handleRestoreTableToPointInTime(request, region);
            case "TransactWriteItems" -> handleTransactWriteItems(request, region);
            case "TransactGetItems" -> handleTransactGetItems(request, region);
            case "TagResource" -> handleTagResource(request, region);
            case "UntagResource" -> handleUntagResource(request, region);
            case "ListTagsOfResource" -> handleListTagsOfResource(request, region);
            case "PutResourcePolicy" -> handlePutResourcePolicy(request, region);
            case "GetResourcePolicy" -> handleGetResourcePolicy(request, region);
            case "DeleteResourcePolicy" -> handleDeleteResourcePolicy(request, region);
            case "EnableKinesisStreamingDestination" -> handleEnableKinesisStreamingDestination(request, region);
            case "UpdateKinesisStreamingDestination" -> handleUpdateKinesisStreamingDestination(request, region);
            case "DisableKinesisStreamingDestination" -> handleDisableKinesisStreamingDestination(request, region);
            case "DescribeKinesisStreamingDestination" -> handleDescribeKinesisStreamingDestination(request, region);
            case "ExportTableToPointInTime" -> handleExportTable(request, region);
            case "CreateGlobalTable" -> handleCreateGlobalTable(request, region);
            case "DescribeGlobalTable" -> handleDescribeGlobalTable(request, region);
            case "UpdateGlobalTable" -> handleUpdateGlobalTable(request, region);
            case "ListGlobalTables" -> handleListGlobalTables(request, region);
            case "DescribeGlobalTableSettings" -> handleDescribeGlobalTableSettings(request, region);
            case "UpdateGlobalTableSettings" -> handleUpdateGlobalTableSettings(request, region);
            case "DescribeTableReplicaAutoScaling" -> handleDescribeTableReplicaAutoScaling(request, region);
            case "UpdateTableReplicaAutoScaling" -> handleUpdateTableReplicaAutoScaling(request, region);
            case "DescribeExport" -> handleDescribeExport(request, region);
            case "ListExports" -> handleListExports(request, region);
            case "ImportTable" -> handleImportTable(request, region);
            case "DescribeImport" -> handleDescribeImport(request, region);
            case "ListImports" -> handleListImports(request, region);
            case "StartBulkPutItems" -> bulkOperationResponse(
                    bulkOperations.start(request, region, this::requireValidBulkRecord));
            case "DescribeBulkOperation" -> bulkOperationResponse(bulkOperations.describe(request, region));
            case "ListBulkOperations" -> handleListBulkOperations(request, region);
            case "CancelBulkOperation" -> handleCancelBulkOperation(request, region);
            case "ExecuteStatement" -> handleExecuteStatement(request, region);
            case "ExecuteTransaction" -> handleExecuteTransaction(request, region);
            case "BatchExecuteStatement" -> handleBatchExecuteStatement(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnknownOperationException", "Operation " + action + " is not supported."))
                    .build();

        };
    }

    private static final int ENDPOINT_CACHE_PERIOD_IN_MINUTES = 1440;

    private Response handleDescribeLimits() {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("AccountMaxReadCapacityUnits", DynamoDbCapacityQuotas.ACCOUNT_MAX_CAPACITY_UNITS);
        response.put("AccountMaxWriteCapacityUnits", DynamoDbCapacityQuotas.ACCOUNT_MAX_CAPACITY_UNITS);
        response.put("TableMaxReadCapacityUnits", DynamoDbCapacityQuotas.TABLE_MAX_CAPACITY_UNITS);
        response.put("TableMaxWriteCapacityUnits", DynamoDbCapacityQuotas.TABLE_MAX_CAPACITY_UNITS);
        return Response.ok(response).build();
    }

    // A client with endpoint discovery on sends its later requests to this address, so it names Floci.
    private Response handleDescribeEndpoints() {
        ObjectNode response = objectMapper.createObjectNode();
        response.putArray("Endpoints").addObject()
                .put("Address", URI.create(config.effectiveBaseUrl()).getAuthority())
                .put("CachePeriodInMinutes", ENDPOINT_CACHE_PERIOD_IN_MINUTES);
        return Response.ok(response).build();
    }

    private Response handleCreateTable(JsonNode request, String region) {
        String tableName = DynamoDbTableNames.resolveForCreate(textOrNull(request, "TableName"), region);
        String policy = textOrNull(request, "ResourcePolicy");
        JsonNode policyDocument = policy == null ? null : dynamoDbService.resourcePolicyDocument(policy,
                new DynamoDbResourcePolicies.Target(tableName, null), region);
        Map<String, String> tags = DynamoDbTags.requireCreateTableTags(request.path("Tags"));
        requireKnownTableClass(textOrNull(request, "TableClass"));
        throwValidationErrors(createTableViolations(request));
        requireMember(request, "KeySchema", "keySchema");
        requireMember(request, "AttributeDefinitions", "attributeDefinitions");
        NativeDynamoDbTableService.requireNoThroughputOnDemand(textOrNull(request, "BillingMode"),
                request.hasNonNull("ProvisionedThroughput"));
        NativeDynamoDbTableService.requireThroughputWhenProvisioned(textOrNull(request, "BillingMode"),
                request.hasNonNull("ProvisionedThroughput"));
        DynamoDbCapacityQuotas.requireThroughputInBounds(request);
        DynamoDbCreateTableChecks.requireOnDemandThroughputToFitBilling(request);
        requireSupportedSseSpecification(request);
        DynamoDbCreateTableChecks.requireValidKeysAndIndexes(request);
        TableDefinition table = createTableFromSpec(request, tableName, "", region,
                dynamoDbService.apiCreateStatus(), policyDocument, tags);

        ObjectNode tableNode = tableToNode(table);
        reportRequestedWarmThroughput(tableNode, request);
        JsonNode requestedGsis = request.path("GlobalSecondaryIndexes");
        if (tableNode.has("GlobalSecondaryIndexes")) {
            int position = 0;
            for (JsonNode gsiNode : tableNode.get("GlobalSecondaryIndexes")) {
                reportRequestedWarmThroughput((ObjectNode) gsiNode, requestedGsis.path(position++));
            }
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TableDescription", tableNode);
        dynamoDbService.startCreatingWindow(table, region);
        return Response.ok(response).build();
    }

    /** Shared by CreateTable and ImportTable, whose TableCreationParameters use the same keys. */
    private TableDefinition createTableFromSpec(JsonNode request, String tableName, String memberPrefix,
                                                String region, String initialStatus, JsonNode resourcePolicy,
                                                Map<String, String> tags) {
        DynamoDbService.validateBillingMode(request, memberPrefix);

        List<KeySchemaElement> keySchema = new ArrayList<>();
        request.path("KeySchema").forEach(ks ->
                keySchema.add(new KeySchemaElement(
                        JsonNodes.asText(ks.path("AttributeName")),
                        JsonNodes.asText(ks.path("KeyType")))));

        List<AttributeDefinition> attrDefs = new ArrayList<>();
        request.path("AttributeDefinitions").forEach(ad ->
                attrDefs.add(new AttributeDefinition(
                        JsonNodes.asText(ad.path("AttributeName")),
                        JsonNodes.asText(ad.path("AttributeType")))));

        JsonNode pt = request.path("ProvisionedThroughput");
        Throughput throughput = null;
        if (!pt.isMissingNode() && !pt.isNull()) {
            throughput = new Throughput(
                    capacityUnits(pt.path("ReadCapacityUnits"), 5), capacityUnits(pt.path("WriteCapacityUnits"), 5));
        }

        List<GlobalSecondaryIndex> gsis = new ArrayList<>();
        JsonNode gsiArray = request.path("GlobalSecondaryIndexes");
        if (!gsiArray.isMissingNode() && gsiArray.isArray()) {
            int gsiPosition = 0;
            for (JsonNode gsiNode : gsiArray) {
                gsiPosition++;
                String indexName = requireIndexName(gsiNode,
                        memberPrefix + "globalSecondaryIndexes." + gsiPosition + ".member");
                List<KeySchemaElement> gsiKeySchema = new ArrayList<>();
                gsiNode.path("KeySchema").forEach(ks ->
                        gsiKeySchema.add(new KeySchemaElement(
                                JsonNodes.asText(ks.path("AttributeName")),
                                JsonNodes.asText(ks.path("KeyType")))));
                String projectionType = JsonNodes.asText(gsiNode.path("Projection").path("ProjectionType"), "ALL");
                JsonNode nonKeyAttrArray = gsiNode.path("Projection").path("NonKeyAttributes");
                List<String> nonKeyAttributes = readNonKeyAttributes(nonKeyAttrArray);
                rejectEmptyNonKeyAttributes(nonKeyAttrArray, "globalSecondaryIndexes." + gsiPosition + ".member");
                validateProjectionSpec(projectionType, nonKeyAttributes);
                GlobalSecondaryIndex gsi = new GlobalSecondaryIndex(indexName, gsiKeySchema, null, projectionType, nonKeyAttributes);
                JsonNode gsiPt = gsiNode.path("ProvisionedThroughput");
                if (!gsiPt.isMissingNode()) {
                    gsi.getProvisionedThroughput().setReadCapacityUnits(capacityUnits(gsiPt.path("ReadCapacityUnits"), 0));
                    gsi.getProvisionedThroughput().setWriteCapacityUnits(capacityUnits(gsiPt.path("WriteCapacityUnits"), 0));
                }
                JsonNode gsiOnDemand = gsiNode.path("OnDemandThroughput");
                if (gsiOnDemand.isObject()) {
                    if (gsiOnDemand.has("MaxReadRequestUnits")) {
                        gsi.setOnDemandMaxReadRequestUnits(JsonNodes.asInt(gsiOnDemand.get("MaxReadRequestUnits"), 0));
                    }
                    if (gsiOnDemand.has("MaxWriteRequestUnits")) {
                        gsi.setOnDemandMaxWriteRequestUnits(JsonNodes.asInt(gsiOnDemand.get("MaxWriteRequestUnits"), 0));
                    }
                }
                if (memberPrefix.isEmpty()) {
                    setWarmThroughput(gsi, parseWarmThroughput(gsiNode.path("WarmThroughput")));
                }
                gsis.add(gsi);
            }
        }

        List<LocalSecondaryIndex> lsis = new ArrayList<>();
        JsonNode lsiArray = request.path("LocalSecondaryIndexes");
        if (!lsiArray.isMissingNode() && lsiArray.isArray()) {
            int lsiPosition = 0;
            for (JsonNode lsiNode : lsiArray) {
                lsiPosition++;
                String indexName = requireIndexName(lsiNode,
                        memberPrefix + "localSecondaryIndexes." + lsiPosition + ".member");
                List<KeySchemaElement> lsiKeySchema = new ArrayList<>();
                lsiNode.path("KeySchema").forEach(ks ->
                        lsiKeySchema.add(new KeySchemaElement(
                                JsonNodes.asText(ks.path("AttributeName")),
                                JsonNodes.asText(ks.path("KeyType")))));
                String projectionType = JsonNodes.asText(lsiNode.path("Projection").path("ProjectionType"), "ALL");
                JsonNode lsiNonKeyAttrArray = lsiNode.path("Projection").path("NonKeyAttributes");
                List<String> lsiNonKeyAttributes = readNonKeyAttributes(lsiNonKeyAttrArray);
                rejectEmptyNonKeyAttributes(lsiNonKeyAttrArray, "localSecondaryIndexes." + lsiPosition + ".member");
                validateProjectionSpec(projectionType, lsiNonKeyAttributes);
                lsis.add(new LocalSecondaryIndex(indexName, lsiKeySchema, null, projectionType, lsiNonKeyAttributes));
            }
        }

        List<DynamoDbService.VectorIndexCreate> vectorIndexes = new ArrayList<>();
        JsonNode vectorIndexArray = request.path("VectorIndexes");
        if (vectorIndexArray.isArray()) {
            int vectorPosition = 0;
            for (JsonNode vectorIndexNode : vectorIndexArray) {
                vectorPosition++;
                String memberPath = "vectorIndexes." + vectorPosition + ".member";
                vectorIndexes.add(new DynamoDbService.VectorIndexCreate(
                        parseVectorIndex(vectorIndexNode, memberPath), memberPath));
            }
        }

        return tableService.createTable(new CreateTableRequest(tableName, keySchema, attrDefs,
                throughput, gsis, lsis, vectorIndexes, tags, parseTableSettings(request),
                memberPrefix.isEmpty() ? parseWarmThroughput(request.path("WarmThroughput")) : null,
                resourcePolicy), initialStatus, region);
    }

    /**
     * The table-level settings CreateTable and UpdateTable share. A member absent from the request
     * is null; the service applies the per-operation defaults.
     */
    private static TableSettings parseTableSettings(JsonNode request) {
        String billingMode = request.has("BillingMode") ? JsonNodes.asText(request.get("BillingMode")) : null;

        JsonNode deletionProtectionNode = request.path("DeletionProtectionEnabled");
        Boolean deletionProtection = deletionProtectionNode.isMissingNode()
                ? null : JsonNodes.asBoolean(deletionProtectionNode, false);

        String tableClass = textOrNull(request, "TableClass");

        JsonNode streamSpec = request.path("StreamSpecification");
        Boolean streamEnabled = streamSpec.isMissingNode() || streamSpec.isNull()
                ? null : JsonNodes.asBoolean(streamSpec.path("StreamEnabled"), false);
        String streamViewType = streamSpec.hasNonNull("StreamViewType")
                ? JsonNodes.asText(streamSpec.get("StreamViewType")) : null;

        JsonNode sseSpec = request.path("SSESpecification");
        Boolean sseEnabled = sseSpec.isMissingNode() ? null : JsonNodes.asBoolean(sseSpec.path("Enabled"), false);
        String sseType = sseSpec.hasNonNull("SSEType") ? JsonNodes.asText(sseSpec.get("SSEType")) : null;
        JsonNode kmsMasterKeyIdNode = sseSpec.path("KMSMasterKeyId");
        String kmsMasterKeyId = kmsMasterKeyIdNode.isMissingNode() || kmsMasterKeyIdNode.isNull()
                ? null : JsonNodes.asText(kmsMasterKeyIdNode);

        return new TableSettings(billingMode, deletionProtection, tableClass,
                parseOnDemandThroughput(request.path("OnDemandThroughput")),
                streamEnabled, streamViewType, sseEnabled, sseType, kmsMasterKeyId);
    }

    static OnDemandThroughput parseOnDemandThroughput(JsonNode onDemand) {
        if (!onDemand.isObject()) {
            return null;
        }
        Integer maxRead = onDemand.hasNonNull("MaxReadRequestUnits") ? JsonNodes.asInt(onDemand.get("MaxReadRequestUnits"), 0) : null;
        Integer maxWrite = onDemand.hasNonNull("MaxWriteRequestUnits") ? JsonNodes.asInt(onDemand.get("MaxWriteRequestUnits"), 0) : null;
        return new OnDemandThroughput(maxRead, maxWrite);
    }

    // AWS reports an empty list as a length constraint on the 1-based member path, before the
    // projection type check. A null NonKeyAttributes counts as not specified.
    private static String requireIndexName(JsonNode node, String memberPath) {
        JsonNode indexNameNode = node.path("IndexName");
        String path = memberPath + ".indexName";
        if (indexNameNode.isMissingNode() || indexNameNode.isNull()) {
            throwValidationErrors(List.of(SmithyValidationErrors.notNull(path)));
        }
        String indexName = JsonNodes.asText(indexNameNode);
        throwValidationErrors(DynamoDbTableNames.nameViolations(indexName, path));
        return indexName;
    }

    private static void rejectEmptyNonKeyAttributes(JsonNode nonKeyAttrArray, String memberPath) {
        if (nonKeyAttrArray.isArray() && nonKeyAttrArray.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    "Value '[]' at '" + memberPath
                    + ".projection.nonKeyAttributes' failed to satisfy constraint: "
                    + "Member must have length greater than or equal to 1");
        }
    }

    /** Reads a VectorIndex or the CreateVectorIndexAction of a VectorIndexUpdate; same members. */
    private static VectorIndex parseVectorIndex(JsonNode node, String memberPath) {
        // An absent VectorAttribute is reported as the member itself, one that is present but
        // carries no AttributeName as the nested member. Only the request shape tells them apart.
        JsonNode vectorAttribute = node.path("VectorAttribute");
        if (vectorAttribute.isObject() && !vectorAttribute.hasNonNull("AttributeName")) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull(memberPath + ".vectorAttribute.attributeName"));
        }
        List<SearchSchemaElement> searchSchema = new ArrayList<>();
        JsonNode searchSchemaArray = node.path("SearchSchema");
        if (searchSchemaArray.isArray()) {
            for (JsonNode element : searchSchemaArray) {
                searchSchema.add(new SearchSchemaElement(
                        JsonNodes.asText(element.path("AttributeName"), null),
                        JsonNodes.asText(element.path("SearchSchemaElementType"), null)));
            }
        }
        String projectionType = node.hasNonNull("Projection")
                ? JsonNodes.asText(node.path("Projection").path("ProjectionType"), "ALL") : null;
        JsonNode nonKeyAttrArray = node.path("Projection").path("NonKeyAttributes");
        List<String> nonKeyAttributes = readNonKeyAttributes(nonKeyAttrArray);
        rejectEmptyNonKeyAttributes(nonKeyAttrArray, memberPath);
        validateProjectionSpec(projectionType, nonKeyAttributes);
        Long dimensions = node.hasNonNull("Dimensions") ? JsonNodes.asLong(node.get("Dimensions"), 0L) : null;
        return new VectorIndex(
                JsonNodes.asText(node.path("IndexName"), null),
                JsonNodes.asText(node.path("VectorAttribute").path("AttributeName"), null),
                searchSchema,
                projectionType,
                nonKeyAttributes,
                dimensions,
                JsonNodes.asText(node.path("DistanceFunction"), null));
    }

    static List<String> readNonKeyAttributes(JsonNode names) {
        List<String> attributes = new ArrayList<>();
        names.forEach(name -> attributes.add(JsonNodes.asText(name, null)));
        return attributes;
    }

    // INCLUDE requires the NonKeyAttributes list; every other projection type forbids it.
    static void validateProjectionSpec(String projectionType, List<String> nonKeyAttributes) {
        if ("INCLUDE".equals(projectionType) && nonKeyAttributes.isEmpty()) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: "
                    + "ProjectionType is INCLUDE, but NonKeyAttributes is not specified", 400);
        }
        if (!"INCLUDE".equals(projectionType) && !nonKeyAttributes.isEmpty()) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: "
                    + "ProjectionType is " + projectionType + ", but NonKeyAttributes is specified", 400);
        }
        Set<String> names = new HashSet<>();
        for (String name : nonKeyAttributes) {
            if (name == null) {
                throw invalidParameterValues("One element in NonKeyAttributes is null");
            }
            if (!names.add(name)) {
                throw invalidParameterValues("Duplicate element in NonKeyAttributes: " + name);
            }
        }
    }

    private Response handleDeleteTable(JsonNode request, String region) {
        requireMember(request, "TableName", "tableName");
        String tableName = JsonNodes.asText(request.path("TableName"));
        TableDefinition table = dynamoDbService.describeTable(tableName, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TableDescription", deletingTableNode(table));
        dynamoDbService.deleteTableFromApi(tableName, region);
        return Response.ok(response).build();
    }

    private ObjectNode deletingTableNode(TableDefinition table) {
        ObjectNode description = tableToNode(table);
        description.remove(MEMBERS_LEFT_OUT_OF_A_DELETED_TABLE);
        description.put("TableStatus", "DELETING");
        return description;
    }

    private static final List<String> MEMBERS_LEFT_OUT_OF_A_DELETED_TABLE = List.of("KeySchema",
            "AttributeDefinitions", "CreationDateTime", "WarmThroughput", "GlobalSecondaryIndexes",
            "LocalSecondaryIndexes", "VectorIndexes");

    // ── Global tables, the 2017.11.29 API ────────────────────────────────────

    private Response handleCreateGlobalTable(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("GlobalTableName"));
        TableDefinition table = dynamoDbService.createGlobalTable(
                name, replicationGroupRegions(request), region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("GlobalTableDescription", globalTableDescription(table, name));
        return Response.ok(root).build();
    }

    private Response handleDescribeGlobalTable(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("GlobalTableName"));
        TableDefinition table = dynamoDbService.describeGlobalTable(name, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("GlobalTableDescription", globalTableDescription(table, name));
        return Response.ok(root).build();
    }

    private Response handleUpdateGlobalTable(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("GlobalTableName"));
        List<String> adds = new ArrayList<>();
        List<String> removes = new ArrayList<>();
        for (JsonNode update : request.path("ReplicaUpdates")) {
            String create = JsonNodes.asText(update.path("Create").path("RegionName"), null);
            String delete = JsonNodes.asText(update.path("Delete").path("RegionName"), null);
            if (create != null) {
                adds.add(create);
            }
            if (delete != null) {
                removes.add(delete);
            }
        }
        TableDefinition table = dynamoDbService.updateGlobalTable(name, adds, removes, region);
        ObjectNode root = objectMapper.createObjectNode();
        root.set("GlobalTableDescription", globalTableDescription(table, name));
        return Response.ok(root).build();
    }

    private Response handleDescribeGlobalTableSettings(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("GlobalTableName"));
        TableDefinition table = dynamoDbService.describeGlobalTable(name, region);
        return Response.ok(globalTableSettings.describe(name, table)).build();
    }

    /**
     * Everything is checked before anything is written: the replicas and indexes named, then the auto scaling
     * changes, then the table's own changes, which go through UpdateTable and are refused by its rules.
     */
    private Response handleUpdateGlobalTableSettings(JsonNode request, String region) {
        String name = JsonNodes.asText(request.path("GlobalTableName"));
        TableDefinition updated;
        Runnable autoScalingChanges;
        // Held across the read, UpdateTable and the replica values, so no other change lands between them.
        synchronized (dynamoDbService.tableControlLock(name, region)) {
            TableDefinition table = dynamoDbService.describeGlobalTable(name, region);
            globalTableSettings.validate(request, table);
            ObjectNode autoScaling = globalTableSettings.autoScalingUpdate(request, table);
            autoScalingChanges = autoScaling == null ? null : replicaAutoScaling.plan(autoScaling, region);
            ObjectNode tableUpdate = globalTableSettings.tableUpdate(request, table);
            if (tableUpdate != null) {
                dynamoDbService.updateReplicaSettings(name, region,
                        stored -> globalTableSettings.seedReplicaValues(request, stored));
                handleUpdateTable(tableUpdate, false, region);
            }
            updated = dynamoDbService.updateReplicaSettings(name, region,
                    stored -> globalTableSettings.keepReplicaValues(request, stored));
        }
        if (autoScalingChanges != null) {
            autoScalingChanges.run();
        }
        return Response.ok(globalTableSettings.describe(name, updated)).build();
    }

    private Response handleListGlobalTables(JsonNode request, String region) {
        String regionFilter = JsonNodes.asText(request.path("RegionName"), null);
        Integer limit = limitInIntRange(request);
        String exclusiveStart = JsonNodes.asText(request.path("ExclusiveStartGlobalTableName"), null);
        List<String> violations = new ArrayList<>();
        addLimitError(limit, violations);
        if (exclusiveStart != null) {
            addStartNameViolations(violations, "exclusiveStartGlobalTableName", exclusiveStart);
        }
        throwValidationErrors(violations);

        PaginatedResult<TableDefinition> page =
                dynamoDbService.listGlobalTables(regionFilter, limit, exclusiveStart, region);
        ArrayNode list = objectMapper.createArrayNode();
        for (TableDefinition table : page.items()) {
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("GlobalTableName", table.getTableName());
            entry.set("ReplicationGroup", replicaNodes(table, objectMapper.createArrayNode(), false));
            list.add(entry);
        }
        ObjectNode root = objectMapper.createObjectNode();
        root.set("GlobalTables", list);
        if (page.nextToken() != null) {
            root.put("LastEvaluatedGlobalTableName", page.nextToken());
        }
        return Response.ok(root).build();
    }

    private static List<String> replicationGroupRegions(JsonNode request) {
        List<String> regions = new ArrayList<>();
        for (JsonNode replica : request.path("ReplicationGroup")) {
            String name = JsonNodes.asText(replica.path("RegionName"), null);
            if (name != null && !name.isBlank()) {
                regions.add(name);
            }
        }
        return regions;
    }

    private ObjectNode globalTableDescription(TableDefinition table, String globalTableName) {
        ObjectNode description = objectMapper.createObjectNode();
        description.put("GlobalTableName", globalTableName);
        description.put("GlobalTableStatus", "ACTIVE");
        description.put("GlobalTableArn", table.getTableArn());
        if (table.getCreationDateTime() != null) {
            description.put("CreationDateTime", epochSeconds(table.getCreationDateTime()));
        }
        description.set("ReplicationGroup", replicaNodes(table, objectMapper.createArrayNode(), true));
        return description;
    }

    /**
     * The replica list of a global table: every tracked replica plus the home region, which AWS
     * reports as a replica of its own global table. ReplicaStatus is only carried by the
     * description shapes, not by the ListGlobalTables entry.
     */
    private ArrayNode replicaNodes(TableDefinition table, ArrayNode replicas, boolean withStatus) {
        LinkedHashSet<String> regions = new LinkedHashSet<>(
                table.getReplicaRegions() != null ? table.getReplicaRegions() : List.of());
        if (table.getGlobalTableHomeRegion() != null) {
            regions.add(table.getGlobalTableHomeRegion());
        }
        for (String replicaRegion : regions) {
            ObjectNode replica = objectMapper.createObjectNode();
            replica.put("RegionName", replicaRegion);
            if (withStatus) {
                replica.put("ReplicaStatus", "ACTIVE");
            }
            replicas.add(replica);
        }
        return replicas;
    }

    private Response handleDescribeTable(JsonNode request, String region) {
        requireMember(request, "TableName", "tableName");
        String tableName = JsonNodes.asText(request.path("TableName"));
        ObjectNode response = objectMapper.createObjectNode();
        // The windows' timers change the table under this lock, so the answer never mixes both sides of one.
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            TableDefinition table = dynamoDbService.describeTable(tableName, region);
            response.set("Table", "DELETING".equals(table.getTableStatus())
                    ? deletingTableNode(table) : tableToNode(table));
        }
        return Response.ok(response).build();
    }

    private Response handleListTables(JsonNode request, String region) {
        Integer limit = request.has("Limit") ? JsonNodes.asInt(request.get("Limit"), 0) : null;
        String exclusiveStart = request.hasNonNull("ExclusiveStartTableName")
                ? JsonNodes.asText(request.get("ExclusiveStartTableName")) : null;

        List<String> violations = new ArrayList<>();
        if (limit != null) {
            addIfPresent(violations, SmithyValidationErrors.outOfRange("limit", limit, 1,
                    DynamoDbService.MAX_TABLE_NAMES_PER_PAGE));
        }
        if (exclusiveStart != null) {
            addStartNameViolations(violations, "exclusiveStartTableName", exclusiveStart);
        }
        throwValidationErrors(violations);

        DynamoDbService.ListTablesResult result = dynamoDbService.listTables(region, limit, exclusiveStart);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tableNames = objectMapper.createArrayNode();
        result.tableNames().forEach(tableNames::add);
        response.set("TableNames", tableNames);
        if (result.lastEvaluatedTableName() != null) {
            response.put("LastEvaluatedTableName", result.lastEvaluatedTableName());
        }
        return Response.ok(response).build();
    }

    private static void addStartNameViolations(List<String> violations, String path, String name) {
        addIfPresent(violations, SmithyValidationErrors.lengthOutOfRange(path, name,
                DynamoDbTableNames.MIN_NAME_LENGTH, DynamoDbTableNames.MAX_NAME_LENGTH));
        if (!DynamoDbTableNames.hasOnlyNameChars(name)) {
            violations.add(SmithyValidationErrors.pattern(path, name, "[a-zA-Z0-9_.-]+"));
        }
    }

    private static final Set<String> VALID_RETURN_CONSUMED_CAPACITY = Set.of("INDEXES", "TOTAL", "NONE");
    private static final Set<String> VALID_RETURN_ITEM_COLLECTION_METRICS = Set.of("SIZE", "NONE");

    static String returnConsumedCapacityError(JsonNode request) {
        // DynamoDB treats a JSON null here as an absent member.
        JsonNode value = request.get("ReturnConsumedCapacity");
        if (value == null || value.isNull() || VALID_RETURN_CONSUMED_CAPACITY.contains(JsonNodes.asText(value))) {
            return null;
        }
        return "Value '" + JsonNodes.asText(value) + "' at 'returnConsumedCapacity' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [INDEXES, TOTAL, NONE]";
    }

    static String returnItemCollectionMetricsError(JsonNode request) {
        JsonNode value = request.get("ReturnItemCollectionMetrics");
        if (value == null || value.isNull() || VALID_RETURN_ITEM_COLLECTION_METRICS.contains(JsonNodes.asText(value))) {
            return null;
        }
        return "Value '" + JsonNodes.asText(value) + "' at 'returnItemCollectionMetrics' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [SIZE, NONE]";
    }

    // DynamoDB names neither the member nor the value outside the enum.
    private static final String UNKNOWN_RETURN_VALUES = "Failed to satisfy constraint: Member must satisfy enum "
            + "value set: [ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]";

    private static String itemWriteReturnValuesError(JsonNode request) {
        JsonNode value = request.get("ReturnValues");
        if (value == null || value.isNull() || VALID_RETURN_VALUES_ITEM_WRITE.contains(JsonNodes.asText(value))) {
            return null;
        }
        if (VALID_RETURN_VALUES_UPDATE.contains(JsonNodes.asText(value))) {
            return "ReturnValues can only be ALL_OLD or NONE";
        }
        return UNKNOWN_RETURN_VALUES;
    }

    // PutItem and DeleteItem list a bad table name or table ARN together with their bad enums.
    private void requireValidItemWriteMembers(JsonNode request, String tableName, String region) {
        List<String> validationErrors = new ArrayList<>();
        if (tableName == null || tableName.isEmpty()) {
            DynamoDbTableNames.resolve(tableName);
        } else if (AwsArnUtils.looksLikeArn(tableName)) {
            addIfPresent(validationErrors, DynamoDbTableNames.itemCallArnViolation(tableName, region,
                    dynamoDbService.partitionOf(region), "tableName"));
        } else {
            addIfPresent(validationErrors, DynamoDbTableNames.nameViolation(tableName));
        }
        addReturnConsumedCapacityError(request, validationErrors);
        addIfPresent(validationErrors, itemWriteReturnValuesError(request));
        addIfPresent(validationErrors, returnItemCollectionMetricsError(request));
        addPartiQLReturnValuesError(request, "returnValuesOnConditionCheckFailure", validationErrors);
        throwValidationErrors(validationErrors);
    }

    // DynamoDB's newer validator gives up on an attribute value that is not one type it knows.
    // It leaves the other unknown members out when it measures how deep a request nests.
    // The first value member is the one the call requires.
    private static boolean readByOlderValidator(JsonNode request, List<String> valueMembers,
            List<String> legacyMembers) {
        if (!request.hasNonNull(valueMembers.getFirst())) {
            return true;
        }
        List<JsonNode> values = attributeValues(request, valueMembers, legacyMembers).toList();
        int deepest = 0;
        for (String member : valueMembers) {
            deepest = Math.max(deepest, jsonDepth(request.path(member)));
        }
        for (String member : legacyMembers) {
            for (JsonNode entry : request.path(member)) {
                int known = Math.max(jsonDepth(entry.path("Value")), jsonDepth(entry.path("AttributeValueList")));
                // The member and its entry hold these members.
                deepest = Math.max(deepest, known + 2);
            }
        }
        // The request holds these members.
        return deepest + 1 >= OLDER_VALIDATOR_DEPTH
                || legacyMembers.stream().flatMap(member -> request.path(member).valueStream()).anyMatch(JsonNode::isNull)
                || needsOlderValidator(request.get("ExpressionAttributeNames"), request.get("ExpressionAttributeValues"),
                        values.stream());
    }

    // The older validator ignores the members it does not know.
    private static boolean switchToOlderValidator(JsonNode request, List<String> valueMembers,
            List<String> legacyMembers) {
        boolean older = readByOlderValidator(request, valueMembers, legacyMembers);
        if (older) {
            attributeValues(request, valueMembers, legacyMembers)
                    .forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
        }
        return older;
    }

    private static Stream<JsonNode> attributeValues(JsonNode request, List<String> valueMembers,
            List<String> legacyMembers) {
        return Stream.concat(valueMembers.stream().flatMap(member -> request.path(member).valueStream()),
                legacyMembers.stream().flatMap(member -> request.path(member).valueStream())
                        .flatMap(entry -> Stream.concat(Stream.of(entry.path("Value")),
                                entry.path("AttributeValueList").valueStream())));
    }

    private static final List<String> OLDER_RETURN_VALUES =
            List.of("ALL_NEW", "UPDATED_OLD", "ALL_OLD", "NONE", "UPDATED_NEW");
    private static final List<String> OLDER_CONDITIONAL_OPERATORS = List.of("OR", "AND");

    // The older validator lists the table name with the members GetItem requires.
    private void requireValidOlderGetItem(JsonNode request, String region) {
        String tableName = textOrNull(request, "TableName");
        dynamoDbService.requireTableCallAccount(tableName);
        List<String> validationErrors = new ArrayList<>();
        if (tableName == null) {
            validationErrors.add(SmithyValidationErrors.notNull("tableName"));
        } else {
            validationErrors.addAll(olderTableNameErrors(tableName, region));
        }
        if (!request.hasNonNull("Key")) {
            validationErrors.add(SmithyValidationErrors.notNull("key"));
        }
        addIfPresent(validationErrors, DynamoDbReadMembers.olderViolation(request, "AttributesToGet"));
        addReturnConsumedCapacityError(request, validationErrors);
        throwValidationErrors(validationErrors);
    }

    private List<String> olderTableNameErrors(String tableName, String region) {
        if (!AwsArnUtils.looksLikeArn(tableName)) {
            return DynamoDbTableNames.nameViolations(tableName);
        }
        String violation = DynamoDbTableNames.tableCallArnViolation(tableName, region,
                dynamoDbService.partitionOf(region), "tableName");
        return violation == null ? List.of() : List.of(violation);
    }

    // DynamoDB's newer validator gives up on a read without a table name, or with an attribute value that is not one
    // type it knows.
    private static boolean readsByOlderValidator(JsonNode request, boolean scan) {
        return !request.hasNonNull("TableName")
                || readValues(request, scan).anyMatch(DynamoDbAttributeValueValidator::needsOlderValidator)
                || conditionMembers(scan).stream().flatMap(member -> request.path(member).valueStream())
                        .anyMatch(DynamoDbLegacyReadConditions::needsOlderValidator);
    }

    private static Stream<JsonNode> readValues(JsonNode request, boolean scan) {
        return attributeValues(request, List.of("ExpressionAttributeValues", "ExclusiveStartKey"),
                conditionMembers(scan));
    }

    private static List<String> conditionMembers(boolean scan) {
        return scan ? List.of("ScanFilter") : List.of("KeyConditions", "QueryFilter");
    }

    // The older validator lists the first 10 faults of these members in this order, then judges a table ARN alone.
    private void requireValidOlderRead(JsonNode request, String region, boolean scan) {
        String tableName = textOrNull(request, "TableName");
        dynamoDbService.requireTableCallAccount(tableName);
        List<String> validationErrors = new ArrayList<>();
        addIfPresent(validationErrors, selectError(textOrNull(request, "Select")));
        if (request.hasNonNull("IndexName")) {
            validationErrors.addAll(
                    DynamoDbTableNames.olderNameViolations(textOrNull(request, "IndexName"), "indexName"));
        }
        if (scan) {
            addIfPresent(validationErrors, DynamoDbReadMembers.olderViolation(request, "TotalSegments"));
        }
        addReturnConsumedCapacityError(request, validationErrors);
        if (!scan) {
            DynamoDbLegacyReadConditions.addOlderOperatorErrors(request.path("QueryFilter"), "queryFilter",
                    validationErrors);
        }
        if (tableName == null) {
            validationErrors.add(SmithyValidationErrors.notNull("tableName"));
        }
        addIfPresent(validationErrors, DynamoDbReadMembers.olderViolation(request, "TableName"));
        addOlderEnumError(request, "ConditionalOperator", "conditionalOperator", OLDER_CONDITIONAL_OPERATORS,
                validationErrors);
        if (scan) {
            DynamoDbLegacyReadConditions.addOlderOperatorErrors(request.path("ScanFilter"), "scanFilter",
                    validationErrors);
            addIfPresent(validationErrors, DynamoDbReadMembers.olderViolation(request, "Segment"));
        }
        addIfPresent(validationErrors, DynamoDbReadMembers.olderViolation(request, "Limit"));
        addIfPresent(validationErrors, DynamoDbReadMembers.olderViolation(request, "AttributesToGet"));
        DynamoDbLegacyReadConditions.addOlderOperatorErrors(request.path("KeyConditions"), "keyConditions",
                validationErrors);
        throwValidationErrors(validationErrors.subList(0, Math.min(validationErrors.size(), 10)));
        if (AwsArnUtils.looksLikeArn(tableName)) {
            throwIfPresent(DynamoDbTableNames.tableCallArnViolation(tableName, region,
                    dynamoDbService.partitionOf(region), "tableName"));
        }
    }

    // The older validator lists the members in this order.
    private void requireValidOlderItemWrite(JsonNode request, String target, String region) {
        String tableName = textOrNull(request, "TableName");
        dynamoDbService.requireTableCallAccount(tableName);
        String returnValues = textOrNull(request, "ReturnValues");
        List<String> validationErrors = new ArrayList<>();
        addOlderEnumError(request, "ReturnValues", "returnValues", OLDER_RETURN_VALUES, validationErrors);
        addOlderEnumError(request, "ConditionalOperator", "conditionalOperator", OLDER_CONDITIONAL_OPERATORS,
                validationErrors);
        if ("Item".equals(target) && !request.hasNonNull(target)) {
            validationErrors.add(SmithyValidationErrors.notNull("item"));
        }
        addPartiQLReturnValuesError(request, "returnValuesOnConditionCheckFailure", validationErrors);
        addOlderComparisonOperatorErrors(request, validationErrors);
        addReturnConsumedCapacityError(request, validationErrors);
        addIfPresent(validationErrors, returnItemCollectionMetricsError(request));
        if ("Key".equals(target) && !request.hasNonNull(target)) {
            validationErrors.add(SmithyValidationErrors.notNull("key"));
        }
        if (tableName == null) {
            validationErrors.add(SmithyValidationErrors.notNull("tableName"));
        } else if (tableName.isEmpty()) {
            validationErrors.add(SmithyValidationErrors.lengthTooShort("tableName", "", 1));
        }
        throwValidationErrors(validationErrors);

        if (tableName != null) {
            throwValidationErrors(olderTableNameErrors(tableName, region));
        }
        if (returnValues != null && !VALID_RETURN_VALUES_ITEM_WRITE.contains(returnValues)) {
            throw new AwsException("ValidationException", "ReturnValues can only be ALL_OLD or NONE", 400);
        }
        requireValidOlderItemAndCondition(request, target);
    }

    private void requireValidOlderItemAndCondition(JsonNode request, String target) {
        rejectMixedParameters(request, List.of("Expected"), List.of("ConditionExpression"));
        // Only the ExpressionAttributeValues message names the missing expression.
        if (!request.has("ConditionExpression")) {
            requireAbsentWithoutExpression(request.get("ExpressionAttributeNames"), "ExpressionAttributeNames");
        }
        rejectValuesWithoutExpression(request.get("ExpressionAttributeValues"),
                request.has("ConditionExpression"), "ConditionExpression is null");
        DynamoDbAttributeValueValidator.requireAttributesInReadOrder(request.get(target));
        requireValidOlderPlaceholders(request.get("ExpressionAttributeNames"),
                request.get("ExpressionAttributeValues"));
        DynamoDbLegacyWriteEntries.requireValidOlderExpected(request.path("Expected"));
        requireValidConditionalOperator(request, "Expected");
    }

    private static void addOlderComparisonOperatorErrors(JsonNode request, List<String> validationErrors) {
        inReadOrder(request.path("Expected")).forEach((name, condition) -> addOlderEnumError(condition,
                "ComparisonOperator", "expected." + name + ".member.comparisonOperator",
                DynamoDbLegacyWriteEntries.COMPARISON_OPERATORS, validationErrors));
    }

    // The older validator lists the members in this order and reports the first 10 errors.
    private void requireValidOlderUpdate(JsonNode request, String region) {
        dynamoDbService.requireTableCallAccount(textOrNull(request, "TableName"));
        List<String> validationErrors = new ArrayList<>();
        addOlderComparisonOperatorErrors(request, validationErrors);
        addReturnConsumedCapacityError(request, validationErrors);
        String tableName = textOrNull(request, "TableName");
        if (tableName == null) {
            validationErrors.add(SmithyValidationErrors.notNull("tableName"));
        } else if (tableName.isEmpty()) {
            validationErrors.add(SmithyValidationErrors.lengthTooShort("tableName", "", 1));
        }
        addOlderEnumError(request, "ReturnValues", "returnValues", OLDER_RETURN_VALUES, validationErrors);
        addOlderEnumError(request, "ConditionalOperator", "conditionalOperator", OLDER_CONDITIONAL_OPERATORS,
                validationErrors);
        addPartiQLReturnValuesError(request, "returnValuesOnConditionCheckFailure", validationErrors);
        inReadOrder(request.path("AttributeUpdates")).forEach((name, update) -> addOlderEnumError(update, "Action",
                "attributeUpdates." + name + ".member.action", DynamoDbLegacyWriteEntries.UPDATE_ACTIONS, validationErrors));
        addIfPresent(validationErrors, returnItemCollectionMetricsError(request));
        if (!request.hasNonNull("Key")) {
            validationErrors.add(SmithyValidationErrors.notNull("key"));
        }
        throwValidationErrors(validationErrors.subList(0, Math.min(validationErrors.size(), 10)));

        throwValidationErrors(olderTableNameErrors(tableName, region));
        rejectMixedParameters(request, List.of("AttributeUpdates", "Expected", "ConditionalOperator"),
                List.of("UpdateExpression", "ConditionExpression"));
        boolean usesExpressions = request.has("UpdateExpression") || request.has("ConditionExpression");
        if (!usesExpressions) {
            requireAbsentWithoutExpression(request.get("ExpressionAttributeNames"), "ExpressionAttributeNames");
        }
        rejectValuesWithoutExpression(request.get("ExpressionAttributeValues"), usesExpressions,
                "UpdateExpression and ConditionExpression are null");
        DynamoDbAttributeValueValidator.requireAttributesInReadOrder(request.get("Key"));
        DynamoDbLegacyWriteEntries.requireValidOlderAttributeUpdates(request.path("AttributeUpdates"));
        requireValidOlderPlaceholders(request.get("ExpressionAttributeNames"),
                request.get("ExpressionAttributeValues"));
        DynamoDbLegacyWriteEntries.requireValidOlderExpected(request.path("Expected"));
        requireValidConditionalOperator(request, "Expected");
    }

    // DynamoDB walks a map in the order of a Java HashMap that starts with one bucket.
    static Map<String, JsonNode> inReadOrder(JsonNode map) {
        Map<String, JsonNode> entries = new HashMap<>(1);
        map.properties().forEach(entry -> entries.put(entry.getKey(), entry.getValue()));
        return entries;
    }

    private void requireStorableInEnvelope(JsonNode attributes) {
        try {
            DynamoDbAttributeValueValidator.requireAttributesInReadOrder(attributes);
        } catch (AwsException e) {
            throw SmithyValidationErrors.inEnvelope(e);
        }
    }

    private static void addOlderEnumError(JsonNode node, String member, String path, List<String> allowed,
            List<String> validationErrors) {
        addIfPresent(validationErrors, DynamoDbLegacyWriteEntries.enumError(node, member, path, allowed));
    }

    // DynamoDB refuses bad Base64 while it reads the request.
    private static void readLegacyEntries(JsonNode request, List<String> members) {
        attributeValues(request, List.of(), members).forEach(DynamoDbAttributeValueValidator::requireBase64);
    }

    private Response handlePutItem(JsonNode request, String region) {
        readLegacyEntries(request, List.of("Expected"));
        if (switchToOlderValidator(request, List.of("Item", "ExpressionAttributeValues"), List.of("Expected"))) {
            requireValidOlderItemWrite(request, "Item", region);
        }
        String tableName = request.has("TableName") ? JsonNodes.asText(request.path("TableName")) : null;
        requireValidItemWriteMembers(request, tableName, region);
        JsonNode item = request.path("Item");
        String returnValues = JsonNodes.asText(request.path("ReturnValues"), "NONE");
        String returnValuesOnConditionCheckFailure = JsonNodes.asText(request.path("ReturnValuesOnConditionCheckFailure"), "NONE");
        String conditionExpression = request.has("ConditionExpression")
                ? JsonNodes.asText(request.get("ConditionExpression")) : null;
        JsonNode exprAttrNames = request.has("ExpressionAttributeNames")
                ? request.get("ExpressionAttributeNames") : null;
        JsonNode exprAttrValues = request.has("ExpressionAttributeValues")
                ? request.get("ExpressionAttributeValues") : null;

        requireStorableInEnvelope(item);
        item.forEach(DynamoDbAttributeValueValidator::validate);

        JsonNode expected = request.has("Expected") ? request.get("Expected") : null;
        String conditionalOperator = request.has("ConditionalOperator")
                ? JsonNodes.asText(request.get("ConditionalOperator")) : "AND";
        requireValidConditionMembers(request, conditionExpression, exprAttrNames, exprAttrValues);

        Consumer<JsonNode> expectedCheck = legacyExpectedCheck(expected, conditionalOperator,
                returnValuesOnConditionCheckFailure);
        JsonNode previousItem = writeItem(tableName, region, item, () -> dynamoDbService.putItem(tableName,
                DynamoDbMapOrder.sortedItem(item), conditionExpression, exprAttrNames, exprAttrValues, region,
                returnValuesOnConditionCheckFailure, expectedCheck));

        ObjectNode response = objectMapper.createObjectNode();
        if ("ALL_OLD".equals(returnValues) && previousItem != null) {
            response.set("Attributes", DynamoDbAttributeOrder.shuffled(previousItem, randomizeOrder));
        }
        addItemCollectionMetrics(response, request, tableName, item, region);
        addWriteConsumedCapacity(response, request, tableName, region, item, previousItem, item);
        return Response.ok(response).build();
    }

    // DynamoDB checks these after the item or key in this order, each inside the validation envelope.
    private void requireValidConditionMembers(JsonNode request, String conditionExpression, JsonNode exprAttrNames,
            JsonNode exprAttrValues) {
        try {
            rejectMixedParameters(request, List.of("Expected", "ConditionalOperator"), List.of("ConditionExpression"));
            requireValidPlaceholderMaps(exprAttrNames, exprAttrValues);
            if (conditionExpression == null) {
                requireAbsentWithoutExpression(exprAttrNames, "ExpressionAttributeNames");
                requireAbsentWithoutExpression(exprAttrValues, "ExpressionAttributeValues");
            }
            requireValidConditionalOperator(request, "Expected");
            requireNonEmptyExpression(conditionExpression, "ConditionExpression");
            DynamoDbLegacyWriteEntries.requireValidExpected(request.path("Expected"));
            DynamoDbExpressionSize.checkWrite(conditionExpression, "ConditionExpression");
            ExpressionEvaluator.validateSyntax(conditionExpression, "ConditionExpression");
            ExpressionEvaluator.validateSemantics(conditionExpression, "ConditionExpression",
                    exprAttrNames, exprAttrValues);
            checkUnusedEan(exprAttrNames, extractHashTokens(conditionExpression));
            checkUnusedEav(exprAttrValues, extractColonTokens(conditionExpression));
        } catch (AwsException e) {
            throw SmithyValidationErrors.inEnvelope(e);
        }
    }

    // The older validator reads the filter and the start key before it looks into the placeholders.
    private void requireValidOlderFilter(JsonNode request, String member, String nullExpressions, String projection,
            String... conditions) {
        boolean hasCondition = Arrays.stream(conditions).anyMatch(Objects::nonNull);
        if (!hasCondition && projection == null) {
            requireAbsentWithoutExpression(request.get("ExpressionAttributeNames"), "ExpressionAttributeNames");
        }
        rejectValuesWithoutExpression(request.get("ExpressionAttributeValues"), hasCondition, nullExpressions);
        boolean scan = "ScanFilter".equals(member);
        if (scan) {
            DynamoDbReadMembers.requireAttributeNames(request.path("AttributesToGet"));
        }
        DynamoDbLegacyReadConditions.requireValid(request.get(member), decapitalize(member), true);
        requireValidConditionalOperator(request, member);
        if (!scan) {
            DynamoDbReadMembers.requireAttributeNames(request.path("AttributesToGet"));
        }
        requireReadableStartKey(request.hasNonNull("ExclusiveStartKey") ? request.get("ExclusiveStartKey") : null,
                true);
    }

    // A projection can hold a name but no value.
    private void requireValidPlaceholders(JsonNode names, JsonNode values, String projection, String... conditions) {
        requireValidPlaceholderMaps(names, values);
        boolean hasCondition = Arrays.stream(conditions).anyMatch(Objects::nonNull);
        if (!hasCondition) {
            if (projection == null) {
                requireAbsentWithoutExpression(names, "ExpressionAttributeNames");
            }
            requireAbsentWithoutExpression(values, "ExpressionAttributeValues");
        }
    }

    private static void requireAbsentWithoutExpression(JsonNode map, String member) {
        if (map != null) {
            throw new AwsException("ValidationException",
                    member + " can only be specified when using expressions", 400);
        }
    }

    private Response handleGetItem(JsonNode request, String region) {
        boolean older = switchToOlderValidator(request, List.of("Key"), List.of())
                || !request.hasNonNull("TableName");
        if (older) {
            requireValidOlderGetItem(request, region);
        } else {
            DynamoDbReadMembers.requireWithinLimits(request, "AttributesToGet", "TableName");
        }
        String tableName = JsonNodes.asText(request.path("TableName"));
        JsonNode key = request.path("Key");
        String projectionExpression = request.has("ProjectionExpression")
                ? JsonNodes.asText(request.get("ProjectionExpression")) : null;
        JsonNode exprAttrNames = request.has("ExpressionAttributeNames")
                ? request.get("ExpressionAttributeNames") : null;
        JsonNode attributesToGet = request.has("AttributesToGet") ? request.get("AttributesToGet") : null;

        requireValidNamesAndCapacity(request, tableName, region);
        List<String> nonExpression = List.of("AttributesToGet");
        List<String> expression = List.of("ProjectionExpression");
        if (older) {
            rejectMixedParameters(request, nonExpression, expression);
            if (projectionExpression == null) {
                requireAbsentWithoutExpression(exprAttrNames, "ExpressionAttributeNames");
            }
        }
        DynamoDbAttributeValueValidator.requireAttributesInReadOrder(key);
        DynamoDbReadMembers.requireAttributeNames(request.path("AttributesToGet"));
        if (!older) {
            rejectMixedParameters(request, nonExpression, expression);
        }
        requireValidPlaceholders(exprAttrNames, null, projectionExpression);

        // Validate ProjectionExpression syntax and reserved words before item lookup
        if (projectionExpression != null) {
            requireNonEmptyExpression(projectionExpression, "ProjectionExpression");
            DynamoDbExpressionSize.checkRead(projectionExpression, "ProjectionExpression");
            ProjectionEvaluator.validateExpression(projectionExpression, exprAttrNames);
            checkUnusedEan(exprAttrNames, extractHashTokens(projectionExpression));
        }

        JsonNode item = dynamoDbService.getItem(tableName, key, region);
        int itemBytes = item != null
                ? DynamoDbItemSize.billedItemSize(dynamoDbService.requireTableForItemCall(tableName, region), item)
                : 0;
        if (item != null && projectionExpression != null) {
            item = ProjectionEvaluator.project(item, projectionExpression, exprAttrNames);
        } else if (item != null && attributesToGet != null) {
            Set<String> keep = new HashSet<>();
            attributesToGet.forEach(n -> keep.add(JsonNodes.asText(n)));
            item = ProjectionEvaluator.trimToAttributes((ObjectNode) item, keep);
        }

        ObjectNode response = objectMapper.createObjectNode();
        if (item != null) {
            response.set("Item", item);
        }
        double units = readCapacityUnits(itemBytes, JsonNodes.asBoolean(request.path("ConsistentRead"), false));
        addConsumedCapacity(response, request, tableName, units, 0.0, null);
        dynamoDbService.findTableWithCountedKeys(tableName, region).ifPresent(table -> dynamoDbService.keyUsage()
                .count(List.of(DynamoDbKeyCharge.read(table, null, key, units))));
        return Response.ok(response).build();
    }

    private static final Set<String> VALID_RETURN_VALUES_ITEM_WRITE = Set.of("NONE", "ALL_OLD");
    private static final Set<String> VALID_RETURN_VALUES_UPDATE =
            Set.of("NONE", "ALL_OLD", "ALL_NEW", "UPDATED_OLD", "UPDATED_NEW");

    private Response handleDeleteItem(JsonNode request, String region) {
        readLegacyEntries(request, List.of("Expected"));
        if (switchToOlderValidator(request, List.of("Key", "ExpressionAttributeValues"), List.of("Expected"))) {
            requireValidOlderItemWrite(request, "Key", region);
        }
        String tableName = JsonNodes.asText(request.path("TableName"));
        requireValidItemWriteMembers(request, tableName, region);
        JsonNode key = request.path("Key");
        String returnValues = JsonNodes.asText(request.path("ReturnValues"), "NONE");
        String returnValuesOnConditionCheckFailure = JsonNodes.asText(request.path("ReturnValuesOnConditionCheckFailure"), "NONE");
        String conditionExpression = request.has("ConditionExpression")
                ? JsonNodes.asText(request.get("ConditionExpression")) : null;
        JsonNode exprAttrNames = request.has("ExpressionAttributeNames")
                ? request.get("ExpressionAttributeNames") : null;
        JsonNode exprAttrValues = request.has("ExpressionAttributeValues")
                ? request.get("ExpressionAttributeValues") : null;

        requireStorableInEnvelope(key);
        JsonNode expectedDel = request.has("Expected") ? request.get("Expected") : null;
        requireValidConditionMembers(request, conditionExpression, exprAttrNames, exprAttrValues);

        String condOpDel = request.has("ConditionalOperator")
                ? JsonNodes.asText(request.get("ConditionalOperator")) : "AND";
        Consumer<JsonNode> expectedCheck = legacyExpectedCheck(expectedDel, condOpDel,
                returnValuesOnConditionCheckFailure);
        JsonNode oldItem = writeItem(tableName, region, key, () -> dynamoDbService.deleteItem(tableName, key,
                conditionExpression, exprAttrNames, exprAttrValues, region, returnValuesOnConditionCheckFailure,
                expectedCheck));

        ObjectNode response = objectMapper.createObjectNode();
        if ("ALL_OLD" .equals(returnValues) && oldItem != null) {
            response.set("Attributes", DynamoDbAttributeOrder.shuffled(oldItem, randomizeOrder));
        }
        addItemCollectionMetrics(response, request, tableName, key, region);
        addWriteConsumedCapacity(response, request, tableName, region, key, oldItem, null);
        return Response.ok(response).build();
    }

    private Response handleUpdateItem(JsonNode request, String region) {
        readLegacyEntries(request, List.of("Expected", "AttributeUpdates"));
        if (switchToOlderValidator(request, List.of("Key", "ExpressionAttributeValues"),
                List.of("Expected", "AttributeUpdates"))) {
            requireValidOlderUpdate(request, region);
        }
        String tableName = JsonNodes.asText(request.path("TableName"));
        // UpdateItem lists every problem of a short name, the pattern first, and the fault of a table ARN alone.
        if (DynamoDbTableNames.isShortName(tableName)) {
            throwValidationErrors(DynamoDbTableNames.nameViolations(tableName, "tableName"));
        }
        DynamoDbTableNames.requireItemCallArn(tableName, region, dynamoDbService.partitionOf(region));
        DynamoDbTableNames.resolve(tableName);
        JsonNode key = request.path("Key");
        JsonNode attributeUpdates = request.path("AttributeUpdates");
        JsonNode exprAttrNames = request.has("ExpressionAttributeNames")
                ? request.get("ExpressionAttributeNames") : null;
        JsonNode exprAttrValues = request.has("ExpressionAttributeValues")
                ? request.get("ExpressionAttributeValues") : null;
        String updateExpression = request.has("UpdateExpression")
                ? JsonNodes.asText(request.get("UpdateExpression")) : null;
        String conditionExpression = request.has("ConditionExpression")
                ? JsonNodes.asText(request.get("ConditionExpression")) : null;
        String returnValues = JsonNodes.asText(request.path("ReturnValues"), "NONE");
        String returnValuesOnConditionCheckFailure = JsonNodes.asText(request.path("ReturnValuesOnConditionCheckFailure"), "NONE");

        // UpdateItem stops at the first invalid enum and reports one error, unlike PutItem
        // and DeleteItem which aggregate. Two of the errors come without the envelope.
        throwIfPresent(VALID_RETURN_VALUES_UPDATE.contains(returnValues) ? null : UNKNOWN_RETURN_VALUES);
        List<String> onFailureErrors = new ArrayList<>();
        addPartiQLReturnValuesError(request, "returnValuesOnConditionCheckFailure", onFailureErrors);
        if (onFailureErrors.isEmpty()) {
            throwIfPresent(returnItemCollectionMetricsError(request));
        } else {
            throw new AwsException("ValidationException", onFailureErrors.getFirst(), 400);
        }
        requireStorableInEnvelope(key);
        requireValidReturnConsumedCapacity(request);
        try {
            rejectMixedParameters(request, List.of("Expected", "ConditionalOperator", "AttributeUpdates"),
                    List.of("ConditionExpression", "UpdateExpression"));
            requireValidPlaceholders(exprAttrNames, exprAttrValues, null, updateExpression, conditionExpression);
        } catch (AwsException e) {
            throw SmithyValidationErrors.inEnvelope(e);
        }
        DynamoDbExpressionSize.checkWrite(updateExpression, "UpdateExpression");
        DynamoDbExpressionSize.checkWrite(conditionExpression, "ConditionExpression");
        JsonNode updateData = attributeUpdates.isMissingNode() ? null : attributeUpdates;
        JsonNode expectedUpd = request.has("Expected") ? request.get("Expected") : null;
        String conditionalOperatorUpd = request.has("ConditionalOperator")
                ? JsonNodes.asText(request.get("ConditionalOperator")) : "AND";

        try {
            DynamoDbLegacyWriteEntries.requireValidAttributeUpdates(attributeUpdates);
            requireValidConditionalOperator(request, "Expected");
            DynamoDbLegacyWriteEntries.requireValidExpected(request.path("Expected"));
            ExpressionEvaluator.validateSyntax(conditionExpression, "ConditionExpression");

            // DynamoDB checks the condition in full before it parses the update.
            ExpressionEvaluator.validateSemantics(conditionExpression, "ConditionExpression", exprAttrNames, exprAttrValues);

            // Validate EAN/EAV usage across UpdateExpression + ConditionExpression
            if (updateExpression != null) {
                if (!updateExpression.isEmpty()) {
                    DynamoDbUpdateExpressionSyntax.check(updateExpression, exprAttrNames, exprAttrValues);
                }
                requireNonEmptyExpression(updateExpression, "UpdateExpression");
                DynamoDbService.requireSectionsUsedOnce(updateExpression);
                Set<String> hashTokens = extractHashTokens(updateExpression, conditionExpression);
                checkUnusedEan(exprAttrNames, hashTokens);
                Set<String> colonTokensAll = extractColonTokens(updateExpression, conditionExpression);
                checkUnusedEav(exprAttrValues, colonTokensAll);
            }
        } catch (AwsException e) {
            throw SmithyValidationErrors.inEnvelope(e);
        }

        if (exprAttrValues != null) {
            exprAttrValues.forEach(DynamoDbAttributeValueValidator::validate);
        }

        Consumer<JsonNode> expectedCheck = legacyExpectedCheck(expectedUpd, conditionalOperatorUpd,
                returnValuesOnConditionCheckFailure);
        DynamoDbService.UpdateResult result = writeItem(tableName, region, key, () -> dynamoDbService.updateItem(
                tableName, key, DynamoDbMapOrder.sortedAttributeUpdates(updateData), updateExpression,
                exprAttrNames, DynamoDbMapOrder.sortedItem(exprAttrValues), returnValues, conditionExpression, region,
                returnValuesOnConditionCheckFailure, expectedCheck));

        ObjectNode response = objectMapper.createObjectNode();
        if ("ALL_NEW" .equals(returnValues) && result.newItem() != null) {
            response.set("Attributes", DynamoDbAttributeOrder.shuffled(result.newItem(), randomizeOrder));
        } else if ("ALL_OLD" .equals(returnValues) && result.oldItem() != null) {
            response.set("Attributes", DynamoDbAttributeOrder.shuffled(result.oldItem(), randomizeOrder));
        } else if ("UPDATED_NEW".equals(returnValues) || "UPDATED_OLD".equals(returnValues)) {
            ObjectNode updated = DynamoDbUpdatedAttributes.collect(result.touched(), "UPDATED_NEW".equals(returnValues));
            // AWS omits Attributes when no touched path has a value on that side.
            if (!updated.isEmpty()) {
                response.set("Attributes", DynamoDbAttributeOrder.shuffled(updated, randomizeOrder));
            }
        }
        addItemCollectionMetrics(response, request, tableName, key, region);
        addWriteConsumedCapacity(response, request, tableName, region, key, result.oldItem(), result.newItem());
        return Response.ok(response).build();
    }

    /** The evaluation of Expected, for the service to run against the stored item under the item's lock. */
    private Consumer<JsonNode> legacyExpectedCheck(JsonNode expected, String conditionalOperator,
                                                   String returnValuesOnConditionCheckFailure) {
        if (expected == null) {
            return null;
        }
        return existing -> evaluateLegacyExpected(existing, expected, conditionalOperator,
                returnValuesOnConditionCheckFailure);
    }

    private void evaluateLegacyExpected(JsonNode existing, JsonNode expected, String conditionalOperator,
                                          String returnValuesOnConditionCheckFailure) {
        boolean useOr = "OR".equals(conditionalOperator);
        boolean overall = !useOr;
        Iterator<Map.Entry<String, JsonNode>> fields = expected.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String attrName = entry.getKey();
            JsonNode condition = entry.getValue();
            JsonNode attrValue = existing != null ? existing.get(attrName) : null;
            boolean condResult;
            if (condition.has("Exists") && !JsonNodes.asBoolean(condition.get("Exists"), false)) {
                condResult = attrValue == null;
            } else {
                // Exists:true always carries a Value, so it evaluates as an attribute
                // comparison exactly like a bare Value: must exist AND match.
                condResult = DynamoDbLegacyCondition.matches(attrValue, normalizeLegacyCondition(condition));
            }
            if (useOr) overall = overall || condResult;
            else overall = overall && condResult;
        }
        if (!overall) {
            throw new ConditionalCheckFailedException(
                    "ALL_OLD".equals(returnValuesOnConditionCheckFailure) ? existing : null, existing);
        }
    }

    /**
     * Converts a legacy Expected condition from the {"Value": {...}} form to the
     * {"AttributeValueList": [{...}]} form expected by {@link DynamoDbLegacyCondition}.
     * Operators that already use AttributeValueList (IN, BETWEEN) pass through unchanged.
     */
    private JsonNode normalizeLegacyCondition(JsonNode condition) {
        if (!condition.has("Value") || condition.has("AttributeValueList")) {
            return condition;
        }
        ObjectNode normalized = objectMapper.createObjectNode();
        condition.properties().iterator().forEachRemaining(e -> {
            if (!"Value".equals(e.getKey())) {
                normalized.set(e.getKey(), e.getValue());
            }
        });
        ArrayNode avl = objectMapper.createArrayNode();
        avl.add(condition.get("Value"));
        normalized.set("AttributeValueList", avl);
        return normalized;
    }

    private void addItemCollectionMetrics(ObjectNode response, JsonNode request, String tableName,
                                           JsonNode itemOrKey, String region) {
        if (!wantsItemCollectionMetrics(request) || itemOrKey == null) {
            return;
        }
        try {
            TableDefinition table = dynamoDbService.requireTableForItemCall(tableName, region);
            String pkName = table.getPartitionKeyName();
            JsonNode pkValue = itemOrKey.get(pkName);
            if (pkValue == null || !hasItemCollections(table)) {
                return;
            }
            ObjectNode metrics = itemCollectionEntry(pkName, normalizedKeyValue(pkName, pkValue));
            response.set("ItemCollectionMetrics", metrics);
        } catch (Exception ignored) {}
    }

    private ObjectNode itemCollectionEntry(String partitionKeyName, JsonNode partitionKeyValue) {
        ObjectNode metrics = objectMapper.createObjectNode();
        ObjectNode collKey = objectMapper.createObjectNode();
        collKey.set(partitionKeyName, partitionKeyValue);
        metrics.set("ItemCollectionKey", collKey);
        ArrayNode sizeRange = objectMapper.createArrayNode();
        sizeRange.add(0.0);
        sizeRange.add(1.0);
        metrics.set("SizeEstimateRangeGB", sizeRange);
        return metrics;
    }

    private static boolean wantsItemCollectionMetrics(JsonNode request) {
        return "SIZE".equals(JsonNodes.asText(request.path("ReturnItemCollectionMetrics"), null));
    }

    private static boolean hasItemCollections(TableDefinition table) {
        return table.getLocalSecondaryIndexes() != null && !table.getLocalSecondaryIndexes().isEmpty();
    }

    private ObjectNode buildItemCollectionMetrics(Map<String, List<JsonNode>> keysByTable, String region,
                                                  boolean plainSpelling) {
        ObjectNode result = objectMapper.createObjectNode();
        for (Map.Entry<String, List<JsonNode>> entry : keysByTable.entrySet()) {
            TableDefinition table = dynamoDbService.requireTableForItemCall(entry.getKey(), region);
            if (!hasItemCollections(table)) {
                continue;
            }
            String pkName = table.getPartitionKeyName();
            Set<String> seen = new HashSet<>();
            ArrayNode entries = result.putArray(entry.getKey());
            for (JsonNode keyNode : entry.getValue()) {
                JsonNode value = keyNode.get(pkName);
                JsonNode normalized = normalizedKeyValue(pkName, value);
                if (seen.add(normalized.toString())) {
                    entries.add(itemCollectionEntry(pkName, plainSpelling ? plainNumber(value) : normalized));
                }
            }
        }
        return result;
    }

    private JsonNode normalizedKeyValue(String keyName, JsonNode value) {
        return DynamoDbNumberUtils.normalizeNumbersInItem(objectMapper.createObjectNode().set(keyName, value)).get(keyName);
    }

    private JsonNode plainNumber(JsonNode value) {
        if (!value.has("N")) {
            return value;
        }
        return objectMapper.createObjectNode().put("N", new BigDecimal(JsonNodes.asText(value.get("N"))).toPlainString());
    }

    private ObjectNode batchWriteItemCollectionMetrics(JsonNode requestItems, String region) {
        Map<String, List<JsonNode>> keysByTable = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> entry : requestItems.properties()) {
            List<JsonNode> keys = new ArrayList<>();
            for (JsonNode writeReq : entry.getValue()) {
                keys.add(writeReq.hasNonNull("PutRequest")
                        ? writeReq.get("PutRequest").get("Item")
                        : writeReq.get("DeleteRequest").get("Key"));
            }
            keysByTable.put(entry.getKey(), keys);
        }
        return buildItemCollectionMetrics(keysByTable, region, true);
    }

    private ObjectNode transactWriteItemCollectionMetrics(List<TransactAction> actions,
                                                          Map<String, String> tableArns, String region) {
        Map<String, List<JsonNode>> keysByTable = new LinkedHashMap<>();
        for (TransactAction action : actions) {
            if ("ConditionCheck".equals(action.type())) {
                continue;
            }
            String resolved = DynamoDbTableNames.resolve(JsonNodes.asText(action.op().path("TableName")));
            JsonNode keyNode = "Put".equals(action.type()) ? action.op().get("Item") : action.op().get("Key");
            keysByTable.computeIfAbsent(tableArns.getOrDefault(resolved, resolved),
                    k -> new ArrayList<>()).add(keyNode);
        }
        return buildItemCollectionMetrics(keysByTable, region, false);
    }

    private static void requireReadableStartKey(JsonNode startKey, boolean older) {
        if (startKey == null) {
            return;
        }
        try {
            DynamoDbAttributeValueValidator.requireAttributesInReadOrder(startKey);
        } catch (AwsException e) {
            if (older && DynamoDbAttributeValueValidator.olderValidatorNamesStartKey(e.getMessage())) {
                throw new AwsException("ValidationException",
                        "The provided starting key is invalid: " + e.getMessage(), 400);
            }
            throw e;
        }
    }

    private static final List<String> CONDITIONAL_OPERATORS = List.of("AND", "OR");

    private static void requireValidConditionalOperator(JsonNode request, String filterMember) {
        String conditionalOperator = textOrNull(request, "ConditionalOperator");
        if (conditionalOperator == null) {
            return;
        }
        int conditions = request.path(filterMember).size();
        if (conditions == 0) {
            throw new AwsException("ValidationException",
                    "ConditionalOperator cannot be used without Filter or Expected", 400);
        }
        if (conditions == 1) {
            throw new AwsException("ValidationException",
                    "ConditionalOperator can only be used when Filter or Expected has two or more elements", 400);
        }
        if (!CONDITIONAL_OPERATORS.contains(conditionalOperator)) {
            throw new AwsException("ValidationException", SmithyValidationErrors.notInEnum(conditionalOperator,
                    "conditionalOperator", CONDITIONAL_OPERATORS), 400);
        }
    }

    private static final Set<String> VALID_SELECT = Set.of(
            "ALL_ATTRIBUTES", "ALL_PROJECTED_ATTRIBUTES", "SPECIFIC_ATTRIBUTES", "COUNT");

    private static String selectError(String select) {
        return select == null || VALID_SELECT.contains(select) ? null
                : "Value '" + select + "' at 'select' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [SPECIFIC_ATTRIBUTES, COUNT, ALL_ATTRIBUTES, ALL_PROJECTED_ATTRIBUTES]";
    }

    private static final String SELECT_NEEDS_PROJECTION =
            "Must specify the AttributesToGet or ProjectionExpression when choosing to get SPECIFIC_ATTRIBUTES";

    private Response handleQuery(JsonNode request, String region) {
        readLegacyEntries(request, conditionMembers(false));
        boolean older = readsByOlderValidator(request, false);
        if (older) {
            readValues(request, false).forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
            requireValidOlderRead(request, region, false);
        } else {
            DynamoDbReadMembers.requireWithinLimits(request, "AttributesToGet", "IndexName", "Limit", "TableName");
        }
        String tableName = JsonNodes.asText(request.path("TableName"));
        JsonNode keyConditions = request.has("KeyConditions") ? request.get("KeyConditions") : null;
        JsonNode exprAttrValues = request.has("ExpressionAttributeValues")
                ? request.get("ExpressionAttributeValues") : null;
        JsonNode exprAttrNames = request.has("ExpressionAttributeNames")
                ? request.get("ExpressionAttributeNames") : null;
        String keyConditionExpr = request.has("KeyConditionExpression")
                ? JsonNodes.asText(request.get("KeyConditionExpression")) : null;
        String filterExpr = request.has("FilterExpression")
                ? JsonNodes.asText(request.get("FilterExpression")) : null;
        JsonNode queryFilter = request.has("QueryFilter") ? request.get("QueryFilter") : null;
        JsonNode attributesToGet = request.has("AttributesToGet") ? request.get("AttributesToGet") : null;
        Integer limit = request.has("Limit") ? JsonNodes.asInt(request.get("Limit"), 0) : null;
        Boolean scanIndexForward = request.has("ScanIndexForward")
                ? JsonNodes.asBoolean(request.get("ScanIndexForward"), false) : null;
        String indexName = request.has("IndexName") ? JsonNodes.asText(request.get("IndexName")) : null;
        JsonNode exclusiveStartKey = request.hasNonNull("ExclusiveStartKey")
                ? request.get("ExclusiveStartKey") : null;
        String select = request.has("Select") ? JsonNodes.asText(request.get("Select")) : null;
        String projectionExpression = request.has("ProjectionExpression")
                ? JsonNodes.asText(request.get("ProjectionExpression")) : null;

        requireValidNamesAndCapacity(request, tableName, region);
        if (!older) {
            DynamoDbReadMembers.requireAttributeNames(request.path("AttributesToGet"));
        }

        // DynamoDB counts KeyConditions as a non-expression parameter only next to a KeyConditionExpression.
        rejectMixedParameters(request,
                keyConditionExpr == null
                        ? List.of("AttributesToGet", "QueryFilter", "ConditionalOperator")
                        : List.of("AttributesToGet", "QueryFilter", "ConditionalOperator", "KeyConditions"),
                List.of("ProjectionExpression", "FilterExpression", "KeyConditionExpression"));
        if (older) {
            requireValidOlderFilter(request, "QueryFilter",
                    "FilterExpression and KeyConditionExpression are null", projectionExpression, keyConditionExpr,
                    filterExpr);
        }
        requireValidPlaceholders(exprAttrNames, exprAttrValues, projectionExpression, keyConditionExpr, filterExpr);
        if (!older) {
            requireValidConditionalOperator(request, "QueryFilter");
            DynamoDbLegacyReadConditions.requireValid(queryFilter, "queryFilter", false);
        }

        // Validate empty KCE
        if (keyConditionExpr != null && keyConditionExpr.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Invalid KeyConditionExpression: The expression can not be empty;", 400);
        }
        requireNonEmptyExpression(filterExpr, "FilterExpression");

        DynamoDbExpressionSize.checkRead(keyConditionExpr, "KeyConditionExpression");
        DynamoDbExpressionSize.checkRead(filterExpr, "FilterExpression");
        DynamoDbExpressionSize.checkRead(projectionExpression, "ProjectionExpression");
        ExpressionEvaluator.validateSyntax(keyConditionExpr, "KeyConditionExpression");
        ExpressionEvaluator.validateSyntax(filterExpr, "FilterExpression");
        // DynamoDB reports filter errors first, then key-condition errors, then projection errors.
        ExpressionEvaluator.validateSemantics(filterExpr, "FilterExpression", exprAttrNames, exprAttrValues);
        // Must run before DynamoDbAccessPathValidator below: an unresolved #name there falls
        // through to "Query condition missed key schema element" instead of the real cause.
        ExpressionEvaluator.validateSemantics(keyConditionExpr, "KeyConditionExpression", exprAttrNames, exprAttrValues);
        DynamoDbAccessPathValidator.validateKeyConditionAttributes(keyConditionExpr, exprAttrNames);
        if (!older && keyConditions != null) {
            DynamoDbLegacyReadConditions.requireValid(keyConditions, "keyConditions", false);
            DynamoDbLegacyReadConditions.requireIndexable(keyConditions);
        }
        requireNonEmptyExpression(projectionExpression, "ProjectionExpression");
        ProjectionEvaluator.validateExpression(projectionExpression, exprAttrNames);
        checkUnusedEan(exprAttrNames, extractHashTokens(keyConditionExpr, filterExpr, projectionExpression));
        checkUnusedEav(exprAttrValues, extractColonTokens(keyConditionExpr, filterExpr));

        if (keyConditionExpr == null && keyConditions == null) {
            throw new AwsException("ValidationException",
                    "Either the KeyConditions or KeyConditionExpression parameter must be specified in the request.",
                    400);
        }
        if (older) {
            DynamoDbLegacyReadConditions.requireValid(keyConditions, "keyConditions", true);
        }
        if (keyConditions != null && keyConditions.isEmpty()) {
            throw new AwsException("ValidationException", "Conditions must be at least length 1", 400);
        }

        throwIfPresent(selectError(select));

        boolean hasAttributesToGet = attributesToGet != null && attributesToGet.size() > 0;
        if ("SPECIFIC_ATTRIBUTES".equals(select) && !ProjectionEvaluator.hasProjection(projectionExpression)
                && !hasAttributesToGet) {
            throw SmithyValidationErrors.validationException(
                    SELECT_NEEDS_PROJECTION);
        }
        DynamoDbAccessPathValidator.validateSelection(select, indexName, projectionExpression, attributesToGet);

        if (!older) {
            requireReadableStartKey(exclusiveStartKey, false);
        }
        TableDefinition queryTable = dynamoDbService.requireTableForItemCall(tableName, region);
        DynamoDbAccessPath queryAccessPath = DynamoDbAccessPath.resolve(queryTable, indexName);
        DynamoDbAccessPathValidator.validateQuery(queryTable, queryAccessPath, keyConditions,
                keyConditionExpr, filterExpr, queryFilter, exprAttrNames, exprAttrValues);
        DynamoDbAccessPathValidator.validateGsiProjection(queryTable, queryAccessPath, select,
                projectionExpression, attributesToGet, exprAttrNames);
        rejectConsistentReadOnGsi(request, queryAccessPath);

        if (exclusiveStartKey != null) {
            DynamoDbAccessPathValidator.validateExclusiveStartKey(exclusiveStartKey, queryTable, queryAccessPath);
        }

        boolean fetchItems = queryAccessPath.fetchesFromTable(queryTable, select,
                DynamoDbAccessPathValidator.requestedAttributes(projectionExpression, attributesToGet, exprAttrNames));
        DynamoDbService.QueryResult result = dynamoDbService.query(tableName, keyConditions,
                exprAttrValues, keyConditionExpr, filterExpr, limit, scanIndexForward, indexName,
                exclusiveStartKey, exprAttrNames, region, DynamoDbService.MAX_RESPONSE_BYTES, fetchItems);

        List<JsonNode> queryItems = result.items();
        // Apply QueryFilter (legacy API)
        if (queryFilter != null) {
            final JsonNode qf = queryFilter;
            queryItems = queryItems.stream()
                    .filter(i -> dynamoDbService.matchesScanFilterPublic(i, qf, textOrNull(request, "ConditionalOperator")))
                    .toList();
        }
        // Apply index projection (KEYS_ONLY / INCLUDE) when querying a secondary index
        if (indexName != null && !ProjectionEvaluator.hasProjection(projectionExpression) && attributesToGet == null) {
            queryItems = applyIndexProjection(queryItems, queryTable, queryAccessPath, select);
        }
        if (projectionExpression != null) {
            Function<JsonNode, ObjectNode> projection =
                    ProjectionEvaluator.projector(projectionExpression, exprAttrNames);
            queryItems = queryItems.stream()
                    .map(i -> (JsonNode) projection.apply(i))
                    .toList();
        } else if (attributesToGet != null) {
            Set<String> keep = new HashSet<>();
            attributesToGet.forEach(n -> keep.add(JsonNodes.asText(n)));
            queryItems = queryItems.stream()
                    .map(i -> (JsonNode) ProjectionEvaluator.trimToAttributes((ObjectNode) i, keep))
                    .toList();
        }

        ObjectNode response = objectMapper.createObjectNode();
        if ("COUNT".equals(select)) {
            response.put("Count", queryItems.size());
            response.put("ScannedCount", result.scannedCount());
        } else {
            ArrayNode itemsArray = objectMapper.createArrayNode();
            queryItems.forEach(itemsArray::add);
            response.set("Items", itemsArray);
            response.put("Count", queryItems.size());
            response.put("ScannedCount", result.scannedCount());
        }
        if (result.lastEvaluatedKey() != null) {
            response.set("LastEvaluatedKey", result.lastEvaluatedKey());
        }
        boolean consistentQuery = JsonNodes.asBoolean(request.path("ConsistentRead"), false);
        double units = readCapacityUnits(result.scannedBytes(), consistentQuery);
        double fetchedUnits = readCapacityUnits(result.fetchedBytes(), consistentQuery);
        addConsumedCapacity(response, request, tableName, units, fetchedUnits, queryAccessPath);
        TableDefinition counted = dynamoDbService.findTableWithCountedKeys(tableName, region).orElse(null);
        if (counted != null) {
            JsonNode key = new DynamoDbQuery(queryAccessPath, keyConditions, keyConditionExpr, exprAttrValues,
                    exprAttrNames, true).partitionKey();
            dynamoDbService.keyUsage().count(List.of(DynamoDbKeyCharge.read(counted,
                    queryAccessPath.isGlobalSecondaryIndex() ? indexName : null, key, units + fetchedUnits)));
        }
        return Response.ok(response).build();
    }

    private static void rejectConsistentReadOnGsi(JsonNode request, DynamoDbAccessPath accessPath) {
        if (JsonNodes.asBoolean(request.path("ConsistentRead"), false) && accessPath.isGlobalSecondaryIndex()) {
            throw new AwsException("ValidationException",
                    "Consistent reads are not supported on global secondary indexes", 400);
        }
    }

    private Response handleScan(JsonNode request, String region) {
        readLegacyEntries(request, conditionMembers(true));
        boolean older = readsByOlderValidator(request, true);
        if (older) {
            readValues(request, true).forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
            requireValidOlderRead(request, region, true);
        } else {
            DynamoDbReadMembers.requireWithinLimits(request, "AttributesToGet", "IndexName", "Limit", "Segment",
                    "TableName", "TotalSegments");
        }
        String tableName = JsonNodes.asText(request.path("TableName"));
        String filterExpr = request.has("FilterExpression")
                ? JsonNodes.asText(request.get("FilterExpression")) : null;
        JsonNode exprAttrNames = request.has("ExpressionAttributeNames")
                ? request.get("ExpressionAttributeNames") : null;
        JsonNode exprAttrValues = request.has("ExpressionAttributeValues")
                ? request.get("ExpressionAttributeValues") : null;
        JsonNode scanFilter = request.has("ScanFilter")
                ? request.get("ScanFilter") : null;
        Integer limit = request.has("Limit") ? JsonNodes.asInt(request.get("Limit"), 0) : null;
        JsonNode exclusiveStartKey = request.hasNonNull("ExclusiveStartKey")
                ? request.get("ExclusiveStartKey") : null;
        String select = request.has("Select") ? JsonNodes.asText(request.get("Select")) : null;
        String indexNameScan = request.has("IndexName") ? JsonNodes.asText(request.get("IndexName")) : null;
        String projectionExpressionScan = request.has("ProjectionExpression")
                ? JsonNodes.asText(request.get("ProjectionExpression")) : null;
        JsonNode attributesToGetScan = request.has("AttributesToGet") ? request.get("AttributesToGet") : null;
        Integer segment = request.has("Segment") ? JsonNodes.asInt(request.get("Segment"), 0) : null;
        Integer totalSegments = request.has("TotalSegments") ? JsonNodes.asInt(request.get("TotalSegments"), 0) : null;

        requireValidNamesAndCapacity(request, tableName, region);
        if (!older) {
            DynamoDbReadMembers.requireAttributeNames(request.path("AttributesToGet"));
        }

        rejectMixedParameters(request,
                List.of("AttributesToGet", "ScanFilter", "ConditionalOperator"),
                List.of("ProjectionExpression", "FilterExpression"));
        if (older) {
            requireValidOlderFilter(request, "ScanFilter", "FilterExpression is null", projectionExpressionScan,
                    filterExpr);
        }
        requireValidPlaceholders(exprAttrNames, exprAttrValues, projectionExpressionScan, filterExpr);
        if (!older) {
            requireValidConditionalOperator(request, "ScanFilter");
            DynamoDbLegacyReadConditions.requireValid(scanFilter, "scanFilter", false);
        }

        requireNonEmptyExpression(filterExpr, "FilterExpression");
        DynamoDbExpressionSize.checkReadWithSize(filterExpr, "FilterExpression");
        DynamoDbExpressionSize.checkRead(projectionExpressionScan, "ProjectionExpression");
        ExpressionEvaluator.validateSyntax(filterExpr, "FilterExpression");
        // DynamoDB reports filter errors before projection errors.
        ExpressionEvaluator.validateSemantics(filterExpr, "FilterExpression", exprAttrNames, exprAttrValues);
        requireNonEmptyExpression(projectionExpressionScan, "ProjectionExpression");
        ProjectionEvaluator.validateExpression(projectionExpressionScan, exprAttrNames);

        // Reject ExpressionAttributeNames/Values entries not referenced by any expression (AWS parity, #2893)
        checkUnusedEan(exprAttrNames, extractHashTokens(filterExpr, projectionExpressionScan));
        checkUnusedEav(exprAttrValues, extractColonTokens(filterExpr));

        throwIfPresent(selectError(select));
        boolean hasAttributesToGetScan = attributesToGetScan != null && attributesToGetScan.size() > 0;
        if ("SPECIFIC_ATTRIBUTES".equals(select)
                && !ProjectionEvaluator.hasProjection(projectionExpressionScan) && !hasAttributesToGetScan) {
            throw SmithyValidationErrors.validationException(
                    SELECT_NEEDS_PROJECTION);
        }
        DynamoDbAccessPathValidator.validateSelection(select, indexNameScan,
                projectionExpressionScan, attributesToGetScan);
        if (segment != null && totalSegments == null) {
            throw new AwsException("ValidationException",
                    "The TotalSegments parameter is required but was not present in the request when Segment parameter is present", 400);
        }
        if (totalSegments != null && segment == null) {
            throw new AwsException("ValidationException",
                    "The Segment parameter is required but was not present in the request when parameter TotalSegments is present", 400);
        }
        if (segment != null && totalSegments != null && segment >= totalSegments) {
            throw new AwsException("ValidationException",
                    "The Segment parameter is zero-based and must be less than parameter TotalSegments", 400);
        }

        if (!older) {
            requireReadableStartKey(exclusiveStartKey, false);
        }
        TableDefinition scanTable = dynamoDbService.requireTableForItemCall(tableName, region);
        DynamoDbAccessPath scanAccessPath = DynamoDbAccessPath.resolve(scanTable, indexNameScan);
        DynamoDbAccessPathValidator.validateGsiProjection(scanTable, scanAccessPath, select,
                projectionExpressionScan, attributesToGetScan, exprAttrNames);
        rejectConsistentReadOnGsi(request, scanAccessPath);

        if (exclusiveStartKey != null) {
            DynamoDbAccessPathValidator.validateScanExclusiveStartKey(exclusiveStartKey, scanTable, scanAccessPath);
        }

        boolean fetchItems = scanAccessPath.fetchesFromTable(scanTable, select,
                DynamoDbAccessPathValidator.requestedAttributes(
                        projectionExpressionScan, attributesToGetScan, exprAttrNames));
        DynamoDbService.ScanResult result = dynamoDbService.scan(
                tableName, filterExpr, exprAttrNames, exprAttrValues, scanFilter, limit,
                exclusiveStartKey, indexNameScan, segment, totalSegments,
                textOrNull(request, "ConditionalOperator"), region, fetchItems);

        List<JsonNode> scanItems = result.items();
        // Apply index projection (KEYS_ONLY / INCLUDE) when scanning a secondary index
        if (indexNameScan != null && !ProjectionEvaluator.hasProjection(projectionExpressionScan) && attributesToGetScan == null) {
            scanItems = applyIndexProjection(scanItems, scanTable, scanAccessPath, select);
        }
        if (projectionExpressionScan != null) {
            Function<JsonNode, ObjectNode> projection =
                    ProjectionEvaluator.projector(projectionExpressionScan, exprAttrNames);
            scanItems = scanItems.stream()
                    .map(i -> (JsonNode) projection.apply(i))
                    .toList();
        } else if (attributesToGetScan != null) {
            Set<String> keep = new HashSet<>();
            attributesToGetScan.forEach(n -> keep.add(JsonNodes.asText(n)));
            scanItems = scanItems.stream()
                    .map(i -> (JsonNode) ProjectionEvaluator.trimToAttributes((ObjectNode) i, keep))
                    .toList();
        }

        ObjectNode response = objectMapper.createObjectNode();
        if ("COUNT".equals(select)) {
            response.put("Count", result.items().size());
            response.put("ScannedCount", result.scannedCount());
        } else {
            ArrayNode itemsArray = objectMapper.createArrayNode();
            scanItems.forEach(itemsArray::add);
            response.set("Items", itemsArray);
            response.put("Count", scanItems.size());
            response.put("ScannedCount", result.scannedCount());
        }
        if (result.lastEvaluatedKey() != null) {
            response.set("LastEvaluatedKey", result.lastEvaluatedKey());
        }
        boolean consistentScan = JsonNodes.asBoolean(request.path("ConsistentRead"), false);
        addConsumedCapacity(response, request, tableName, readCapacityUnits(result.readBytes(), consistentScan),
                readCapacityUnits(result.fetchedBytes(), consistentScan), scanAccessPath);
        return Response.ok(response).build();
    }

    private static final int MAX_VECTOR_SEARCH_TOP_K = 100;

    private Response handleSearchVectors(JsonNode request, String region) {
        DynamoDbRequestShapes.requireSearchVectorsMembers(request);
        request.path("ExpressionAttributeValues").forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
        String tableName = JsonNodes.asText(request.path("TableName"));
        String indexName = JsonNodes.asText(request.get("IndexName"));
        String rccSearchError = returnConsumedCapacityError(request);
        if (rccSearchError != null) {
            // No "N validation errors detected" envelope here, unlike every other operation.
            throw new AwsException("ValidationException", rccSearchError, 400);
        }
        String rccSearch = JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE");
        int topK = JsonNodes.asInt(request.get("TopK"), 0);
        if (topK < 1) {
            // AWS names this member TopK and quotes no value, unlike every other member of this
            // family. Measured on real DynamoDB, eu-west-2, 2026-09-23.
            throw SmithyValidationErrors.validationException(
                    "Value at 'TopK' failed to satisfy "
                    + "constraint: Member must have value greater than or equal to 1");
        }
        // Both bounds answer before the table and the index are resolved: AWS reports the range
        // even for a table that does not exist.
        if (topK > MAX_VECTOR_SEARCH_TOP_K) {
            throw new AwsException("ValidationException",
                    "Provided TopK value '" + topK + "' is out of valid range. "
                    + "The value must be between 1 and " + MAX_VECTOR_SEARCH_TOP_K + " inclusive", 400);
        }

        JsonNode exprAttrNames = request.hasNonNull("ExpressionAttributeNames")
                ? request.get("ExpressionAttributeNames") : null;
        JsonNode exprAttrValues = request.hasNonNull("ExpressionAttributeValues")
                ? request.get("ExpressionAttributeValues") : null;
        String searchCondition = request.hasNonNull("SearchConditionExpression")
                ? JsonNodes.asText(request.get("SearchConditionExpression")) : null;
        String projectionExpression = request.hasNonNull("ProjectionExpression")
                ? JsonNodes.asText(request.get("ProjectionExpression")) : null;

        // AWS answers all of these before it looks up the table.
        requireValidPlaceholderMaps(exprAttrNames, exprAttrValues);
        boolean hasCondition = searchCondition != null && !searchCondition.isBlank();
        if (!hasCondition) {
            if (!ProjectionEvaluator.hasProjection(projectionExpression)) {
                requireAbsentWithoutExpression(exprAttrNames, "ExpressionAttributeNames");
            }
            requireAbsentWithoutExpression(exprAttrValues, "ExpressionAttributeValues");
        }
        DynamoDbExpressionSize.checkRead(projectionExpression, "ProjectionExpression");
        ProjectionEvaluator.validateExpression(projectionExpression, exprAttrNames);
        DynamoDbExpressionSize.checkRead(searchCondition, "SearchConditionExpression");
        ExpressionEvaluator.Expr condition =
                DynamoDbVectorSearch.parseSearchCondition(searchCondition, exprAttrNames, exprAttrValues);
        checkUnusedEan(exprAttrNames, extractHashTokens(searchCondition, projectionExpression));
        checkUnusedEav(exprAttrValues, extractColonTokens(searchCondition));

        TableDefinition table = dynamoDbService.settledTable(tableName, region);
        VectorIndex index = requireSearchableVectorIndex(table, indexName);

        List<DynamoDbVectorSearch.Hit> hits = DynamoDbVectorSearch.search(table, index,
                dynamoDbService.liveItems(table, region),
                request.path("SearchVector"), topK, condition,
                exprAttrNames, exprAttrValues, projectionExpression);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode searchResults = objectMapper.createArrayNode();
        for (DynamoDbVectorSearch.Hit hit : hits) {
            ObjectNode searchResult = objectMapper.createObjectNode();
            searchResult.set("Item", hit.item());
            searchResult.put("Score", hit.score());
            searchResults.add(searchResult);
        }
        response.set("SearchResults", searchResults);
        if (!"NONE".equals(rccSearch)) {
            ObjectNode consumedCapacity = objectMapper.createObjectNode();
            consumedCapacity.put("VectorSearchRequestBytes", DynamoDbVectorSearch.requestBytes(table, index, hits,
                    projectionExpression, exprAttrNames));
            response.set("ConsumedCapacity", consumedCapacity);
        }
        return Response.ok(response).build();
    }

    /**
     * The vector index a search may run against.
     *
     * <p>An index still in its resource allocation phase answers as if the table did not have it,
     * which is the wording AWS uses there and what the documented readiness wait retries on.
     */
    private VectorIndex requireSearchableVectorIndex(TableDefinition table, String indexName) {
        VectorIndex index = table.findVectorIndex(indexName).orElse(null);
        if (index == null) {
            throw new AwsException("ValidationException",
                    "The table does not have the specified index: " + indexName, 400);
        }
        if ("CREATING".equals(index.getIndexStatus())) {
            if (!dynamoDbService.isVectorIndexBackfilling(index)) {
                throw new AwsException("ValidationException",
                        "The table does not have the specified index: " + indexName, 400);
            }
            throw new AwsException("ValidationException",
                    "Cannot search backfilling vector index: " + indexName, 400);
        }
        return index;
    }

    private static Stream<JsonNode> batchWriteValues(JsonNode requestItems) {
        return requestItems.valueStream().flatMap(JsonNode::valueStream)
                .flatMap(write -> Stream.of(write.path("PutRequest").path("Item"),
                        write.path("DeleteRequest").path("Key")))
                .flatMap(JsonNode::valueStream);
    }

    private Response handleBatchWriteItem(JsonNode request, String region) {
        JsonNode requestItems = request.get("RequestItems");
        DynamoDbBatchRequestItems.requireValid(request, region, dynamoDbService.partitionOf(region), true);
        batchWriteValues(requestItems).forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
        dynamoDbService.requireOneAccount(requestItems.propertyNames(), region);
        Map<String, List<JsonNode>> items = new HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> tables = requestItems.properties().iterator();
        while (tables.hasNext()) {
            Map.Entry<String, JsonNode> entry = tables.next();
            List<JsonNode> writes = new ArrayList<>();
            for (JsonNode writeReq : entry.getValue()) {
                DynamoDbAttributeValueValidator.requireNestingWithinLimit(writeReq.path("PutRequest").get("Item"));
                writes.add(writeReq);
            }
            items.put(entry.getKey(), writes);
        }

        // BatchWriteItem still reads a value the way a PartiQL parameter is read.
        for (List<JsonNode> writes : items.values()) {
            for (JsonNode writeReq : writes) {
                requirePartiQLMembers(writeReq.path("PutRequest").path("Item"), 1);
                requirePartiQLMembers(writeReq.path("DeleteRequest").path("Key"), 1);
            }
        }

        DynamoDbService.requireBatchWriteCount(items);

        for (Map.Entry<String, List<JsonNode>> entry : items.entrySet()) {
            TableDefinition bwTable = dynamoDbService.requireTableForItemCall(entry.getKey(), region);
            Set<String> seen = new HashSet<>();
            for (JsonNode writeReq : entry.getValue()) {
                JsonNode keyNode = writeReq.hasNonNull("PutRequest")
                        ? writeReq.get("PutRequest").get("Item")
                        : writeReq.get("DeleteRequest").get("Key");
                String key = dynamoDbService.buildItemKey(bwTable, keyNode, writeReq.hasNonNull("PutRequest")
                        ? DynamoDbService.KeySurface.BATCH_WRITE : DynamoDbService.KeySurface.BATCH_DELETE);
                if (!seen.add(key)) {
                    throw new AwsException("ValidationException",
                            "Provided list of item keys contains duplicates", 400);
                }
            }
        }

        // The per-table write cost needs the stored images from before the batch runs.
        String returnCCBatch = JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE");
        boolean returnsCosts = !"NONE".equals(returnCCBatch);
        Map<String, DynamoDbWriteCapacity.Cost> costs = new LinkedHashMap<>();
        List<DynamoDbKeyCharge> charges = new ArrayList<>();
        if (returnsCosts || dynamoDbService.keyUsage().isOn()) {
            for (Map.Entry<String, List<JsonNode>> entry : items.entrySet()) {
                boolean counted = dynamoDbService.findTableWithCountedKeys(entry.getKey(), region).isPresent();
                if (!returnsCosts && !counted) {
                    continue;
                }
                TableDefinition costTable = dynamoDbService.requireTableForItemCall(entry.getKey(), region);
                for (JsonNode writeReq : entry.getValue()) {
                    ObjectNode newItem = writeReq.hasNonNull("PutRequest")
                            ? DynamoDbNumberUtils.normalizeNumbersInItem(writeReq.get("PutRequest").get("Item"))
                            : null;
                    JsonNode keyNode = writeReq.hasNonNull("PutRequest")
                            ? writeReq.get("PutRequest").get("Item")
                            : writeReq.get("DeleteRequest").get("Key");
                    JsonNode previous = dynamoDbService.getItem(entry.getKey(),
                            DynamoDbKeyAttributes.of(keyNode, costTable), region);
                    DynamoDbWriteCapacity.Cost cost = DynamoDbWriteCapacity.forWrite(costTable, previous, newItem);
                    if (returnsCosts) {
                        costs.merge(entry.getKey(), cost, DynamoDbWriteCapacity.Cost::plus);
                    }
                    if (counted) {
                        charges.addAll(DynamoDbKeyCharge.ofWrite(costTable, keyNode, previous, newItem, cost));
                    }
                }
            }
        }

        ObjectNode collectionMetrics = wantsItemCollectionMetrics(request)
                ? batchWriteItemCollectionMetrics(requestItems, region) : null;

        dynamoDbService.batchWriteItem(withSortedPutItems(items), region);
        dynamoDbService.keyUsage().count(charges);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("UnprocessedItems", objectMapper.createObjectNode());
        if (collectionMetrics != null) {
            response.set("ItemCollectionMetrics", collectionMetrics);
        }
        if (returnsCosts) {
            ArrayNode ccArray = objectMapper.createArrayNode();
            for (Map.Entry<String, DynamoDbWriteCapacity.Cost> entry : costs.entrySet()) {
                ccArray.add(writeCapacityNode(entry.getKey(), entry.getValue(),
                        "INDEXES".equals(returnCCBatch)));
            }
            response.set("ConsumedCapacity", ccArray);
        }
        return Response.ok(response).build();
    }

    private static Map<String, List<JsonNode>> withSortedPutItems(Map<String, List<JsonNode>> items) {
        Map<String, List<JsonNode>> sorted = new LinkedHashMap<>();
        for (Map.Entry<String, List<JsonNode>> entry : items.entrySet()) {
            List<JsonNode> writes = new ArrayList<>(entry.getValue().size());
            for (JsonNode writeReq : entry.getValue()) {
                writes.add(DynamoDbMapOrder.withSortedMember(writeReq, "PutRequest", "Item"));
            }
            sorted.put(entry.getKey(), writes);
        }
        return sorted;
    }

    private Response handleBatchGetItem(JsonNode request, String region) {
        JsonNode requestItems = request.get("RequestItems");
        DynamoDbBatchRequestItems.requireValid(request, region, dynamoDbService.partitionOf(region), false);
        boolean older = DynamoDbBatchRequestItems.readsByOlderValidator(requestItems);
        DynamoDbBatchRequestItems.keyValues(requestItems)
                .forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
        Map<String, JsonNode> items = new HashMap<>();
        Iterator<Map.Entry<String, JsonNode>> tables = requestItems.properties().iterator();
        while (tables.hasNext()) {
            Map.Entry<String, JsonNode> entry = tables.next();
            items.put(entry.getKey(), entry.getValue());
        }

        // DynamoDB checks one table entry at a time, in an order that changes per request. It compares
        // each entry's account and projection style with those of the entries before it.
        String firstTable = null;
        boolean usesAttributesToGet = false;
        boolean usesProjectionExpression = false;
        for (Map.Entry<String, JsonNode> entry : requestItems.properties()) {
            if (firstTable == null) {
                firstTable = entry.getKey();
            }
            dynamoDbService.requireOneAccount(List.of(firstTable, entry.getKey()), region);
            JsonNode tableRequest = entry.getValue();
            usesAttributesToGet |= tableRequest.hasNonNull("AttributesToGet");
            usesProjectionExpression |= tableRequest.hasNonNull("ProjectionExpression");
            if (usesAttributesToGet && usesProjectionExpression) {
                throw new AwsException("ValidationException",
                        "Can not use both expression and non-expression parameters in the same request: "
                        + "Non-expression parameters: {AttributesToGet} Expression parameters: {ProjectionExpression}",
                        400);
            }

            JsonNode projection = tableRequest.path("ProjectionExpression");
            if (older && !projection.isString()) {
                requireAbsentWithoutExpression(tableRequest.get("ExpressionAttributeNames"),
                        "ExpressionAttributeNames");
            }
            DynamoDbReadMembers.requireAttributeNames(tableRequest.path("AttributesToGet"));
            requireValidPlaceholders(tableRequest.get("ExpressionAttributeNames"), null, projection.stringValue(null));
            if (projection.isString()) {
                requireNonEmptyExpression(JsonNodes.asText(projection), "ProjectionExpression");
                DynamoDbExpressionSize.checkRead(JsonNodes.asText(projection), "ProjectionExpression");
                ProjectionEvaluator.validateExpression(JsonNodes.asText(projection),
                        tableRequest.get("ExpressionAttributeNames"));
                checkUnusedEan(tableRequest.get("ExpressionAttributeNames"),
                        extractHashTokens(JsonNodes.asText(projection)));
            }

            // The older validator reads the values of a key before it compares that key with the ones before it.
            // The newer one compares all keys as sent before it reads a value, and refuses NULL while it does.
            Set<JsonNode> sent = new HashSet<>();
            for (JsonNode key : tableRequest.path("Keys")) {
                if (older) {
                    DynamoDbAttributeValueValidator.requireAttributesInReadOrder(key);
                } else if (key.valueStream().anyMatch(value -> value.has("NULL"))) {
                    throw new AwsException("ValidationException", DynamoDbAttributeValueValidator.NULL_VALUE, 400);
                }
                if (!sent.add(key)) {
                    throw new AwsException("ValidationException",
                            "Provided list of item keys contains duplicates", 400);
                }
            }
            if (!older) {
                tableRequest.path("Keys").forEach(DynamoDbAttributeValueValidator::requireAttributesInReadOrder);
            }
        }

        DynamoDbBatchRequestItems.requireCount(
                items.values().stream().mapToInt(entry -> entry.path("Keys").size()).sum(), 100, "BatchGetItem");

        // The table can be replaced during the read, and its keys then no longer fit, so the units use this definition.
        Map<String, TableDefinition> tablesRead = new HashMap<>();
        for (Map.Entry<String, JsonNode> entry : items.entrySet()) {
            TableDefinition bgTable = dynamoDbService.requireTableForItemCall(entry.getKey(), region);
            tablesRead.put(entry.getKey(), bgTable);
            JsonNode keys = entry.getValue().get("Keys");
            if (keys == null || !keys.isArray()) continue;
            Set<String> seen = new HashSet<>();
            for (JsonNode key : keys) {
                String itemKey = dynamoDbService.buildItemKey(bgTable, key);
                dynamoDbService.requireKeyElementsOnly(bgTable, key);
                if (!seen.add(itemKey)) {
                    throw new AwsException("ValidationException",
                            "Provided list of item keys contains duplicates", 400);
                }
            }
        }

        DynamoDbService.BatchGetResult result = dynamoDbService.batchGetItem(items, region);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode responses = objectMapper.createObjectNode();
        boolean capacityRequested = !"NONE".equals(JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE"));
        Map<String, Double> unitsByTable = new LinkedHashMap<>();
        for (Map.Entry<String, List<JsonNode>> entry : result.responses().entrySet()) {
            String tblName = entry.getKey();
            JsonNode tableRequest = requestItems.get(tblName);
            String projExpr = tableRequest != null && tableRequest.has("ProjectionExpression")
                    ? JsonNodes.asText(tableRequest.get("ProjectionExpression")) : null;
            JsonNode exprNames = tableRequest != null && tableRequest.has("ExpressionAttributeNames")
                    ? tableRequest.get("ExpressionAttributeNames") : null;
            JsonNode attrToGet = tableRequest != null && tableRequest.has("AttributesToGet")
                    ? tableRequest.get("AttributesToGet") : null;
            ArrayNode tableItems = objectMapper.createArrayNode();
            Function<JsonNode, ObjectNode> projection = projExpr != null
                    ? ProjectionEvaluator.projector(projExpr, exprNames) : null;
            for (JsonNode item : entry.getValue()) {
                JsonNode projected;
                if (projection != null) {
                    projected = projection.apply(item);
                } else if (attrToGet != null) {
                    Set<String> keep = new HashSet<>();
                    attrToGet.forEach(n -> keep.add(JsonNodes.asText(n)));
                    projected = ProjectionEvaluator.trimToAttributes((ObjectNode) item, keep);
                } else {
                    projected = item;
                }
                tableItems.add(projected);
            }
            responses.set(tblName, tableItems);
            TableDefinition table = tablesRead.get(tblName);
            boolean counted = dynamoDbService.keyUsage().isOn() && dynamoDbService.keyUsage().counts(table);
            if (counted || capacityRequested) {
                List<DynamoDbKeyCharge> charges = batchGetCharges(table, tableRequest, entry.getValue());
                unitsByTable.put(tblName, charges.stream().mapToDouble(DynamoDbKeyCharge::units).sum());
                if (counted) {
                    dynamoDbService.keyUsage().count(charges);
                }
            }
        }
        response.set("Responses", responses);
        response.set("UnprocessedKeys", objectMapper.createObjectNode());
        addBatchConsumedCapacity(response, request, unitsByTable);
        return Response.ok(response).build();
    }

    /** Each key costs what a GetItem of the whole item costs, even a missing or projected one. */
    private List<DynamoDbKeyCharge> batchGetCharges(TableDefinition table, JsonNode tableRequest,
                                                    List<JsonNode> found) {
        boolean consistentRead = JsonNodes.asBoolean(tableRequest.path("ConsistentRead"), false);
        List<DynamoDbKeyCharge> charges = new ArrayList<>();
        Set<String> foundKeys = new HashSet<>();
        for (JsonNode item : found) {
            foundKeys.add(dynamoDbService.buildItemKey(table, item));
            charges.add(DynamoDbKeyCharge.read(table, null, item,
                    readCapacityUnits(DynamoDbItemSize.billedItemSize(table, item), consistentRead)));
        }
        for (JsonNode key : tableRequest.path("Keys")) {
            if (!foundKeys.contains(dynamoDbService.buildItemKey(table, key))) {
                charges.add(DynamoDbKeyCharge.read(table, null, key, readCapacityUnits(0, consistentRead)));
            }
        }
        return charges;
    }

    private Response handleUpdateTable(JsonNode request, boolean fromApi, String region) {
        requireMember(request, "TableName", "tableName");
        String tableName = JsonNodes.asText(request.path("TableName"));
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        requireUpdateEntries(request);
        requireKnownTableClass(textOrNull(request, "TableClass"));
        throwValidationErrors(updateTableViolations(request));
        Throughput throughput = null;
        if (request.hasNonNull("ProvisionedThroughput")) {
            throughput = parseThroughput(request.get("ProvisionedThroughput"));
        }
        DynamoDbUpdateTableChecks.requireAnyChange(request);
        DynamoDbUpdateTableChecks.requireThroughputToFitBilling(request);
        DynamoDbCapacityQuotas.requireThroughputInBounds(request);
        requireSupportedSseSpecification(request);
        DynamoDbUpdateTableChecks.requireDistinctIndexNames(request);

        JsonNode replicaUpdates = request.path("ReplicaUpdates");
        List<String> addRegions = new ArrayList<>();
        List<String> removeRegions = new ArrayList<>();
        List<String> updateRegions = new ArrayList<>();
        List<DynamoDbReplicaSettings> replicaSettings = new ArrayList<>();
        if (replicaUpdates.isArray()) {
            for (JsonNode update : replicaUpdates) {
                JsonNode create = update.path("Create");
                if (create.isObject()) {
                    addRegions.add(JsonNodes.asText(create.get("RegionName")));
                    replicaSettings.add(DynamoDbReplicaSettings.of(create));
                }
                JsonNode delete = update.path("Delete");
                if (delete.isObject()) {
                    removeRegions.add(JsonNodes.asText(delete.get("RegionName")));
                }
                JsonNode updateNode = update.path("Update");
                if (updateNode.isObject()) {
                    updateRegions.add(JsonNodes.asText(updateNode.get("RegionName")));
                    replicaSettings.add(DynamoDbReplicaSettings.of(updateNode));
                }
            }
        }

        List<AttributeDefinition> newAttrDefs = new ArrayList<>();
        JsonNode attrDefsNode = request.path("AttributeDefinitions");
        if (!attrDefsNode.isMissingNode() && attrDefsNode.isArray()) {
            for (JsonNode ad : attrDefsNode) {
                newAttrDefs.add(new AttributeDefinition(
                        JsonNodes.asText(ad.path("AttributeName")),
                        JsonNodes.asText(ad.path("AttributeType"))));
            }
        }

        List<GlobalSecondaryIndex> gsiCreates = new ArrayList<>();
        List<String> gsiDeletes = new ArrayList<>();
        List<GsiThroughputUpdate> gsiThroughputUpdates = new ArrayList<>();
        JsonNode gsiUpdates = request.path("GlobalSecondaryIndexUpdates");
        if (!gsiUpdates.isMissingNode() && gsiUpdates.isArray()) {
            DynamoDbUpdateTableChecks.requireOneActionPerIndex(request);
            for (JsonNode update : gsiUpdates) {
                JsonNode createNode = update.path("Create");
                if (createNode.isObject()) {
                    String indexName = JsonNodes.asText(createNode.get("IndexName"));
                    List<KeySchemaElement> gsiKeySchema = new ArrayList<>();
                    createNode.path("KeySchema").forEach(ks ->
                            gsiKeySchema.add(new KeySchemaElement(
                                    JsonNodes.asText(ks.path("AttributeName")),
                                    JsonNodes.asText(ks.path("KeyType")))));
                    String projectionType = JsonNodes.asText(createNode.path("Projection").path("ProjectionType"), null);
                    List<String> nonKeyAttributes =
                            readNonKeyAttributes(createNode.path("Projection").path("NonKeyAttributes"));
                    if (!request.hasNonNull("AttributeDefinitions")) {
                        throw invalidParameterValues("AttributeDefinitions is not specified for index: " + indexName);
                    }
                    DynamoDbKeySchemaChecks.requireGlobalIndexKeys(gsiKeySchema, newAttrDefs);
                    DynamoDbUpdateTableChecks.requireNewIndexToFitBilling(request, createNode);
                    if (projectionType == null) {
                        throw invalidParameterValues("Unknown ProjectionType: null");
                    }
                    validateProjectionSpec(projectionType, nonKeyAttributes);
                    GlobalSecondaryIndex newGsi = new GlobalSecondaryIndex(indexName, gsiKeySchema, null, projectionType, nonKeyAttributes);
                    newGsi.setThroughputGiven(createNode.hasNonNull("ProvisionedThroughput"));
                    JsonNode newGsiPt = createNode.path("ProvisionedThroughput");
                    if (!newGsiPt.isMissingNode()) {
                        newGsi.getProvisionedThroughput().setReadCapacityUnits(capacityUnits(newGsiPt.path("ReadCapacityUnits"), 0));
                        newGsi.getProvisionedThroughput().setWriteCapacityUnits(capacityUnits(newGsiPt.path("WriteCapacityUnits"), 0));
                    }
                    JsonNode newGsiOnDemand = createNode.path("OnDemandThroughput");
                    if (newGsiOnDemand.isObject()) {
                        if (newGsiOnDemand.has("MaxReadRequestUnits")) {
                            newGsi.setOnDemandMaxReadRequestUnits(JsonNodes.asInt(newGsiOnDemand.get("MaxReadRequestUnits"), 0));
                        }
                        if (newGsiOnDemand.has("MaxWriteRequestUnits")) {
                            newGsi.setOnDemandMaxWriteRequestUnits(JsonNodes.asInt(newGsiOnDemand.get("MaxWriteRequestUnits"), 0));
                        }
                    }
                    setWarmThroughput(newGsi, parseWarmThroughput(createNode.path("WarmThroughput")));
                    gsiCreates.add(newGsi);
                }
                JsonNode deleteNode = update.path("Delete");
                if (deleteNode.isObject()) {
                    gsiDeletes.add(JsonNodes.asText(deleteNode.get("IndexName")));
                }
                JsonNode updateNode = update.path("Update");
                if (updateNode.isObject()) {
                    JsonNode gsiPt = updateNode.path("ProvisionedThroughput");
                    String indexName = JsonNodes.asText(updateNode.get("IndexName"));
                    DynamoDbUpdateTableChecks.requireIndexUpdateToFitBilling(request, updateNode);
                    gsiThroughputUpdates.add(new GsiThroughputUpdate(indexName,
                            gsiPt.isObject() ? parseThroughput(gsiPt) : null,
                            parseOnDemandThroughput(updateNode.path("OnDemandThroughput")),
                            parseWarmThroughput(updateNode.path("WarmThroughput"))));
                }
            }
        }

        List<DynamoDbService.VectorIndexCreate> vectorCreates = new ArrayList<>();
        List<String> vectorDeletes = new ArrayList<>();
        DynamoDbVectorIndexChecks.requireOneActionPerUpdate(request);
        JsonNode vectorIndexUpdates = request.path("VectorIndexUpdates");
        if (vectorIndexUpdates.isArray()) {
            // AWS reports a per-member constraint under the position in this array, which a
            // create shares with the deletes beside it.
            int updatePosition = 0;
            for (JsonNode update : vectorIndexUpdates) {
                updatePosition++;
                JsonNode createNode = update.path("Create");
                if (createNode.isObject()) {
                    String memberPath = "vectorIndexUpdates." + updatePosition + ".member.create";
                    DynamoDbVectorIndexChecks.requireValidNewIndex(createNode, newAttrDefs);
                    vectorCreates.add(new DynamoDbService.VectorIndexCreate(
                            parseVectorIndex(createNode, memberPath), memberPath));
                }
                JsonNode deleteNode = update.path("Delete");
                if (deleteNode.isObject()) {
                    vectorDeletes.add(JsonNodes.asText(deleteNode.path("IndexName"), null));
                }
            }
        }

        boolean hasWitness = request.hasNonNull("GlobalTableWitnessUpdates")
                && dynamoDbService.findTable(tableName, region)
                        .filter(table -> table.getWitnessRegion() != null).isPresent();
        DynamoDbUpdateTableChecks.requireSeparateGlobalTableChange(request, hasWitness);
        TableSettings settings = parseTableSettings(request);
        requireStreamViewTypeToMatchStatus(settings);

        if (fromApi) {
            DynamoDbUpdateTableChecks.requireChangesToCombine(request);
        }
        if (!(gsiCreates.isEmpty() && gsiDeletes.isEmpty()) && "PAY_PER_REQUEST".equals(settings.billingMode())
                && dynamoDbService.findTable(tableName, region)
                        .filter(table -> !"PAY_PER_REQUEST".equals(table.getBillingMode())).isPresent()) {
            throw invalidParameterValues(DynamoDbUpdateTableChecks.INDEX_CHANGE_DURING_IOPS_UPDATE);
        }
        DynamoDbUpdateTableChecks.requireReplicaActionsToCombine(request, region,
                dynamoDbService.unknownRegionsAllowed());
        if (request.hasNonNull("DisassociationProtectionEnabled")) {
            boolean enabled = request.get("DisassociationProtectionEnabled").asBoolean();
            return updatedGlobalTable(tableName, region,
                    () -> dynamoDbService.setDisassociationProtection(tableName, enabled, region));
        }
        if (DynamoDbUpdateTableChecks.disassociatesReplica(request)) {
            return updatedGlobalTable(tableName, region, () -> dynamoDbService.disassociateReplica(tableName, region));
        }

        TableDefinition before = dynamoDbService.findTable(tableName, region).orElse(null);
        // An Update of the home Region changes the table itself. Updates of other Regions may stand beside it.
        DynamoDbReplicaSettings home = before == null ? null : replicaSettings.stream()
                .filter(replica -> replica.region().equals(before.getGlobalTableHomeRegion())).findFirst().orElse(null);
        if (home != null) {
            throughput = home.limits().throughput();
            gsiThroughputUpdates.addAll(home.indexUpdates());
            settings = home.tableSettings();
        }

        UpdateTableRequest update = new UpdateTableRequest(tableName, throughput, newAttrDefs, gsiCreates, gsiDeletes,
                gsiThroughputUpdates, vectorCreates, vectorDeletes, addRegions, removeRegions, updateRegions,
                replicaSettings, settings, parseWarmThroughput(request.path("WarmThroughput")), true,
                new ConsistencyChange(DynamoDbUpdateTableChecks.isStrong(request),
                        DynamoDbUpdateTableChecks.witnessRegion(request, "Create"),
                        DynamoDbUpdateTableChecks.witnessRegion(request, "Delete")));
        boolean startsWindow = before != null && changesTableState(before, throughput, settings);
        ObjectNode tableNode;
        // The windows' timers take this lock too, so none can end a window before the answer is built.
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            requireIndexUpdatesToFitTable(update, region);
            List<Consumer<TableDefinition>> overrideChanges = !fromApi ? List.of()
                    : dynamoDbService.findTable(tableName, region)
                            .filter(current -> current.getGlobalTableHomeRegion() != null)
                            .map(current -> home != null ? List.<Consumer<TableDefinition>>of(
                                    home.valuesOf(current)::fillReplicas)
                                    : DynamoDbReplicaSettings.replacedBy(update, current)).orElse(List.of());
            try {
                TableDefinition table = tableService.updateTable(update, region);
                if (!overrideChanges.isEmpty()) {
                    table = dynamoDbService.updateReplicaSettings(tableName, region,
                            stored -> overrideChanges.forEach(change -> change.accept(stored)));
                }
                if (startsWindow) {
                    table = dynamoDbService.startUpdatingWindow(table, region);
                }
                tableNode = tableToNode(table);
            } finally {
                // An update that fails after it stored a new index or throughput still leaves it a window to end.
                if (before != null) {
                    dynamoDbService.startIndexWindows(before, region);
                    dynamoDbService.startIopsWindow(before, region);
                }
            }
        }
        markWarmThroughputUpdating(tableNode, request);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("TableDescription", tableNode);
        return Response.ok(response).build();
    }

    private void requireIndexUpdatesToFitTable(UpdateTableRequest update, String region) {
        if (update.gsiUpdates().isEmpty()) {
            return;
        }
        Throughput throughput = update.provisionedThroughput();
        TableSettings settings = update.settings();
        TableDefinition currentTable = dynamoDbService.describeTable(update.tableName(), region);
        DynamoDbService.requireNotCreatingOrDeleting(currentTable);
        // DynamoDB refuses a table throughput change before the quota and index checks below.
        dynamoDbService.requireNoChangeDuringIndexAllocation(update.tableName(), throughput != null,
                settings.billingMode(), false, false, null, region);
        dynamoDbService.requireNoChangeDuringIopsUpdate(update.tableName(), throughput != null, settings.billingMode(),
                settings.streamEnabled() != null, settings.tableClass() != null,
                !update.gsiCreates().isEmpty() || !update.gsiDeletes().isEmpty(), region);
        String billingMode = NativeDynamoDbTableService.billingModeAfter(settings.billingMode(), currentTable);
        NativeDynamoDbTableService.requireNoThroughputOnDemand(billingMode, throughput != null);
        boolean onDemand = "PAY_PER_REQUEST".equals(billingMode);
        if (throughput != null) {
            DynamoDbCapacityQuotas.requireWithinTableQuota(
                    throughput.readCapacityUnits(), throughput.writeCapacityUnits(), region);
        }
        for (GsiThroughputUpdate gsiUpdate : update.gsiUpdates()) {
            Throughput gsiThroughput = gsiUpdate.provisionedThroughput();
            if (gsiThroughput != null && !onDemand) {
                DynamoDbCapacityQuotas.requireWithinIndexQuota(gsiUpdate.indexName(),
                        gsiThroughput.readCapacityUnits(), gsiThroughput.writeCapacityUnits(), region);
            }
        }
        for (GsiThroughputUpdate gsiUpdate : update.gsiUpdates()) {
            String indexName = gsiUpdate.indexName();
            if (update.gsiDeletes().contains(indexName)) {
                throw new AwsException("ValidationException",
                        "Cannot delete and update the same index: " + indexName, 400);
            }
            if (currentTable.findGsi(indexName).isEmpty()) {
                if (gsiUpdate.warmThroughput() != null && gsiUpdate.provisionedThroughput() == null
                        && gsiUpdate.onDemandThroughput() == null) {
                    // AWS answers a warm-only update of a missing index with InternalFailure.
                    throw new AwsException("InternalFailure", null, 500);
                }
                throw DynamoDbService.missingGsi(indexName, currentTable.getTableName());
            }
            if (currentTable.findGsi(indexName).filter(GlobalSecondaryIndex::inAllocation).isPresent()) {
                throw new AwsException("ResourceInUseException",
                        DynamoDbService.RESOURCE_IN_USE + "Index is being created but is "
                        + "not backfilling yet.  Table: " + currentTable.getTableName()
                        + " Index: " + indexName, 400);
            }
            if (onDemand && !gsiUpdate.fitsOnDemandTable()) {
                throw DynamoDbUpdateTableChecks.indexThroughputOnDemand(indexName);
            }
        }
    }

    private Response updatedGlobalTable(String tableName, String region, Supplier<TableDefinition> change) {
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            TableDefinition table = dynamoDbService.startUpdatingWindow(change.get(), region);
            ObjectNode response = objectMapper.createObjectNode();
            response.set("TableDescription", tableToNode(table));
            return Response.ok(response).build();
        }
    }

    private static boolean changesTableState(TableDefinition before, Throughput throughput, TableSettings settings) {
        String billingBefore = before.getBillingMode() != null ? before.getBillingMode() : "PROVISIONED";
        String classBefore = before.getTableClass() != null ? before.getTableClass() : "STANDARD";
        return throughput != null
                || (settings.billingMode() != null && !settings.billingMode().equals(billingBefore))
                || settings.streamEnabled() != null
                || (settings.tableClass() != null && !settings.tableClass().equals(classBefore));
    }

    private static Throughput parseThroughput(JsonNode pt) {
        Long readCapacity = pt.has("ReadCapacityUnits") ? capacityUnits(pt.get("ReadCapacityUnits"), 0L) : null;
        Long writeCapacity = pt.has("WriteCapacityUnits") ? capacityUnits(pt.get("WriteCapacityUnits"), 0L) : null;
        return new Throughput(readCapacity, writeCapacity);
    }

    private Response handleDescribeTimeToLive(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        TableDefinition table = dynamoDbService.describeTable(tableName, region);
        String tableStatus = table.getTableStatus();
        if ("CREATING".equals(tableStatus) || "DELETING".equals(tableStatus)) {
            throw new AwsException("ValidationException", "Cannot describe time to live while table is in "
                    + tableStatus + " state: Current table state is " + tableStatus, 400);
        }

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode ttlDesc = objectMapper.createObjectNode();
        if (table.isTtlActive()) {
            ttlDesc.put("TimeToLiveStatus", "ENABLED");
            ttlDesc.put("AttributeName", table.getTtlAttributeName());
        } else {
            ttlDesc.put("TimeToLiveStatus", "DISABLED");
        }
        response.set("TimeToLiveDescription", ttlDesc);
        return Response.ok(response).build();
    }

    private Response handleUpdateTimeToLive(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        JsonNode spec = request.path("TimeToLiveSpecification");
        if (spec.isMissingNode() || spec.isNull()) {
            throwValidationErrors(List.of(SmithyValidationErrors.notNull("timeToLiveSpecification")));
        }
        List<String> violations = new ArrayList<>();
        String ttlAttributeName = JsonNodes.asText(spec.path("AttributeName"), null);
        String attributePath = "timeToLiveSpecification.attributeName";
        if (ttlAttributeName == null) {
            violations.add(SmithyValidationErrors.notNull(attributePath));
        } else {
            String lengthViolation = SmithyValidationErrors.lengthOutOfRange(attributePath, ttlAttributeName, 1, 255);
            if (lengthViolation != null) {
                violations.add(lengthViolation);
            }
        }
        JsonNode enabledNode = spec.path("Enabled");
        if (enabledNode.isMissingNode() || enabledNode.isNull()) {
            violations.add(SmithyValidationErrors.notNull("timeToLiveSpecification.enabled"));
        }
        throwValidationErrors(violations);
        boolean enabled = JsonNodes.asBoolean(enabledNode, false);

        dynamoDbService.updateTimeToLive(tableName, ttlAttributeName, enabled, region);

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode ttlSpec = objectMapper.createObjectNode();
        ttlSpec.put("AttributeName", ttlAttributeName);
        ttlSpec.put("Enabled", enabled);
        response.set("TimeToLiveSpecification", ttlSpec);
        return Response.ok(response).build();
    }

    private Response handleDescribeContinuousBackups(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        DynamoDbService.ContinuousBackups backups = dynamoDbService.describeContinuousBackups(tableName, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("ContinuousBackupsDescription", continuousBackupsDescriptionNode(backups));
        return Response.ok(response).build();
    }

    private Response handleUpdateContinuousBackups(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        JsonNode spec = request.path("PointInTimeRecoverySpecification");
        if (spec.isMissingNode() || spec.isNull()) {
            throwValidationErrors(List.of(SmithyValidationErrors.notNull("pointInTimeRecoverySpecification")));
        }
        List<String> violations = new ArrayList<>();
        JsonNode period = spec.path("RecoveryPeriodInDays");
        String periodConstraint = "Value '" + JsonNodes.asText(period) + "' at 'pointInTimeRecoverySpecification."
                + "recoveryPeriodInDays' failed to satisfy constraint: ";
        if (period.isNumber() && JsonNodes.asLong(period, 0L) < 1) {
            violations.add(periodConstraint + "Member must have value greater than or equal to 1");
        }
        if (period.isNumber() && DynamoDbService.MAX_RECOVERY_PERIOD_DAYS < JsonNodes.asLong(period, 0L)) {
            violations.add(periodConstraint + "Member must have value less than or equal to "
                    + DynamoDbService.MAX_RECOVERY_PERIOD_DAYS);
        }
        JsonNode enabled = spec.path("PointInTimeRecoveryEnabled");
        if (enabled.isMissingNode() || enabled.isNull()) {
            violations.add(
                    SmithyValidationErrors.notNull("pointInTimeRecoverySpecification.pointInTimeRecoveryEnabled"));
        }
        throwValidationErrors(violations);
        Integer recoveryPeriodInDays = period.isNumber() ? JsonNodes.asInt(period, 0) : null;
        DynamoDbService.requireRecoveryPeriodOnlyWhenEnabled(JsonNodes.asBoolean(enabled, false),
                recoveryPeriodInDays);

        DynamoDbService.ContinuousBackups backups = dynamoDbService.updateContinuousBackups(
                tableName, JsonNodes.asBoolean(enabled, false), recoveryPeriodInDays, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("ContinuousBackupsDescription", continuousBackupsDescriptionNode(backups));
        return Response.ok(response).build();
    }

    /** AWS answers ENABLING or DISABLING here; Floci settles at once, so a describe reads ENABLED or DISABLED. */
    private Response handleUpdateContributorInsights(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        List<String> violations = new ArrayList<>();
        String indexName = contributorInsightsIndexName(request, violations);
        JsonNode action = request.path("ContributorInsightsAction");
        if (action.isMissingNode() || action.isNull()) {
            violations.add(SmithyValidationErrors.notNull("contributorInsightsAction"));
        } else if (!CONTRIBUTOR_INSIGHTS_ACTIONS.contains(JsonNodes.asText(action))) {
            violations.add(SmithyValidationErrors.notInEnum(JsonNodes.asText(action), "contributorInsightsAction",
                    CONTRIBUTOR_INSIGHTS_ACTIONS));
        }
        String mode = request.hasNonNull("ContributorInsightsMode")
                ? JsonNodes.asText(request.get("ContributorInsightsMode")) : null;
        if (mode != null && !CONTRIBUTOR_INSIGHTS_MODES.contains(mode)) {
            violations.add(SmithyValidationErrors.notInEnum(mode, "contributorInsightsMode",
                    CONTRIBUTOR_INSIGHTS_MODES));
        }
        throwValidationErrors(violations);
        boolean enable = "ENABLE".equals(JsonNodes.asText(action));

        DynamoDbService.ContributorInsightsTarget target =
                dynamoDbService.updateContributorInsights(tableName, indexName, enable, mode, region);

        ObjectNode response = contributorInsightsNode(target);
        response.put("ContributorInsightsStatus", enable ? "ENABLING" : "DISABLING");
        if (enable) {
            response.put("ContributorInsightsMode", target.insights().getMode());
        }
        return Response.ok(response).build();
    }

    private Response handleDescribeContributorInsights(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        List<String> violations = new ArrayList<>();
        String indexName = contributorInsightsIndexName(request, violations);
        throwValidationErrors(violations);

        DynamoDbService.ContributorInsightsTarget target =
                dynamoDbService.describeContributorInsights(tableName, indexName, region);

        ObjectNode response = contributorInsightsNode(target);
        ContributorInsights insights = target.insights();
        if (target.enabled()) {
            ArrayNode rules = response.putArray("ContributorInsightsRuleList");
            DynamoDbInsightRules.names(target).forEach(rules::add);
            response.put("ContributorInsightsStatus", "ENABLED");
            response.put("ContributorInsightsMode", insights.getMode());
        } else {
            response.put("ContributorInsightsStatus", "DISABLED");
        }
        if (insights != null) {
            response.put("LastUpdateDateTime", epochSeconds(insights.getLastUpdateDateTime()));
        }
        return Response.ok(response).build();
    }

    private Response handleListContributorInsights(JsonNode request, String region) {
        String tableName = request.hasNonNull("TableName") ? JsonNodes.asText(request.get("TableName")) : null;
        if (tableName != null) {
            DynamoDbTableNames.resolveWithRegion(tableName, region);
        }
        Integer maxResults = request.hasNonNull("MaxResults") ? JsonNodes.asInt(request.get("MaxResults"), 0) : null;
        String nextToken = request.hasNonNull("NextToken") ? JsonNodes.asText(request.get("NextToken")) : null;

        DynamoDbService.ContributorInsightsPage page =
                dynamoDbService.listContributorInsights(tableName, maxResults, nextToken, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("ContributorInsightsSummaries");
        for (DynamoDbService.ContributorInsightsTarget target : page.summaries()) {
            ObjectNode summary = contributorInsightsNode(target);
            summary.put("ContributorInsightsStatus", "ENABLED");
            summary.put("ContributorInsightsMode", target.insights().getMode());
            summaries.add(summary);
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private static String contributorInsightsIndexName(JsonNode request, List<String> violations) {
        if (!request.hasNonNull("IndexName")) {
            return null;
        }
        String indexName = JsonNodes.asText(request.get("IndexName"));
        violations.addAll(DynamoDbTableNames.nameViolations(indexName, "indexName"));
        return indexName;
    }

    private ObjectNode contributorInsightsNode(DynamoDbService.ContributorInsightsTarget target) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("TableName", target.tableName());
        if (target.indexName() != null) {
            node.put("IndexName", target.indexName());
        }
        return node;
    }

    private Response handleCreateBackup(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        DynamoDbTableNames.resolveWithRegion(tableName, region);
        JsonNode backupNameNode = request.path("BackupName");
        if (backupNameNode.isMissingNode() || backupNameNode.isNull()) {
            throwValidationErrors(List.of(
                    SmithyValidationErrors.notNull("backupName")));
        }
        String backupName = JsonNodes.asText(backupNameNode);
        throwValidationErrors(DynamoDbTableNames.nameViolations(backupName, "backupName"));

        TableBackup backup = dynamoDbService.createBackup(tableName, backupName, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("BackupDetails", backupDetailsNode(backup, "CREATING"));
        return Response.ok(response).build();
    }

    private Response handleDescribeBackup(JsonNode request, String region) {
        TableBackup backup = dynamoDbService.describeBackup(textOrNull(request, "BackupArn"), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("BackupDescription", backupDescriptionNode(backup, "AVAILABLE"));
        return Response.ok(response).build();
    }

    private Response handleDeleteBackup(JsonNode request, String region) {
        TableBackup backup = dynamoDbService.deleteBackup(textOrNull(request, "BackupArn"), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("BackupDescription", backupDescriptionNode(backup, "DELETED"));
        return Response.ok(response).build();
    }

    private Response handleListBackups(JsonNode request, String region) {
        String tableName = request.hasNonNull("TableName")
                ? DynamoDbTableNames.resolveWithRegion(JsonNodes.asText(request.get("TableName")), region).name()
                : null;
        List<String> violations = new ArrayList<>();
        Integer limit = request.hasNonNull("Limit") ? JsonNodes.asInt(request.get("Limit"), 0) : null;
        if (limit != null && limit < 1) {
            violations.add("Value '" + limit + "' at 'limit' failed to satisfy constraint: "
                    + "Member must have value greater than or equal to 1");
        }
        if (limit != null && MAX_LIST_BACKUPS_LIMIT < limit) {
            violations.add("Value '" + limit + "' at 'limit' failed to satisfy constraint: "
                    + "Member must have value less than or equal to " + MAX_LIST_BACKUPS_LIMIT);
        }
        String exclusiveStartBackupArn = textOrNull(request, "ExclusiveStartBackupArn");
        if (exclusiveStartBackupArn != null) {
            String lengthViolation = SmithyValidationErrors.lengthOutOfRange("exclusiveStartBackupArn",
                    exclusiveStartBackupArn, MIN_BACKUP_ARN_LENGTH, MAX_BACKUP_ARN_LENGTH);
            if (lengthViolation != null) {
                violations.add(lengthViolation);
            }
        }
        String backupType = request.hasNonNull("BackupType") ? JsonNodes.asText(request.get("BackupType")) : "USER";
        if (!BACKUP_TYPE_FILTERS.contains(backupType)) {
            violations.add("Value '" + backupType + "' at 'backupType' failed to satisfy constraint: "
                    + "Member must satisfy enum value set: " + BACKUP_TYPE_FILTERS);
        }
        throwValidationErrors(violations);
        if (exclusiveStartBackupArn != null) {
            DynamoDbBackupArns.parse(exclusiveStartBackupArn);
        }
        Instant lowerBound = timestampOrNull(request, "TimeRangeLowerBound");
        Instant upperBound = timestampOrNull(request, "TimeRangeUpperBound");
        if (lowerBound != null && upperBound != null && upperBound.isBefore(lowerBound)) {
            throw new AwsException("ValidationException", "One or more parameter values were invalid: "
                    + "Time range lower bound must be less than or equal to upper bound", 400);
        }
        checkTimeRangeBound("TimeRangeLowerBound", lowerBound);
        checkTimeRangeBound("TimeRangeUpperBound", upperBound);

        DynamoDbService.ListBackupsResult result = dynamoDbService.listBackups(tableName, limit, lowerBound,
                upperBound, exclusiveStartBackupArn, backupType, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("BackupSummaries");
        for (TableBackup backup : result.backups()) {
            summaries.add(backupSummaryNode(backup));
        }
        if (result.lastEvaluatedBackupArn() != null) {
            response.put("LastEvaluatedBackupArn", result.lastEvaluatedBackupArn());
        }
        return Response.ok(response).build();
    }

    /**
     * Restores synchronously. The answer reports the table CREATING with the restore in progress, as AWS
     * does, but the table is ACTIVE by the time it is sent unless the CREATING window is on.
     */
    private Response handleRestoreTableFromBackup(JsonNode request, String region) {
        String backupArn = textOrNull(request, "BackupArn");
        DynamoDbBackupArns.BackupArn arn = dynamoDbService.requireOwnBackupArn(backupArn);
        String targetTableName = requireTableNameParameter(request, "TargetTableName");
        throwValidationErrors(restoreViolations(request, targetTableName));
        DynamoDbService.requireSseOverrideAcrossRegions(arn.region(), region,
                request.path("SSESpecificationOverride").isObject());

        TableBackup backup = dynamoDbService.restoreSourceBackup(arn, targetTableName, region);
        TableDefinition table = tableService.restoreTable(DynamoDbService.snapshotOf(backup.getTable()),
                targetTableName, parseRestoreOverrides(request), new RestoreSummary(backup.getBackupArn(),
                        backup.getTable().getTableArn(), backup.getCreationDateTime()), region);
        ObjectNode description = tableToNode(table);
        dynamoDbService.finishRestore(targetTableName, backup.getItems(), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("TableDescription", description);
        return Response.ok(response).build();
    }

    /**
     * Restores synchronously, like {@link #handleRestoreTableFromBackup}. AWS checks a source table
     * name for its length before the validation list, and a source table ARN before both.
     */
    private Response handleRestoreTableToPointInTime(JsonNode request, String region) {
        String targetTableName = requireTableNameParameter(request, "TargetTableName");
        String sourceTableName = textOrNull(request, "SourceTableName");
        String sourceTableArn = textOrNull(request, "SourceTableArn");
        if (sourceTableName == null && sourceTableArn == null) {
            requireTableNameParameter(request, "SourceTableName");
        }
        DynamoDbTableNames.ResolvedTableRef source;
        if (sourceTableArn != null) {
            source = dynamoDbService.pointInTimeSourceArn(sourceTableArn, region,
                    request.path("SSESpecificationOverride").isObject());
        } else if (sourceTableName.length() < DynamoDbTableNames.MIN_NAME_LENGTH
                || DynamoDbTableNames.MAX_NAME_LENGTH < sourceTableName.length()) {
            throw new AwsException("ValidationException",
                    DynamoDbTableNames.NAME_LENGTH_REFUSAL, 400);
        } else {
            source = new DynamoDbTableNames.ResolvedTableRef(sourceTableName, region);
        }
        List<String> violations = new ArrayList<>();
        if (sourceTableName != null) {
            violations.addAll(DynamoDbTableNames.nameViolations(sourceTableName, "sourceTableName"));
        }
        violations.addAll(restoreViolations(request, targetTableName));
        throwValidationErrors(violations);
        if (sourceTableName != null && sourceTableArn != null) {
            throw new AwsException("ValidationException",
                    "Invalid Request: Must provide exactly one of: sourceTableArn, sourceTableName", 400);
        }
        dynamoDbService.requireSourceInPartition(source.region(), region);
        boolean useLatestRestorableTime = JsonNodes.asBoolean(request.path("UseLatestRestorableTime"), false);
        Instant restoreDateTime = timestampOrNull(request, "RestoreDateTime");
        if (useLatestRestorableTime && restoreDateTime != null) {
            throw new AwsException("ValidationException", "Invalid Request: Both RestoreDateTime and "
                    + "UseLatestRestorableTime cannot be set for point-in-time restore request. Please specify "
                    + "either RestoreDateTime time or UseLatestRestorableTime", 400);
        }

        DynamoDbService.PointInTimeState state = dynamoDbService.pointInTimeState(source.name(), source.region(),
                region, useLatestRestorableTime, restoreDateTime);
        TableDefinition table = tableService.restoreTable(state.table(), targetTableName,
                parseRestoreOverrides(request),
                new RestoreSummary(null, state.table().getTableArn(), state.restoreDateTime()), region);
        ObjectNode description = tableToNode(table);
        dynamoDbService.finishRestore(targetTableName, state.items(), region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("TableDescription", description);
        return Response.ok(response).build();
    }

    /** The validation list both restores share, in the AWS order. */
    private static List<String> restoreViolations(JsonNode request, String targetTableName) {
        List<String> violations = new ArrayList<>(throughputViolations(request.path("ProvisionedThroughputOverride"),
                "provisionedThroughputOverride"));
        JsonNode billingModeOverride = request.path("BillingModeOverride");
        if (billingModeOverride.isString() && !"PROVISIONED".equals(JsonNodes.asText(billingModeOverride))
                && !"PAY_PER_REQUEST".equals(JsonNodes.asText(billingModeOverride))) {
            violations.add("Value '" + JsonNodes.asText(billingModeOverride) + "' at 'billingModeOverride' failed to "
                    + "satisfy constraint: Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]");
        }
        violations.addAll(DynamoDbTableNames.nameViolations(targetTableName, "targetTableName"));
        JsonNode gsiOverrides = request.path("GlobalSecondaryIndexOverride");
        if (gsiOverrides.isArray()) {
            int position = 0;
            for (JsonNode gsiOverride : gsiOverrides) {
                position++;
                String member = "globalSecondaryIndexOverride." + position + ".member";
                violations.addAll(indexNameViolations(gsiOverride.path("IndexName"), member + ".indexName"));
                violations.addAll(throughputViolations(gsiOverride.path("ProvisionedThroughput"),
                        member + ".provisionedThroughput"));
            }
        }
        return violations;
    }

    static void requireKnownTableClass(String tableClass) {
        requireKnownTableClass(tableClass, "table-class");
    }

    private static void requireKnownTableClass(String tableClass, String parameter) {
        if (tableClass != null && !TABLE_CLASSES.contains(tableClass)) {
            throw new AwsException("ValidationException", "Invalid " + parameter + " parameter provided. Please try "
                    + "again with a valid " + parameter + " value: [" + String.join(", ", TABLE_CLASSES) + "].", 400);
        }
    }

    // DynamoDB answers these before the violations it lists together.
    private static void requireUpdateEntries(JsonNode request) {
        requireNoNullEntry(request, "GlobalTableWitnessUpdates");
        for (JsonNode update : request.path("ReplicaUpdates")) {
            if (update.isNull()) {
                throw nullEntryFailure();
            }
            if (update.hasNonNull("Create") && !update.get("Create").hasNonNull("RegionName")) {
                throw new AwsException("ValidationException", "One or more parameter values were invalid", 400);
            }
        }
        requireNoNullEntry(request, "GlobalSecondaryIndexUpdates");
        requireNoNullEntry(request, "VectorIndexUpdates");
        for (JsonNode update : request.path("ReplicaUpdates")) {
            for (String action : REPLICA_SETTING_ACTIONS) {
                requireKnownTableClass(textOrNull(update.path(action), "TableClassOverride"), "table-class-override");
            }
        }
    }

    private static void requireNoNullEntry(JsonNode request, String list) {
        for (JsonNode entry : request.path(list)) {
            if (entry.isNull()) {
                throw nullEntryFailure();
            }
        }
    }

    private static AwsException nullEntryFailure() {
        return new AwsException("InternalFailure", null, 500);
    }

    private static void requireSupportedSseSpecification(JsonNode request) {
        JsonNode sse = request.path("SSESpecification");
        boolean keyGiven = sse.hasNonNull("KMSMasterKeyId");
        if (sse.hasNonNull("Enabled") && !JsonNodes.asBoolean(sse.get("Enabled"), false)) {
            if (sse.hasNonNull("SSEType")) {
                throw invalidParameterValues("SSEType can not be specified if Enabled is false");
            }
            if (keyGiven) {
                throw invalidParameterValues("KMSMasterKeyId can not be specified if Enabled is false");
            }
        } else if ("AES256".equals(textOrNull(sse, "SSEType"))) {
            throw invalidParameterValues(keyGiven
                    ? "KMSMasterKeyId is only supported for KMS encryption type"
                    : "SSEType AES256 is not supported");
        }
    }

    private static void requireMember(JsonNode request, String member, String path) {
        if (!request.hasNonNull(member)) {
            throw SmithyValidationErrors.validationException(SmithyValidationErrors.notNull(path));
        }
    }

    private static AwsException invalidParameterValues(String problem) {
        return new AwsException("ValidationException", "One or more parameter values were invalid: " + problem, 400);
    }

    // DynamoDB lists the members in this order, whatever order the request gives them, and reports the first 10.
    private static List<String> createTableViolations(JsonNode request) {
        List<String> violations = new ArrayList<>();
        forEachMember(request.path("GlobalSecondaryIndexes"), "globalSecondaryIndexes",
                (index, member) -> addIndexViolations(index, member, true, violations));
        addOlderEnumError(request, "BillingMode", "billingMode", DynamoDbService.BILLING_MODES, violations);
        violations.addAll(sseSpecificationViolations(request.path("SSESpecification")));
        addKeySchemaViolations(request.path("KeySchema"), "keySchema", violations);
        violations.addAll(throughputViolations(request.path("ProvisionedThroughput"), "provisionedThroughput"));
        forEachMember(request.path("VectorIndexes"), "vectorIndexes",
                (index, member) -> addVectorIndexViolations(index, member, violations));
        addStreamSpecificationViolations(request.path("StreamSpecification"), violations);
        addAttributeDefinitionViolations(request, violations);
        forEachMember(request.path("LocalSecondaryIndexes"), "localSecondaryIndexes",
                (index, member) -> addIndexViolations(index, member, false, violations));
        return violations.subList(0, Math.min(violations.size(), 10));
    }

    private static List<String> updateTableViolations(JsonNode request) {
        List<String> violations = new ArrayList<>();
        addOlderEnumError(request, "GlobalTableSettingsReplicationMode", "globalTableSettingsReplicationMode",
                List.of("ENABLED", "ENABLED_WITH_OVERRIDES", "DISABLED"), violations);
        addEmptyListError(request, "ReplicaUpdates", "replicaUpdates", violations);
        forEachMember(request.path("ReplicaUpdates"), "replicaUpdates", (update, member) -> {
            for (String action : REPLICA_SETTING_ACTIONS) {
                addReplicaSettingViolations(update.path(action), member + "." + action.toLowerCase(Locale.ROOT),
                        violations);
            }
            addMissingRegionError(update, "Delete", member + ".delete", violations);
            addMissingRegionError(update, "Disassociate", member + ".disassociate", violations);
            addOlderEnumError(update.path("Disassociate"), "DisassociationMode",
                    member + ".disassociate.disassociationMode", List.of("WAIT_FOR_REPLICATION"), violations);
        });
        if (request.path("BillingMode").isString()) {
            addOlderEnumError(request, "BillingMode", "billingMode", DynamoDbService.BILLING_MODES, violations);
        }
        violations.addAll(sseSpecificationViolations(request.path("SSESpecification")));
        addWitnessCountError(request.path("GlobalTableWitnessUpdates"), violations);
        forEachMember(request.path("GlobalTableWitnessUpdates"), "globalTableWitnessUpdates", (update, member) -> {
            addMissingRegionError(update, "Create", member + ".create", violations);
            addMissingRegionError(update, "Delete", member + ".delete", violations);
        });
        addOlderEnumError(request, "MultiRegionConsistency", "multiRegionConsistency", List.of("EVENTUAL", "STRONG"),
                violations);
        violations.addAll(throughputViolations(request.path("ProvisionedThroughput"), "provisionedThroughput"));
        forEachMember(request.path("GlobalSecondaryIndexUpdates"), "globalSecondaryIndexUpdates", (update, member) -> {
            if (update.hasNonNull("Create")) {
                addIndexViolations(update.get("Create"), member + ".create", true, violations);
            }
            if (update.hasNonNull("Update")) {
                JsonNode index = update.get("Update");
                violations.addAll(indexNameViolations(index.path("IndexName"), member + ".update.indexName"));
                violations.addAll(throughputViolations(index.path("ProvisionedThroughput"),
                        member + ".update.provisionedThroughput"));
            }
            if (update.hasNonNull("Delete")) {
                violations.addAll(indexNameViolations(update.get("Delete").path("IndexName"),
                        member + ".delete.indexName"));
            }
        });
        addStreamSpecificationViolations(request.path("StreamSpecification"), violations);
        addAttributeDefinitionViolations(request, violations);
        forEachMember(request.path("VectorIndexUpdates"), "vectorIndexUpdates", (update, member) -> {
            if (update.hasNonNull("Create")) {
                addVectorIndexViolations(update.get("Create"), member + ".create", violations);
            }
            if (update.hasNonNull("Delete")) {
                violations.addAll(indexNameViolations(update.get("Delete").path("IndexName"),
                        member + ".delete.indexName"));
            }
        });
        return violations.subList(0, Math.min(violations.size(), 10));
    }

    private static void addReplicaSettingViolations(JsonNode replica, String path, List<String> violations) {
        if (!replica.isObject()) {
            return;
        }
        addEmptyListError(replica, "GlobalSecondaryIndexes", path + ".globalSecondaryIndexes", violations);
        forEachMember(replica.path("GlobalSecondaryIndexes"), path + ".globalSecondaryIndexes", (index, member) -> {
            addReadCapacityOverrideError(index, member, violations);
            violations.addAll(indexNameViolations(index.path("IndexName"), member + ".indexName"));
        });
        if ("".equals(textOrNull(replica, "KMSMasterKeyId"))) {
            violations.add(SmithyValidationErrors.lengthTooShort(path + ".kMSMasterKeyId", "", 1));
        }
        addReadCapacityOverrideError(replica, path, violations);
        if (!replica.hasNonNull("RegionName")) {
            violations.add(SmithyValidationErrors.notNull(path + ".regionName"));
        }
    }

    private static void addReadCapacityOverrideError(JsonNode owner, String path, List<String> violations) {
        JsonNode units = owner.path("ProvisionedThroughputOverride").path("ReadCapacityUnits");
        if (units.isMissingNode() || units.isNull()) {
            return;
        }
        long value = capacityUnits(units, 0);
        if (value < 1) {
            violations.add(SmithyValidationErrors.valueTooSmall(
                    path + ".provisionedThroughputOverride.readCapacityUnits", String.valueOf(value), 1));
        }
    }

    private static void addWitnessCountError(JsonNode updates, List<String> violations) {
        if (!updates.isArray()) {
            return;
        }
        List<String> entries = new ArrayList<>();
        for (JsonNode update : updates) {
            entries.add("GlobalTableWitnessGroupUpdate(create=" + witnessAction(update, "Create")
                    + ", delete=" + witnessAction(update, "Delete") + ")");
        }
        addIfPresent(violations, SmithyValidationErrors.Violations.QUOTED.sizeOutOfRange("globalTableWitnessUpdates",
                entries.toString(), entries.size(), 1, 1));
    }

    private static String witnessAction(JsonNode update, String action) {
        return update.hasNonNull(action) ? action + "GlobalTableWitnessGroupMemberAction(regionName="
                + textOrNull(update.get(action), "RegionName") + ")" : null;
    }

    private static void addMissingRegionError(JsonNode update, String action, String path, List<String> violations) {
        if (update.hasNonNull(action) && !update.get(action).hasNonNull("RegionName")) {
            violations.add(SmithyValidationErrors.notNull(path + ".regionName"));
        }
    }

    private static void addEmptyListError(JsonNode owner, String member, String path, List<String> violations) {
        JsonNode list = owner.path(member);
        if (list.isArray() && list.isEmpty()) {
            violations.add(SmithyValidationErrors.lengthTooShort(path, "[]", 1));
        }
    }

    private static void addVectorIndexViolations(JsonNode index, String path, List<String> violations) {
        addRequiredEnumError(index, "DistanceFunction", path + ".distanceFunction",
                DynamoDbService.VECTOR_DISTANCE_FUNCTIONS, violations);
        violations.addAll(indexNameViolations(index.path("IndexName"), path + ".indexName"));
        if (index.hasNonNull("Projection")) {
            addProjectionViolations(index.get("Projection"), path + ".projection", violations);
        } else {
            violations.add(SmithyValidationErrors.notNull(path + ".projection"));
        }
        if (index.hasNonNull("VectorAttribute")) {
            addAttributeNameError(index.get("VectorAttribute"), path + ".vectorAttribute.attributeName", violations);
        } else {
            violations.add(SmithyValidationErrors.notNull(path + ".vectorAttribute"));
        }
        addEmptyListError(index, "SearchSchema", path + ".searchSchema", violations);
        forEachMember(index.path("SearchSchema"), path + ".searchSchema", (element, member) -> {
            addAttributeNameError(element, member + ".attributeName", violations);
            addRequiredEnumError(element, "SearchSchemaElementType", member + ".searchSchemaElementType",
                    SEARCH_SCHEMA_ELEMENT_TYPES, violations);
        });
        if (!index.hasNonNull("Dimensions")) {
            violations.add(SmithyValidationErrors.notNull(path + ".dimensions"));
        } else if (JsonNodes.asLong(index.get("Dimensions"), 0L) < 1) {
            violations.add(SmithyValidationErrors.valueTooSmall(path + ".dimensions",
                    String.valueOf(JsonNodes.asLong(index.get("Dimensions"), 0L)), 1));
        }
    }

    private static void addAttributeDefinitionViolations(JsonNode request, List<String> violations) {
        forEachMember(request.path("AttributeDefinitions"), "attributeDefinitions", (definition, member) -> {
            addRequiredEnumError(definition, "AttributeType", member + ".attributeType", ATTRIBUTE_TYPES, violations);
            addAttributeNameError(definition, member + ".attributeName", violations);
        });
    }

    private static List<String> sseSpecificationViolations(JsonNode sse) {
        return NativeDynamoDbTableService.sseSpecificationViolations(textOrNull(sse, "SSEType"),
                textOrNull(sse, "KMSMasterKeyId"));
    }

    private static void addStreamSpecificationViolations(JsonNode stream, List<String> violations) {
        addOlderEnumError(stream, "StreamViewType", "streamSpecification.streamViewType", STREAM_VIEW_TYPES,
                violations);
        if (stream.isObject() && !stream.hasNonNull("StreamEnabled")) {
            violations.add(SmithyValidationErrors.notNull("streamSpecification.streamEnabled"));
        }
    }

    private static void requireStreamViewTypeToMatchStatus(TableSettings settings) {
        if (Boolean.TRUE.equals(settings.streamEnabled()) && settings.streamViewType() == null) {
            throw new AwsException("ValidationException", "One or more parameter values were invalid: "
                    + "If stream is being enabled then UpdateViewType is required", 400);
        }
        if (Boolean.FALSE.equals(settings.streamEnabled()) && settings.streamViewType() != null) {
            throw new AwsException("ValidationException", "One or more parameter values were invalid: "
                    + "If stream is being disabled, then UpdateViewType must not be specified", 400);
        }
    }

    // A local secondary index has no ProvisionedThroughput member, so DynamoDB ignores one there.
    private static void addIndexViolations(JsonNode index, String path, boolean global, List<String> violations) {
        violations.addAll(indexNameViolations(index.path("IndexName"), path + ".indexName"));
        if (index.hasNonNull("KeySchema")) {
            addKeySchemaViolations(index.get("KeySchema"), path + ".keySchema", violations);
        } else {
            violations.add(SmithyValidationErrors.notNull(path + ".keySchema"));
        }
        if (index.hasNonNull("Projection")) {
            addProjectionViolations(index.get("Projection"), path + ".projection", violations);
        } else {
            violations.add(SmithyValidationErrors.notNull(path + ".projection"));
        }
        if (global) {
            violations.addAll(throughputViolations(index.path("ProvisionedThroughput"),
                    path + ".provisionedThroughput"));
        }
    }

    // A table key schema over two elements is refused later, with its own message.
    private static void addKeySchemaViolations(JsonNode keySchema, String path, List<String> violations) {
        if (!keySchema.isArray()) {
            return;
        }
        if (keySchema.isEmpty()) {
            violations.add(SmithyValidationErrors.lengthTooShort(path, "[]", 1));
        }
        forEachMember(keySchema, path, (element, member) -> {
            addAttributeNameError(element, member + ".attributeName", violations);
            addRequiredEnumError(element, "KeyType", member + ".keyType", KEY_TYPES, violations);
        });
    }

    // DynamoDB quotes the whole NonKeyAttributes list in each of its errors.
    private static void addProjectionViolations(JsonNode projection, String path, List<String> violations) {
        JsonNode nonKeyAttributes = projection.path("NonKeyAttributes");
        if (nonKeyAttributes.isArray()) {
            List<String> names = new ArrayList<>();
            nonKeyAttributes.forEach(name -> names.add(name.isNull() ? null : JsonNodes.asText(name)));
            String nonKeyPath = path + ".nonKeyAttributes";
            String value = names.toString();
            if (names.isEmpty()) {
                violations.add(SmithyValidationErrors.lengthTooShort(nonKeyPath, value, 1));
            } else if (20 < names.size()) {
                violations.add(SmithyValidationErrors.Violations.QUOTED.constraint(nonKeyPath, value,
                        "Member must have length less than or equal to 20"));
            }
            if (names.stream().anyMatch(name -> name != null
                    && (name.isEmpty() || 255 < name.codePointCount(0, name.length())))) {
                violations.add(SmithyValidationErrors.Violations.QUOTED.constraint(nonKeyPath, value,
                        "Member must satisfy constraint: " + SmithyValidationErrors.constraintSet(1, 255, null, null)));
            }
        }
        addOlderEnumError(projection, "ProjectionType", path + ".projectionType", PROJECTION_TYPES, violations);
    }

    private static void addAttributeNameError(JsonNode node, String path, List<String> violations) {
        String name = textOrNull(node, "AttributeName");
        addIfPresent(violations, name == null
                ? SmithyValidationErrors.notNull(path)
                : SmithyValidationErrors.lengthOutOfRange(path, name, 1, 255));
    }

    private static void addRequiredEnumError(JsonNode node, String member, String path, List<String> allowed,
            List<String> violations) {
        if (node.hasNonNull(member)) {
            addOlderEnumError(node, member, path, allowed, violations);
        } else {
            violations.add(SmithyValidationErrors.notNull(path));
        }
    }

    // DynamoDB skips a null member here, but still counts it in the positions and in the list length.
    private static void forEachMember(JsonNode list, String path, BiConsumer<JsonNode, String> check) {
        for (int i = 0; i < list.size(); i++) {
            JsonNode member = list.get(i);
            if (member != null && !member.isNull()) {
                check.accept(member, path + "." + (i + 1) + ".member");
            }
        }
    }

    private static RestoreOverrides parseRestoreOverrides(JsonNode request) {
        JsonNode throughputNode = request.path("ProvisionedThroughputOverride");
        Throughput throughput = throughputNode.isObject()
                ? new Throughput(capacityUnits(throughputNode.path("ReadCapacityUnits"), 0L),
                        capacityUnits(throughputNode.path("WriteCapacityUnits"), 0L))
                : null;
        List<VectorIndex> vectorIndexes = null;
        JsonNode vectorArray = request.path("VectorIndexOverride");
        if (vectorArray.isArray()) {
            vectorIndexes = new ArrayList<>();
            int position = 0;
            for (JsonNode vectorNode : vectorArray) {
                position++;
                vectorIndexes.add(parseVectorIndex(vectorNode, "vectorIndexOverride." + position + ".member"));
            }
        }
        JsonNode sse = request.path("SSESpecificationOverride");
        return new RestoreOverrides(textOrNull(request, "BillingModeOverride"), throughput,
                parseOnDemandThroughput(request.path("OnDemandThroughputOverride")),
                parseIndexOverrides(request.path("GlobalSecondaryIndexOverride"), "globalSecondaryIndexOverride"),
                parseIndexOverrides(request.path("LocalSecondaryIndexOverride"), "localSecondaryIndexOverride"),
                vectorIndexes,
                sse.isObject() ? JsonNodes.asBoolean(sse.path("Enabled"), false) : null,
                textOrNull(sse, "SSEType"), textOrNull(sse, "KMSMasterKeyId"));
    }

    private static List<IndexOverride> parseIndexOverrides(JsonNode array, String memberPrefix) {
        if (!array.isArray()) {
            return null;
        }
        List<IndexOverride> overrides = new ArrayList<>();
        int position = 0;
        for (JsonNode node : array) {
            position++;
            String indexName = requireIndexName(node, memberPrefix + "." + position + ".member");
            List<KeySchemaElement> keySchema = new ArrayList<>();
            node.path("KeySchema").forEach(ks -> keySchema.add(
                    new KeySchemaElement(JsonNodes.asText(ks.path("AttributeName")), JsonNodes.asText(ks.path("KeyType")))));
            List<String> nonKeyAttributes = new ArrayList<>();
            node.path("Projection").path("NonKeyAttributes").forEach(a -> nonKeyAttributes.add(JsonNodes.asText(a)));
            JsonNode throughputNode = node.path("ProvisionedThroughput");
            Throughput throughput = throughputNode.isObject()
                    ? new Throughput(capacityUnits(throughputNode.path("ReadCapacityUnits"), 0L),
                            capacityUnits(throughputNode.path("WriteCapacityUnits"), 0L))
                    : null;
            overrides.add(new IndexOverride(indexName, keySchema,
                    JsonNodes.asText(node.path("Projection").path("ProjectionType"), "ALL"), nonKeyAttributes, throughput,
                    parseOnDemandThroughput(node.path("OnDemandThroughput"))));
        }
        return overrides;
    }

    private Response handleDescribeTableReplicaAutoScaling(JsonNode request, String region) {
        requireTableNameParameter(request, "TableName");
        return Response.ok(replicaAutoScaling.describe(request, region)).build();
    }

    private Response handleUpdateTableReplicaAutoScaling(JsonNode request, String region) {
        requireTableNameParameter(request, "TableName");
        return Response.ok(replicaAutoScaling.update(request, region)).build();
    }

    /** AWS names the member 'TableName' in this message even when the request calls it something else. */
    private static String requireTableNameParameter(JsonNode request, String member) {
        JsonNode node = request.path(member);
        if (node.isMissingNode() || node.isNull()) {
            throw new AwsException("ValidationException",
                    "The parameter 'TableName' is required but was not present in the request", 400);
        }
        return JsonNodes.asText(node);
    }

    /** AWS lists WriteCapacityUnits before ReadCapacityUnits. */
    private static List<String> throughputViolations(JsonNode throughput, String memberPath) {
        List<String> violations = new ArrayList<>();
        if (!throughput.isObject()) {
            return violations;
        }
        for (String member : List.of("WriteCapacityUnits", "ReadCapacityUnits")) {
            JsonNode value = throughput.path(member);
            String path = memberPath + "." + Character.toLowerCase(member.charAt(0)) + member.substring(1);
            String constraint = " at '" + path + "' failed to satisfy constraint: ";
            if (value.isMissingNode() || value.isNull()) {
                violations.add(SmithyValidationErrors.notNull(path));
            } else if (capacityUnits(value, 0) < 1) {
                violations.add("Value '" + capacityUnits(value, 0) + "'" + constraint
                        + "Member must have value greater than or equal to 1");
            }
        }
        return violations;
    }

    /** CreateTable and a restore list the length violation of an index name before the pattern. */
    private static List<String> indexNameViolations(JsonNode indexName, String memberPath) {
        String constraint = " at '" + memberPath + "' failed to satisfy constraint: ";
        if (indexName.isMissingNode() || indexName.isNull()) {
            return List.of(SmithyValidationErrors.notNull(memberPath));
        }
        String value = "Value '" + JsonNodes.asText(indexName) + "'" + constraint;
        List<String> violations = new ArrayList<>();
        String lengthViolation = SmithyValidationErrors.lengthOutOfRange(memberPath, JsonNodes.asText(indexName),
                DynamoDbTableNames.MIN_NAME_LENGTH, DynamoDbTableNames.MAX_NAME_LENGTH);
        if (lengthViolation != null) {
            violations.add(lengthViolation);
        }
        if (!DynamoDbTableNames.hasOnlyNameChars(JsonNodes.asText(indexName))) {
            violations.add(value + "Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+");
        }
        return violations;
    }

    private static String textOrNull(JsonNode node, String member) {
        return node.hasNonNull(member) ? JsonNodes.asText(node.get(member)) : null;
    }

    private static void checkTimeRangeBound(String member, Instant bound) {
        if (bound != null && bound.isBefore(Instant.EPOCH)) {
            throw new AwsException("ValidationException",
                    "Invalid Request: The supplied " + member + " must not be before " + Instant.EPOCH, 400);
        }
        if (bound != null && MAX_TIME_RANGE_BOUND.isBefore(bound)) {
            throw new AwsException("ValidationException",
                    "Invalid Request: The supplied " + member + " must not be after " + MAX_TIME_RANGE_BOUND, 400);
        }
    }

    private static Instant timestampOrNull(JsonNode request, String member) {
        JsonNode node = request.path(member);
        // AWS rounds the seconds as a double, so a value beyond the long range of milliseconds saturates.
        return node.isNumber() ? Instant.ofEpochMilli(Math.round(node.doubleValue() * 1000)) : null;
    }

    private ObjectNode backupDetailsNode(TableBackup backup, String status) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("BackupArn", backup.getBackupArn());
        node.put("BackupName", backup.getBackupName());
        node.put("BackupSizeBytes", backup.getSizeBytes());
        node.put("BackupStatus", status);
        node.put("BackupType", backup.getBackupType());
        node.put("BackupCreationDateTime", epochSeconds(backup.getCreationDateTime()));
        if (backup.getExpiryDateTime() != null) {
            node.put("BackupExpiryDateTime", epochSeconds(backup.getExpiryDateTime()));
        }
        return node;
    }

    private ObjectNode backupSummaryNode(TableBackup backup) {
        ObjectNode node = backupDetailsNode(backup, "AVAILABLE");
        TableDefinition table = backup.getTable();
        node.put("TableName", table.getTableName());
        node.put("TableId", table.getTableId());
        node.put("TableArn", table.getTableArn());
        return node;
    }

    /** The source table parts are DescribeTable's, minus the members that only describe a live table. */
    private ObjectNode backupDescriptionNode(TableBackup backup, String status) {
        TableDefinition table = backup.getTable();
        ObjectNode described = tableToNode(table);

        ObjectNode source = objectMapper.createObjectNode();
        source.put("TableName", table.getTableName());
        source.put("TableId", table.getTableId());
        source.put("TableArn", table.getTableArn());
        source.put("TableSizeBytes", table.getTableSizeBytes());
        source.set("KeySchema", described.get("KeySchema"));
        source.set("TableCreationDateTime", described.get("CreationDateTime"));
        ObjectNode throughput = (ObjectNode) described.get("ProvisionedThroughput");
        throughput.remove("NumberOfDecreasesToday");
        source.set("ProvisionedThroughput", throughput);
        if (described.has("OnDemandThroughput")) {
            source.set("OnDemandThroughput", described.get("OnDemandThroughput"));
        }
        source.put("ItemCount", table.getItemCount());
        source.put("BillingMode", "PAY_PER_REQUEST".equals(table.getBillingMode()) ? "PAY_PER_REQUEST" : "PROVISIONED");

        ObjectNode features = objectMapper.createObjectNode();
        if (described.has("LocalSecondaryIndexes")) {
            for (JsonNode lsi : described.get("LocalSecondaryIndexes")) {
                ((ObjectNode) lsi).remove(List.of("IndexArn", "IndexSizeBytes", "ItemCount"));
            }
            features.set("LocalSecondaryIndexes", described.get("LocalSecondaryIndexes"));
        }
        if (described.has("GlobalSecondaryIndexes")) {
            for (JsonNode gsi : described.get("GlobalSecondaryIndexes")) {
                ((ObjectNode) gsi).remove(
                        List.of("IndexArn", "IndexStatus", "IndexSizeBytes", "ItemCount", "WarmThroughput"));
                ((ObjectNode) gsi.get("ProvisionedThroughput")).remove("NumberOfDecreasesToday");
            }
            features.set("GlobalSecondaryIndexes", described.get("GlobalSecondaryIndexes"));
        }
        if (table.isStreamEnabled()) {
            ObjectNode stream = features.putObject("StreamDescription");
            stream.put("StreamEnabled", true);
            stream.put("StreamViewType", table.getStreamViewType());
        }
        if (table.isTtlEnabled()) {
            ObjectNode ttl = features.putObject("TimeToLiveDescription");
            ttl.put("AttributeName", table.getTtlAttributeName());
            ttl.put("TimeToLiveStatus", "ENABLED");
        }
        if (described.has("SSEDescription")) {
            features.set("SSEDescription", described.get("SSEDescription"));
        }
        if (described.has("VectorIndexes")) {
            for (JsonNode vectorIndex : described.get("VectorIndexes")) {
                ((ObjectNode) vectorIndex).remove(
                        List.of("IndexArn", "IndexStatus", "Backfilling", "IndexSizeBytes", "ItemCount"));
            }
            features.set("VectorIndexes", described.get("VectorIndexes"));
        }

        ObjectNode node = objectMapper.createObjectNode();
        node.set("BackupDetails", backupDetailsNode(backup, status));
        node.set("SourceTableDetails", source);
        node.set("SourceTableFeatureDetails", features);
        return node;
    }

    private ObjectNode restoreSummaryNode(RestoreSummary restore) {
        ObjectNode node = objectMapper.createObjectNode();
        if (restore.sourceBackupArn() != null) {
            node.put("SourceBackupArn", restore.sourceBackupArn());
        }
        node.put("SourceTableArn", restore.sourceTableArn());
        node.put("RestoreDateTime", epochSeconds(restore.restoreDateTime()));
        node.put("RestoreInProgress", true);
        return node;
    }

    private Response handleTransactWriteItems(JsonNode request, String region) {
        TransactRequest checked = requireValidTransactRequest(request, true, region);
        JsonNode transactItemsNode = checked.items();

        for (TransactAction action : checked.actions()) {
            requireValidTransactAction(action, checked.older());
        }

        // Check 4MB total item size limit
        final int MAX_TRANSACTION_BYTES = 4 * 1024 * 1024;
        int totalSize = 0;
        for (JsonNode txItem : transactItemsNode) {
            JsonNode item = txItem.has("Put") ? txItem.get("Put").get("Item")
                         : txItem.has("Update") ? txItem.get("Update").get("Key")
                         : txItem.has("Delete") ? txItem.get("Delete").get("Key")
                         : txItem.has("ConditionCheck") ? txItem.get("ConditionCheck").get("Key")
                         : null;
            if (item != null) totalSize += DynamoDbItemSize.calculateItemSize(item);
        }
        if (totalSize > MAX_TRANSACTION_BYTES) {
            throw new AwsException("ValidationException",
                    "Transaction failed: The total size of all items in the transaction request cannot exceed 4 MB", 400);
        }

        List<JsonNode> transactItems = new ArrayList<>();
        transactItemsNode.forEach(transactItems::add);
        dynamoDbService.requireOneAccount(transactTableNames(checked.actions()), region);
        try {
            dynamoDbService.validateTransactMemberKeysAndSizes(transactItems, region);
        } catch (TransactionCanceledException e) {
            return transactWriteCanceled(e);
        }

        Map<String, TableDefinition> tableCache = new HashMap<>();
        Set<String> seen = new HashSet<>();
        for (JsonNode txItem : transactItemsNode) {
            JsonNode op = txItem.has("Put") ? txItem.get("Put")
                        : txItem.has("Delete") ? txItem.get("Delete")
                        : txItem.has("Update") ? txItem.get("Update")
                        : txItem.has("ConditionCheck") ? txItem.get("ConditionCheck") : null;
            if (op == null) continue;
            String opTable = JsonNodes.asText(op.path("TableName"));
            TableDefinition txTable = tableCache.computeIfAbsent(opTable,
                    tn -> dynamoDbService.requireTableForItemCall(tn, region));
            JsonNode keyNode = op.has("Item") ? op.get("Item") : op.get("Key");
            if (keyNode == null) continue;
            String key = region + "::" + opTable + "::" + dynamoDbService.buildItemKey(txTable, keyNode);
            if (!seen.add(key)) {
                throw new AwsException("ValidationException",
                        "Transaction request cannot include multiple operations on one item", 400);
            }
        }

        // ClientRequestToken makes TransactWriteItems idempotent within ~10 minutes.
        // Forward the token and the raw request so the service can reject replays whose
        // transaction changed.
        String clientRequestToken = request.has("ClientRequestToken") && !request.get("ClientRequestToken").isNull()
                ? JsonNodes.asText(request.get("ClientRequestToken"))
                : null;

        Map<String, String> tableArns = tableArnsByName(checked.actions());
        ObjectNode collectionMetrics = wantsItemCollectionMetrics(request)
                ? transactWriteItemCollectionMetrics(checked.actions(), tableArns, region) : null;
        try {
            DynamoDbService.TransactWriteResult result =
                    dynamoDbService.transactWriteItems(withSortedMaps(transactItems), region,
                            clientRequestToken, request);
            ObjectNode response = objectMapper.createObjectNode();
            addTransactWriteConsumedCapacity(response, request, result, tableArns);
            dynamoDbService.keyUsage().count(result.charges());
            if (collectionMetrics != null) {
                response.set("ItemCollectionMetrics", collectionMetrics);
            }
            return Response.ok(response).build();
        } catch (TransactionCanceledException e) {
            dynamoDbService.keyUsage().count(e.charges());
            return transactWriteCanceled(e);
        }
    }

    private static List<JsonNode> withSortedMaps(List<JsonNode> transactItems) {
        List<JsonNode> sorted = new ArrayList<>(transactItems.size());
        for (JsonNode txItem : transactItems) {
            sorted.add(DynamoDbMapOrder.withSortedMember(
                    DynamoDbMapOrder.withSortedMember(txItem, "Put", "Item"),
                    "Update", "ExpressionAttributeValues"));
        }
        return sorted;
    }

    // DynamoDB reads an action with more than one operation as the first one in this order.
    static final List<String> TRANSACT_WRITE_OPS = List.of("ConditionCheck", "Put", "Delete", "Update");

    private static final int MAX_TRANSACT_ITEMS = 100;

    // DynamoDB names the required members of an action in this order.
    private static final Map<String, List<String>> TRANSACT_REQUIRED_MEMBERS = Map.of(
            "Put", List.of("Item", "TableName"),
            "Delete", List.of("Key", "TableName"),
            "Update", List.of("UpdateExpression", "Key", "TableName"),
            "ConditionCheck", List.of("ConditionExpression", "Key", "TableName"),
            "Get", List.of("Key", "TableName"));

    private static final Map<String, List<String>> TRANSACT_VALUE_MEMBERS = Map.of(
            "Put", List.of("Item", "ExpressionAttributeValues"),
            "Delete", List.of("Key", "ExpressionAttributeValues"),
            "Update", List.of("Key", "ExpressionAttributeValues"),
            "ConditionCheck", List.of("Key", "ExpressionAttributeValues"),
            "Get", List.of("Key"));

    // DynamoDB's newer validator gives up on a request nested this deep, and the older one answers.
    private static final int OLDER_VALIDATOR_DEPTH = 128;

    private record TransactAction(int index, String type, JsonNode op) {
        String path(String member) {
            return "transactItems." + (index + 1) + ".member." + decapitalize(type) + "." + decapitalize(member);
        }
    }

    private record TransactRequest(JsonNode items, List<TransactAction> actions, boolean older) {}

    // DynamoDB checks the lengths with its newer validator first. It skips that validator when a
    // required member is missing or the request is nested too deep, and the older one checks the rest.
    private TransactRequest requireValidTransactRequest(JsonNode request, boolean write, String region) {
        String token = write ? request.path("ClientRequestToken").stringValue(null) : null;
        List<String> memberErrors = new ArrayList<>();
        if (token != null) {
            addIfPresent(memberErrors, SmithyValidationErrors.lengthOutOfRange("clientRequestToken", token, 1,
                    MAX_CLIENT_REQUEST_TOKEN_LENGTH));
        }
        addReturnConsumedCapacityError(request, memberErrors);
        if (write) {
            addIfPresent(memberErrors, returnItemCollectionMetricsError(request));
        }
        JsonNode transactItems = request.path("TransactItems");
        if (transactItems.isMissingNode() || transactItems.isNull() || !transactItems.isArray()) {
            List<String> validationErrors = new ArrayList<>();
            validationErrors.add(SmithyValidationErrors.notNull("transactItems"));
            validationErrors.addAll(memberErrors);
            throwValidationErrors(validationErrors);
        }
        List<String> ops = write ? TRANSACT_WRITE_OPS : List.of("Get");
        transactValues(transactItems, ops).forEach(DynamoDbAttributeValueValidator::requireBase64);
        List<TransactAction> actions = new ArrayList<>();
        List<String> required = new ArrayList<>();
        boolean missing = false;
        boolean noOperation = false;
        boolean manyOperations = false;
        for (int i = 0; i < transactItems.size(); i++) {
            JsonNode txItem = transactItems.get(i);
            if (txItem.isNull()) {
                continue;
            }
            List<String> types = ops.stream().filter(txItem::hasNonNull).toList();
            noOperation |= types.isEmpty();
            manyOperations |= types.size() > 1;
            if (!write && types.isEmpty()) {
                required.add(SmithyValidationErrors.notNull("transactItems." + (i + 1) + ".member.get"));
                missing = true;
            }
            if (types.isEmpty()) {
                continue;
            }
            TransactAction action = new TransactAction(i, types.getFirst(), txItem.get(types.getFirst()));
            actions.add(action);
            for (String member : TRANSACT_REQUIRED_MEMBERS.get(action.type())) {
                JsonNode value = action.op().get(member);
                if (value == null || value.isNull()) {
                    required.add(SmithyValidationErrors.notNull(action.path(member)));
                    missing = true;
                } else if ("TableName".equals(member) && JsonNodes.asText(value).isEmpty()) {
                    required.add(SmithyValidationErrors.lengthTooShort(action.path(member), "", 1));
                }
            }
            if (write) {
                addPartiQLReturnValuesError(action.op(), action.path("ReturnValuesOnConditionCheckFailure"), required);
            }
        }
        boolean nullItem = transactItems.valueStream().anyMatch(JsonNode::isNull);
        boolean older = nullItem || transactDepth(transactItems, ops) >= OLDER_VALIDATOR_DEPTH
                || transactItems.valueStream().anyMatch(txItem -> ops.stream().anyMatch(op -> needsOlderValidator(
                        txItem.path(op).get("ExpressionAttributeNames"), txItem.path(op).get("ExpressionAttributeValues"),
                        attributeValues(txItem.path(op), TRANSACT_VALUE_MEMBERS.get(op), List.of()))));
        transactValues(transactItems, ops).forEach(DynamoDbAttributeValueValidator::dropUnknownMembers);
        if (missing || older) {
            // DynamoDB refuses a null item before it looks at the account of a table.
            if (!nullItem) {
                for (TransactAction action : actions) {
                    dynamoDbService.requireTableCallAccount(textOrNull(action.op(), "TableName"));
                }
            }
        } else {
            requireTransactLengths(transactItems.size(), actions, token);
        }

        if (transactItems.size() > MAX_TRANSACT_ITEMS) {
            required.addFirst("Value '" + transactItems + "' at 'transactItems' failed to satisfy constraint: "
                    + "Member must have length less than or equal to " + MAX_TRANSACT_ITEMS);
        }
        // The older validator stops at a missing member or an unknown ReturnValuesOnConditionCheckFailure,
        // before the operation and name checks. The newer one leaves that enum to the per-action checks.
        if ((missing || older) && !required.isEmpty()) {
            required.addAll(memberErrors);
            throwValidationErrors(required);
        }
        List<String> tableNames = new ArrayList<>();
        String partition = dynamoDbService.partitionOf(region);
        for (TransactAction action : actions) {
            String name = JsonNodes.asText(action.op().get("TableName"));
            if (!AwsArnUtils.looksLikeArn(name)) {
                tableNames.addAll(older ? DynamoDbTableNames.olderNameViolations(name, action.path("TableName"))
                        : DynamoDbTableNames.nameViolations(name, action.path("TableName")));
            } else if (older) {
                addIfPresent(tableNames,
                        DynamoDbTableNames.tableCallArnViolation(name, region, partition, action.path("TableName")));
            } else {
                addIfPresent(tableNames,
                        DynamoDbTableNames.itemCallArnViolation(name, region, partition, action.path("TableName")));
            }
        }
        boolean refuseNoOperation = write && noOperation;
        // A request too deep for the newer validator also gets an older answer for an empty action.
        if (older) {
            throwValidationErrors(memberErrors);
            for (JsonNode txItem : transactItems) {
                if (txItem.isNull()) {
                    throw new AwsException("ValidationException", "TransactItems can't be null", 400);
                }
                if (ops.stream().noneMatch(txItem::hasNonNull)) {
                    throw new AwsException("ValidationException",
                            "Invalid Request: TransactWriteRequest should contain Delete or Put or Update request", 400);
                }
            }
            throwValidationErrors(tableNames);
        } else {
            List<String> listed = refuseNoOperation
                    ? new ArrayList<>(List.of("Value '' at 'transactItems' failed to satisfy constraint: "
                            + "TransactWriteRequest should contain Delete or Put or Update or ConditionCheck"))
                    : tableNames;
            listed.addAll(memberErrors);
            throwValidationErrors(listed);
        }
        if (manyOperations) {
            throw new AwsException("ValidationException",
                    "TransactItems can only contain one of Check, Put, Update or Delete", 400);
        }
        return new TransactRequest(transactItems, actions, older);
    }

    // The newer validator names a member by its 0-based position and leaves the value out.
    private static void requireTransactLengths(int count, List<TransactAction> actions, String token) {
        SmithyValidationErrors.Violations unquoted = SmithyValidationErrors.Violations.WITHOUT_VALUES;
        List<String> validationErrors = new ArrayList<>();
        if (token != null) {
            addIfPresent(validationErrors, unquoted.lengthOutOfRange("ClientRequestToken", token, 1,
                    MAX_CLIENT_REQUEST_TOKEN_LENGTH));
        }
        addIfPresent(validationErrors, SmithyValidationErrors.sizeOutOfRange("TransactItems", count, 1,
                MAX_TRANSACT_ITEMS));
        for (TransactAction action : actions) {
            addIfPresent(validationErrors, unquoted.lengthOutOfRange(
                    "TransactItems." + action.index() + ".member." + action.type() + ".TableName",
                    JsonNodes.asText(action.op().get("TableName")), 1, 1024));
        }
        throwValidationErrors(validationErrors);
    }

    // DynamoDB checks an action's ConditionExpression in full before its UpdateExpression. In a request too deep
    // for the newer validator, it checks the expressions before the action's item or key.
    private void requireValidTransactAction(TransactAction action, boolean older) {
        JsonNode op = action.op();
        if (older) {
            requireValidTransactExpressions(op, true);
            requireTransactItemOrKey(action);
        } else {
            requireTransactItemOrKey(action);
            List<String> onFailureErrors = new ArrayList<>();
            addPartiQLReturnValuesError(op, action.path("ReturnValuesOnConditionCheckFailure"), onFailureErrors);
            throwValidationErrors(onFailureErrors);
            requireValidTransactExpressions(op, false);
        }
    }

    private void requireTransactItemOrKey(TransactAction action) {
        DynamoDbAttributeValueValidator.requireAttributesInReadOrder(action.op().get("Put".equals(action.type()) ? "Item" : "Key"));
    }

    private void requireValidTransactExpressions(JsonNode op, boolean older) {
        String conditionExpression = textOrNull(op, "ConditionExpression");
        String updateExpression = textOrNull(op, "UpdateExpression");
        JsonNode exprAttrNames = op.get("ExpressionAttributeNames");
        JsonNode exprAttrValues = op.get("ExpressionAttributeValues");
        // An action without an expression ignores its ExpressionAttributeNames and ExpressionAttributeValues.
        if (conditionExpression == null && updateExpression == null) {
            return;
        }
        if (older) {
            requireValidOlderPlaceholders(exprAttrNames, exprAttrValues);
        } else {
            // Unlike in an item write, DynamoDB reads the values before the keys of the names.
            requireReadableExpressionValues(exprAttrValues);
            DynamoDbPlaceholders.requireValidNames(exprAttrNames);
            DynamoDbPlaceholders.requireValidValueKeys(exprAttrValues);
        }

        requireNonEmptyExpression(conditionExpression, "ConditionExpression");
        // Only a request too deep for the newer validator reports the condition's size.
        if (older) {
            DynamoDbExpressionSize.checkReadWithSize(conditionExpression, "ConditionExpression");
        } else {
            DynamoDbExpressionSize.checkRead(conditionExpression, "ConditionExpression");
        }
        ExpressionEvaluator.validateSyntax(conditionExpression, "ConditionExpression");
        // Undefined tokens must fail here as a ValidationException, never a
        // TransactionCanceledException with a false ConditionalCheckFailed reason.
        ExpressionEvaluator.validateSemantics(conditionExpression, "ConditionExpression",
                exprAttrNames, exprAttrValues);

        requireNonEmptyExpression(updateExpression, "UpdateExpression");
        DynamoDbExpressionSize.checkRead(updateExpression, "UpdateExpression");
        if (updateExpression != null) {
            DynamoDbUpdateExpressionSyntax.check(updateExpression, exprAttrNames, exprAttrValues);
            DynamoDbService.requireSectionsUsedOnce(updateExpression);
        }

        checkUnusedEan(exprAttrNames, extractHashTokens(conditionExpression, updateExpression));
        checkUnusedEav(exprAttrValues, extractColonTokens(conditionExpression, updateExpression));
    }

    // DynamoDB's newer validator gives up on a null placeholder and on a value that is not one type it knows.
    private static boolean needsOlderValidator(JsonNode names, JsonNode exprValues, Stream<JsonNode> values) {
        return Stream.of(names, exprValues).filter(Objects::nonNull).flatMap(JsonNode::valueStream).anyMatch(JsonNode::isNull)
                || values.anyMatch(DynamoDbAttributeValueValidator::needsOlderValidator);
    }

    // DynamoDB reads each value in full before it checks the keys.
    private void requireValidPlaceholderMaps(JsonNode names, JsonNode values) {
        if (needsOlderValidator(names, values, Stream.ofNullable(values).flatMap(JsonNode::valueStream))) {
            requireValidOlderPlaceholders(names, values);
            return;
        }
        DynamoDbPlaceholders.requireValidNames(names);
        requireReadableExpressionValues(values);
        DynamoDbPlaceholders.requireValidValueKeys(values);
    }

    private static void requireReadableExpressionValues(JsonNode values) {
        if (values != null) {
            values.forEach(DynamoDbAttributeValueValidator::requireReadableInReadOrder);
        }
    }

    private void requireValidOlderPlaceholders(JsonNode names, JsonNode values) {
        DynamoDbPlaceholders.requireValidNames(names);
        DynamoDbPlaceholders.requireValidValueKeys(values);
        requireNamedExpressionValues(values);
        DynamoDbPlaceholders.requireNoNullName(names);
    }

    // The older validator names the ExpressionAttributeValues key it refuses.
    private void requireNamedExpressionValues(JsonNode exprAttrValues) {
        if (exprAttrValues == null) {
            return;
        }
        for (Map.Entry<String, JsonNode> entry : inReadOrder(exprAttrValues).entrySet()) {
            try {
                DynamoDbAttributeValueValidator.requireReadableInReadOrder(entry.getValue());
            } catch (AwsException e) {
                throw new AwsException("ValidationException", "ExpressionAttributeValues contains invalid value: "
                        + e.getMessage() + " for key " + entry.getKey(), 400);
            }
        }
    }

    private static void requireNonEmptyExpression(String expression, String exprType) {
        if (expression != null && expression.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Invalid " + exprType + ": The expression can not be empty;", 400);
        }
    }

    private static Stream<JsonNode> transactValues(JsonNode transactItems, List<String> ops) {
        return transactItems.valueStream().flatMap(txItem -> ops.stream()
                .flatMap(op -> attributeValues(txItem.path(op), TRANSACT_VALUE_MEMBERS.get(op), List.of())));
    }

    // DynamoDB leaves unknown members out when it measures how deep a request nests.
    private static int transactDepth(JsonNode transactItems, List<String> ops) {
        int deepest = 0;
        for (JsonNode txItem : transactItems) {
            for (String op : ops) {
                for (String member : List.of("Item", "Key", "ExpressionAttributeValues")) {
                    deepest = Math.max(deepest, jsonDepth(txItem.path(op).path(member)));
                }
            }
        }
        // The request, TransactItems, the action and the operation hold these members.
        return deepest + 4;
    }

    private static int jsonDepth(JsonNode node) {
        int deepest = 0;
        for (JsonNode child : node) {
            deepest = Math.max(deepest, jsonDepth(child));
        }
        return node.isContainer() ? deepest + 1 : 0;
    }

    static String decapitalize(String name) {
        return Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static void addIfPresent(List<String> validationErrors, String error) {
        if (error != null) {
            validationErrors.add(error);
        }
    }

    private static void addReturnConsumedCapacityError(JsonNode request, List<String> validationErrors) {
        String error = returnConsumedCapacityError(request);
        if (error != null) {
            validationErrors.add(error);
        }
    }

    private static void requireValidReturnConsumedCapacity(JsonNode request) {
        String error = returnConsumedCapacityError(request);
        if (error != null) {
            throw new AwsException("ValidationException", error, 400);
        }
    }

    // A bad table name hides a bad index name.
    private void requireValidNamesAndCapacity(JsonNode request, String tableName, String region) {
        List<String> validationErrors = new ArrayList<>();
        addIfPresent(validationErrors, AwsArnUtils.looksLikeArn(tableName)
                ? DynamoDbTableNames.itemCallArnViolation(tableName, region, dynamoDbService.partitionOf(region),
                        "tableName")
                : DynamoDbTableNames.nameViolation(tableName));
        if (validationErrors.isEmpty() && request.hasNonNull("IndexName")) {
            validationErrors.addAll(
                    DynamoDbTableNames.nameViolations(textOrNull(request, "IndexName"), "indexName"));
        }
        addReturnConsumedCapacityError(request, validationErrors);
        throwValidationErrors(validationErrors);
    }

    private static void rejectMixedParameters(JsonNode request, List<String> nonExpressionNames,
                                              List<String> expressionNames) {
        List<String> nonExpression = nonExpressionNames.stream().filter(request::has).toList();
        List<String> expression = expressionNames.stream().filter(request::has).toList();
        if (!nonExpression.isEmpty() && !expression.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Can not use both expression and non-expression parameters in the same request: "
                    + "Non-expression parameters: {" + String.join(", ", nonExpression)
                    + "} Expression parameters: {" + String.join(", ", expression) + "}", 400);
        }
    }

    private static void throwValidationErrors(List<String> validationErrors) {
        if (validationErrors.isEmpty()) {
            return;
        }
        throw SmithyValidationErrors.validationException(validationErrors);
    }

    private static void throwIfPresent(String validationError) {
        if (validationError != null) {
            throw SmithyValidationErrors.validationException(validationError);
        }
    }

    private Response transactWriteCanceled(TransactionCanceledException e) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("__type", "TransactionCanceledException");
        body.put("message", e.getMessage());
        ArrayNode reasons = body.putArray("CancellationReasons");
        for (TransactionCanceledException.CancellationReason reason : e.getCancellationReasons()) {
            ObjectNode r = objectMapper.createObjectNode();
            r.put("Code", reason.code().isEmpty() ? "None" : reason.code());
            if (!reason.code().isEmpty()) {
                r.put("Message", reason.message() != null ? reason.message() : "The conditional request failed");
            }
            if (reason.item() != null) {
                r.set("Item", DynamoDbAttributeOrder.shuffled(reason.item(), randomizeOrder));
            }
            reasons.add(r);
        }
        return Response.status(400).entity(body).build();
    }

    private Response handleTransactGetItems(JsonNode request, String region) {
        TransactRequest checked = requireValidTransactRequest(request, false, region);
        JsonNode transactItemsNode = checked.items();

        // DynamoDB checks every ProjectionExpression before the table lookup, one Get after the other.
        // Its older validator checks the expression before the key.
        for (TransactAction action : checked.actions()) {
            JsonNode get = action.op();
            if (!checked.older()) {
                requireTransactItemOrKey(action);
            }
            String projection = textOrNull(get, "ProjectionExpression");
            if (projection != null) {
                requireValidPlaceholderMaps(get.get("ExpressionAttributeNames"), null);
                DynamoDbExpressionSize.checkRead(projection, "ProjectionExpression");
                ProjectionEvaluator.validateExpression(projection, get.get("ExpressionAttributeNames"));
                checkUnusedEan(get.get("ExpressionAttributeNames"), extractHashTokens(projection));
            }
            if (checked.older()) {
                requireTransactItemOrKey(action);
            }
        }

        dynamoDbService.requireOneAccount(transactTableNames(checked.actions()), region);
        Map<String, TableDefinition> tableCache = new HashMap<>();
        Set<String> seenGet = new HashSet<>();
        for (JsonNode txItem : transactItemsNode) {
            JsonNode get = txItem.has("Get") ? txItem.get("Get") : null;
            if (get == null) continue;
            String opTable = JsonNodes.asText(get.path("TableName"));
            TableDefinition txTable = tableCache.computeIfAbsent(opTable,
                    tn -> dynamoDbService.requireTableForItemCall(tn, region));
            JsonNode keyNode = get.get("Key");
            if (keyNode == null) continue;
            try {
                String key = region + "::" + opTable + "::" + dynamoDbService.buildItemKey(txTable, keyNode);
                if (!seenGet.add(key)) {
                    throw new AwsException("ValidationException",
                            "Transaction request cannot include multiple operations on one item", 400);
                }
            } catch (AwsException e) {
                if ("Transaction request cannot include multiple operations on one item".equals(e.getMessage())) {
                    throw e;
                }
                // Per-action validation error - will be surfaced via TransactionCanceledException in transactGetItems
            }
        }

        List<JsonNode> transactItems = new ArrayList<>();
        transactItemsNode.forEach(transactItems::add);
        Map<String, String> tableArns = tableArnsByName(checked.actions());

        DynamoDbService.TransactGetResult result;
        try {
            result = dynamoDbService.transactGetItems(transactItems, region);
        } catch (TransactionCanceledException e) {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("__type", "TransactionCanceledException");
            body.put("message", e.getMessage());
            ArrayNode reasons = body.putArray("CancellationReasons");
            for (TransactionCanceledException.CancellationReason reason : e.getCancellationReasons()) {
                ObjectNode r = objectMapper.createObjectNode();
                r.put("Code", reason.code().isEmpty() ? "None" : reason.code());
                if (!reason.code().isEmpty()) {
                    r.put("Message", reason.message() != null ? reason.message() : "");
                }
                if (reason.item() != null) {
                    r.set("Item", reason.item());
                }
                reasons.add(r);
            }
            return Response.status(400).entity(body).build();
        }

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode responsesArray = objectMapper.createArrayNode();
        for (JsonNode item : result.items()) {
            ObjectNode entry = objectMapper.createObjectNode();
            if (item != null) {
                entry.set("Item", DynamoDbAttributeOrder.shuffled(item, randomizeOrder));
            }
            responsesArray.add(entry);
        }
        response.set("Responses", responsesArray);
        addPerTableConsumedCapacity(response, request, result.capacity(), "ReadCapacityUnits", tableArns);
        dynamoDbService.keyUsage().count(result.charges());
        return Response.ok(response).build();
    }

    /**
     * Botocore gives DynamoDB's {@code ResourceArnString} no pattern at all, only a length range,
     * so this shape is the emulator's own. Widening the partition keeps it from rejecting a legal
     * GovCloud or China table ARN.
     */
    private static final Pattern DYNAMODB_TABLE_ARN_PATTERN =
            Pattern.compile("^arn:" + AwsArnUtils.PARTITION_REGEX
                    + ":dynamodb:[a-z0-9-]+:\\d{12}:table/[a-zA-Z0-9._-]+$");

    private static boolean isValidDynamoDbTableArn(String arn) {
        return arn != null && DYNAMODB_TABLE_ARN_PATTERN.matcher(arn).matches();
    }

    private Response handleTagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceArn"));
        if (!isValidDynamoDbTableArn(resourceArn)) {
            throw new AwsException("ValidationException",
                    "Invalid ResourceArn: " + resourceArn, 400);
        }
        Map<String, String> tags = DynamoDbTags.requireTagResourceTags(request.path("Tags"));
        dynamoDbService.tagResource(resourceArn, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceArn"));
        List<String> tagKeys = DynamoDbTags.requireUntagResourceKeys(request.path("TagKeys"));
        dynamoDbService.untagResource(resourceArn, tagKeys, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsOfResource(JsonNode request, String region) {
        String resourceArn = JsonNodes.asText(request.path("ResourceArn"));
        Map<String, String> tags;
        try {
            tags = dynamoDbService.listTagsOfResource(resourceArn, region);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                throw new AwsException("AccessDeniedException",
                        "User is not authorized to perform: dynamodb:ListTagsOfResource on resource: "
                        + resourceArn, 400);
            }
            throw e;
        }

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tagsArray = objectMapper.createArrayNode();
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            ObjectNode tagNode = objectMapper.createObjectNode();
            tagNode.put("Key", entry.getKey());
            tagNode.put("Value", entry.getValue());
            tagsArray.add(tagNode);
        }
        response.set("Tags", tagsArray);
        return Response.ok(response).build();
    }

    private Response handlePutResourcePolicy(JsonNode request, String region) {
        String resourceArn = textOrNull(request, "ResourceArn");
        String policy = textOrNull(request, "Policy");
        String expectedRevisionId = textOrNull(request, "ExpectedRevisionId");
        DynamoDbResourcePolicies.requirePutConstraints(expectedRevisionId, resourceArn, policy);
        DynamoDbResourcePolicies.Target target = dynamoDbService.resourcePolicyTarget(resourceArn, region);
        JsonNode document = dynamoDbService.resourcePolicyDocument(policy, target, region);

        String revisionId = dynamoDbService.putResourcePolicy(target, document, expectedRevisionId, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("RevisionId", revisionId);
        return Response.ok(response).build();
    }

    private Response handleGetResourcePolicy(JsonNode request, String region) {
        String resourceArn = textOrNull(request, "ResourceArn");
        DynamoDbResourcePolicies.requireConstraints(null, resourceArn);
        DynamoDbResourcePolicies.Target target = dynamoDbService.resourcePolicyTarget(resourceArn, region);
        DynamoDbService.ResourcePolicyResult result =
                dynamoDbService.getResourcePolicy(target, resourceArn, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("Policy", result.policy());
        response.put("RevisionId", result.revisionId());
        return Response.ok(response).build();
    }

    private Response handleDeleteResourcePolicy(JsonNode request, String region) {
        String resourceArn = textOrNull(request, "ResourceArn");
        String expectedRevisionId = textOrNull(request, "ExpectedRevisionId");
        DynamoDbResourcePolicies.requireConstraints(expectedRevisionId, resourceArn);
        DynamoDbResourcePolicies.Target target = dynamoDbService.resourcePolicyTarget(resourceArn, region);

        String revisionId = dynamoDbService.deleteResourcePolicy(target, expectedRevisionId, region);

        ObjectNode response = objectMapper.createObjectNode();
        if (revisionId != null) {
            response.put("RevisionId", revisionId);
        }
        return Response.ok(response).build();
    }

    private Response handleEnableKinesisStreamingDestination(JsonNode request, String region) {
        KinesisDestinationInput input = kinesisDestinationInput(request, "EnableKinesisStreamingConfiguration");
        String precision = input.precision() == null
                ? KinesisStreamingDestination.PRECISION_MILLISECOND : input.precision();

        return Response.ok(kinesisDestinationResponse(tableService.enableKinesisStreamingDestination(
                input.tableName(), input.streamArn(), precision, region))).build();
    }

    private Response handleDisableKinesisStreamingDestination(JsonNode request, String region) {
        KinesisDestinationInput input = kinesisDestinationInput(request, "EnableKinesisStreamingConfiguration");

        return Response.ok(kinesisDestinationResponse(tableService.disableKinesisStreamingDestination(
                input.tableName(), input.streamArn(), region))).build();
    }

    private Response handleUpdateKinesisStreamingDestination(JsonNode request, String region) {
        KinesisDestinationInput input = kinesisDestinationInput(request, "UpdateKinesisStreamingConfiguration");
        KinesisDestination result = tableService.updateKinesisStreamingDestination(
                input.tableName(), input.streamArn(), input.precision(), region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("TableName", result.tableName());
        response.put("StreamArn", result.streamArn());
        response.put("DestinationStatus", result.destinationStatus());
        response.putObject("UpdateKinesisStreamingConfiguration")
                .put("ApproximateCreationDateTimePrecision", result.approximateCreationDateTimePrecision());
        return Response.ok(response).build();
    }

    private static final List<String> KINESIS_PRECISIONS = List.of(
            KinesisStreamingDestination.PRECISION_MILLISECOND, KinesisStreamingDestination.PRECISION_MICROSECOND);

    private record KinesisDestinationInput(String tableName, String streamArn, String precision) {}

    private static KinesisDestinationInput kinesisDestinationInput(JsonNode request, String configuration) {
        String tableName = requireTableNameParameter(request, "TableName");
        String streamArn = textOrNull(request, "StreamArn");
        String precisionMember = "ApproximateCreationDateTimePrecision";
        List<String> violations = new ArrayList<>();
        addIfPresent(violations, streamArn == null ? SmithyValidationErrors.notNull("streamArn")
                : SmithyValidationErrors.lengthOutOfRange("streamArn", streamArn, 37, 1024));
        addIfPresent(violations, DynamoDbLegacyWriteEntries.enumError(request.path(configuration), precisionMember,
                decapitalize(configuration) + "." + decapitalize(precisionMember), KINESIS_PRECISIONS));
        throwValidationErrors(violations);
        return new KinesisDestinationInput(tableName, streamArn, textOrNull(request.path(configuration), precisionMember));
    }

    /**
     * The shape Enable and Disable both answer with: TableName, StreamArn, DestinationStatus and
     * EnableKinesisStreamingConfiguration. DestinationStatusDescription belongs to Describe only.
     */
    private ObjectNode kinesisDestinationResponse(KinesisDestination result) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("TableName", result.tableName());
        response.put("StreamArn", result.streamArn());
        response.put("DestinationStatus", result.destinationStatus());
        response.putObject("EnableKinesisStreamingConfiguration")
                .put("ApproximateCreationDateTimePrecision",
                        result.approximateCreationDateTimePrecision());
        return response;
    }

    private Response handleDescribeKinesisStreamingDestination(JsonNode request, String region) {
        String tableName = requireTableNameParameter(request, "TableName");
        TableDefinition table = dynamoDbService.describeTable(tableName, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("TableName", table.getTableName());

        ArrayNode destinations = objectMapper.createArrayNode();
        for (KinesisStreamingDestination dest : table.getKinesisStreamingDestinations()) {
            ObjectNode destNode = objectMapper.createObjectNode();
            destNode.put("StreamArn", dest.getStreamArn());
            destNode.put("DestinationStatus", dest.getDestinationStatus());
            destNode.put("DestinationStatusDescription", dest.getDestinationStatusDescription());
            destNode.put("ApproximateCreationDateTimePrecision",
                    dest.getApproximateCreationDateTimePrecision());
            destinations.add(destNode);
        }
        response.set("KinesisDataStreamDestinations", destinations);
        return Response.ok(response).build();
    }

    private void checkAttrSets(JsonNode attr) {
        if (attr == null) return;
        if (DynamoDbAttributeValueValidator.hasFalseNull(attr)) {
            throw new AwsException("ValidationException",
                    DynamoDbAttributeValueValidator.FALSE_NULL, 400);
        }
        if (attr.has("SS")) {
            JsonNode ss = attr.get("SS");
            if (ss.isEmpty()) throw new AwsException("ValidationException",
                    DynamoDbAttributeValueValidator.emptySetProblem("SS"), 400);
            DynamoDbAttributeValueValidator.requireNoNullMember("SS", ss);
            Set<String> seen = new HashSet<>();
            for (JsonNode e : ss) {
                if (!seen.add(JsonNodes.asText(e))) throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Input collection " + formatSetForError(ss) + " contains duplicates.", 400);
            }
        } else if (attr.has("NS")) {
            JsonNode ns = attr.get("NS");
            if (ns.isEmpty()) throw new AwsException("ValidationException",
                    DynamoDbAttributeValueValidator.emptySetProblem("NS"), 400);
            Set<String> seen = new HashSet<>();
            for (JsonNode e : ns) {
                if (!seen.add(JsonNodes.asText(e))) throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Input collection " + formatSetForError(ns) + " contains duplicates.", 400);
            }
        } else if (attr.has("BS")) {
            JsonNode bs = attr.get("BS");
            if (bs.isEmpty()) throw new AwsException("ValidationException",
                    DynamoDbAttributeValueValidator.emptySetProblem("BS"), 400);
            DynamoDbAttributeValueValidator.requireNoNullMember("BS", bs);
            Set<String> seen = new HashSet<>();
            for (JsonNode e : bs) {
                // A binary set names its type, and AWS leaves out the space before "of".
                if (!seen.add(JsonNodes.asText(e))) throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: Input collection " + formatSetForError(bs)
                        + "of type BS contains duplicates.", 400);
            }
        } else if (attr.has("M")) {
            attr.get("M").properties().iterator().forEachRemaining(e -> checkAttrSets(e.getValue()));
        } else if (attr.has("L")) {
            attr.get("L").forEach(this::checkAttrSets);
        }
    }

    // ── Expression token utilities ──

    // A #name or :value placeholder found while scanning an expression left to right.
    private record ExprToken(char prefix, String text) {}

    // Scans an expression once, left to right, for #name and :value placeholders, in the order
    // they occur in the text.
    private static List<ExprToken> scanExprTokens(String expr) {
        List<ExprToken> tokens = new ArrayList<>();
        if (expr == null) {
            return tokens;
        }
        int i = 0;
        while (i < expr.length()) {
            char c = expr.charAt(i);
            if (c != '#' && c != ':') {
                i++;
                continue;
            }
            int start = i++;
            while (i < expr.length() && (Character.isLetterOrDigit(expr.charAt(i)) || expr.charAt(i) == '_')) {
                i++;
            }
            if (i > start + 1) {
                tokens.add(new ExprToken(c, expr.substring(start, i)));
            }
        }
        return tokens;
    }

    private static Set<String> extractHashTokens(String... expressions) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String expr : expressions) {
            for (ExprToken t : scanExprTokens(expr)) {
                if (t.prefix() == '#') {
                    tokens.add(t.text());
                }
            }
        }
        return tokens;
    }

    private static Set<String> extractColonTokens(String... expressions) {
        Set<String> tokens = new LinkedHashSet<>();
        for (String expr : expressions) {
            for (ExprToken t : scanExprTokens(expr)) {
                if (t.prefix() == ':') {
                    tokens.add(t.text());
                }
            }
        }
        return tokens;
    }

    /** {@code nullExpressionParams} spells the absent expressions as DynamoDB does, e.g. "ConditionExpression is null". */
    private static void rejectValuesWithoutExpression(JsonNode exprAttrValues, boolean hasAnyExpression,
            String nullExpressionParams) {
        if (!hasAnyExpression && exprAttrValues != null) {
            throw new AwsException("ValidationException",
                    "ExpressionAttributeValues can only be specified when using expressions: " + nullExpressionParams, 400);
        }
    }

    private static void checkUnusedEan(JsonNode exprAttrNames, Set<String> usedHashTokens) {
        if (exprAttrNames == null) return;
        List<String> unused = new ArrayList<>();
        exprAttrNames.propertyNames().iterator().forEachRemaining(k -> {
            if (!usedHashTokens.contains(k)) unused.add(k);
        });
        if (!unused.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Value provided in ExpressionAttributeNames unused in expressions: keys: {"
                    + String.join(", ", unused) + "}", 400);
        }
    }

    private static void checkUnusedEav(JsonNode exprAttrValues, Set<String> usedColonTokens) {
        if (exprAttrValues == null) return;
        List<String> unused = new ArrayList<>();
        exprAttrValues.propertyNames().iterator().forEachRemaining(k -> {
            if (!usedColonTokens.contains(k)) unused.add(k);
        });
        if (!unused.isEmpty()) {
            throw new AwsException("ValidationException",
                    "Value provided in ExpressionAttributeValues unused in expressions: keys: {"
                    + String.join(", ", unused) + "}", 400);
        }
    }

    private String formatSetForError(JsonNode arr) {
        StringBuilder sb = new StringBuilder("[");
        boolean first = true;
        for (JsonNode e : arr) {
            if (!first) sb.append(", ");
            sb.append(JsonNodes.asText(e));
            first = false;
        }
        sb.append("]");
        return sb.toString();
    }

    // Filters items to only include the attributes projected into the given index.
    private List<JsonNode> applyIndexProjection(List<JsonNode> items, TableDefinition table,
                                                 DynamoDbAccessPath accessPath, String select) {
        if ("ALL_ATTRIBUTES".equals(select) || "ALL".equals(accessPath.projectionType())) {
            return items;
        }

        Set<String> allowed = accessPath.projectedAttributeNames(table);
        return items.stream()
                .map(item -> (JsonNode) ProjectionEvaluator.trimToAttributes((ObjectNode) item, allowed))
                .toList();
    }

    /**
     * Half a read unit per 4KB read, doubled for a strongly consistent read, with the
     * half-unit minimum DynamoDB charges even when nothing is found.
     */
    static double readCapacityUnits(long bytes, boolean consistentRead) {
        double units = Math.max(1, (bytes + 4095) / 4096) * 0.5;
        return consistentRead ? units * 2 : units;
    }

    /** Each read DynamoDB charges on its own, such as each partition a scan page reads. */
    static double readCapacityUnits(List<Long> reads, boolean consistentRead) {
        return reads.stream().mapToDouble(bytes -> readCapacityUnits(bytes, consistentRead)).sum();
    }

    /**
     * Write-side ConsumedCapacity with the per-index arms DynamoDB reports under
     * INDEXES, also counted per key while Contributor Insights is on. key holds
     * the table key. oldItem and newItem are the stored images around the write; the
     * new image is normalized the way storage normalizes it so an identical overwrite
     * compares equal.
     */
    private void addWriteConsumedCapacity(ObjectNode response, JsonNode request, String tableName,
                                           String region, JsonNode key, JsonNode oldItem, JsonNode newItem) {
        String returnCC = JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE");
        boolean returnsCost = !"NONE".equals(returnCC);
        TableDefinition counted = dynamoDbService.findTableWithCountedKeys(tableName, region).orElse(null);
        if (!returnsCost && counted == null) {
            return;
        }
        TableDefinition table = counted != null ? counted : dynamoDbService.requireTableForItemCall(tableName, region);
        JsonNode storedItem = newItem != null ? DynamoDbNumberUtils.normalizeNumbersInItem(newItem) : null;
        DynamoDbWriteCapacity.Cost cost = DynamoDbWriteCapacity.forWrite(table, oldItem, storedItem);
        if (counted != null) {
            dynamoDbService.keyUsage().count(DynamoDbKeyCharge.ofWrite(table, key, oldItem, storedItem, cost));
        }
        if (!returnsCost) {
            return;
        }
        response.set("ConsumedCapacity",
                writeCapacityNode(tableName, cost, "INDEXES".equals(returnCC)));
    }

    private void addTransactWriteConsumedCapacity(ObjectNode response, JsonNode request,
                                                  DynamoDbService.TransactWriteResult result,
                                                  Map<String, String> tableArns) {
        addPerTableConsumedCapacity(response, request, result.capacity(),
                result.replayed() ? "ReadCapacityUnits" : "WriteCapacityUnits", tableArns);
    }

    private void addPerTableConsumedCapacity(ObjectNode response, JsonNode request,
                                             Map<String, DynamoDbWriteCapacity.Cost> capacityByTable,
                                             String unitsField, Map<String, String> tableArns) {
        String returnCC = JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE");
        if ("NONE".equals(returnCC) || capacityByTable.isEmpty()) {
            return;
        }
        ArrayNode entries = objectMapper.createArrayNode();
        capacityByTable.forEach((tableName, cost) -> entries.add(writeCapacityNode(
                tableArns.getOrDefault(tableName, tableName), cost, "INDEXES".equals(returnCC), unitsField)));
        response.set("ConsumedCapacity", entries);
    }

    private static List<String> transactTableNames(List<TransactAction> actions) {
        return actions.stream().map(action -> JsonNodes.asText(action.op().path("TableName"), null)).toList();
    }

    private static Map<String, String> tableArnsByName(List<TransactAction> actions) {
        Map<String, String> tableArns = new HashMap<>();
        for (TransactAction action : actions) {
            String tableName = JsonNodes.asText(action.op().path("TableName"), null);
            if (tableName != null && AwsArnUtils.looksLikeArn(tableName)) {
                tableArns.putIfAbsent(DynamoDbTableNames.resolve(tableName), tableName);
            }
        }
        return tableArns;
    }

    private ObjectNode writeCapacityNode(String tableName, DynamoDbWriteCapacity.Cost cost,
                                          boolean withBreakdown) {
        return writeCapacityNode(tableName, cost, withBreakdown, null);
    }

    private ObjectNode writeCapacityNode(String tableName, DynamoDbWriteCapacity.Cost cost,
                                          boolean withBreakdown, String unitsField) {
        ObjectNode cc = objectMapper.createObjectNode();
        cc.put("TableName", tableName);
        cc.setAll(capacityUnitsNode(cost.total(), unitsField));
        if (withBreakdown) {
            cc.set("Table", capacityUnitsNode(cost.table(), unitsField));
            if (!cost.gsi().isEmpty()) {
                cc.set("GlobalSecondaryIndexes", capacityUnitsMap(cost.gsi(), unitsField));
            }
            if (!cost.lsi().isEmpty()) {
                cc.set("LocalSecondaryIndexes", capacityUnitsMap(cost.lsi(), unitsField));
            }
            if (!cost.vectorBytes().isEmpty()) {
                cc.set("VectorIndexes", vectorWriteBytesMap(cost.vectorBytes()));
            }
        }
        return cc;
    }

    /** A vector index meters bytes processed, so it carries no CapacityUnits of its own. */
    private ObjectNode vectorWriteBytesMap(Map<String, Double> bytesByIndex) {
        ObjectNode node = objectMapper.createObjectNode();
        bytesByIndex.forEach((indexName, bytes) -> {
            ObjectNode entry = objectMapper.createObjectNode();
            entry.put("VectorWriteRequestBytes", bytes);
            node.set(indexName, entry);
        });
        return node;
    }

    private ObjectNode capacityUnitsMap(Map<String, Double> unitsByIndex, String unitsField) {
        ObjectNode node = objectMapper.createObjectNode();
        unitsByIndex.forEach((indexName, units) -> node.set(indexName, capacityUnitsNode(units, unitsField)));
        return node;
    }

    private ObjectNode capacityUnitsNode(double units, String unitsField) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CapacityUnits", units);
        if (unitsField != null) {
            node.put(unitsField, units);
        }
        return node;
    }

    private void addConsumedCapacity(ObjectNode response, JsonNode request, String tableName,
                                      double cu, double tableUnits, DynamoDbAccessPath accessPath) {
        String returnCC = JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE");
        if ("NONE".equals(returnCC)) return;

        ObjectNode cc = objectMapper.createObjectNode();
        cc.put("TableName", tableName);
        cc.put("CapacityUnits", cu + tableUnits);

        if ("INDEXES".equals(returnCC)) {
            ObjectNode tableCap = objectMapper.createObjectNode();
            if (accessPath != null && accessPath.isIndex()) {
                tableCap.put("CapacityUnits", tableUnits);
                cc.set("Table", tableCap);
                ObjectNode indexCaps = objectMapper.createObjectNode();
                ObjectNode indexCap = objectMapper.createObjectNode();
                indexCap.put("CapacityUnits", cu);
                indexCaps.set(accessPath.indexName(), indexCap);
                cc.set(accessPath.isGlobalSecondaryIndex()
                        ? "GlobalSecondaryIndexes" : "LocalSecondaryIndexes", indexCaps);
            } else {
                tableCap.put("CapacityUnits", cu);
                cc.set("Table", tableCap);
            }
        }

        response.set("ConsumedCapacity", cc);
    }

    /**
     * Builds the list-style ConsumedCapacity of BatchGetItem, one entry per table.
     */
    private void addBatchConsumedCapacity(ObjectNode response, JsonNode request,
                                           Map<String, Double> unitsByTable) {
        String returnCC = JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE");
        if ("NONE".equals(returnCC)) return;

        ArrayNode ccArray = objectMapper.createArrayNode();
        unitsByTable.forEach((tableName, units) -> {
            ObjectNode cc = objectMapper.createObjectNode();
            cc.put("TableName", tableName);
            cc.put("CapacityUnits", units);
            if ("INDEXES".equals(returnCC)) {
                cc.set("Table", capacityUnitsNode(units, null));
            }
            ccArray.add(cc);
        });
        response.set("ConsumedCapacity", ccArray);
    }

    /** The table as DescribeTable describes it, its {@code Table}. */
    ObjectNode description(TableDefinition table) {
        return tableToNode(table);
    }

    private ObjectNode tableToNode(TableDefinition table) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("TableName", table.getTableName());
        node.put("TableId", table.getTableId());
        node.put("TableStatus", table.getTableStatus());
        node.put("TableArn", table.getTableArn());
        node.put("CreationDateTime", epochSeconds(table.getCreationDateTime()));
        node.put("ItemCount", table.getItemCount());
        node.put("TableSizeBytes", table.getTableSizeBytes());
        node.put("DeletionProtectionEnabled", table.isDeletionProtectionEnabled());
        if (table.getRestoreSummary() != null) {
            node.set("RestoreSummary", restoreSummaryNode(table.getRestoreSummary()));
        }

        if ("PAY_PER_REQUEST".equals(table.getBillingMode())) {
            ObjectNode billing = objectMapper.createObjectNode();
            billing.put("BillingMode", "PAY_PER_REQUEST");
            billing.put("LastUpdateToPayPerRequestDateTime",
                    epochSeconds(table.getCreationDateTime()));
            node.set("BillingModeSummary", billing);
        }

        // TableClassSummary always present; defaults to STANDARD.
        ObjectNode tableClassSummary = objectMapper.createObjectNode();
        tableClassSummary.put("TableClass",
                table.getTableClass() != null ? table.getTableClass() : "STANDARD");
        node.set("TableClassSummary", tableClassSummary);

        if (table.getOnDemandMaxReadRequestUnits() != null
                || table.getOnDemandMaxWriteRequestUnits() != null) {
            ObjectNode odt = objectMapper.createObjectNode();
            if (table.getOnDemandMaxReadRequestUnits() != null) {
                odt.put("MaxReadRequestUnits", table.getOnDemandMaxReadRequestUnits());
            }
            if (table.getOnDemandMaxWriteRequestUnits() != null) {
                odt.put("MaxWriteRequestUnits", table.getOnDemandMaxWriteRequestUnits());
            }
            node.set("OnDemandThroughput", odt);
        }

        ObjectNode warmThroughput = objectMapper.createObjectNode();
        warmThroughput.put("Status", "ACTIVE");
        warmThroughput.put("ReadUnitsPerSecond", table.getWarmReadUnitsPerSecond());
        warmThroughput.put("WriteUnitsPerSecond", table.getWarmWriteUnitsPerSecond());
        node.set("WarmThroughput", warmThroughput);

        // Global-table replicas. In a single-process emulator every region is served by this same
        // table, so a replica is metadata; AWS reports each as an ACTIVE Replica and marks the table
        // a 2019.11.21 global table. A global table also lists its own home region as a replica, so it
        // is appended (once) after the tracked ones; a plain table (no replicas, no home) has neither.
        List<String> replicaRegions = table.getReplicaRegions();
        String homeRegion = table.getGlobalTableHomeRegion();
        LinkedHashSet<String> regions = new LinkedHashSet<>(
                replicaRegions != null ? replicaRegions : List.of());
        if (homeRegion != null && !homeRegion.isBlank()) {
            regions.add(homeRegion);
        }
        if (!regions.isEmpty()) {
            ArrayNode replicas = objectMapper.createArrayNode();
            for (String replicaRegion : regions) {
                ObjectNode replica = objectMapper.createObjectNode();
                replica.put("RegionName", replicaRegion);
                replica.put("ReplicaStatus", "ACTIVE");
                DynamoDbReplicaSettings.describe(table, replicaRegion, replica);
                replicas.add(replica);
            }
            node.set("Replicas", replicas);
            node.put("GlobalTableVersion", "2019.11.21");
            node.put("DisassociationProtectionEnabled", table.isDisassociationProtectionEnabled());
            if (table.isStronglyConsistent()) {
                node.put("MultiRegionConsistency", "STRONG");
            }
            if (table.getWitnessRegion() != null) {
                node.putArray("GlobalTableWitnesses").addObject()
                        .put("RegionName", table.getWitnessRegion())
                        .put("WitnessStatus", "ACTIVE");
            }
        }

        ArrayNode keySchemaArray = objectMapper.createArrayNode();
        for (KeySchemaElement ks : table.getKeySchema()) {
            ObjectNode ksNode = objectMapper.createObjectNode();
            ksNode.put("AttributeName", ks.getAttributeName());
            ksNode.put("KeyType", ks.getKeyType());
            keySchemaArray.add(ksNode);
        }
        node.set("KeySchema", keySchemaArray);

        ArrayNode attrDefsArray = objectMapper.createArrayNode();
        for (AttributeDefinition ad : table.getAttributeDefinitions()) {
            ObjectNode adNode = objectMapper.createObjectNode();
            adNode.put("AttributeName", ad.getAttributeName());
            adNode.put("AttributeType", ad.getAttributeType());
            attrDefsArray.add(adNode);
        }
        node.set("AttributeDefinitions", attrDefsArray);

        ObjectNode ptNode = objectMapper.createObjectNode();
        ptNode.put("ReadCapacityUnits", table.getProvisionedThroughput().getReadCapacityUnits());
        ptNode.put("WriteCapacityUnits", table.getProvisionedThroughput().getWriteCapacityUnits());
        ptNode.put("NumberOfDecreasesToday", table.getProvisionedThroughput().getNumberOfDecreasesToday());
        node.set("ProvisionedThroughput", ptNode);

        if (table.isSseEnabled()) {
            ObjectNode sseDescription = objectMapper.createObjectNode();
            sseDescription.put("Status", "ENABLED");
            String sseType = table.getSseType() != null ? table.getSseType() : SSE_TYPE_KMS;
            sseDescription.put("SSEType", sseType);
            if (SSE_TYPE_KMS.equals(sseType)) {
                sseDescription.put("KMSMasterKeyArn", table.getKmsMasterKeyArn() != null
                        ? table.getKmsMasterKeyArn()
                        : NativeDynamoDbTableService.defaultKmsMasterKeyArn(table.getTableArn()));
            }
            node.set("SSEDescription", sseDescription);
        }

        List<GlobalSecondaryIndex> gsis = table.getGlobalSecondaryIndexes();
        if (gsis != null && !gsis.isEmpty()) {
            ArrayNode gsiArray = objectMapper.createArrayNode();
            for (GlobalSecondaryIndex gsi : gsis) {
                ObjectNode gsiNode = objectMapper.createObjectNode();
                gsiNode.put("IndexName", gsi.getIndexName());
                gsiNode.put("IndexArn", gsi.getIndexArn());
                boolean tableCreating = "CREATING".equals(table.getTableStatus());
                gsiNode.put("IndexStatus", tableCreating || gsi.creating() ? "CREATING" : "ACTIVE");
                if (gsi.creating()) {
                    gsiNode.put("Backfilling", gsi.inBackfill());
                }

                ArrayNode gsiKeySchema = objectMapper.createArrayNode();
                for (KeySchemaElement ks : gsi.getKeySchema()) {
                    ObjectNode ksNode = objectMapper.createObjectNode();
                    ksNode.put("AttributeName", ks.getAttributeName());
                    ksNode.put("KeyType", ks.getKeyType());
                    gsiKeySchema.add(ksNode);
                }
                gsiNode.set("KeySchema", gsiKeySchema);

                ObjectNode projection = objectMapper.createObjectNode();
                projection.put("ProjectionType",
                        gsi.getProjectionType() != null ? gsi.getProjectionType() : "ALL");
                if ("INCLUDE".equals(gsi.getProjectionType())){
                    ArrayNode nonKeyAttributes = objectMapper.createArrayNode();
                    for (String attr : gsi.getNonKeyAttributes()){
                        nonKeyAttributes.add(attr);
                    }
                    projection.set("NonKeyAttributes", nonKeyAttributes);
                }
                gsiNode.set("Projection", projection);

                ObjectNode gsiPt = objectMapper.createObjectNode();
                gsiPt.put("ReadCapacityUnits", gsi.getProvisionedThroughput().getReadCapacityUnits());
                gsiPt.put("WriteCapacityUnits", gsi.getProvisionedThroughput().getWriteCapacityUnits());
                gsiPt.put("NumberOfDecreasesToday", gsi.getProvisionedThroughput().getNumberOfDecreasesToday());
                gsiNode.set("ProvisionedThroughput", gsiPt);
                gsiNode.put("IndexSizeBytes", gsi.getIndexSizeBytes());
                gsiNode.put("ItemCount", gsi.getItemCount());

                if (gsi.getOnDemandMaxReadRequestUnits() != null
                        || gsi.getOnDemandMaxWriteRequestUnits() != null) {
                    ObjectNode gsiOdt = objectMapper.createObjectNode();
                    if (gsi.getOnDemandMaxReadRequestUnits() != null) {
                        gsiOdt.put("MaxReadRequestUnits", gsi.getOnDemandMaxReadRequestUnits());
                    }
                    if (gsi.getOnDemandMaxWriteRequestUnits() != null) {
                        gsiOdt.put("MaxWriteRequestUnits", gsi.getOnDemandMaxWriteRequestUnits());
                    }
                    gsiNode.set("OnDemandThroughput", gsiOdt);
                }
                if (!gsi.inAllocation()) {
                    gsiNode.set("WarmThroughput", gsiWarmThroughput(table, gsi));
                }

                gsiArray.add(gsiNode);
            }
            node.set("GlobalSecondaryIndexes", gsiArray);
        }

        List<LocalSecondaryIndex> lsis = table.getLocalSecondaryIndexes();
        if (lsis != null && !lsis.isEmpty()) {
            ArrayNode lsiArray = objectMapper.createArrayNode();
            for (LocalSecondaryIndex lsi : lsis) {
                ObjectNode lsiNode = objectMapper.createObjectNode();
                lsiNode.put("IndexName", lsi.getIndexName());
                lsiNode.put("IndexArn", lsi.getIndexArn());

                ArrayNode lsiKeySchema = objectMapper.createArrayNode();
                for (KeySchemaElement ks : lsi.getKeySchema()) {
                    ObjectNode ksNode = objectMapper.createObjectNode();
                    ksNode.put("AttributeName", ks.getAttributeName());
                    ksNode.put("KeyType", ks.getKeyType());
                    lsiKeySchema.add(ksNode);
                }
                lsiNode.set("KeySchema", lsiKeySchema);

                ObjectNode projection = objectMapper.createObjectNode();
                projection.put("ProjectionType",
                        lsi.getProjectionType() != null ? lsi.getProjectionType() : "ALL");
                lsiNode.set("Projection", projection);

                lsiNode.put("IndexSizeBytes", lsi.getIndexSizeBytes());
                lsiNode.put("ItemCount", lsi.getItemCount());

                lsiArray.add(lsiNode);
            }
            node.set("LocalSecondaryIndexes", lsiArray);
        }

        List<VectorIndex> vectorIndexes = table.getVectorIndexes();
        if (!vectorIndexes.isEmpty()) {
            ArrayNode vectorIndexArray = objectMapper.createArrayNode();
            for (VectorIndex vectorIndex : vectorIndexes) {
                ObjectNode vectorIndexNode = vectorIndexToNode(vectorIndex);
                if ("CREATING".equals(table.getTableStatus())) {
                    vectorIndexNode.put("IndexStatus", "CREATING");
                }
                vectorIndexArray.add(vectorIndexNode);
            }
            node.set("VectorIndexes", vectorIndexArray);
        }

        if (table.getStreamArn() != null) {
            if (table.isStreamEnabled()) {
                ObjectNode streamSpecNode = objectMapper.createObjectNode();
                streamSpecNode.put("StreamEnabled", true);
                streamSpecNode.put("StreamViewType", table.getStreamViewType());
                node.set("StreamSpecification", streamSpecNode);
            }
            node.put("LatestStreamArn", table.getStreamArn());
            String label = table.getStreamArn().contains("/stream/")
                    ? table.getStreamArn().substring(table.getStreamArn().lastIndexOf("/stream/") + 8)
                    : "";
            node.put("LatestStreamLabel", label);
        }

        return node;
    }

    /**
     * CreateTable describes a table or index's warm throughput only when the request gave one, and
     * then only the members it gave, still UPDATING.
     */
    private void reportRequestedWarmThroughput(ObjectNode described, JsonNode requested) {
        described.remove("WarmThroughput");
        WarmThroughput warm = parseWarmThroughput(requested.path("WarmThroughput"));
        if (warm == null || warm.isEmpty()) {
            return;
        }
        ObjectNode reported = described.putObject("WarmThroughput");
        if (warm.readUnitsPerSecond() != null) {
            reported.put("ReadUnitsPerSecond", warm.readUnitsPerSecond());
        }
        if (warm.writeUnitsPerSecond() != null) {
            reported.put("WriteUnitsPerSecond", warm.writeUnitsPerSecond());
        }
        reported.put("Status", "UPDATING");
    }

    /** UpdateTable reports UPDATING only for the table and indexes whose request carried a WarmThroughput. */
    private static void markWarmThroughputUpdating(ObjectNode described, JsonNode request) {
        if (request.path("WarmThroughput").isObject()) {
            ((ObjectNode) described.get("WarmThroughput")).put("Status", "UPDATING");
        }
        Set<String> updatedIndexes = new HashSet<>();
        for (JsonNode indexUpdate : request.path("GlobalSecondaryIndexUpdates")) {
            for (String action : List.of("Create", "Update")) {
                JsonNode node = indexUpdate.path(action);
                WarmThroughput warm = parseWarmThroughput(node.path("WarmThroughput"));
                if (warm != null && !warm.isEmpty()) {
                    updatedIndexes.add(JsonNodes.asText(node.path("IndexName")));
                }
            }
        }
        for (JsonNode gsiNode : described.path("GlobalSecondaryIndexes")) {
            if (updatedIndexes.contains(JsonNodes.asText(gsiNode.path("IndexName")))) {
                ((ObjectNode) gsiNode.get("WarmThroughput")).put("Status", "UPDATING");
            }
        }
    }

    private static WarmThroughput parseWarmThroughput(JsonNode warm) {
        if (!warm.isObject()) {
            return null;
        }
        return new WarmThroughput(
                warm.hasNonNull("ReadUnitsPerSecond") ? JsonNodes.asLong(warm.get("ReadUnitsPerSecond"), 0L) : null,
                warm.hasNonNull("WriteUnitsPerSecond") ? JsonNodes.asLong(warm.get("WriteUnitsPerSecond"), 0L) : null);
    }

    private static void setWarmThroughput(GlobalSecondaryIndex gsi, WarmThroughput warm) {
        if (warm != null) {
            gsi.setWarmReadUnitsPerSecond(warm.readUnitsPerSecond());
            gsi.setWarmWriteUnitsPerSecond(warm.writeUnitsPerSecond());
        }
    }

    /**
     * AWS reports a provisioned index's warm throughput as its provisioned capacity, and an on-demand
     * one's as the values a new on-demand index starts with. An index is ACTIVE as soon as it exists here.
     */
    private ObjectNode gsiWarmThroughput(TableDefinition table, GlobalSecondaryIndex gsi) {
        ObjectNode warmThroughput = objectMapper.createObjectNode();
        warmThroughput.put("ReadUnitsPerSecond", table.gsiWarmReadUnits(gsi));
        warmThroughput.put("WriteUnitsPerSecond", table.gsiWarmWriteUnits(gsi));
        warmThroughput.put("Status", gsi.inBackfill() ? "UPDATING" : "ACTIVE");
        return warmThroughput;
    }

    /**
     * Renders a VectorIndexDescription. ItemCount and IndexSizeBytes are always 0. AWS refreshes
     * those two roughly every six hours, so a freshly built index reports 0 for both there too.
     */
    private ObjectNode vectorIndexToNode(VectorIndex vectorIndex) {
        ObjectNode vectorIndexNode = objectMapper.createObjectNode();
        vectorIndexNode.put("IndexName", vectorIndex.getIndexName());

        ObjectNode vectorAttribute = objectMapper.createObjectNode();
        vectorAttribute.put("AttributeName", vectorIndex.getVectorAttributeName());
        vectorIndexNode.set("VectorAttribute", vectorAttribute);

        List<SearchSchemaElement> searchSchema = vectorIndex.getSearchSchema();
        if (searchSchema != null && !searchSchema.isEmpty()) {
            ArrayNode searchSchemaArray = objectMapper.createArrayNode();
            for (SearchSchemaElement element : searchSchema) {
                ObjectNode elementNode = objectMapper.createObjectNode();
                elementNode.put("AttributeName", element.getAttributeName());
                elementNode.put("SearchSchemaElementType", element.getSearchSchemaElementType());
                searchSchemaArray.add(elementNode);
            }
            vectorIndexNode.set("SearchSchema", searchSchemaArray);
        }

        ObjectNode projection = objectMapper.createObjectNode();
        projection.put("ProjectionType",
                vectorIndex.getProjectionType() != null ? vectorIndex.getProjectionType() : "ALL");
        if ("INCLUDE".equals(vectorIndex.getProjectionType())) {
            ArrayNode nonKeyAttributes = objectMapper.createArrayNode();
            for (String attr : vectorIndex.getNonKeyAttributes()) {
                nonKeyAttributes.add(attr);
            }
            projection.set("NonKeyAttributes", nonKeyAttributes);
        }
        vectorIndexNode.set("Projection", projection);

        vectorIndexNode.put("Dimensions", vectorIndex.getDimensions());
        vectorIndexNode.put("DistanceFunction", vectorIndex.getDistanceFunction());
        vectorIndexNode.put("IndexStatus", vectorIndex.getIndexStatus());
        if (dynamoDbService.reportsVectorIndexBackfilling(vectorIndex)) {
            vectorIndexNode.put("Backfilling", dynamoDbService.isVectorIndexBackfilling(vectorIndex));
        }
        vectorIndexNode.put("IndexSizeBytes", 0);
        vectorIndexNode.put("ItemCount", 0);
        vectorIndexNode.put("IndexArn", vectorIndex.getIndexArn());
        return vectorIndexNode;
    }

    /** AWS also answers PointInTimeRecoveryWindowDays, a member its API model does not list. */
    private ObjectNode continuousBackupsDescriptionNode(DynamoDbService.ContinuousBackups backups) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("ContinuousBackupsStatus", "ENABLED");

        ObjectNode pitrNode = objectMapper.createObjectNode();
        TableDefinition table = backups.table();
        pitrNode.put("PointInTimeRecoveryStatus",
                table.isPointInTimeRecoveryEnabled() ? "ENABLED" : "DISABLED");
        if (backups.window() != null) {
            pitrNode.put("EarliestRestorableDateTime", epochSeconds(backups.window().earliest()));
            pitrNode.put("LatestRestorableDateTime", epochSeconds(backups.window().latest()));
            pitrNode.put("RecoveryPeriodInDays", table.getPointInTimeRecoveryRecoveryPeriodInDays());
            pitrNode.put("PointInTimeRecoveryWindowDays", table.getPointInTimeRecoveryRecoveryPeriodInDays());
        }
        node.set("PointInTimeRecoveryDescription", pitrNode);
        return node;
    }

    private Response handleExportTable(JsonNode request, String region) {
        Map<String, Object> params = new HashMap<>();
        request.properties().iterator().forEachRemaining(e -> params.put(e.getKey(), e.getValue().isString()
                ? JsonNodes.asText(e.getValue()) : e.getValue()));

        JsonNode spec = request.path("IncrementalExportSpecification");
        DynamoDbService.IncrementalExportRequest incremental = spec.isObject()
                ? new DynamoDbService.IncrementalExportRequest(timestampOrNull(spec, "ExportFromTime"),
                        timestampOrNull(spec, "ExportToTime"), spec.path("ExportViewType").stringValue(null))
                : null;
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ExportDescription", objectMapper.valueToTree(
                findOrStartExport(params, timestampOrNull(request, "ExportTime"), incremental, region)));
        return Response.ok(response).build();
    }

    /**
     * Requests with the same ClientToken in one account and Region take the same lock across the token lookup and
     * the export start, so identical concurrent requests share one export. A request without a token takes no lock.
     */
    private ExportDescription findOrStartExport(Map<String, Object> params, Instant exportTime,
                                                DynamoDbService.IncrementalExportRequest incremental, String region) {
        if (!(params.get("ClientToken") instanceof String clientToken)) {
            return dynamoDbService.exportTable(params, exportTime, incremental, region, callerAccess.currentCaller());
        }
        synchronized (dynamoDbService.exportTokenLock(clientToken, region)) {
            ExportDescription existing = dynamoDbService.findExportByClientToken(params, exportTime, incremental);
            if (existing != null) {
                return existing;
            }
            return dynamoDbService.exportTable(params, exportTime, incremental, region, callerAccess.currentCaller());
        }
    }

    private Response handleDescribeExport(JsonNode request, String region) {
        String exportArn = JsonNodes.asText(request.path("ExportArn"));
        ExportDescription desc =
                dynamoDbService.describeExport(exportArn);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("ExportDescription", objectMapper.valueToTree(desc));
        return Response.ok(response).build();
    }

    private Response handleListExports(JsonNode request, String region) {
        String tableArn = request.has("TableArn") ? JsonNodes.asText(request.get("TableArn")) : null;
        Integer maxResults = request.has("MaxResults") ? JsonNodes.asInt(request.get("MaxResults"), 0) : null;
        String nextToken = request.has("NextToken") && !request.get("NextToken").isNull()
                ? JsonNodes.asText(request.get("NextToken")) : null;

        DynamoDbService.ListExportsResult result = dynamoDbService.listExports(tableArn, maxResults, nextToken);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = objectMapper.createArrayNode();
        for (ExportSummary s : result.exportSummaries()) {
            summaries.add(objectMapper.valueToTree(s));
        }
        response.set("ExportSummaries", summaries);
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleImportTable(JsonNode request, String region) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ImportTableDescription", objectMapper.valueToTree(
                findOrStartImport(DynamoDbRequestShapes.withKnownTableParameters(request), region)));
        return Response.ok(response).build();
    }

    /** Held across the ClientToken lookup and the table creation so identical concurrent requests share one import. */
    private ImportTableDescription findOrStartImport(JsonNode request, String region) {
        synchronized (importLock) {
            ImportTableDescription existing = dynamoDbService.validateImportRequest(request);
            if (existing != null) {
                return existing;
            }
            JsonNode parameters = request.path("TableCreationParameters");
            String tableName = DynamoDbTableNames.requireShortName(textOrNull(parameters, "TableName"));
            return dynamoDbService.startImport(request,
                    createTableFromSpec(parameters, tableName, "tableCreationParameters.", region, "CREATING", null,
                            new LinkedHashMap<>()),
                    region, callerAccess.currentCaller());
        }
    }

    private Response handleDescribeImport(JsonNode request, String region) {
        ImportTableDescription desc = dynamoDbService.describeImport(JsonNodes.asText(request.path("ImportArn")));

        ObjectNode response = objectMapper.createObjectNode();
        response.set("ImportTableDescription", objectMapper.valueToTree(desc));
        return Response.ok(response).build();
    }

    private Response bulkOperationResponse(BulkOperationDescription desc) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("BulkOperationDescription", objectMapper.valueToTree(desc));
        return Response.ok(response).build();
    }

    private Response handleCancelBulkOperation(JsonNode request, String region) {
        BulkOperationDescription desc = bulkOperations.cancel(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("BulkOperationArn", desc.getBulkOperationArn());
        response.put("BulkOperationStatus", desc.getBulkOperationStatus());
        return Response.ok(response).build();
    }

    /** A bulk put record is checked as a PutItem request carrying the same members is. */
    private void requireValidBulkRecord(JsonNode record) {
        JsonNode item = record.path("Item");
        String conditionExpression = record.has("ConditionExpression")
                ? JsonNodes.asText(record.get("ConditionExpression")) : null;
        JsonNode exprAttrNames = record.get("ExpressionAttributeNames");
        JsonNode exprAttrValues = record.get("ExpressionAttributeValues");
        if (switchToOlderValidator(record, List.of("Item", "ExpressionAttributeValues"), List.of())) {
            requireValidOlderItemAndCondition(record, "Item");
        }
        requireStorableInEnvelope(item);
        item.forEach(DynamoDbAttributeValueValidator::validate);
        requireValidConditionMembers(record, conditionExpression, exprAttrNames, exprAttrValues);
    }

    private Response handleListBulkOperations(JsonNode request, String region) {
        DynamoDbBulkOperationService.ListResult result = bulkOperations.list(request, region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("BulkOperationsSummaryList");
        for (BulkOperationDescription desc : result.operations()) {
            ObjectNode summary = summaries.addObject();
            summary.put("BulkOperationArn", desc.getBulkOperationArn());
            summary.put("BulkOperationStatus", desc.getBulkOperationStatus());
            summary.set("StartTime", objectMapper.valueToTree(desc.getStartTime()));
            if (desc.getEndTime() != null) {
                summary.set("EndTime", objectMapper.valueToTree(desc.getEndTime()));
            }
        }
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleListImports(JsonNode request, String region) {
        String tableArn = request.hasNonNull("TableArn") ? JsonNodes.asText(request.get("TableArn")) : null;
        Integer pageSize = request.hasNonNull("PageSize") ? JsonNodes.asInt(request.get("PageSize"), 0) : null;
        String nextToken = request.hasNonNull("NextToken") ? JsonNodes.asText(request.get("NextToken")) : null;

        DynamoDbService.ListImportsResult result = dynamoDbService.listImports(tableArn, pageSize, nextToken);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = objectMapper.createArrayNode();
        for (ImportSummary summary : result.importSummaryList()) {
            summaries.add(objectMapper.valueToTree(summary));
        }
        response.set("ImportSummaryList", summaries);
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private static final int MAX_STATEMENT_LENGTH = 8192;
    private static final int MAX_NEXT_TOKEN_LENGTH = 32768;
    private static final int MAX_CLIENT_REQUEST_TOKEN_LENGTH = 36;
    private static final List<String> PARTIQL_RETURN_VALUES_ON_CONDITION_CHECK_FAILURE = List.of("ALL_OLD", "NONE");
    // ExecuteTransaction and BatchExecuteStatement name only the first 10 violations.
    private static final int MAX_PARTIQL_VIOLATIONS = 10;

    private static void addStatementError(JsonNode member, String path, List<String> validationErrors) {
        JsonNode statement = member.path("Statement");
        if (statement.isMissingNode() || statement.isNull()) {
            validationErrors.add(SmithyValidationErrors.notNull(path));
            return;
        }
        addLengthError(member, "Statement", path, MAX_STATEMENT_LENGTH, validationErrors);
    }

    private static void addLengthError(JsonNode request, String member, String path, int max,
                                       List<String> validationErrors) {
        JsonNode value = request.get(member);
        if (value == null || value.isNull()) {
            return;
        }
        String error = SmithyValidationErrors.lengthOutOfRange(path, JsonNodes.asText(value), 1, max);
        if (error != null) {
            validationErrors.add(error);
        }
    }

    // DynamoDB drops the fraction of Limit and holds it to the int range.
    private static Integer limitInIntRange(JsonNode request) {
        JsonNode limit = request.get("Limit");
        return limit == null || limit.isNull() ? null : (int) JsonNodes.doubleValue(limit);
    }

    private static void addLimitError(Integer limit, List<String> validationErrors) {
        if (limit != null && limit < 1) {
            validationErrors.add(SmithyValidationErrors.valueTooSmall("limit", String.valueOf(limit), 1));
        }
    }

    private static void addParametersError(JsonNode request, String path, List<String> validationErrors) {
        JsonNode parameters = request.path("Parameters");
        if (parameters.isArray() && parameters.isEmpty()) {
            validationErrors.add(SmithyValidationErrors.lengthTooShort(path, "[]", 1));
        }
    }

    private static void addPartiQLReturnValuesError(JsonNode request, String path, List<String> validationErrors) {
        JsonNode value = request.get("ReturnValuesOnConditionCheckFailure");
        if (value != null && !value.isNull()
                && !PARTIQL_RETURN_VALUES_ON_CONDITION_CHECK_FAILURE.contains(JsonNodes.asText(value))) {
            validationErrors.add(SmithyValidationErrors.notInEnum(JsonNodes.asText(value), path,
                    PARTIQL_RETURN_VALUES_ON_CONDITION_CHECK_FAILURE));
        }
    }

    private static void addStatementListErrors(JsonNode statements, String path, List<String> validationErrors) {
        if (!statements.isArray()) {
            validationErrors.add(SmithyValidationErrors.notNull(path));
            return;
        }
        if (statements.isEmpty()) {
            validationErrors.add(SmithyValidationErrors.lengthTooShort(path, "[]", 1));
        }
        for (int i = 0; i < statements.size(); i++) {
            JsonNode member = statements.get(i);
            if (member.isNull()) {
                continue;
            }
            String memberPath = path + "." + (i + 1) + ".member.";
            addPartiQLReturnValuesError(member, memberPath + "returnValuesOnConditionCheckFailure", validationErrors);
            addStatementError(member, memberPath + "statement", validationErrors);
            addParametersError(member, memberPath + "parameters", validationErrors);
        }
    }

    private static void throwPartiQLValidationErrors(List<String> validationErrors) {
        throwValidationErrors(validationErrors.subList(0, Math.min(validationErrors.size(), MAX_PARTIQL_VIOLATIONS)));
    }

    private Response handleExecuteStatement(JsonNode request, String region) {
        decodePartiQLParameters(request.path("Parameters"));
        List<String> validationErrors = new ArrayList<>();
        addPartiQLReturnValuesError(request, "returnValuesOnConditionCheckFailure", validationErrors);
        addLengthError(request, "NextToken", "nextToken", MAX_NEXT_TOKEN_LENGTH, validationErrors);
        Integer limit = limitInIntRange(request);
        addLimitError(limit, validationErrors);
        addStatementError(request, "statement", validationErrors);
        addReturnConsumedCapacityError(request, validationErrors);
        addParametersError(request, "parameters", validationErrors);
        throwValidationErrors(validationErrors);
        String statement = JsonNodes.asText(request.path("Statement"));
        List<JsonNode> parameters = toPartiQLParams(request.path("Parameters"));
        DynamoDbPartiQLParser.Stmt stmt = parsePartiQLStatement(statement, parameters, region);
        PartiQLExecuteContext ctx = PartiQLExecuteContext.builder()
                .limit(limit)
                .nextToken(request.has("NextToken") ? JsonNodes.asText(request.get("NextToken")) : null)
                .consistentRead(JsonNodes.asBoolean(request.path("ConsistentRead"), false))
                .returnValuesOnConditionCheckFailure(JsonNodes.asText(request.path("ReturnValuesOnConditionCheckFailure"), "NONE"))
                .tokenBinding(partiQLHandler.tokenBinding(statement, parameters));
        DynamoDbPartiQLHandler.Result result = partiQLHandler.execute(stmt, ctx, region);
        ObjectNode response = result.body();
        String returnCC = JsonNodes.asText(request.path("ReturnConsumedCapacity"), "NONE");
        if (!"NONE".equals(returnCC)) {
            response.set("ConsumedCapacity",
                    writeCapacityNode(stmt.table(), result.capacity(), "INDEXES".equals(returnCC)));
        }
        return Response.ok(response).build();
    }

    private Response handleExecuteTransaction(JsonNode request, String region) {
        JsonNode stmts = request.path("TransactStatements");
        stmts.forEach(s -> decodePartiQLParameters(s.path("Parameters")));
        List<String> validationErrors = new ArrayList<>();
        addLengthError(request, "ClientRequestToken", "clientRequestToken", MAX_CLIENT_REQUEST_TOKEN_LENGTH,
                validationErrors);
        addStatementListErrors(stmts, "transactStatements", validationErrors);
        addReturnConsumedCapacityError(request, validationErrors);
        throwPartiQLValidationErrors(validationErrors);
        try {
            List<DynamoDbPartiQLParser.Stmt> statements = new ArrayList<>();
            for (int i = 0; i < stmts.size(); i++) {
                JsonNode s = stmts.get(i);
                if (s.isNull()) {
                    throw new AwsException("ValidationException",
                            "ExecuteTransaction can not have empty statement.", 400);
                }
                List<JsonNode> parameters = toPartiQLParams(s.path("Parameters"));
                statements.add(inTransactStatement(i,
                        () -> DynamoDbPartiQLParser.parse(JsonNodes.asText(s.path("Statement")), parameters, true,
                                DynamoDbPartiQLHandler::requireValidNames)));
            }
            long reads = statements.stream().filter(DynamoDbPartiQLParser.Stmt.Select.class::isInstance).count();
            if (reads > 0 && reads < statements.size()) {
                throw new AwsException("ValidationException",
                        "ExecuteTransaction API does not support both read and write operations in the same request.", 400);
            }
            if (reads == statements.size()) {
                return executeTransactionReads(statements.stream()
                        .map(DynamoDbPartiQLParser.Stmt.Select.class::cast)
                        .toList(), request, region);
            }
            List<DynamoDbPartiQLHandler.TransactMember> members = new ArrayList<>();
            for (int i = 0; i < statements.size(); i++) {
                DynamoDbPartiQLParser.Stmt stmt = statements.get(i);
                String returnValuesOnConditionCheckFailure =
                        JsonNodes.asText(stmts.get(i).path("ReturnValuesOnConditionCheckFailure"), "NONE");
                members.add(inTransactStatement(i,
                        () -> partiQLHandler.toTransactItem(stmt, returnValuesOnConditionCheckFailure, region)));
            }
            List<JsonNode> transactItems = cancelOnMemberReasons(members);
            DynamoDbService.TransactWriteResult result;
            try {
                result = dynamoDbService.transactWriteItems(transactItems, region,
                        JsonNodes.asText(request.path("ClientRequestToken"), null), request);
            } catch (TransactionCanceledException e) {
                throw new TransactionCanceledException(duplicateItemReasons(statements, e.getCancellationReasons()));
            }
            ObjectNode resp = objectMapper.createObjectNode();
            resp.set("Responses", objectMapper.createArrayNode());
            addTransactWriteConsumedCapacity(resp, request, result, Map.of());
            return Response.ok(resp).build();
        } catch (TransactionCanceledException e) {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("__type", "TransactionCanceledException");
            body.put("message", e.getMessage());
            ArrayNode reasons = body.putArray("CancellationReasons");
            for (TransactionCanceledException.CancellationReason reason : e.getCancellationReasons()) {
                ObjectNode r = objectMapper.createObjectNode();
                r.put("Code", reason.code().isEmpty() ? "None" : reason.code());
                if (!reason.code().isEmpty()) {
                    r.put("Message", reason.message() != null ? reason.message() : "The conditional request failed");
                }
                if (reason.item() != null) {
                    r.set("Item", reason.item());
                }
                reasons.add(r);
            }
            return Response.status(400).entity(body).build();
        }
    }

    private static List<TransactionCanceledException.CancellationReason> duplicateItemReasons(
            List<DynamoDbPartiQLParser.Stmt> statements,
            List<TransactionCanceledException.CancellationReason> reasons) {
        List<TransactionCanceledException.CancellationReason> mapped = new ArrayList<>();
        for (int i = 0; i < reasons.size(); i++) {
            TransactionCanceledException.CancellationReason reason = reasons.get(i);
            boolean duplicate = i < statements.size()
                    && statements.get(i) instanceof DynamoDbPartiQLParser.Stmt.Insert
                    && "ConditionalCheckFailed".equals(reason.code());
            mapped.add(duplicate
                    ? new TransactionCanceledException.CancellationReason("DuplicateItem", null,
                            DynamoDbPartiQLHandler.DUPLICATE_ITEM_MESSAGE)
                    : reason);
        }
        return mapped;
    }

    private Response executeTransactionReads(List<DynamoDbPartiQLParser.Stmt.Select> selects, JsonNode request,
                                             String region) {
        List<DynamoDbPartiQLHandler.TransactMember> members = new ArrayList<>();
        for (int i = 0; i < selects.size(); i++) {
            DynamoDbPartiQLParser.Stmt.Select select = selects.get(i);
            members.add(inTransactStatement(i, () -> partiQLHandler.toTransactGetItem(select, region)));
        }
        List<JsonNode> getItems = cancelOnMemberReasons(members);

        DynamoDbService.TransactGetResult result = dynamoDbService.transactGetItems(getItems, region);
        requireOneReadPerItem(getItems, region);
        List<JsonNode> results = result.items();
        ArrayNode responses = objectMapper.createArrayNode();
        for (int i = 0; i < results.size(); i++) {
            JsonNode item = partiQLHandler.projectSelected(selects.get(i), results.get(i));
            ObjectNode entry = objectMapper.createObjectNode();
            if (item != null) {
                entry.set("Item", item);
            }
            responses.add(entry);
        }
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("Responses", responses);
        addPerTableConsumedCapacity(resp, request, result.capacity(), "ReadCapacityUnits", Map.of());
        return Response.ok(resp).build();
    }

    private static List<JsonNode> cancelOnMemberReasons(List<DynamoDbPartiQLHandler.TransactMember> members) {
        List<JsonNode> items = new ArrayList<>();
        List<TransactionCanceledException.CancellationReason> reasons = new ArrayList<>();
        boolean cancelled = false;
        for (DynamoDbPartiQLHandler.TransactMember member : members) {
            cancelled |= member.reason() != null;
            items.add(member.item());
            reasons.add(member.reason() != null ? member.reason() : new TransactionCanceledException.CancellationReason("", null));
        }
        if (cancelled) {
            throw new TransactionCanceledException(reasons);
        }
        return items;
    }

    private void requireOneReadPerItem(List<JsonNode> getItems, String region) {
        Set<List<String>> items = new HashSet<>();
        for (JsonNode getItem : getItems) {
            JsonNode get = getItem.path("Get");
            String tableName = JsonNodes.asText(get.path("TableName"));
            TableDefinition table = dynamoDbService.findTable(tableName, region).orElseThrow();
            String itemKey = dynamoDbService.buildItemKey(table, get.path("Key"), true);
            if (!items.add(List.of(tableName, itemKey))) {
                throw new AwsException("ValidationException",
                        "Transaction request cannot include multiple operations on one item", 400);
            }
        }
    }

    private <T> T inTransactStatement(int index, Supplier<T> member) {
        try {
            return member.get();
        } catch (AwsException e) {
            if (!"ValidationException".equals(e.getErrorCode())) {
                throw e;
            }
            throw new AwsException("ValidationException",
                    "Validation failed in TransactStatements[" + index + "]: " + e.getMessage(), 400);
        }
    }

    private Response handleBatchExecuteStatement(JsonNode request, String region) {
        JsonNode stmts = request.path("Statements");
        stmts.forEach(s -> decodePartiQLParameters(s.path("Parameters")));
        List<String> validationErrors = new ArrayList<>();
        addReturnConsumedCapacityError(request, validationErrors);
        addStatementListErrors(stmts, "statements", validationErrors);
        throwPartiQLValidationErrors(validationErrors);
        if (stmts.valueStream().anyMatch(JsonNode::isNull)) {
            // AWS answers a null statement with InternalFailure.
            throw new AwsException("InternalFailure", null, 500);
        }
        ArrayNode responses = objectMapper.createArrayNode();
        Map<String, DynamoDbWriteCapacity.Cost> capacity = new LinkedHashMap<>();
        for (JsonNode s : stmts) {
            responses.add(batchMemberResponse(s, region, capacity));
        }
        ObjectNode resp = objectMapper.createObjectNode();
        resp.set("Responses", responses);
        addPerTableConsumedCapacity(resp, request, capacity, null, Map.of());
        return Response.ok(resp).build();
    }

    private ObjectNode batchMemberResponse(JsonNode statement, String region,
                                           Map<String, DynamoDbWriteCapacity.Cost> capacity) {
        ObjectNode slot = objectMapper.createObjectNode();
        String tableName = null;
        try {
            DynamoDbPartiQLParser.Stmt stmt = parsePartiQLStatement(statement, region);
            tableName = stmt.table();
            if (stmt instanceof DynamoDbPartiQLParser.Stmt.Select select) {
                requireBatchSelectReadsByKey(select, region);
            }
            DynamoDbPartiQLHandler.Result result = partiQLHandler.execute(stmt, PartiQLExecuteContext.builder()
                    .consistentRead(JsonNodes.asBoolean(statement.path("ConsistentRead"), false))
                    .returnValuesOnConditionCheckFailure(
                            JsonNodes.asText(statement.path("ReturnValuesOnConditionCheckFailure"), "NONE")), region);
            JsonNode firstItem = result.body().path("Items").path(0);
            if (!firstItem.isMissingNode()) {
                slot.set("Item", firstItem);
            }
            slot.put("TableName", tableName);
            capacity.merge(tableName, result.capacity(), DynamoDbWriteCapacity.Cost::plus);
        } catch (AwsException e) {
            ObjectNode err = objectMapper.createObjectNode();
            err.put("Code", batchMemberErrorCode(e.getErrorCode()));
            err.put("Message", e.getMessage());
            if (e instanceof ConditionalCheckFailedException failed && failed.getItem() != null) {
                err.set("Item", failed.getItem());
            }
            slot.set("Error", err);
            if (tableName != null && batchMemberReachedItsTable(e)) {
                slot.put("TableName", tableName);
            }
        }
        return slot;
    }

    private static String batchMemberErrorCode(String errorCode) {
        if ("ValidationException".equals(errorCode)) {
            return "ValidationError";
        }
        return errorCode.endsWith("Exception")
                ? errorCode.substring(0, errorCode.length() - "Exception".length())
                : errorCode;
    }

    private static boolean batchMemberReachedItsTable(AwsException e) {
        return e instanceof ItemNestingExceededException
                || "ConditionalCheckFailedException".equals(e.getErrorCode())
                || "DuplicateItemException".equals(e.getErrorCode());
    }

    // BatchExecuteStatement only runs SELECT statements that resolve through
    // the table's primary key: index-qualified statements and partial-key
    // WHERE clauses are rejected per statement (characterised on real AWS,
    // eu-west-1, 2026-09-02).
    private void requireBatchSelectReadsByKey(DynamoDbPartiQLParser.Stmt.Select select, String region) {
        TableDefinition table = dynamoDbService.requireTableForItemCall(select.table(), region);
        if (select.index() != null) {
            throw batchSelectNeedsKey();
        }
        DynamoDbPartiQLHandler.requireReadsWithinLimit(table, select.where());
        if (!DynamoDbPartiQLHandler.namesOnlyTheKey(table, select.where())) {
            throw batchSelectNeedsKey();
        }
    }

    private static AwsException batchSelectNeedsKey() {
        return new AwsException("ValidationException",
                "Select statements within BatchExecuteStatement must specify the primary key in the where clause.", 400);
    }

    private DynamoDbPartiQLParser.Stmt parsePartiQLStatement(JsonNode statement, String region) {
        return parsePartiQLStatement(JsonNodes.asText(statement.path("Statement")),
                toPartiQLParams(statement.path("Parameters")), region);
    }

    private DynamoDbPartiQLParser.Stmt parsePartiQLStatement(String statement, List<JsonNode> parameters,
                                                             String region) {
        return DynamoDbPartiQLParser.parse(statement, parameters, false,
                parsed -> {
                    DynamoDbPartiQLHandler.requireValidNames(parsed);
                    partiQLHandler.requireReadableIndex(parsed, region);
                });
    }

    private List<JsonNode> toPartiQLParams(JsonNode node) {
        if (node == null || node.isMissingNode() || !node.isArray()) {
            return Collections.emptyList();
        }
        List<JsonNode> params = new ArrayList<>();
        for (JsonNode parameter : node) {
            requirePartiQLParameter(parameter, 1);
            params.add(parameter);
        }
        return params;
    }

    // DynamoDB decodes the binary values of every statement before it checks anything else.
    private static void decodePartiQLParameters(JsonNode parameters) {
        for (JsonNode parameter : parameters) {
            DynamoDbAttributeValueValidator.dropUnknownMembers(parameter);
            DynamoDbAttributeValueValidator.requireBase64(parameter);
        }
    }

    // DynamoDB reads the parameters in order and refuses the first value it cannot take. It reads the
    // members of a map in the order of a HashMap sized for them, and a number before the type count.
    private void requirePartiQLParameter(JsonNode value, int level) {
        DynamoDbAttributeValueValidator.requireValue(value);
        DynamoDbAttributeValueValidator.requireParameterLevelWithinLimit(level);
        if (value.has("N")) {
            DynamoDbNumberUtils.requirePartiQLParameterNumber(JsonNodes.asText(value.get("N")));
        } else if (value.has("NS")) {
            DynamoDbNumberUtils.requireNumberSetInReadOrder(value.get("NS"));
        }
        switch (DynamoDbAttributeValueValidator.typeOf(value)) {
            case "M" -> requirePartiQLMembers(value.get("M"), level + 1);
            case "L" -> {
                for (JsonNode member : value.get("L")) {
                    requirePartiQLParameter(member, level + 1);
                }
            }
            default -> checkAttrSets(value);
        }
    }

    private void requirePartiQLMembers(JsonNode map, int level) {
        Map<String, JsonNode> members = HashMap.newHashMap(map.size());
        map.properties().forEach(member -> members.put(member.getKey(), member.getValue()));
        members.forEach((name, member) -> {
            DynamoDbAttributeValueValidator.requireNamedValue(name, member);
            requirePartiQLParameter(member, level);
        });
    }
}
