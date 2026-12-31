package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.util.List;

/** The BulkOperationDescription that StartBulkPutItems and DescribeBulkOperation return. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BulkOperationDescription {

    @JsonProperty("BulkOperationArn")
    private String bulkOperationArn;

    @JsonProperty("BulkOperationStatus")
    private String bulkOperationStatus;

    @JsonProperty("TableDetails")
    private List<TableDetail> tableDetails;

    @JsonProperty("ClientToken")
    private String clientToken;

    @JsonProperty("InputS3Configuration")
    private JsonNode inputS3Configuration;

    @JsonProperty("OutputS3Configuration")
    private JsonNode outputS3Configuration;

    @JsonProperty("StartTime")
    private BigDecimal startTime;

    @JsonProperty("EndTime")
    private BigDecimal endTime;

    @JsonProperty("ProcessedItemCount")
    private Long processedItemCount = 0L;

    @JsonProperty("ProcessedInputBytes")
    private Long processedInputBytes = 0L;

    @JsonProperty("TotalInputBytes")
    private Long totalInputBytes;

    @JsonProperty("FailedItemCount")
    private Long failedItemCount = 0L;

    @JsonProperty("FailureCode")
    private String failureCode;

    @JsonProperty("FailureMessage")
    private String failureMessage;

    @JsonProperty("MaxWriteRequestUnits")
    private Long maxWriteRequestUnits;

    @JsonProperty("PerformanceTier")
    private String performanceTier;

    /** One entry of TableDetails. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class TableDetail {

        @JsonProperty("TableName")
        private String tableName;

        @JsonProperty("TableId")
        private String tableId;

        public TableDetail() {}

        public TableDetail(String tableName, String tableId) {
            this.tableName = tableName;
            this.tableId = tableId;
        }

        public String getTableName() { return tableName; }
        public void setTableName(String tableName) { this.tableName = tableName; }

        public String getTableId() { return tableId; }
        public void setTableId(String tableId) { this.tableId = tableId; }
    }

    public BulkOperationDescription() {}

    public String getBulkOperationArn() { return bulkOperationArn; }
    public void setBulkOperationArn(String bulkOperationArn) { this.bulkOperationArn = bulkOperationArn; }

    public String getBulkOperationStatus() { return bulkOperationStatus; }
    public void setBulkOperationStatus(String bulkOperationStatus) { this.bulkOperationStatus = bulkOperationStatus; }

    public List<TableDetail> getTableDetails() { return tableDetails; }
    public void setTableDetails(List<TableDetail> tableDetails) { this.tableDetails = tableDetails; }

    public String getClientToken() { return clientToken; }
    public void setClientToken(String clientToken) { this.clientToken = clientToken; }

    public JsonNode getInputS3Configuration() { return inputS3Configuration; }
    public void setInputS3Configuration(JsonNode inputS3Configuration) { this.inputS3Configuration = inputS3Configuration; }

    public JsonNode getOutputS3Configuration() { return outputS3Configuration; }
    public void setOutputS3Configuration(JsonNode outputS3Configuration) { this.outputS3Configuration = outputS3Configuration; }

    public BigDecimal getStartTime() { return startTime; }
    public void setStartTime(BigDecimal startTime) { this.startTime = startTime; }

    public BigDecimal getEndTime() { return endTime; }
    public void setEndTime(BigDecimal endTime) { this.endTime = endTime; }

    public Long getProcessedItemCount() { return processedItemCount; }
    public void setProcessedItemCount(Long processedItemCount) { this.processedItemCount = processedItemCount; }

    public Long getProcessedInputBytes() { return processedInputBytes; }
    public void setProcessedInputBytes(Long processedInputBytes) { this.processedInputBytes = processedInputBytes; }

    public Long getTotalInputBytes() { return totalInputBytes; }
    public void setTotalInputBytes(Long totalInputBytes) { this.totalInputBytes = totalInputBytes; }

    public Long getFailedItemCount() { return failedItemCount; }
    public void setFailedItemCount(Long failedItemCount) { this.failedItemCount = failedItemCount; }

    public String getFailureCode() { return failureCode; }
    public void setFailureCode(String failureCode) { this.failureCode = failureCode; }

    public String getFailureMessage() { return failureMessage; }
    public void setFailureMessage(String failureMessage) { this.failureMessage = failureMessage; }

    public Long getMaxWriteRequestUnits() { return maxWriteRequestUnits; }
    public void setMaxWriteRequestUnits(Long maxWriteRequestUnits) { this.maxWriteRequestUnits = maxWriteRequestUnits; }

    public String getPerformanceTier() { return performanceTier; }
    public void setPerformanceTier(String performanceTier) { this.performanceTier = performanceTier; }
}
