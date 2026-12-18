package io.floci.aws.services.eventbridgev2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class RetainedEventV2 {
    private String eventBusArn;
    private String sequenceNumber;
    private Instant ingestionTime;
    private JsonNode data;
    private JsonNode metadata;
    private JsonNode systemMetadata;
    private String rawData;
    private List<String> forwardedFrom = List.of();
    private boolean awsService;

    public RetainedEventV2() {
    }

    public String getEventBusArn() {
        return eventBusArn;
    }

    public void setEventBusArn(String eventBusArn) {
        this.eventBusArn = eventBusArn;
    }

    public String getSequenceNumber() {
        return sequenceNumber;
    }

    public void setSequenceNumber(String sequenceNumber) {
        this.sequenceNumber = sequenceNumber;
    }

    public Instant getIngestionTime() {
        return ingestionTime;
    }

    public void setIngestionTime(Instant ingestionTime) {
        this.ingestionTime = ingestionTime;
    }

    public JsonNode getData() {
        return data;
    }

    public void setData(JsonNode data) {
        this.data = data;
    }

    public JsonNode getMetadata() {
        return metadata;
    }

    public void setMetadata(JsonNode metadata) {
        this.metadata = metadata;
    }

    public JsonNode getSystemMetadata() {
        return systemMetadata;
    }

    public void setSystemMetadata(JsonNode systemMetadata) {
        this.systemMetadata = systemMetadata;
    }

    public String getRawData() {
        return rawData;
    }

    public void setRawData(String rawData) {
        this.rawData = rawData;
    }

    public List<String> getForwardedFrom() {
        return forwardedFrom;
    }

    public void setForwardedFrom(List<String> forwardedFrom) {
        this.forwardedFrom = forwardedFrom;
    }

    public boolean isAwsService() {
        return awsService;
    }

    public void setAwsService(boolean awsService) {
        this.awsService = awsService;
    }
}
