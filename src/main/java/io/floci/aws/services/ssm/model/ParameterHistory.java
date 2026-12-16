package io.floci.aws.services.ssm.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ParameterHistory {

    @JsonProperty("Name")
    private String name;

    @JsonProperty("Version")
    private long version;

    @JsonProperty("Value")
    private String value;

    @JsonProperty("EncryptedValue")
    private String encryptedValue;

    @JsonProperty("Type")
    private String type;

    @JsonProperty("KeyId")
    private String keyId;

    @JsonProperty("LastModifiedDate")
    private Instant lastModifiedDate;

    /** The ARN of the caller whose PutParameter wrote this version, or null for a write Floci made itself. */
    @JsonProperty("LastModifiedUser")
    private String lastModifiedUser;

    @JsonProperty("Description")
    private String description;

    /** Null in history stored before the data type was kept: such a version reports the current one's. */
    @JsonProperty("DataType")
    private String dataType;

    @JsonProperty("Labels")
    private List<String> labels = new ArrayList<>();

    public ParameterHistory() {}

    public ParameterHistory(Parameter parameter) {
        this.name = parameter.getName();
        this.version = parameter.getVersion();
        this.value = parameter.getValue();
        this.encryptedValue = parameter.getEncryptedValue();
        this.type = parameter.getType();
        this.keyId = parameter.getKeyId();
        this.lastModifiedDate = parameter.getLastModifiedDate();
        this.lastModifiedUser = parameter.getLastModifiedUser();
        this.description = parameter.getDescription();
        this.dataType = parameter.getDataType();
    }

    public ParameterHistory(ParameterHistory other) {
        this.name = other.name;
        this.version = other.version;
        this.value = other.value;
        this.encryptedValue = other.encryptedValue;
        this.type = other.type;
        this.keyId = other.keyId;
        this.lastModifiedDate = other.lastModifiedDate;
        this.lastModifiedUser = other.lastModifiedUser;
        this.description = other.description;
        this.dataType = other.dataType;
        this.labels = other.labels != null ? new ArrayList<>(other.labels) : new ArrayList<>();
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }

    public String getValue() { return value; }
    public void setValue(String value) { this.value = value; }

    public String getEncryptedValue() { return encryptedValue; }
    public void setEncryptedValue(String encryptedValue) { this.encryptedValue = encryptedValue; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public String getKeyId() { return keyId; }
    public void setKeyId(String keyId) { this.keyId = keyId; }

    public Instant getLastModifiedDate() { return lastModifiedDate; }
    public void setLastModifiedDate(Instant lastModifiedDate) { this.lastModifiedDate = lastModifiedDate; }

    public String getLastModifiedUser() { return lastModifiedUser; }
    public void setLastModifiedUser(String lastModifiedUser) { this.lastModifiedUser = lastModifiedUser; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public String getDataType() { return dataType; }
    public void setDataType(String dataType) { this.dataType = dataType; }

    public List<String> getLabels() { return labels; }
    public void setLabels(List<String> labels) { this.labels = labels; }
}
