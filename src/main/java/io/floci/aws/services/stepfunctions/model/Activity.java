package io.floci.aws.services.stepfunctions.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.core.common.EpochSeconds;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Activity {
    private String activityArn;
    private String name;
    private double creationDate;
    private JsonNode encryptionConfiguration;
    private volatile Map<String, String> tags = new HashMap<>();

    public Activity() {
        this.creationDate = EpochSeconds.fromMillis(System.currentTimeMillis());
    }

    public String getActivityArn() { return activityArn; }
    public void setActivityArn(String activityArn) { this.activityArn = activityArn; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public double getCreationDate() { return creationDate; }
    public void setCreationDate(double creationDate) { this.creationDate = creationDate; }

    public JsonNode getEncryptionConfiguration() { return encryptionConfiguration; }
    public void setEncryptionConfiguration(JsonNode encryptionConfiguration) {
        this.encryptionConfiguration = encryptionConfiguration;
    }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}
