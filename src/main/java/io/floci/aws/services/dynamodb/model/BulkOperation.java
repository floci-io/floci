package io.floci.aws.services.dynamodb.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/**
 * A stored bulk put items operation: the description the API returns, and what Floci keeps
 * beside it to run the operation and to answer a retried start.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BulkOperation {

    @JsonProperty("Description")
    private BulkOperationDescription description;

    /** The table's short name, which the worker writes to. */
    @JsonProperty("TableName")
    private String tableName;

    /** The start request without its ClientToken, so a retry with other parameters is refused. */
    @JsonProperty("StartParameters")
    private JsonNode startParameters;

    public BulkOperation() {}

    public BulkOperation(BulkOperationDescription description, String tableName, JsonNode startParameters) {
        this.description = description;
        this.tableName = tableName;
        this.startParameters = startParameters;
    }

    public BulkOperationDescription getDescription() { return description; }
    public void setDescription(BulkOperationDescription description) { this.description = description; }

    public String getTableName() { return tableName; }
    public void setTableName(String tableName) { this.tableName = tableName; }

    public JsonNode getStartParameters() { return startParameters; }
    public void setStartParameters(JsonNode startParameters) { this.startParameters = startParameters; }
}
