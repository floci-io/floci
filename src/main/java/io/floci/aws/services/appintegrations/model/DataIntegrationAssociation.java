package io.floci.aws.services.appintegrations.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.Map;

/** A client associated with a data integration. */
@RegisterForReflection
public class DataIntegrationAssociation {

    private String id;
    private String arn;
    private String dataIntegrationId;
    private String dataIntegrationArn;
    private String clientId;
    private String destinationUri;
    private JsonNode executionConfiguration;
    private JsonNode creationRequest;
    private Map<String, String> tags = new LinkedHashMap<>();

    public String getId() {
        return id;
    }

    public void setId(String id) {
        this.id = id;
    }

    public String getArn() {
        return arn;
    }

    public void setArn(String arn) {
        this.arn = arn;
    }

    public String getDataIntegrationId() {
        return dataIntegrationId;
    }

    public void setDataIntegrationId(String dataIntegrationId) {
        this.dataIntegrationId = dataIntegrationId;
    }

    public String getDataIntegrationArn() {
        return dataIntegrationArn;
    }

    public void setDataIntegrationArn(String dataIntegrationArn) {
        this.dataIntegrationArn = dataIntegrationArn;
    }

    public String getClientId() {
        return clientId;
    }

    public void setClientId(String clientId) {
        this.clientId = clientId;
    }

    public String getDestinationUri() {
        return destinationUri;
    }

    public void setDestinationUri(String destinationUri) {
        this.destinationUri = destinationUri;
    }

    public JsonNode getExecutionConfiguration() {
        return executionConfiguration;
    }

    public void setExecutionConfiguration(JsonNode executionConfiguration) {
        this.executionConfiguration = executionConfiguration;
    }

    public JsonNode getCreationRequest() {
        return creationRequest;
    }

    public void setCreationRequest(JsonNode creationRequest) {
        this.creationRequest = creationRequest;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }
}
