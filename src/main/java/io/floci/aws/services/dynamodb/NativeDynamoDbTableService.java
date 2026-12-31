package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.CapacityUnits;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputChange;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.ThroughputSpec;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess.WarmUnits;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.GlobalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.KinesisStreamingDestination;
import io.floci.aws.services.dynamodb.model.LocalSecondaryIndex;
import io.floci.aws.services.dynamodb.model.RestoreSummary;
import io.floci.aws.services.dynamodb.model.StreamDescription;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.dynamodb.model.VectorIndex;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Table control operations on the native DynamoDB engine: CreateTable, UpdateTable, the table a
 * restore creates and the Kinesis streaming destination toggles.
 *
 * <p>Owns the sequence each operation runs against the backend: the validation that must fail
 * before any side effect, the underlying create or update, the settings applied to the stored
 * table afterwards, stream enable/disable, and the final flush. The JSON handler parses the wire
 * request into these records and formats the response. It also keeps UpdateTable's
 * PAY_PER_REQUEST with ProvisionedThroughput check and the GSI update index checks, which must
 * precede request parsing errors, and the Kinesis precision check.
 */
@ApplicationScoped
public class NativeDynamoDbTableService {

    private static final String DEFAULT_ACCOUNT_ID = "000000000000";
    static final String SSE_TYPE_KMS = "KMS";
    // AWS says "enable" on Disable and Update too.
    private static final String DESTINATION_STATE = "Table is not in a valid state to enable Kinesis Streaming Destination: ";
    // The order AWS prints the enum constraint in.
    static final List<String> SSE_TYPES = List.of("AES256", "KMS");
    private static final String CURRENT_WARM_REASON =
            "current WarmThroughput, decreasing WarmThroughput is not supported";

    // A null field or throughput record means "not specified in the request". Collections and the
    // settings record must not be null.
    record Throughput(Long readCapacityUnits, Long writeCapacityUnits) {}

    record OnDemandThroughput(Integer maxReadRequestUnits, Integer maxWriteRequestUnits) {
        boolean isEmpty() {
            return maxReadRequestUnits == null && maxWriteRequestUnits == null;
        }
    }

    // Both members null is a request that sent WarmThroughput as an empty object.
    record WarmThroughput(Long readUnitsPerSecond, Long writeUnitsPerSecond) {
        boolean isEmpty() {
            return readUnitsPerSecond == null && writeUnitsPerSecond == null;
        }
    }

    record GsiThroughputUpdate(String indexName, Throughput provisionedThroughput,
                               OnDemandThroughput onDemandThroughput, WarmThroughput warmThroughput) {
        boolean fitsOnDemandTable() {
            return provisionedThroughput == null
                    && (warmThroughput != null || onDemandThroughput != null && !onDemandThroughput.isEmpty());
        }
    }

    record TableSettings(String billingMode, Boolean deletionProtectionEnabled, String tableClass,
                         OnDemandThroughput onDemandThroughput,
                         Boolean streamEnabled, String streamViewType,
                         Boolean sseEnabled, String sseType, String kmsMasterKeyId) {

        static final TableSettings NONE = new TableSettings(null, null, null, null, null, null, null, null, null);
    }

    record CreateTableRequest(String tableName, List<KeySchemaElement> keySchema,
                              List<AttributeDefinition> attributeDefinitions, Throughput provisionedThroughput,
                              List<GlobalSecondaryIndex> globalSecondaryIndexes,
                              List<LocalSecondaryIndex> localSecondaryIndexes,
                              List<DynamoDbService.VectorIndexCreate> vectorIndexes,
                              Map<String, String> tags, TableSettings settings, WarmThroughput warmThroughput,
                              JsonNode resourcePolicy) {}

    record UpdateTableRequest(String tableName, Throughput provisionedThroughput,
                              List<AttributeDefinition> attributeDefinitions,
                              List<GlobalSecondaryIndex> gsiCreates, List<String> gsiDeletes,
                              List<GsiThroughputUpdate> gsiUpdates,
                              List<DynamoDbService.VectorIndexCreate> vectorCreates, List<String> vectorDeletes,
                              List<String> replicaAdds, List<String> replicaRemoves, List<String> replicaUpdates,
                              List<DynamoDbReplicaSettings> replicaSettings, TableSettings settings,
                              WarmThroughput warmThroughput, boolean indexWindows,
                              ConsistencyChange consistency) {}

    /** What an UpdateTable changes about multi-Region strong consistency, beside its replicas. */
    record ConsistencyChange(boolean strong, String witnessAdd, String witnessRemove) {

        static final ConsistencyChange NONE = new ConsistencyChange(false, null, null);
    }

    /**
     * What one Enable or Disable call applied. The values are the ones the call itself wrote, not a
     * read-back of the stored {@link KinesisStreamingDestination}: that object is shared across
     * requests, so reading it again could report a status a concurrent call wrote in the meantime.
     */
    public record KinesisDestination(String tableName, String streamArn, String destinationStatus,
                              String approximateCreationDateTimePrecision) {}

    /** One GlobalSecondaryIndexOverride or LocalSecondaryIndexOverride entry; LSIs carry no throughput. */
    record IndexOverride(String indexName, List<KeySchemaElement> keySchema, String projectionType,
                         List<String> nonKeyAttributes, Throughput provisionedThroughput,
                         OnDemandThroughput onDemandThroughput) {}

    /** The overrides of a restore request. A null member or list means the request did not override it. */
    record RestoreOverrides(String billingMode, Throughput provisionedThroughput,
                            OnDemandThroughput onDemandThroughput,
                            List<IndexOverride> globalSecondaryIndexes, List<IndexOverride> localSecondaryIndexes,
                            List<VectorIndex> vectorIndexes,
                            Boolean sseEnabled, String sseType, String kmsMasterKeyId) {}

    private final DynamoDbService dynamoDbService;
    private final DynamoDbStreamService streamService;
    private final KinesisService kinesisService;
    private final KmsService kmsService;

    @Inject
    public NativeDynamoDbTableService(DynamoDbService dynamoDbService, DynamoDbStreamService streamService,
                                      KinesisService kinesisService, KmsService kmsService) {
        this.dynamoDbService = dynamoDbService;
        this.streamService = streamService;
        this.kinesisService = kinesisService;
        this.kmsService = kmsService;
    }

