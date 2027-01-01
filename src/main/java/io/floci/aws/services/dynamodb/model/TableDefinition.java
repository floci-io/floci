package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsArnUtils;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.UUID;

/**
 * Represents a DynamoDB table definition (metadata, not items).
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class TableDefinition {

    private String tableName;
    private List<KeySchemaElement> keySchema;
    private List<AttributeDefinition> attributeDefinitions;
    private String tableStatus;
    private Instant creationDateTime;
    private long itemCount;
    private long tableSizeBytes;
    private ProvisionedThroughput provisionedThroughput;
    private long warmReadUnitsPerSecond;
    private long warmWriteUnitsPerSecond;
    private String tableArn;
    private volatile Map<String, String> tags;
    private List<GlobalSecondaryIndex> globalSecondaryIndexes;
    private List<LocalSecondaryIndex> localSecondaryIndexes;
    private List<VectorIndex> vectorIndexes;
    private String billingMode; // "PROVISIONED" or "PAY_PER_REQUEST"
    private String ttlAttributeName;
    private boolean ttlEnabled;
    private Instant ttlChangedAt;
    private boolean pointInTimeRecoveryEnabled;
    private int pointInTimeRecoveryRecoveryPeriodInDays;
    private Instant pointInTimeRecoveryStartDateTime;
    private boolean deletionProtectionEnabled;
    private boolean iopsUpdating;
    // Set only while a restore keeps the table CREATING.
    private RestoreSummary restoreSummary;
    private boolean streamEnabled;
    private String streamArn;
    private String streamViewType;
    /** When the latest stream was disabled, so a restart keeps its 24-hour retention deadline. */
    private Instant streamDisabledAt;
    private boolean sseEnabled;
    private String sseType;
    private String kmsMasterKeyArn;
    private List<KinesisStreamingDestination> kinesisStreamingDestinations;
    private String tableId;
    private String tableClass; // "STANDARD" or "STANDARD_INFREQUENT_ACCESS"
    private Integer onDemandMaxReadRequestUnits;
    private Integer onDemandMaxWriteRequestUnits;
    // Replica regions for a global table (single-process emulator backs them all with this table's
    // data; the list drives the DescribeTable Replicas/GlobalTableVersion projection).
    private List<String> replicaRegions;
    private Map<String, Long> replicaReadCapacity = new LinkedHashMap<>();
    private Map<String, Long> replicaIndexReadCapacity = new LinkedHashMap<>();
    private Map<String, String> replicaTableClasses = new LinkedHashMap<>();
    private Map<String, String> replicaKmsKeys = new LinkedHashMap<>();
    private Map<String, Integer> replicaOnDemandReadLimits = new LinkedHashMap<>();
    private Map<String, Integer> replicaIndexOnDemandReadLimits = new LinkedHashMap<>();
    private boolean stronglyConsistent;
    private String witnessRegion;
    private String globalTableHomeRegion;
    private boolean disassociationProtectionEnabled = true;
    // Resource-based policy attached via PutResourcePolicy (JSON policy document text), and the
    // revision id AWS hands back so callers can pass ExpectedRevisionId for optimistic
    // concurrency on subsequent Put/DeleteResourcePolicy calls. The policy is null when none is
    // attached. The revision id outlives a delete, so the next policy never reuses it.
    private String resourcePolicy;
    private String resourcePolicyRevisionId;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> resourcePolicyPrincipalIds;
    // Keyed by stream label, null in tables stored before streams kept a policy.
    private Map<String, StreamResourcePolicy> streamResourcePolicies;
    // Null until the first UpdateContributorInsights call on the table itself.
    private ContributorInsights contributorInsights;

    public TableDefinition() {
        this.keySchema = new ArrayList<>();
        this.attributeDefinitions = new ArrayList<>();
        this.tags = new HashMap<>();
        this.globalSecondaryIndexes = new ArrayList<>();
        this.localSecondaryIndexes = new ArrayList<>();
        this.vectorIndexes = new ArrayList<>();
        this.pointInTimeRecoveryRecoveryPeriodInDays = 35;
        this.kinesisStreamingDestinations = new ArrayList<>();
        this.replicaRegions = new ArrayList<>();
    }

    public TableDefinition(String tableName,
                            List<KeySchemaElement> keySchema,
                            List<AttributeDefinition> attributeDefinitions) {
        this(tableName, keySchema, attributeDefinitions, "us-east-1", "000000000000"); // partition-literal: test-shaped constructor default
    }

    public TableDefinition(String tableName,
                            List<KeySchemaElement> keySchema,
                            List<AttributeDefinition> attributeDefinitions,
                            String region, String accountId) {
        this(tableName, keySchema, attributeDefinitions,
                AwsArnUtils.Arn.of("dynamodb", region, accountId, "table/" + tableName).toString());
    }

    public TableDefinition(String tableName,
                            List<KeySchemaElement> keySchema,
                            List<AttributeDefinition> attributeDefinitions,
                            String tableArn) {
        this.tableName = tableName;
        this.keySchema = keySchema;
        this.attributeDefinitions = attributeDefinitions;
        this.tableStatus = "ACTIVE";
        this.creationDateTime = Instant.now();
        this.itemCount = 0;
        this.tableSizeBytes = 0;
        this.tableArn = tableArn;
        this.tableId = UUID.randomUUID().toString();
        this.provisionedThroughput = new ProvisionedThroughput(5, 5);
        this.warmReadUnitsPerSecond = 5;
        this.warmWriteUnitsPerSecond = 5;
        this.tags = new HashMap<>();
        this.globalSecondaryIndexes = new ArrayList<>();
        this.localSecondaryIndexes = new ArrayList<>();
        this.vectorIndexes = new ArrayList<>();
        this.pointInTimeRecoveryRecoveryPeriodInDays = 35;
        this.kinesisStreamingDestinations = new ArrayList<>();
        this.replicaRegions = new ArrayList<>();
    }

    /** Baseline warm read units for a table given its billing mode and provisioned capacity. */
    public static long defaultWarmReadUnits(String billingMode, ProvisionedThroughput pt) {
        if ("PAY_PER_REQUEST".equals(billingMode)) {
            return 12000;
        }
        long rcu = pt != null ? pt.getReadCapacityUnits() : 0;
        return rcu > 0 ? rcu : 5;
    }

    /** Baseline warm write units for a table given its billing mode and provisioned capacity. */
    public static long defaultWarmWriteUnits(String billingMode, ProvisionedThroughput pt) {
        if ("PAY_PER_REQUEST".equals(billingMode)) {
            return 4000;
        }
        long wcu = pt != null ? pt.getWriteCapacityUnits() : 0;
        return wcu > 0 ? wcu : 5;
    }

    /** The warm read units an index reports: its baseline, or a higher value the index was given. */
    public long gsiWarmReadUnits(GlobalSecondaryIndex gsi) {
        long baseline = "PAY_PER_REQUEST".equals(billingMode)
                ? defaultWarmReadUnits(billingMode, null) : gsi.getProvisionedThroughput().getReadCapacityUnits();
        Long stored = gsi.getWarmReadUnitsPerSecond();
        return stored != null && stored > baseline ? stored : baseline;
    }

    /** The warm write units an index reports: its baseline, or a higher value the index was given. */
    public long gsiWarmWriteUnits(GlobalSecondaryIndex gsi) {
        long baseline = "PAY_PER_REQUEST".equals(billingMode)
                ? defaultWarmWriteUnits(billingMode, null) : gsi.getProvisionedThroughput().getWriteCapacityUnits();
        Long stored = gsi.getWarmWriteUnitsPerSecond();
        return stored != null && stored > baseline ? stored : baseline;
    }

    public String getTableName() { return tableName; }
    public void setTableName(String tableName) { this.tableName = tableName; }

    public List<KeySchemaElement> getKeySchema() { return keySchema; }
    public void setKeySchema(List<KeySchemaElement> keySchema) { this.keySchema = keySchema; }

    public List<AttributeDefinition> getAttributeDefinitions() { return attributeDefinitions; }
    public void setAttributeDefinitions(List<AttributeDefinition> attributeDefinitions) { this.attributeDefinitions = attributeDefinitions; }

    public String attributeType(String attributeName) {
        if (attributeDefinitions == null) {
            return null;
        }
        for (AttributeDefinition definition : attributeDefinitions) {
            if (attributeName.equals(definition.getAttributeName())) {
                return definition.getAttributeType();
            }
        }
        return null;
    }

    public String getTableStatus() { return tableStatus; }
    public void setTableStatus(String tableStatus) { this.tableStatus = tableStatus; }

    public Instant getCreationDateTime() { return creationDateTime; }
    public void setCreationDateTime(Instant creationDateTime) { this.creationDateTime = creationDateTime; }

    public long getItemCount() { return itemCount; }
    public void setItemCount(long itemCount) { this.itemCount = itemCount; }

    public long getTableSizeBytes() { return tableSizeBytes; }
    public void setTableSizeBytes(long tableSizeBytes) { this.tableSizeBytes = tableSizeBytes; }

    public ProvisionedThroughput getProvisionedThroughput() { return provisionedThroughput; }
    public void setProvisionedThroughput(ProvisionedThroughput provisionedThroughput) { this.provisionedThroughput = provisionedThroughput; }

    public long getWarmReadUnitsPerSecond() {
        if (warmReadUnitsPerSecond <= 0) {
            return defaultWarmReadUnits(billingMode, provisionedThroughput);
        }
        return warmReadUnitsPerSecond;
    }
    public void setWarmReadUnitsPerSecond(long v) { this.warmReadUnitsPerSecond = v; }

    public long getWarmWriteUnitsPerSecond() {
        if (warmWriteUnitsPerSecond <= 0) {
            return defaultWarmWriteUnits(billingMode, provisionedThroughput);
        }
        return warmWriteUnitsPerSecond;
    }
    public void setWarmWriteUnitsPerSecond(long v) { this.warmWriteUnitsPerSecond = v; }

    public String getTableArn() { return tableArn; }
    public void setTableArn(String tableArn) { this.tableArn = tableArn; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public List<GlobalSecondaryIndex> getGlobalSecondaryIndexes() { return globalSecondaryIndexes; }
    public void setGlobalSecondaryIndexes(List<GlobalSecondaryIndex> globalSecondaryIndexes) {
        this.globalSecondaryIndexes = globalSecondaryIndexes != null ? globalSecondaryIndexes : new ArrayList<>();
    }

    public List<LocalSecondaryIndex> getLocalSecondaryIndexes() { return localSecondaryIndexes; }
    public void setLocalSecondaryIndexes(List<LocalSecondaryIndex> localSecondaryIndexes) {
        this.localSecondaryIndexes = localSecondaryIndexes != null ? localSecondaryIndexes : new ArrayList<>();
    }

    public List<VectorIndex> getVectorIndexes() {
        if (vectorIndexes == null) {
            vectorIndexes = new ArrayList<>();
        }
        return vectorIndexes;
    }
    public void setVectorIndexes(List<VectorIndex> vectorIndexes) {
        this.vectorIndexes = vectorIndexes != null ? vectorIndexes : new ArrayList<>();
    }

    public String getBillingMode() { return billingMode; }
    public void setBillingMode(String billingMode) { this.billingMode = billingMode; }

    public String getTtlAttributeName() { return ttlAttributeName; }
    public void setTtlAttributeName(String ttlAttributeName) { this.ttlAttributeName = ttlAttributeName; }

    public boolean isTtlEnabled() { return ttlEnabled; }
    public void setTtlEnabled(boolean ttlEnabled) { this.ttlEnabled = ttlEnabled; }

    @JsonIgnore
    public boolean isTtlActive() { return ttlEnabled && ttlAttributeName != null; }

    public Instant getTtlChangedAt() { return ttlChangedAt; }
    public void setTtlChangedAt(Instant ttlChangedAt) { this.ttlChangedAt = ttlChangedAt; }

    public boolean isPointInTimeRecoveryEnabled() { return pointInTimeRecoveryEnabled; }
    public void setPointInTimeRecoveryEnabled(boolean pointInTimeRecoveryEnabled) {
        this.pointInTimeRecoveryEnabled = pointInTimeRecoveryEnabled;
    }

    public int getPointInTimeRecoveryRecoveryPeriodInDays() { return pointInTimeRecoveryRecoveryPeriodInDays; }
    public void setPointInTimeRecoveryRecoveryPeriodInDays(int pointInTimeRecoveryRecoveryPeriodInDays) {
        this.pointInTimeRecoveryRecoveryPeriodInDays = pointInTimeRecoveryRecoveryPeriodInDays;
    }

    public Instant getPointInTimeRecoveryStartDateTime() { return pointInTimeRecoveryStartDateTime; }
    public void setPointInTimeRecoveryStartDateTime(Instant pointInTimeRecoveryStartDateTime) {
        this.pointInTimeRecoveryStartDateTime = pointInTimeRecoveryStartDateTime;
    }

    public RestoreSummary getRestoreSummary() { return restoreSummary; }
    public void setRestoreSummary(RestoreSummary restoreSummary) { this.restoreSummary = restoreSummary; }

    public boolean isIopsUpdating() { return iopsUpdating; }
    public void setIopsUpdating(boolean iopsUpdating) { this.iopsUpdating = iopsUpdating; }

    public boolean isDeletionProtectionEnabled() { return deletionProtectionEnabled; }
    public void setDeletionProtectionEnabled(boolean deletionProtectionEnabled) { this.deletionProtectionEnabled = deletionProtectionEnabled; }

    public boolean isStreamEnabled() { return streamEnabled; }
    public void setStreamEnabled(boolean streamEnabled) { this.streamEnabled = streamEnabled; }

    public String getStreamArn() { return streamArn; }
    public void setStreamArn(String streamArn) { this.streamArn = streamArn; }

    public String getStreamViewType() { return streamViewType; }
    public void setStreamViewType(String streamViewType) { this.streamViewType = streamViewType; }

    public Instant getStreamDisabledAt() { return streamDisabledAt; }
    public void setStreamDisabledAt(Instant streamDisabledAt) { this.streamDisabledAt = streamDisabledAt; }

    public boolean isSseEnabled() { return sseEnabled; }
    public void setSseEnabled(boolean sseEnabled) { this.sseEnabled = sseEnabled; }

    public String getSseType() { return sseType; }
    public void setSseType(String sseType) { this.sseType = sseType; }

    public String getKmsMasterKeyArn() { return kmsMasterKeyArn; }
    public void setKmsMasterKeyArn(String kmsMasterKeyArn) { this.kmsMasterKeyArn = kmsMasterKeyArn; }

    public List<KinesisStreamingDestination> getKinesisStreamingDestinations() {
        return kinesisStreamingDestinations != null ? kinesisStreamingDestinations : new ArrayList<>();
    }
    public void setKinesisStreamingDestinations(List<KinesisStreamingDestination> destinations) {
        this.kinesisStreamingDestinations = destinations != null ? destinations : new ArrayList<>();
    }

    public Optional<KinesisStreamingDestination> findKinesisStreamingDestination(String streamArn) {
        return getKinesisStreamingDestinations().stream()
                .filter(d -> streamArn.equals(d.getStreamArn()))
                .findFirst();
    }

    /** Returns the partition key attribute name. */
    public String getTableId() {
        if (tableId == null) tableId = UUID.randomUUID().toString();
        return tableId;
    }
    public void setTableId(String tableId) { this.tableId = tableId; }

    public String getTableClass() { return tableClass; }
    public void setTableClass(String tableClass) { this.tableClass = tableClass; }

    public List<String> getReplicaRegions() {
        return replicaRegions != null ? replicaRegions : new ArrayList<>();
    }
    public void setReplicaRegions(List<String> replicaRegions) {
        this.replicaRegions = replicaRegions != null ? replicaRegions : new ArrayList<>();
    }

    public Map<String, Long> getReplicaReadCapacity() { return replicaReadCapacity; }
    public void setReplicaReadCapacity(Map<String, Long> replicaReadCapacity) {
        this.replicaReadCapacity = replicaReadCapacity != null ? replicaReadCapacity : new LinkedHashMap<>();
    }

    public Map<String, Long> getReplicaIndexReadCapacity() { return replicaIndexReadCapacity; }
    public void setReplicaIndexReadCapacity(Map<String, Long> replicaIndexReadCapacity) {
        this.replicaIndexReadCapacity = replicaIndexReadCapacity != null ? replicaIndexReadCapacity
                : new LinkedHashMap<>();
    }

    public Map<String, String> getReplicaTableClasses() { return replicaTableClasses; }
    public void setReplicaTableClasses(Map<String, String> replicaTableClasses) {
        this.replicaTableClasses = replicaTableClasses != null ? replicaTableClasses : new LinkedHashMap<>();
    }

    public Map<String, String> getReplicaKmsKeys() { return replicaKmsKeys; }
    public void setReplicaKmsKeys(Map<String, String> replicaKmsKeys) {
        this.replicaKmsKeys = replicaKmsKeys != null ? replicaKmsKeys : new LinkedHashMap<>();
    }

    public Map<String, Integer> getReplicaOnDemandReadLimits() { return replicaOnDemandReadLimits; }
    public void setReplicaOnDemandReadLimits(Map<String, Integer> replicaOnDemandReadLimits) {
        this.replicaOnDemandReadLimits = replicaOnDemandReadLimits != null ? replicaOnDemandReadLimits : new LinkedHashMap<>();
    }

    public Map<String, Integer> getReplicaIndexOnDemandReadLimits() { return replicaIndexOnDemandReadLimits; }
    public void setReplicaIndexOnDemandReadLimits(Map<String, Integer> replicaIndexOnDemandReadLimits) {
        this.replicaIndexOnDemandReadLimits = replicaIndexOnDemandReadLimits != null ? replicaIndexOnDemandReadLimits : new LinkedHashMap<>();
    }

    // The region that owns the table once it has become a global table. On AWS a global table lists
    // its own home region as an ACTIVE replica alongside the others; null means a plain table.
    public String getGlobalTableHomeRegion() { return globalTableHomeRegion; }
    public void setGlobalTableHomeRegion(String globalTableHomeRegion) {
        this.globalTableHomeRegion = globalTableHomeRegion;
    }

    public boolean isStronglyConsistent() { return stronglyConsistent; }
    public void setStronglyConsistent(boolean stronglyConsistent) { this.stronglyConsistent = stronglyConsistent; }

    public String getWitnessRegion() { return witnessRegion; }
    public void setWitnessRegion(String witnessRegion) { this.witnessRegion = witnessRegion; }

    public boolean isDisassociationProtectionEnabled() { return disassociationProtectionEnabled; }
    public void setDisassociationProtectionEnabled(boolean disassociationProtectionEnabled) {
        this.disassociationProtectionEnabled = disassociationProtectionEnabled;
    }

    public Integer getOnDemandMaxReadRequestUnits() { return onDemandMaxReadRequestUnits; }
    public void setOnDemandMaxReadRequestUnits(Integer v) { this.onDemandMaxReadRequestUnits = v; }

    public Integer getOnDemandMaxWriteRequestUnits() { return onDemandMaxWriteRequestUnits; }
    public void setOnDemandMaxWriteRequestUnits(Integer v) { this.onDemandMaxWriteRequestUnits = v; }

    public Map<String, String> getResourcePolicyPrincipalIds() { return resourcePolicyPrincipalIds; }
    public void setResourcePolicyPrincipalIds(Map<String, String> resourcePolicyPrincipalIds) {
        this.resourcePolicyPrincipalIds = resourcePolicyPrincipalIds;
    }

    public String getResourcePolicy() { return resourcePolicy; }
    public void setResourcePolicy(String resourcePolicy) { this.resourcePolicy = resourcePolicy; }

    public Map<String, StreamResourcePolicy> getStreamResourcePolicies() { return streamResourcePolicies; }
    public void setStreamResourcePolicies(Map<String, StreamResourcePolicy> streamResourcePolicies) { this.streamResourcePolicies = streamResourcePolicies; }

    public String getResourcePolicyRevisionId() { return resourcePolicyRevisionId; }
    public void setResourcePolicyRevisionId(String resourcePolicyRevisionId) { this.resourcePolicyRevisionId = resourcePolicyRevisionId; }

    public ContributorInsights getContributorInsights() { return contributorInsights; }
    public void setContributorInsights(ContributorInsights contributorInsights) {
        this.contributorInsights = contributorInsights;
    }

    @JsonIgnore
    public String getPartitionKeyName() {
        String name = keyAttributeName("HASH");
        if (name == null) {
            throw new NoSuchElementException("No partition key");
        }
        return name;
    }

    /** Returns the sort key attribute name, or null if none. */
    @JsonIgnore
    public String getSortKeyName() {
        return keyAttributeName("RANGE");
    }

    // A loop on purpose: every key of every request asks for these names.
    private String keyAttributeName(String keyType) {
        for (KeySchemaElement key : keySchema) {
            if (keyType.equals(key.getKeyType())) {
                return key.getAttributeName();
            }
        }
        return null;
    }

    public Optional<GlobalSecondaryIndex> findGsi(String indexName) {
        if (globalSecondaryIndexes == null) {
            return Optional.empty();
        }
        return globalSecondaryIndexes.stream()
                .filter(g -> indexName.equals(g.getIndexName()))
                .findFirst();
    }

    public Optional<LocalSecondaryIndex> findLsi(String indexName) {
        if (localSecondaryIndexes == null) {
            return Optional.empty();
        }
        return localSecondaryIndexes.stream()
                .filter(l -> indexName.equals(l.getIndexName()))
                .findFirst();
    }

    /** Whether the table has a global secondary, local secondary or vector index of this name. */
    public boolean holdsIndex(String indexName) {
        return findGsi(indexName).isPresent() || findLsi(indexName).isPresent()
                || findVectorIndex(indexName).isPresent();
    }

    @JsonIgnore
    public Optional<VectorIndex> findVectorIndex(String indexName) {
        if (vectorIndexes == null || vectorIndexes.isEmpty() || indexName == null) {
            return Optional.empty();
        }
        return vectorIndexes.stream()
                .filter(v -> indexName.equals(v.getIndexName()))
                .findFirst();
    }
}
