package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class ChangeSet {
    private String changeSetId;
    private String changeSetName;
    private String stackName;
    private String stackId;
    private String status = "CREATE_COMPLETE";
    private String executionStatus = "AVAILABLE";
    private String statusReason;
    private String templateBody;
    private String includedTemplateBody;
    private String processedTemplateBody;
    private Map<String, String> parameters;
    private List<String> capabilities;
    // The resource types the request said it works with (ResourceTypes): a template resource of any other type fails
    // the stack when the change set executes. Empty for every type, as when the request names none.
    private List<String> resourceTypes;
    private Map<String, String> tags;
    private String changeSetType; // CREATE or UPDATE
    private Instant creationTime = Instant.now();
    // AWS change sets carry no stack policy; this is the policy a CreateStack or UpdateStack
    // applies with its change set.
    private String stackPolicyBody;
    private String roleArn;

    /** The {@code RoleARN} the request creating this change set named, which its execution gives the stack. */
    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }
    public String getChangeSetId() { return changeSetId; }
    public void setChangeSetId(String changeSetId) { this.changeSetId = changeSetId; }
    public String getChangeSetName() { return changeSetName; }
    public void setChangeSetName(String changeSetName) { this.changeSetName = changeSetName; }
    public String getStackName() { return stackName; }
    public void setStackName(String stackName) { this.stackName = stackName; }
    public String getStackId() { return stackId; }
    public void setStackId(String stackId) { this.stackId = stackId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getExecutionStatus() { return executionStatus; }
    public void setExecutionStatus(String executionStatus) { this.executionStatus = executionStatus; }
    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }
    public String getTemplateBody() { return templateBody; }
    public void setTemplateBody(String templateBody) { this.templateBody = templateBody; }
    public String getIncludedTemplateBody() { return includedTemplateBody; }
    public void setIncludedTemplateBody(String includedTemplateBody) { this.includedTemplateBody = includedTemplateBody; }

    public String getProcessedTemplateBody() { return processedTemplateBody; }
    public void setProcessedTemplateBody(String processedTemplateBody) { this.processedTemplateBody = processedTemplateBody; }

    public String templateForExecution() {
        return includedTemplateBody != null ? includedTemplateBody : templateBody;
    }

    public Map<String, String> getParameters() { return parameters; }
    public void setParameters(Map<String, String> parameters) { this.parameters = parameters; }
    public List<String> getCapabilities() { return capabilities; }
    public void setCapabilities(List<String> capabilities) { this.capabilities = capabilities; }
    public List<String> getResourceTypes() { return resourceTypes == null ? List.of() : resourceTypes; }
    public void setResourceTypes(List<String> resourceTypes) {
        this.resourceTypes = resourceTypes == null ? null : List.copyOf(resourceTypes);
    }
    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags == null ? null : new LinkedHashMap<>(tags); }
    public String getChangeSetType() { return changeSetType; }
    public void setChangeSetType(String changeSetType) { this.changeSetType = changeSetType; }
    public Instant getCreationTime() { return creationTime; }
    public void setCreationTime(Instant creationTime) { this.creationTime = creationTime; }
    public String getStackPolicyBody() { return stackPolicyBody; }
    public void setStackPolicyBody(String stackPolicyBody) { this.stackPolicyBody = stackPolicyBody; }
}
