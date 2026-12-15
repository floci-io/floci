package io.floci.aws.services.glue.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;

@RegisterForReflection
public class SecurityConfiguration {

    private String name;
    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    private Instant createdTimeStamp;
    private JsonNode encryptionConfiguration;

    public SecurityConfiguration() {}

    @JsonProperty("Name")
    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    @JsonProperty("CreatedTimeStamp")
    public Instant getCreatedTimeStamp() {
        return createdTimeStamp;
    }

    public void setCreatedTimeStamp(Instant createdTimeStamp) {
        this.createdTimeStamp = createdTimeStamp;
    }

    @JsonProperty("EncryptionConfiguration")
    public JsonNode getEncryptionConfiguration() {
        return encryptionConfiguration;
    }

    public void setEncryptionConfiguration(JsonNode encryptionConfiguration) {
        this.encryptionConfiguration = encryptionConfiguration;
    }
}
