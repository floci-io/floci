package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class GlobalSecondaryIndex {

    private String indexName;
    private List<KeySchemaElement> keySchema;
    private String indexArn;
    private String projectionType;
    private ProvisionedThroughput provisionedThroughput;
    private long itemCount;
    private long indexSizeBytes;
    private List<String> nonKeyAttributes;
    private Integer onDemandMaxReadRequestUnits;
    private Integer onDemandMaxWriteRequestUnits;
    // Null until a request sets the index's warm throughput.
    private Long warmReadUnitsPerSecond;
    private Long warmWriteUnitsPerSecond;
    // Null until the first UpdateContributorInsights call on this index.
    private ContributorInsights contributorInsights;
    // Null means ACTIVE.
    private String indexStatus;
    private Boolean backfilling;
    private Boolean throughputGiven;

    public GlobalSecondaryIndex() {
        this.provisionedThroughput = new ProvisionedThroughput(0, 0);
        this.nonKeyAttributes = new ArrayList<String>();
    }

    public GlobalSecondaryIndex(String indexName, List<KeySchemaElement> keySchema,
                                 String indexArn, String projectionType, List<String> nonKeyAttributes) {
        this.indexName = indexName;
        this.keySchema = keySchema;
        this.indexArn = indexArn;
        this.projectionType = projectionType != null ? projectionType : "ALL";
        if ("INCLUDE".equals(this.projectionType) && nonKeyAttributes != null){
            this.nonKeyAttributes = nonKeyAttributes;
        }
        else {
            this.nonKeyAttributes = new ArrayList<String>();
        }
        this.provisionedThroughput = new ProvisionedThroughput(0, 0);
    }

    public String getIndexName() { return indexName; }
    public void setIndexName(String indexName) { this.indexName = indexName; }

    public List<KeySchemaElement> getKeySchema() { return keySchema; }
    public void setKeySchema(List<KeySchemaElement> keySchema) { this.keySchema = keySchema; }

    public String getIndexArn() { return indexArn; }
    public void setIndexArn(String indexArn) { this.indexArn = indexArn; }

    public String getProjectionType() { return projectionType; }
    public void setProjectionType(String projectionType) { this.projectionType = projectionType; }

    public List<String> getNonKeyAttributes() { return nonKeyAttributes; }
    public void setNonKeyAttributes(List<String> nonKeyAttributes) { this.nonKeyAttributes = nonKeyAttributes; }

    public ProvisionedThroughput getProvisionedThroughput() { return provisionedThroughput; }
    public void setProvisionedThroughput(ProvisionedThroughput provisionedThroughput) { this.provisionedThroughput = provisionedThroughput; }

    @JsonIgnore
    public Boolean getThroughputGiven() { return throughputGiven; }
    public void setThroughputGiven(Boolean throughputGiven) { this.throughputGiven = throughputGiven; }

    public long getItemCount() { return itemCount; }
    public void setItemCount(long itemCount) { this.itemCount = itemCount; }

    public long getIndexSizeBytes() { return indexSizeBytes; }
    public void setIndexSizeBytes(long indexSizeBytes) { this.indexSizeBytes = indexSizeBytes; }

    public Integer getOnDemandMaxReadRequestUnits() { return onDemandMaxReadRequestUnits; }
    public void setOnDemandMaxReadRequestUnits(Integer v) { this.onDemandMaxReadRequestUnits = v; }

    public Integer getOnDemandMaxWriteRequestUnits() { return onDemandMaxWriteRequestUnits; }
    public void setOnDemandMaxWriteRequestUnits(Integer v) { this.onDemandMaxWriteRequestUnits = v; }

    public Long getWarmReadUnitsPerSecond() { return warmReadUnitsPerSecond; }
    public void setWarmReadUnitsPerSecond(Long v) { this.warmReadUnitsPerSecond = v; }

    public Long getWarmWriteUnitsPerSecond() { return warmWriteUnitsPerSecond; }
    public void setWarmWriteUnitsPerSecond(Long v) { this.warmWriteUnitsPerSecond = v; }

    public ContributorInsights getContributorInsights() { return contributorInsights; }
    public void setContributorInsights(ContributorInsights contributorInsights) {
        this.contributorInsights = contributorInsights;
    }

    public String getIndexStatus() { return indexStatus; }
    public void setIndexStatus(String indexStatus) { this.indexStatus = indexStatus; }

    public Boolean getBackfilling() { return backfilling; }
    public void setBackfilling(Boolean backfilling) { this.backfilling = backfilling; }

    public boolean creating() { return "CREATING".equals(indexStatus); }

    public boolean inAllocation() { return creating() && !Boolean.TRUE.equals(backfilling); }

    public boolean inBackfill() { return creating() && Boolean.TRUE.equals(backfilling); }

    @JsonIgnore
    public String getPartitionKeyName() {
        return keySchema.stream()
                .filter(k -> "HASH".equals(k.getKeyType()))
                .map(KeySchemaElement::getAttributeName)
                .findFirst()
                .orElseThrow();
    }

    @JsonIgnore
    public String getSortKeyName() {
        return keySchema.stream()
                .filter(k -> "RANGE".equals(k.getKeyType()))
                .map(KeySchemaElement::getAttributeName)
                .findFirst()
                .orElse(null);
    }

    /**
     * Returns all sort key attribute names in key-schema order. For a composite sort key this
     * contains more than one element; ordering must consider all of them, not just the first.
     *
     * <p>{@code @JsonIgnore}d: it is derived from {@code keySchema} (redundant with
     * {@link #getSortKeyName()}), and without a backing setter Jackson's getter-as-setter
     * fallback tries to append into the immutable list this method returns, throwing
     * {@code UnsupportedOperationException} on deserialization whenever the index has a sort key.
     */
    @JsonIgnore
    public List<String> getSortKeyNames() {
        return keySchema.stream()
                .filter(k -> "RANGE".equals(k.getKeyType()))
                .map(KeySchemaElement::getAttributeName)
                .toList();
    }
}
