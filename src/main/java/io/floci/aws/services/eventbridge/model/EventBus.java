package io.floci.aws.services.eventbridge.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

@RegisterForReflection
public class EventBus {

    private String name;
    private String arn;
    private String description;
    private Map<String, String> tags = new HashMap<>();
    private Instant createdTime;
    private String policy;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    private String kmsKeyIdentifier;
    private String deadLetterConfig;  // raw JSON: {"Arn":"..."}
    private String logConfig;         // raw JSON: {"IncludeDetail":"...","Level":"..."}

    public EventBus() {}

    public EventBus(String name, String arn, String description, Instant createdTime) {
        this.name = name;
        this.arn = arn;
        this.description = description;
        this.createdTime = createdTime;
    }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public Instant getCreatedTime() { return createdTime; }
    public void setCreatedTime(Instant createdTime) { this.createdTime = createdTime; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public String getPolicy() { return policy; }
    public void setPolicy(String policy) { this.policy = policy; }

    public String getKmsKeyIdentifier() { return kmsKeyIdentifier; }
    public void setKmsKeyIdentifier(String kmsKeyIdentifier) { this.kmsKeyIdentifier = kmsKeyIdentifier; }

    public String getDeadLetterConfig() { return deadLetterConfig; }
    public void setDeadLetterConfig(String deadLetterConfig) { this.deadLetterConfig = deadLetterConfig; }

    public String getLogConfig() { return logConfig; }
    public void setLogConfig(String logConfig) { this.logConfig = logConfig; }
}