    /**
     * Creates the table, applies the request's settings to it and persists the result.
     *
     * @param initialStatus the status the new table reports: ACTIVE for CreateTable, CREATING for
     *                      a table an ImportTable job is still loading
     */
    TableDefinition createTable(CreateTableRequest request, String initialStatus, String region) {
        String tableName = request.tableName();
        TableSettings settings = request.settings();
        String billingMode = settings.billingMode();

        // Validated before createTable below: that call and the stream-enable that follows it
        // both have side effects, so an invalid SSEType must fail before either runs rather than
        // after, or ValidationException would leave a real table (and stream) behind.
        boolean sseEnabled = Boolean.TRUE.equals(settings.sseEnabled());
        String sseType = sseEnabled ? effectiveSseType(settings) : null;
        if (sseEnabled) {
            validateSseType(sseType);
        }

        Throughput throughput = request.provisionedThroughput();
        requireNoThroughputOnDemand(billingMode, throughput != null);

        // Held from the store, so no other call changes the new table before its settings are flushed.
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            TableDefinition table = dynamoDbService.createTable(tableName, request.keySchema(),
                    request.attributeDefinitions(),
                    throughput != null ? throughput.readCapacityUnits() : null,
                    throughput != null ? throughput.writeCapacityUnits() : null,
                    request.globalSecondaryIndexes(), request.localSecondaryIndexes(), request.vectorIndexes(),
                    billingMode, region, initialStatus,
                    () -> {
                        requireStreamViewTypeOfNewTable(settings);
                        requireCreateWarmThroughput(request, "PAY_PER_REQUEST".equals(billingMode), region);
                    });

            table.setDeletionProtectionEnabled(Boolean.TRUE.equals(settings.deletionProtectionEnabled()));

            if (!"PAY_PER_REQUEST".equals(billingMode)) {
                table.setBillingMode("PROVISIONED");
            }

            if (settings.tableClass() != null) {
                table.setTableClass(settings.tableClass());
            }

            applyOnDemandThroughput(table, settings.onDemandThroughput());

            applyWarmThroughput(table, request.warmThroughput());

            dynamoDbService.putCreationTags(table, request.tags(), region);

            if (request.resourcePolicy() != null) {
                dynamoDbService.attachCreationPolicy(table, request.resourcePolicy(), region);
            }

            if (Boolean.TRUE.equals(settings.streamEnabled())) {
                enableStream(table, settings.streamViewType(), region);
            }

            if (sseEnabled) {
                table.setSseEnabled(true);
                table.setSseType(sseType);
                if (SSE_TYPE_KMS.equals(sseType)) {
                    table.setKmsMasterKeyArn(kmsMasterKeyArn(settings.kmsMasterKeyId(), table.getTableArn()));
                }
            }

            // Everything above mutates the table AFTER createTable stored it, and a persistent
            // backend serializes on write rather than holding the live object. Flush once so the
            // stream, billing, class, tag and SSE settings survive a restart: stream state
            // especially, since startup rebuilds streams from the persisted table.
            dynamoDbService.persistTable(tableName, table, region);
            return table;
        }
    }

    /**
     * Creates the target of a restore in CREATING from {@code source}, a copy of the table a backup
     * holds or of the source of a point-in-time restore, with the request's overrides applied. Like
     * AWS, the new table gets the keys, indexes, capacity and encryption, and none of the stream,
     * TTL, point-in-time recovery, tags, deletion protection or table class.
     */
    TableDefinition restoreTable(TableDefinition source, String targetTableName, RestoreOverrides overrides,
                                 RestoreSummary restore, String region) {
        String billingMode = overrides.billingMode() != null
                ? overrides.billingMode()
                : "PAY_PER_REQUEST".equals(source.getBillingMode()) ? "PAY_PER_REQUEST" : "PROVISIONED";
        boolean provisioned = "PROVISIONED".equals(billingMode);
        checkThroughputOverrides(overrides.billingMode(), provisioned, overrides.provisionedThroughput(),
                overrides.onDemandThroughput(), "");
        Throughput throughput = null;
        if (provisioned) {
            throughput = overrides.provisionedThroughput() != null
                    ? overrides.provisionedThroughput()
                    : new Throughput(source.getProvisionedThroughput().getReadCapacityUnits(),
                            source.getProvisionedThroughput().getWriteCapacityUnits());
        }

        List<GlobalSecondaryIndex> gsis = restoredGlobalSecondaryIndexes(source, overrides, provisioned);
        List<LocalSecondaryIndex> lsis = restoredLocalSecondaryIndexes(source, overrides);
        List<DynamoDbService.VectorIndexCreate> vectorIndexes = restoredVectorIndexes(source, overrides);

        Set<String> usedAttributes = new HashSet<>();
        source.getKeySchema().forEach(k -> usedAttributes.add(k.getAttributeName()));
        gsis.forEach(g -> g.getKeySchema().forEach(k -> usedAttributes.add(k.getAttributeName())));
        lsis.forEach(l -> l.getKeySchema().forEach(k -> usedAttributes.add(k.getAttributeName())));
        vectorIndexes.forEach(v -> usedAttributes.addAll(v.index().getSearchSchemaAttributeNames()));
        List<AttributeDefinition> attributeDefinitions = source.getAttributeDefinitions().stream()
                .filter(a -> usedAttributes.contains(a.getAttributeName()))
                .toList();

        Boolean sseEnabled = overrides.sseEnabled() != null ? overrides.sseEnabled() : source.isSseEnabled();
        String sseType = overrides.sseEnabled() != null ? overrides.sseType() : source.getSseType();
        String kmsMasterKeyId = overrides.sseEnabled() != null ? overrides.kmsMasterKeyId() : source.getKmsMasterKeyArn();
        OnDemandThroughput onDemand = provisioned ? null : mergedOnDemand(overrides.onDemandThroughput(),
                source.getOnDemandMaxReadRequestUnits(), source.getOnDemandMaxWriteRequestUnits());
        TableSettings settings = new TableSettings(billingMode, false, null, onDemand, null, null,
                sseEnabled, sseType, kmsMasterKeyId);
        CreateTableRequest request = new CreateTableRequest(targetTableName, new ArrayList<>(source.getKeySchema()),
                new ArrayList<>(attributeDefinitions), throughput, gsis, lsis, vectorIndexes, Map.of(), settings, null,
                null);
        String backupArn = restore.sourceBackupArn();
        if (backupArn == null) {
            dynamoDbService.requireRestoreTarget(targetTableName, region);
            return dynamoDbService.startRestore(createTable(request, "CREATING", region), restore, region);
        }
        synchronized (dynamoDbService.backupLock(backupArn)) {
            dynamoDbService.requireRestoreTarget(targetTableName, region);
            dynamoDbService.requireRestorableBackup(backupArn);
            return dynamoDbService.startRestore(createTable(request, "CREATING", region), restore, region);
        }
    }

    private static List<GlobalSecondaryIndex> restoredGlobalSecondaryIndexes(TableDefinition source,
            RestoreOverrides overrides, boolean provisioned) {
        List<GlobalSecondaryIndex> restored = new ArrayList<>();
        if (overrides.globalSecondaryIndexes() == null) {
            for (GlobalSecondaryIndex gsi : source.getGlobalSecondaryIndexes()) {
                if ("PROVISIONED".equals(overrides.billingMode())) {
                    throw invalidRestore("Must override ProvisionedThroughput if BillingMode is overridden to "
                            + "PROVISIONED for index " + gsi.getIndexName());
                }
                restored.add(restoredGsi(gsi.getIndexName(), gsi, provisioned, null, null));
            }
            return restored;
        }
        for (IndexOverride override : overrides.globalSecondaryIndexes()) {
            GlobalSecondaryIndex match = source.getGlobalSecondaryIndexes().stream()
                    .filter(gsi -> sameIndex(override, gsi.getKeySchema(), gsi.getProjectionType(),
                            gsi.getNonKeyAttributes()))
                    .findFirst()
                    .orElseThrow(() -> indexMismatch(override.indexName()));
            String forIndex = " for index " + override.indexName();
            checkThroughputOverrides(overrides.billingMode(), provisioned, override.provisionedThroughput(),
                    override.onDemandThroughput(), forIndex);
            if (provisioned && override.provisionedThroughput() == null) {
                throw invalidRestore("Must specify provisioned throughput" + forIndex);
            }
            restored.add(restoredGsi(override.indexName(), match, provisioned, override.provisionedThroughput(),
                    override.onDemandThroughput()));
        }
        return restored;
    }

    /**
     * The table and each index override go through the same checks in this order. An empty
     * OnDemandThroughput is ignored, and the message names the first member the override sets.
     */
    private static void checkThroughputOverrides(String billingModeOverride, boolean provisioned,
                                                 Throughput throughput, OnDemandThroughput onDemand, String suffix) {
        if ("PAY_PER_REQUEST".equals(billingModeOverride) && throughput != null) {
            throw invalidRestore("Cannot override ProvisionedThroughput if BillingMode is overridden to "
                    + "PAY_PER_REQUEST" + suffix);
        }
        if ("PROVISIONED".equals(billingModeOverride) && throughput == null) {
            throw invalidRestore("Must override ProvisionedThroughput if BillingMode is overridden to PROVISIONED"
                    + suffix);
        }
        if (onDemand != null && (onDemand.maxReadRequestUnits() != null || onDemand.maxWriteRequestUnits() != null)) {
            String cannot = "Cannot override "
                    + (onDemand.maxReadRequestUnits() != null ? "MaxReadRequestUnits" : "MaxWriteRequestUnits")
                    + " for OnDemandThroughput ";
            if ("PROVISIONED".equals(billingModeOverride)) {
                throw invalidRestore(cannot + "when BillingMode is PROVISIONED" + suffix);
            }
            if (throughput != null) {
                throw invalidRestore(cannot + "when ProvisionedThroughputOverride is present" + suffix);
            }
            if (provisioned) {
                throw invalidRestore(cannot + "unless BillingModeOverride is PAY_PER_REQUEST" + suffix);
            }
        }
        if (!provisioned && throughput != null) {
            throw invalidRestore("Cannot override ProvisionedThroughput unless BillingMode is PROVISIONED" + suffix);
        }
    }

    /** An on-demand override replaces only the members it sets. */
    private static OnDemandThroughput mergedOnDemand(OnDemandThroughput override, Integer maxReadRequestUnits,
                                                     Integer maxWriteRequestUnits) {
        Integer maxRead = override != null && override.maxReadRequestUnits() != null
                ? override.maxReadRequestUnits() : maxReadRequestUnits;
        Integer maxWrite = override != null && override.maxWriteRequestUnits() != null
                ? override.maxWriteRequestUnits() : maxWriteRequestUnits;
        return maxRead == null && maxWrite == null ? null : new OnDemandThroughput(maxRead, maxWrite);
    }

    private static GlobalSecondaryIndex restoredGsi(String indexName, GlobalSecondaryIndex source, boolean provisioned,
                                                    Throughput throughput, OnDemandThroughput onDemandOverride) {
        GlobalSecondaryIndex gsi = new GlobalSecondaryIndex(indexName, new ArrayList<>(source.getKeySchema()), null,
                source.getProjectionType(), new ArrayList<>(source.getNonKeyAttributes()));
        if (provisioned) {
            gsi.getProvisionedThroughput().setReadCapacityUnits(throughput != null ? throughput.readCapacityUnits()
                    : source.getProvisionedThroughput().getReadCapacityUnits());
            gsi.getProvisionedThroughput().setWriteCapacityUnits(throughput != null ? throughput.writeCapacityUnits()
                    : source.getProvisionedThroughput().getWriteCapacityUnits());
            return gsi;
        }
        OnDemandThroughput onDemand = mergedOnDemand(onDemandOverride, source.getOnDemandMaxReadRequestUnits(),
                source.getOnDemandMaxWriteRequestUnits());
        if (onDemand != null) {
            gsi.setOnDemandMaxReadRequestUnits(onDemand.maxReadRequestUnits());
            gsi.setOnDemandMaxWriteRequestUnits(onDemand.maxWriteRequestUnits());
        }
        return gsi;
    }

    private static List<LocalSecondaryIndex> restoredLocalSecondaryIndexes(TableDefinition source,
                                                                           RestoreOverrides overrides) {
        List<LocalSecondaryIndex> restored = new ArrayList<>();
        if (overrides.localSecondaryIndexes() == null) {
            for (LocalSecondaryIndex lsi : source.getLocalSecondaryIndexes()) {
                restored.add(new LocalSecondaryIndex(lsi.getIndexName(), new ArrayList<>(lsi.getKeySchema()), null,
                        lsi.getProjectionType(), new ArrayList<>(lsi.getNonKeyAttributes())));
            }
            return restored;
        }
        for (IndexOverride override : overrides.localSecondaryIndexes()) {
            LocalSecondaryIndex match = source.getLocalSecondaryIndexes().stream()
                    .filter(lsi -> sameIndex(override, lsi.getKeySchema(), lsi.getProjectionType(),
                            lsi.getNonKeyAttributes()))
                    .findFirst()
                    .orElseThrow(() -> indexMismatch(override.indexName()));
            restored.add(new LocalSecondaryIndex(override.indexName(), new ArrayList<>(match.getKeySchema()), null,
                    match.getProjectionType(), new ArrayList<>(match.getNonKeyAttributes())));
        }
        return restored;
    }

    /** Vector indexes, unlike the others, are matched by name. */
    private static List<DynamoDbService.VectorIndexCreate> restoredVectorIndexes(TableDefinition source,
                                                                                 RestoreOverrides overrides) {
        List<VectorIndex> kept = new ArrayList<>();
        if (overrides.vectorIndexes() == null) {
            kept.addAll(source.getVectorIndexes());
        } else {
            for (VectorIndex override : overrides.vectorIndexes()) {
                kept.add(source.getVectorIndexes().stream()
                        .filter(v -> v.getIndexName().equals(override.getIndexName()))
                        .findFirst()
                        .orElseThrow(() -> invalidRestore("Vector index " + override.getIndexName()
                                + " does not match a vector index that existed in the source table and cannot be "
                                + "created during the restore operation")));
            }
        }
        List<DynamoDbService.VectorIndexCreate> restored = new ArrayList<>();
        for (int i = 0; i < kept.size(); i++) {
            VectorIndex v = kept.get(i);
            VectorIndex copy = new VectorIndex(v.getIndexName(), v.getVectorAttributeName(),
                    new ArrayList<>(v.getSearchSchema()), v.getProjectionType(),
                    new ArrayList<>(v.getNonKeyAttributes()), v.getDimensions(), v.getDistanceFunction());
            restored.add(new DynamoDbService.VectorIndexCreate(copy, "vectorIndexOverride." + (i + 1) + ".member"));
        }
        return restored;
    }

    private static boolean sameIndex(IndexOverride override, List<KeySchemaElement> keySchema, String projectionType,
                                     List<String> nonKeyAttributes) {
        if (override.keySchema().size() != keySchema.size()) {
            return false;
        }
        for (int i = 0; i < keySchema.size(); i++) {
            KeySchemaElement want = override.keySchema().get(i);
            KeySchemaElement have = keySchema.get(i);
            if (!want.getAttributeName().equals(have.getAttributeName()) || !want.getKeyType().equals(have.getKeyType())) {
                return false;
            }
        }
        String type = projectionType != null ? projectionType : "ALL";
        if (!type.equals(override.projectionType())) {
            return false;
        }
        return !"INCLUDE".equals(type) || Set.copyOf(nonKeyAttributes).equals(Set.copyOf(override.nonKeyAttributes()));
    }

    private static AwsException indexMismatch(String indexName) {
        return invalidRestore("Index " + indexName + " does not match a secondary index that existed in the source "
                + "table and cannot be created during the restore operation");
    }

    private static AwsException invalidRestore(String message) {
        return new AwsException("ValidationException", "Invalid Request: " + message, 400);
    }

    /** The CreateTable a template's declared throughput asks for, with the checks of the API. */
    public TableDefinition createTable(String tableName, List<KeySchemaElement> keySchema,
                                       List<AttributeDefinition> attributeDefinitions, boolean onDemand,
                                       ThroughputSpec throughput, List<GlobalSecondaryIndex> globalSecondaryIndexes,
                                       List<LocalSecondaryIndex> localSecondaryIndexes, String region) {
        TableSettings settings = new TableSettings(onDemand ? "PAY_PER_REQUEST" : null, null, null, null, null,
                null, null, null, null);
        return createTable(new CreateTableRequest(tableName, keySchema, attributeDefinitions,
                throughput(throughput.capacity()), globalSecondaryIndexes, localSecondaryIndexes, List.of(),
                Map.of(), settings, warm(throughput.warm()), null), "ACTIVE", region);
    }

    /** The one UpdateTable a template's declared throughput asks for, with the checks of the API. */
    public TableDefinition updateThroughput(String tableName, ThroughputChange change, String region) {
        List<GsiThroughputUpdate> indexUpdates = new ArrayList<>();
        change.indexes().forEach((indexName, spec) -> indexUpdates.add(new GsiThroughputUpdate(indexName,
                throughput(spec.capacity()), null, warm(spec.warm()))));
        return updateTable(new UpdateTableRequest(tableName, throughput(change.table().capacity()), List.of(),
                List.of(), List.of(), indexUpdates, List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                TableSettings.NONE, warm(change.table().warm()), false, ConsistencyChange.NONE), region);
    }

    /** The UpdateTable that turns server-side encryption on, with the checks of the API. */
    public TableDefinition enableServerSideEncryption(String tableName, String sseType, String kmsMasterKeyId,
                                                      String region) {
        requireValidSseSpecification(sseType, kmsMasterKeyId);
        return updateSettings(tableName, new TableSettings(null, null, null, null, null, null, true, sseType,
                kmsMasterKeyId), region);
    }

    /** The UpdateTable that turns deletion protection on or off. */
    public TableDefinition setDeletionProtection(String tableName, boolean enabled, String region) {
        return updateSettings(tableName, new TableSettings(null, enabled, null, null, null, null, null, null, null),
                region);
    }

    /** The UpdateTable that makes a regional table a strongly consistent global table, with the checks of the API. */
    public TableDefinition addStrongReplicas(String tableName, List<String> replicaRegions, String witnessRegion,
                                             String region) {
        DynamoDbUpdateTableChecks.requireStrongGroup(replicaRegions, Stream.ofNullable(witnessRegion).toList(), region,
                dynamoDbService.unknownRegionsAllowed());
        return updateReplicas(tableName, replicaRegions, List.of(), new ConsistencyChange(true, witnessRegion, null),
                region);
    }

    /** The UpdateTable that removes every other replica and the witness of a strongly consistent global table. */
    public TableDefinition removeStrongReplicas(String tableName, String region) {
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            TableDefinition table = dynamoDbService.describeTable(tableName, region);
            return updateReplicas(tableName, List.of(), List.copyOf(table.getReplicaRegions()),
                    new ConsistencyChange(false, null, table.getWitnessRegion()), region);
        }
    }

    private TableDefinition updateReplicas(String tableName, List<String> adds, List<String> removes,
                                           ConsistencyChange consistency, String region) {
        return updateTable(new UpdateTableRequest(tableName, null, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), adds, removes, List.of(), List.of(), TableSettings.NONE, null, false,
                consistency), region);
    }

    /** An UpdateTable that carries only {@code settings}. */
    private TableDefinition updateSettings(String tableName, TableSettings settings, String region) {
        return updateTable(new UpdateTableRequest(tableName, null, List.of(), List.of(), List.of(), List.of(),
                List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), settings, null, false,
                ConsistencyChange.NONE), region);
    }

    private static Throughput throughput(CapacityUnits capacity) {
        return capacity == null ? null : new Throughput(capacity.readCapacityUnits(), capacity.writeCapacityUnits());
    }

    private static WarmThroughput warm(WarmUnits warm) {
        return warm == null ? null : new WarmThroughput(warm.readUnitsPerSecond(), warm.writeUnitsPerSecond());
    }

    /**
     * Updates the table, applies the request's settings and replica changes to it and persists
     * the result.
     */
    TableDefinition updateTable(UpdateTableRequest request, String region) {
        synchronized (dynamoDbService.tableControlLock(request.tableName(), region)) {
            synchronized (dynamoDbService.capacityLock()) {
                return applyUpdate(request, region);
            }
        }
    }

    private TableDefinition applyUpdate(UpdateTableRequest request, String region) {
        String tableName = request.tableName();
        TableSettings settings = request.settings();
        List<String> addRegions = request.replicaAdds();
        List<String> removeRegions = request.replicaRemoves();
        List<String> updateRegions = request.replicaUpdates();
        boolean replicaUpdates = !addRegions.isEmpty() || !removeRegions.isEmpty() || !updateRegions.isEmpty();

        if (replicaUpdates) {
            dynamoDbService.validateReplicaUpdates(
                    tableName, addRegions, removeRegions, updateRegions, region);
            TableDefinition current = dynamoDbService.describeTable(tableName, region);
            if (request.consistency().strong()) {
                DynamoDbUpdateTableChecks.requireStrongConsistencyToFit(current, region,
                        request.consistency().witnessAdd());
            }
            DynamoDbService.requireWholeStrongGroup(current, addRegions, removeRegions,
                    request.consistency().witnessRemove());
            request.replicaSettings().forEach(replica -> {
                replica.requireToFit(current);
                requireKeyTypeOfTable(replica, current, addRegions.contains(replica.region()));
            });
        }

        // Validated up front, same as the replica check above: updateTable and the mutations that
        // follow it have side effects (persisted throughput/GSI changes, stream enable/disable),
        // so an invalid SSEType must fail before any of them run rather than after, or
        // ValidationException would leave a partially-applied update behind.
        boolean sseEnabled = Boolean.TRUE.equals(settings.sseEnabled());
        String sseType = sseEnabled ? effectiveSseType(settings) : null;
        if (sseEnabled) {
            validateSseType(sseType);
        }

        requireUpdateWarmThroughput(request, region);
        Throughput throughput = request.provisionedThroughput();
        dynamoDbService.requireNoChangeDuringIndexAllocation(tableName, throughput != null, settings.billingMode(),
                settings.onDemandThroughput() != null, settings.streamEnabled() != null, settings.tableClass(),
                region);
        if (request.indexWindows()) {
            dynamoDbService.requireNoChangeDuringIopsUpdate(tableName, throughput != null, settings.billingMode(),
                    settings.streamEnabled() != null, settings.tableClass() != null,
                    !request.gsiCreates().isEmpty() || !request.gsiDeletes().isEmpty(), region);
        }
        requireStreamStatusChange(settings, tableName, region);

        TableDefinition table = dynamoDbService.updateTable(tableName,
                throughput != null ? throughput.readCapacityUnits() : null,
                throughput != null ? throughput.writeCapacityUnits() : null,
                request.gsiCreates(), request.gsiDeletes(), request.gsiUpdates(), request.attributeDefinitions(),
                request.vectorCreates(), request.vectorDeletes(),
                settings.billingMode(), region, request.indexWindows());

        for (GsiThroughputUpdate update : request.gsiUpdates()) {
            GlobalSecondaryIndex gsi = table.findGsi(update.indexName()).orElseThrow();
            Throughput gsiThroughput = update.provisionedThroughput();
            if (gsiThroughput != null) {
                // A capacity cut leaves the index's warm throughput where it was.
                gsi.setWarmReadUnitsPerSecond(table.gsiWarmReadUnits(gsi));
                gsi.setWarmWriteUnitsPerSecond(table.gsiWarmWriteUnits(gsi));
                if (gsiThroughput.readCapacityUnits() != null) {
                    gsi.getProvisionedThroughput().setReadCapacityUnits(gsiThroughput.readCapacityUnits());
                }
                if (gsiThroughput.writeCapacityUnits() != null) {
                    gsi.getProvisionedThroughput().setWriteCapacityUnits(gsiThroughput.writeCapacityUnits());
                }
            }
            applyWarmThroughput(gsi, update.warmThroughput());
            OnDemandThroughput gsiOnDemand = update.onDemandThroughput();
            if (gsiOnDemand != null) {
                if (gsiOnDemand.maxReadRequestUnits() != null) {
                    gsi.setOnDemandMaxReadRequestUnits(gsiOnDemand.maxReadRequestUnits());
                }
                if (gsiOnDemand.maxWriteRequestUnits() != null) {
                    gsi.setOnDemandMaxWriteRequestUnits(gsiOnDemand.maxWriteRequestUnits());
                }
            }
        }

        if (settings.deletionProtectionEnabled() != null) {
            table.setDeletionProtectionEnabled(settings.deletionProtectionEnabled());
        }


        if (settings.tableClass() != null) {
            table.setTableClass(settings.tableClass());
        }

        applyOnDemandThroughput(table, settings.onDemandThroughput());

        applyWarmThroughput(table, request.warmThroughput());

        if (settings.streamEnabled() != null) {
            if (settings.streamEnabled()) {
                enableStream(table, settings.streamViewType(), region);
            } else {
                table.setStreamDisabledAt(streamService.disableStream(table.getTableArn()));
                table.setStreamEnabled(false);
            }
        }

        if (settings.sseEnabled() != null) {
            if (sseEnabled) {
                table.setSseEnabled(true);
                table.setSseType(sseType);
                if (SSE_TYPE_KMS.equals(sseType)) {
                    table.setKmsMasterKeyArn(kmsMasterKeyArn(settings.kmsMasterKeyId(), table.getTableArn()));
                } else {
                    table.setKmsMasterKeyArn(null);
                }
            } else {
                table.setSseEnabled(false);
                table.setSseType(null);
                table.setKmsMasterKeyArn(null);
            }
            if (!isCustomerKey(table.getKmsMasterKeyArn(), table)) {
                table.getReplicaKmsKeys().clear();
            }
        }

        if (request.consistency().strong()) {
            table.setStronglyConsistent(true);
            table.setWitnessRegion(request.consistency().witnessAdd());
        }

        // Same flush as CreateTable: the stream and SSE mutations above land after updateTable's
        // write, so without this a new stream or SSE change is rebuilt from the stale
        // persisted value on restart. Must run before applyReplicaUpdates below, which re-fetches
        // the table from storage for its own persist. A persistent backend serializes on write
        // rather than holding the live object, so without this flush first, that re-fetch would
        // see neither the stream nor the SSE mutations above.
        dynamoDbService.persistTable(tableName, table, region);

        if (replicaUpdates) {
            table = dynamoDbService.applyReplicaUpdates(tableName, addRegions, removeRegions, updateRegions, region);
            if (!request.replicaSettings().isEmpty()) {
                table = dynamoDbService.updateReplicaSettings(tableName, region, stored -> request.replicaSettings()
                        .stream().filter(replica -> !replica.region().equals(stored.getGlobalTableHomeRegion()))
                        .forEach(replica -> applyReplicaSettings(replica, stored)));
            }
        }
        return table;
    }

    /**
     * Turns on forwarding to a Kinesis stream, reusing the table's destination for that stream
     * when one exists.
     *
     * @param precision an already validated ApproximateCreationDateTimePrecision
     * @return a snapshot of what this call left on the destination, with the canonical table name
     */
    public KinesisDestination enableKinesisStreamingDestination(String tableName, String streamArn, String precision,
                                                                String region) {
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            return enableKinesisStreamingDestinationLocked(tableName, streamArn, precision, region);
        }
    }

    private KinesisDestination enableKinesisStreamingDestinationLocked(String tableName, String streamArn,
                                                                       String precision, String region) {
        TableDefinition table = dynamoDbService.describeTable(tableName, region);
        String resolvedTableName = table.getTableName();

        // A table streams to one Kinesis stream at a time, so any destination still in use blocks the Enable.
        for (KinesisStreamingDestination other : table.getKinesisStreamingDestinations()) {
            if (!"DISABLED".equals(other.getDestinationStatus()) && !"ENABLE_FAILED".equals(other.getDestinationStatus())) {
                throw new AwsException("ValidationException", DESTINATION_STATE
                        + "EnableKinesisStreamingDestination must be DISABLED or ENABLE_FAILED to perform ENABLE operation.",
                        400);
            }
        }

        try {
            kinesisService.describeStreamByArn(streamArn, region);
        } catch (AwsException e) {
            throw new AwsException("ResourceNotFoundException",
                    "Kinesis stream not found: " + streamArn, 400);
        }

        Optional<KinesisStreamingDestination> existing = table.findKinesisStreamingDestination(streamArn);
        KinesisStreamingDestination destination;
        if (existing.isPresent()) {
            destination = existing.get();
            destination.setApproximateCreationDateTimePrecision(precision);
            destination.setDestinationStatusDescription("Kinesis streaming is enabled for this table");
            destination.setDestinationStatus("ACTIVE");
        } else {
            destination = new KinesisStreamingDestination(streamArn, precision);
            table.getKinesisStreamingDestinations().add(destination);
        }
        KinesisDestination enabled = new KinesisDestination(resolvedTableName, streamArn, "ACTIVE", precision);

        // DynamoDB Streams is left as the caller configured it: Kinesis forwarding does not depend on it, and
        // turning it on here showed up as stream_enabled drift on aws_dynamodb_table that never converged.
        dynamoDbService.persistTable(resolvedTableName, table, region);
        return enabled;
    }

    /**
     * Turns off forwarding to a Kinesis stream and stops the forwarder draining it.
     *
     * @return a snapshot of what this call left on the destination, with the canonical table name
     */
    public KinesisDestination disableKinesisStreamingDestination(String tableName, String streamArn, String region) {
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            return disableKinesisStreamingDestinationLocked(tableName, streamArn, region);
        }
    }

    private KinesisDestination disableKinesisStreamingDestinationLocked(String tableName, String streamArn, String region) {
        TableDefinition table = dynamoDbService.describeTable(tableName, region);
        String resolvedTableName = table.getTableName();

        Optional<KinesisStreamingDestination> existing = table.findKinesisStreamingDestination(streamArn);
        if (existing.isEmpty() || !"ACTIVE".equals(existing.get().getDestinationStatus())) {
            throw new AwsException("ValidationException", DESTINATION_STATE
                    + "KinesisStreamingDestination must be ACTIVE to perform DISABLE operation.", 400);
        }

        KinesisStreamingDestination destination = existing.get();
        // Disable does not take a precision, so the destination's own is read once, here.
        String precision = destination.getApproximateCreationDateTimePrecision();
        destination.setDestinationStatus("DISABLED");
        destination.setDestinationStatusDescription("Kinesis streaming is disabled for this table");
        KinesisDestination disabled = new KinesisDestination(resolvedTableName, streamArn, "DISABLED", precision);
        dynamoDbService.persistTable(resolvedTableName, table, region);
        // Stop forwarding and discard buffered CDC records for this now-disabled destination.
        dynamoDbService.onKinesisStreamingDestinationDisabled(resolvedTableName, streamArn, region);
        return disabled;
    }

    /**
     * Changes the precision of an active destination in place, as UpdateKinesisStreamingDestination
     * does. Forwarding never stops: records already captured are still delivered, and the forwarder
     * stamps each later write with the new precision.
     *
     * @param precision an already validated ApproximateCreationDateTimePrecision, or null when the request has none
     * @return a snapshot of what this call left on the destination, with the canonical table name
     */
    public KinesisDestination updateKinesisStreamingDestination(String tableName, String streamArn, String precision,
                                                                String region) {
        synchronized (dynamoDbService.tableControlLock(tableName, region)) {
            return updateKinesisStreamingDestinationLocked(tableName, streamArn, precision, region);
        }
    }

    private KinesisDestination updateKinesisStreamingDestinationLocked(String tableName, String streamArn,
                                                                       String precision, String region) {
        TableDefinition table = dynamoDbService.describeTable(tableName, region);
        if (AwsArnUtils.looksLikeArn(tableName) && !tableName.equals(table.getTableArn())) {
            throw DynamoDbService.resourceNotFoundException(table.getTableName());
        }
        if (precision == null) {
            throw new AwsException("ValidationException",
                    "Streaming destination cannot be updated with given parameters: "
                            + "UpdateKinesisStreamingConfiguration cannot be null or contain only null values", 400);
        }
        String resolvedTableName = table.getTableName();

        Optional<KinesisStreamingDestination> existing = table.findKinesisStreamingDestination(streamArn);
        if (existing.isEmpty()) {
            throw new AwsException("ValidationException", DESTINATION_STATE
                    + "No streaming destination with streamArn: " + streamArn
                    + " found for table with tableName: " + resolvedTableName, 400);
        }
        if (!"ACTIVE".equals(existing.get().getDestinationStatus())) {
            throw new AwsException("ValidationException", DESTINATION_STATE
                    + "Kinesis streaming is not in ACTIVE state. Updates are only allowed in ACTIVE state. TableName: "
                    + resolvedTableName + ", kdsArn: " + streamArn, 400);
        }
        KinesisStreamingDestination destination = existing.get();
        if (precision.equals(destination.getApproximateCreationDateTimePrecision())) {
            throw new AwsException("ValidationException", "Invalid Request: Precision is already set to the desired value of "
                    + precision + " for tableId: " + table.getTableId() + ", kdsArn: " + streamArn, 400);
        }

        destination.setApproximateCreationDateTimePrecision(precision);
        KinesisDestination updated = new KinesisDestination(resolvedTableName, streamArn, "ACTIVE", precision);
        dynamoDbService.persistTable(resolvedTableName, table, region);
        return updated;
    }

    /** The AWS managed key a table reports when SSE is KMS and no customer key was given. */
    static String defaultKmsMasterKeyArn(String tableArn) {
        AwsArnUtils.Arn table = AwsArnUtils.parse(tableArn);
        return new AwsArnUtils.Arn(table.partition(), "kms", table.region(), DEFAULT_ACCOUNT_ID,
                "key/aws-managed-dynamodb").toString();
    }

    private void enableStream(TableDefinition table, String streamViewType, String region) {
        String viewType = streamViewType != null ? streamViewType : DynamoDbService.DEFAULT_STREAM_VIEW_TYPE;
        StreamDescription sd = streamService.enableStream(table, viewType, region);
        table.setStreamEnabled(true);
        table.setStreamArn(sd.getStreamArn());
        table.setStreamViewType(viewType);
    }

    private static void requireStreamViewTypeOfNewTable(TableSettings settings) {
        if (Boolean.TRUE.equals(settings.streamEnabled()) && settings.streamViewType() == null) {
            throw DynamoDbService.invalidParameter(
                    "Table is being created with a stream enabled, UpdateViewType is required");
        }
        if (Boolean.FALSE.equals(settings.streamEnabled()) && settings.streamViewType() != null) {
            throw DynamoDbService.invalidParameter(
                    "Table is being created with a stream disabled, UpdateViewType should not be specified");
        }
    }

    private static void requireCreateWarmThroughput(CreateTableRequest request, boolean onDemand, String region) {
        Throughput provisioned = request.provisionedThroughput();
        WarmThroughput tableWarm = request.warmThroughput();
        if (tableWarm != null) {
            requireCreateWarmThroughput("table", tableWarm.readUnitsPerSecond(), tableWarm.writeUnitsPerSecond(),
                    onDemand, provisioned != null ? provisioned.readCapacityUnits() : null,
                    provisioned != null ? provisioned.writeCapacityUnits() : null, region);
        }
        requireNewIndexWarmThroughput(request.globalSecondaryIndexes(), onDemand, region);
    }

    private static void requireNewIndexWarmThroughput(List<GlobalSecondaryIndex> indexes, boolean onDemand,
                                                      String region) {
        for (GlobalSecondaryIndex gsi : indexes) {
            requireCreateWarmThroughput("index " + gsi.getIndexName(), gsi.getWarmReadUnitsPerSecond(),
                    gsi.getWarmWriteUnitsPerSecond(), onDemand, gsi.getProvisionedThroughput().getReadCapacityUnits(),
                    gsi.getProvisionedThroughput().getWriteCapacityUnits(), region);
        }
    }

    private static void requireCreateWarmThroughput(String target, Long read, Long write, boolean onDemand,
                                                    Long readCapacity, Long writeCapacity, String region) {
        if (onDemand) {
            String reason = "initial throughput for OnDemand. See: https://docs.aws.amazon.com/amazondynamodb/"
                    + "latest/developerguide/on-demand-capacity-mode.html#on-demand-capacity-mode-initial";
            requireWarmThroughputInRange(target, read, write, TableDefinition.defaultWarmReadUnits("PAY_PER_REQUEST", null),
                    TableDefinition.defaultWarmWriteUnits("PAY_PER_REQUEST", null), reason, reason, region);
        } else {
            requireWarmThroughputInRange(target, read, write,
                    readCapacity != null && writeCapacity != null ? readCapacity : Long.MIN_VALUE,
                    readCapacity != null && writeCapacity != null ? writeCapacity : Long.MIN_VALUE,
                    "ReadCapacityUnits of ProvisionedThroughput", "WriteCapacityUnits of ProvisionedThroughput",
                    region);
        }
    }

    private void requireUpdateWarmThroughput(UpdateTableRequest request, String region) {
        WarmThroughput tableWarm = request.warmThroughput();
        boolean indexWarm = request.gsiUpdates().stream().anyMatch(u -> u.warmThroughput() != null)
                || request.gsiCreates().stream().anyMatch(g -> g.getWarmReadUnitsPerSecond() != null
                        || g.getWarmWriteUnitsPerSecond() != null);
        if (tableWarm == null && !indexWarm) {
            return;
        }
        TableDefinition table = dynamoDbService.describeTable(request.tableName(), region);
        if (tableWarm != null) {
            if (tableWarm.isEmpty()) {
                // AWS answers an empty table WarmThroughput with InternalFailure.
                throw new AwsException("InternalFailure", null, 500);
            }
            requireWarmThroughputInRange("table", tableWarm.readUnitsPerSecond(), tableWarm.writeUnitsPerSecond(),
                    table.getWarmReadUnitsPerSecond(), table.getWarmWriteUnitsPerSecond(),
                    CURRENT_WARM_REASON, CURRENT_WARM_REASON, region);
        }
        for (GsiThroughputUpdate update : request.gsiUpdates()) {
            WarmThroughput warm = update.warmThroughput();
            if (warm == null) {
                continue;
            }
            if (warm.isEmpty()) {
                throw new AwsException("ValidationException",
                        "One or more parameter values were invalid: WarmThroughput must have at least one of "
                        + "ReadUnitsPerSecond or WriteUnitsPerSecond specified for index: " + update.indexName(), 400);
            }
            GlobalSecondaryIndex gsi = table.findGsi(update.indexName()).orElseThrow();
            requireWarmThroughputInRange("index " + update.indexName(), warm.readUnitsPerSecond(),
                    warm.writeUnitsPerSecond(), table.gsiWarmReadUnits(gsi), table.gsiWarmWriteUnits(gsi),
                    CURRENT_WARM_REASON, CURRENT_WARM_REASON, region);
        }
        requireNewIndexWarmThroughput(request.gsiCreates(), "PAY_PER_REQUEST".equals(table.getBillingMode()),
                region);
    }

    private static void requireWarmThroughputInRange(String target, Long read, Long write, long minimumRead,
                                                     long minimumWrite, String readReason, String writeReason,
                                                     String region) {
        if (read != null && read < minimumRead) {
            throw lowWarmThroughput("ReadUnitsPerSecond", target, readReason);
        }
        requireWarmThroughputWithinQuota("Read", target, read, region);
        if (write != null && write < minimumWrite) {
            throw lowWarmThroughput("WriteUnitsPerSecond", target, writeReason);
        }
        requireWarmThroughputWithinQuota("Write", target, write, region);
    }

    private static void requireWarmThroughputWithinQuota(String kind, String target, Long units, String region) {
        if (units != null && units > DynamoDbCapacityQuotas.TABLE_MAX_CAPACITY_UNITS) {
            throw new AwsException("LimitExceededException", "Subscriber limit exceeded: Requested " + kind
                    + "UnitsPerSecond for WarmThroughput for " + target + " exceeds TableMax" + kind
                    + "CapacityUnits of the account in region " + region, 400);
        }
    }

    private static AwsException lowWarmThroughput(String member, String target, String reason) {
        return new AwsException("ValidationException", "One or more parameter values were invalid: Requested "
                + member + " for WarmThroughput for " + target + " is lower than " + reason, 400);
    }

    private static void applyWarmThroughput(TableDefinition table, WarmThroughput warm) {
        if (warm == null) {
            return;
        }
        if (warm.readUnitsPerSecond() != null && table.getWarmReadUnitsPerSecond() < warm.readUnitsPerSecond()) {
            table.setWarmReadUnitsPerSecond(warm.readUnitsPerSecond());
        }
        if (warm.writeUnitsPerSecond() != null && table.getWarmWriteUnitsPerSecond() < warm.writeUnitsPerSecond()) {
            table.setWarmWriteUnitsPerSecond(warm.writeUnitsPerSecond());
        }
    }

    private static void applyWarmThroughput(GlobalSecondaryIndex gsi, WarmThroughput warm) {
        if (warm == null) {
            return;
        }
        if (warm.readUnitsPerSecond() != null) {
            gsi.setWarmReadUnitsPerSecond(warm.readUnitsPerSecond());
        }
        if (warm.writeUnitsPerSecond() != null) {
            gsi.setWarmWriteUnitsPerSecond(warm.writeUnitsPerSecond());
        }
    }

    private static void applyOnDemandThroughput(TableDefinition table, OnDemandThroughput onDemand) {
        if (onDemand == null) {
            return;
        }
        if (onDemand.maxReadRequestUnits() != null) {
            table.setOnDemandMaxReadRequestUnits(onDemand.maxReadRequestUnits());
        }
        if (onDemand.maxWriteRequestUnits() != null) {
            table.setOnDemandMaxWriteRequestUnits(onDemand.maxWriteRequestUnits());
        }
    }

    /**
     * The key a table's {@code KMSMasterKeyId} names, by the key's ARN in the table's account and Region, which
     * DynamoDB records as {@code SSEDescription.KMSMasterKeyArn} whichever way the request names the key: an alias
     * pointed at another key later leaves the table on the key it named. AWS's managed key for none; the identifier as
     * given for a key KMS holds nothing under, or with no KMS beside the table (a unit test's).
     */
    private String kmsMasterKeyArn(String kmsMasterKeyId, String tableArn) {
        if (kmsMasterKeyId == null) {
            return defaultKmsMasterKeyArn(tableArn);
        }
        return namedKmsKeyArn(kmsMasterKeyId, tableArn, AwsArnUtils.parse(tableArn).region());
    }

    private String namedKmsKeyArn(String kmsMasterKeyId, String tableArn, String region) {
        return Optional.ofNullable(kmsService)
                .flatMap(kms -> kms.findKeyArnOfAccount(kmsMasterKeyId, AwsArnUtils.parse(tableArn).accountId(),
                        region))
                .orElse(kmsMasterKeyId);
    }

    /** A new replica without a key gets the AWS managed one, or the AWS owned one of a table without KMS. */
    private void requireKeyTypeOfTable(DynamoDbReplicaSettings replica, TableDefinition table, boolean added) {
        String key = replica.kmsMasterKeyId();
        if (key == null && !added) {
            return;
        }
        boolean customerKey = key != null
                && isCustomerKey(namedKmsKeyArn(key, table.getTableArn(), replica.region()), table);
        if (key != null && !table.isSseEnabled() || customerKey != isCustomerKey(table.getKmsMasterKeyArn(), table)) {
            throw DynamoDbUpdateTableChecks.replicaKeyOfAnotherType();
        }
    }

    private boolean isCustomerKey(String keyArn, TableDefinition table) {
        return keyArn != null && !keyArn.equals(defaultKmsMasterKeyArn(table.getTableArn()))
                && (kmsService == null || !kmsService.isAwsManagedKey(keyArn));
    }

    private void applyReplicaSettings(DynamoDbReplicaSettings settings, TableDefinition table) {
        String key = settings.kmsMasterKeyId();
        DynamoDbReplicaSettings resolved = key == null ? settings
                : settings.withKey(namedKmsKeyArn(key, table.getTableArn(), settings.region()));
        resolved.applyTo(table);
    }

    /** CreateTable's checks on the members of {@code SSESpecification}, in the order DynamoDB reports them. */
    static List<String> sseSpecificationViolations(String sseType, String kmsMasterKeyId) {
        List<String> violations = new ArrayList<>();
        if (kmsMasterKeyId != null) {
            String keyViolation = SmithyValidationErrors.lengthOutOfRange("sSESpecification.kMSMasterKeyId",
                    kmsMasterKeyId, 1, 2048);
            if (keyViolation != null) {
                violations.add(keyViolation);
            }
        }
        if (sseType != null && !SSE_TYPES.contains(sseType)) {
            violations.add(SmithyValidationErrors.notInEnum(sseType, "sSESpecification.sSEType", SSE_TYPES));
        }
        return violations;
    }

    /** Refuses an {@code SSESpecification} that CreateTable would refuse, whichever engine keeps the table. */
    public static void requireValidSseSpecification(String sseType, String kmsMasterKeyId) {
        List<String> violations = sseSpecificationViolations(sseType, kmsMasterKeyId);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }

    static String billingModeAfter(String requested, TableDefinition table) {
        return requested != null ? requested : table.getBillingMode();
    }

    static void requireNoThroughputOnDemand(String billingMode, boolean throughputGiven) {
        if ("PAY_PER_REQUEST".equals(billingMode) && throughputGiven) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: Neither ReadCapacityUnits nor WriteCapacityUnits "
                    + "can be specified when BillingMode is PAY_PER_REQUEST", 400);
        }
    }

    static void requireThroughputWhenProvisioned(String billingMode, boolean throughputGiven) {
        if (!"PAY_PER_REQUEST".equals(billingMode) && !throughputGiven) {
            throw new AwsException("ValidationException",
                    "One or more parameter values were invalid: ReadCapacityUnits and WriteCapacityUnits "
                    + "must both be specified when BillingMode is PROVISIONED", 400);
        }
    }

    private void requireStreamStatusChange(TableSettings settings, String tableName, String region) {
        if (settings.streamEnabled() == null) {
            return;
        }
        TableDefinition current = dynamoDbService.describeTable(tableName, region);
        if (settings.streamEnabled() && current.isStreamEnabled()) {
            throw new AwsException("ValidationException",
                    "Table already has an enabled stream: TableName: " + current.getTableName(), 400);
        }
        if (!settings.streamEnabled() && !current.isStreamEnabled()) {
            throw new AwsException("ValidationException",
                    "Table has no stream to disable: TableName: " + current.getTableName(), 400);
        }
    }

    private static void validateSseType(String sseType) {
        if (!SSE_TYPES.contains(sseType)) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notInEnum(sseType, "sSESpecification.sSEType", SSE_TYPES));
        }
    }

    /** SSEType is optional when SSE is enabled; AWS then uses KMS. */
    private static String effectiveSseType(TableSettings settings) {
        return settings.sseType() != null ? settings.sseType() : SSE_TYPE_KMS;
    }
}
