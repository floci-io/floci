package io.floci.aws.services.appconfig.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ConfigurationProfile {
    @JsonProperty("Id")
    private String id;
    @JsonProperty("ApplicationId")
    private String applicationId;
    @JsonProperty("Name")
    private String name;
    @JsonProperty("Description")
    private String description;
    @JsonProperty("LocationUri")
    private String locationUri;
    @JsonProperty("Type")
    private String type; // AWS.AppConfig.FeatureFlags, AWS.Freeform
    @JsonProperty("RetrievalRoleArn")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String retrievalRoleArn;
    // Null when the profile has none: AWS then returns no Validators member.
    @JsonProperty("Validators")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<Validator> validators;
    @JsonProperty("KmsKeyIdentifier")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String kmsKeyIdentifier;
    @JsonProperty("KmsKeyArn")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String kmsKeyArn;
    private Map<String, String> tags = new HashMap<>();

    public ConfigurationProfile() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getApplicationId() { return applicationId; }
    public void setApplicationId(String applicationId) { this.applicationId = applicationId; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getLocationUri() { return locationUri; }
    public void setLocationUri(String locationUri) { this.locationUri = locationUri; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public String getRetrievalRoleArn() { return retrievalRoleArn; }
    public void setRetrievalRoleArn(String retrievalRoleArn) { this.retrievalRoleArn = retrievalRoleArn; }

    public List<Validator> getValidators() { return validators; }
    public void setValidators(List<Validator> validators) { this.validators = validators; }

    public String getKmsKeyIdentifier() { return kmsKeyIdentifier; }
    public void setKmsKeyIdentifier(String kmsKeyIdentifier) { this.kmsKeyIdentifier = kmsKeyIdentifier; }

    public String getKmsKeyArn() { return kmsKeyArn; }
    public void setKmsKeyArn(String kmsKeyArn) { this.kmsKeyArn = kmsKeyArn; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags != null ? tags : new HashMap<>(); }
}
