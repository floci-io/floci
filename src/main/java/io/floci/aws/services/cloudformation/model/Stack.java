package io.floci.aws.services.cloudformation.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.floci.aws.services.cloudcontrol.CloudControlHandlerAuthorizer.HandlerPrincipal;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * A stack is shared state: it lives in the service's {@code stacks} map and is handed to every
 * request that names it, while a background executor provisions it. Its collections are therefore
 * thread-safe by construction, and every one keeps insertion order because the wire responses
 * (DescribeStacks outputs and parameters, DescribeStackEvents, ListChangeSets) reproduce it:
 * {@link Collections#synchronizedMap} over a {@link LinkedHashMap} for the maps and a
 * {@link CopyOnWriteArrayList} for the append-mostly event log. A single get, put, remove or add
 * on the live collection is safe; iterating one is not (the synchronized-map contract), so
 * callers that walk or copy a collection use the {@code *Snapshot()} accessors, which hold the
 * map's own monitor while copying. Jackson serializes through those snapshots too, so persisting
 * a stack mid-deploy never races the deploy.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Stack {
    private String stackId;
    private String stackName;
    /** AWS account that owns this stack; absent only on legacy records. */
    private String accountId;
    private String region;
    /**
     * ExecuteChangeSet hands deployment to a background executor and returns without waiting for
     * it, so a caller (DescribeStacks) observes this field from a different thread than the one
     * that sets it. It is always the last field a deploy writes, after resources, exports and
     * outputs; {@code volatile} gives that ordering a happens-before edge, so a reader that
     * observes a terminal status is guaranteed to also see every write that preceded it, such as a
     * nested stack's resolved {@code Outputs.*} attributes.
     */
    private volatile String status = "CREATE_IN_PROGRESS";
    private String statusReason;
    /** The stack that nests this one; null for a root stack. */
    private String parentId;
    /**
     * The ClientRequestToken of this stack's current operation, null when it was given none. A nested
     * stack never has one. Set before the operation's first record and read on its worker thread.
     */
    private volatile String clientRequestToken;
    private Instant creationTime = Instant.now();
    private Instant lastUpdatedTime;
    /** Set once the stack reaches DELETE_COMPLETE; null for every stack that is still there. */
    private Instant deletionTime;
    private String templateBody;
    private String originalTemplateBody;
    private List<String> capabilities = new ArrayList<>();
    private Map<String, String> parameters = orderedMap();
    // Parameters after AWS::SSM::Parameter::Value<String> and list-form resolution, as last
    // applied by executeTemplate — used to detect drift in the live SSM value between deploys even
    // when the referencing parameter (name) is unchanged, so change-set previews agree with
    // execution.
    private Map<String, String> resolvedParameters = orderedMap();
    // A keyed digest of what each string holding a dynamic reference resolved to when the stack's
    // last operation committed, keyed by the string as the comparison of an update sees it. An
    // update compares what the string resolves to now against it, so a stored value that moved is a
    // change, as on AWS; the digest keeps a secret the reference resolves to out of the stored stack.
    private Map<String, String> dynamicReferenceDigests = orderedMap();
    // The stack's own random key for those digests.
    private String dynamicReferenceKey;
    private Map<String, String> outputs = orderedMap();
    private Map<String, String> exports = orderedMap();
    // Maps output key to its export name (when Export.Name is defined on an output)
    private Map<String, String> outputExportNames = orderedMap();
    private Map<String, StackResource> resources = orderedMap();
    private List<StackEvent> events = new CopyOnWriteArrayList<>();
    private Map<String, ChangeSet> changeSets = orderedMap();
    private Map<String, String> tags = orderedMap();
    private boolean enableTerminationProtection = false;
    private String stackPolicyBody;
    private String onFailure;
    private volatile String delegatedRoleBoundaryArn;
    private volatile String callerPrincipalArn;
    private volatile String roleArn;
    private transient volatile HandlerPrincipal handlerPrincipal;
    /**
     * Set when an update rollback fails, or when an update pauses in UPDATE_FAILED, and kept until a
     * rollback or a later update completes or the stack is deleted: the state from before the failed
     * update, and the logical ids whose rollback has not succeeded yet. A ContinueUpdateRollback or
     * RollbackStack reads them in UPDATE_ROLLBACK_IN_PROGRESS, so that transition must keep them.
     * Absent on a stack stored before they were kept.
     */
    private StackUpdateSnapshot updateRollbackSnapshot;
    private List<String> updateRollbackResourceIds;
    /** The resources an update paused in UPDATE_FAILED did not get to update, which the next update does. */
    private List<String> pendingUpdateResourceIds;
    private boolean rollbackDisabled;
    /**
     * The {@code RetainResources} of the last DeleteStack that started a delete. A DeleteStack
     * repeated while that delete runs must name the same list, in the same order.
     */
    private List<String> retainResources = List.of();

    public String getStackId() { return stackId; }
    public void setStackId(String stackId) { this.stackId = stackId; }
    public String getStackName() { return stackName; }
    public void setStackName(String stackName) { this.stackName = stackName; }
    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }
    public String getRegion() { return region; }
    public void setRegion(String region) { this.region = region; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getStatusReason() { return statusReason; }
    public void setStatusReason(String statusReason) { this.statusReason = statusReason; }
    public String getParentId() { return parentId; }
    public void setParentId(String parentId) { this.parentId = parentId; }
    @JsonIgnore
    public String getClientRequestToken() { return clientRequestToken; }
    @JsonIgnore
    public void setClientRequestToken(String clientRequestToken) { this.clientRequestToken = clientRequestToken; }
    public Instant getCreationTime() { return creationTime; }
    public void setCreationTime(Instant creationTime) { this.creationTime = creationTime; }
    public Instant getLastUpdatedTime() { return lastUpdatedTime; }
    public void setLastUpdatedTime(Instant lastUpdatedTime) { this.lastUpdatedTime = lastUpdatedTime; }
    public Instant getDeletionTime() { return deletionTime; }
    public void setDeletionTime(Instant deletionTime) { this.deletionTime = deletionTime; }
    public String getTemplateBody() { return templateBody; }
    public void setTemplateBody(String templateBody) { this.templateBody = templateBody; }
    public String getOriginalTemplateBody() { return originalTemplateBody; }
    public void setOriginalTemplateBody(String originalTemplateBody) { this.originalTemplateBody = originalTemplateBody; }
    public List<String> getCapabilities() { return capabilities; }
    public void setCapabilities(List<String> capabilities) { this.capabilities = capabilities; }
    @JsonIgnore
    public Map<String, String> getParameters() { return parameters; }
    @JsonProperty("parameters")
    public void setParameters(Map<String, String> parameters) { this.parameters = orderedMap(parameters); }
    @JsonProperty("parameters")
    public Map<String, String> parametersSnapshot() { return snapshot(parameters); }
    @JsonIgnore
    public Map<String, String> getResolvedParameters() { return resolvedParameters; }
    @JsonProperty("resolvedParameters")
    public void setResolvedParameters(Map<String, String> resolvedParameters) { this.resolvedParameters = orderedMap(resolvedParameters); }
    @JsonProperty("resolvedParameters")
    public Map<String, String> resolvedParametersSnapshot() { return snapshot(resolvedParameters); }
    public void replaceDynamicReferenceDigests(Map<String, String> source) { replace(dynamicReferenceDigests, source); }
    @JsonProperty("dynamicReferenceDigests")
    public void setDynamicReferenceDigests(Map<String, String> dynamicReferenceDigests) {
        this.dynamicReferenceDigests = orderedMap(dynamicReferenceDigests);
    }
    @JsonProperty("dynamicReferenceDigests")
    public Map<String, String> dynamicReferenceDigestsSnapshot() { return snapshot(dynamicReferenceDigests); }
    /** The key of the stack's dynamic reference digests, made the first time one is needed. */
    @JsonProperty("dynamicReferenceKey")
    public synchronized String dynamicReferenceKey() {
        if (dynamicReferenceKey == null) {
            dynamicReferenceKey = UUID.randomUUID().toString();
        }
        return dynamicReferenceKey;
    }
    @JsonProperty("dynamicReferenceKey")
    public synchronized void setDynamicReferenceKey(String dynamicReferenceKey) {
        this.dynamicReferenceKey = dynamicReferenceKey;
    }
    @JsonIgnore
    public Map<String, String> getOutputs() { return outputs; }
    @JsonProperty("outputs")
    public void setOutputs(Map<String, String> outputs) { this.outputs = orderedMap(outputs); }
    @JsonProperty("outputs")
    public Map<String, String> outputsSnapshot() { return snapshot(outputs); }
    @JsonIgnore
    public Map<String, String> getExports() { return exports; }
    @JsonProperty("exports")
    public void setExports(Map<String, String> exports) { this.exports = orderedMap(exports); }
    @JsonProperty("exports")
    public Map<String, String> exportsSnapshot() { return snapshot(exports); }
    @JsonIgnore
    public Map<String, String> getOutputExportNames() { return outputExportNames; }
    @JsonProperty("outputExportNames")
    public void setOutputExportNames(Map<String, String> outputExportNames) { this.outputExportNames = orderedMap(outputExportNames); }
    @JsonProperty("outputExportNames")
    public Map<String, String> outputExportNamesSnapshot() { return snapshot(outputExportNames); }
    @JsonIgnore
    public Map<String, StackResource> getResources() { return resources; }
    @JsonProperty("resources")
    public void setResources(Map<String, StackResource> resources) { this.resources = orderedMap(resources); }
    @JsonProperty("resources")
    public Map<String, StackResource> resourcesSnapshot() { return snapshot(resources); }
    @JsonIgnore
    public List<StackEvent> getEvents() { return events; }
    @JsonProperty("events")
    public void setEvents(List<StackEvent> events) {
        this.events = new CopyOnWriteArrayList<>(events != null ? events : List.of());
    }
    /** The events in order; a copy-on-write list iterates a snapshot, so this is always consistent. */
    @JsonProperty("events")
    public List<StackEvent> eventsSnapshot() { return new ArrayList<>(events); }
    @JsonIgnore
    public Map<String, ChangeSet> getChangeSets() { return changeSets; }
    @JsonProperty("changeSets")
    public void setChangeSets(Map<String, ChangeSet> changeSets) { this.changeSets = orderedMap(changeSets); }
    @JsonProperty("changeSets")
    public Map<String, ChangeSet> changeSetsSnapshot() { return snapshot(changeSets); }
    @JsonIgnore
    public Map<String, String> getTags() { return tags; }
    @JsonProperty("tags")
    public void setTags(Map<String, String> tags) { this.tags = orderedMap(tags); }
    @JsonProperty("tags")
    public Map<String, String> tagsSnapshot() { return snapshot(tags); }

    /**
     * Replace a whole map as one step. {@code clear()} and {@code putAll()} are two separately
     * locked operations on a synchronized map, so a snapshot taken between them copies an empty
     * map: a DescribeStacks mid-update reporting no Outputs. Holding the map's monitor across the
     * pair makes the replace atomic to {@link #snapshot}, which takes the same monitor.
     */
    public void replaceParameters(Map<String, String> source) { replace(parameters, source); }
    public void replaceResolvedParameters(Map<String, String> source) { replace(resolvedParameters, source); }
    public void replaceOutputs(Map<String, String> source) { replace(outputs, source); }
    public void replaceExports(Map<String, String> source) { replace(exports, source); }
    public void replaceOutputExportNames(Map<String, String> source) { replace(outputExportNames, source); }
    public void replaceTags(Map<String, String> source) { replace(tags, source); }

    private static <V> void replace(Map<String, V> target, Map<String, V> source) {
        synchronized (target) {
            target.clear();
            target.putAll(source);
        }
    }

    private static <V> Map<String, V> orderedMap() {
        return Collections.synchronizedMap(new LinkedHashMap<>());
    }

    private static <V> Map<String, V> orderedMap(Map<String, V> source) {
        Map<String, V> map = orderedMap();
        if (source != null) {
            map.putAll(source);
        }
        return map;
    }

    /** A consistent, insertion-ordered copy; the map's monitor guards the walk (synchronizedMap contract). */
    private static <V> Map<String, V> snapshot(Map<String, V> map) {
        synchronized (map) {
            return new LinkedHashMap<>(map);
        }
    }
    /** What a failed create does, as {@code CreateStack}'s {@code OnFailure} names it; null means roll back. */
    public String getOnFailure() { return onFailure; }
    public void setOnFailure(String onFailure) { this.onFailure = onFailure; }

    public boolean isEnableTerminationProtection() { return enableTerminationProtection; }
    public void setEnableTerminationProtection(boolean enableTerminationProtection) { this.enableTerminationProtection = enableTerminationProtection; }
    public String getStackPolicyBody() { return stackPolicyBody; }
    public void setStackPolicyBody(String stackPolicyBody) { this.stackPolicyBody = stackPolicyBody; }

    /**
     * The permissions boundary a delegation registered for whoever created or last updated this
     * stack, or null for every other stack. A role this stack provisions carries it, the partner
     * guide limiting roles "created or managed through temporary access": provisioning runs after
     * the request that asked for it, so the cap has to travel with the stack to reach the role.
     */
    public String getDelegatedRoleBoundaryArn() { return delegatedRoleBoundaryArn; }
    public void setDelegatedRoleBoundaryArn(String delegatedRoleBoundaryArn) {
        this.delegatedRoleBoundaryArn = delegatedRoleBoundaryArn;
    }

    /**
     * The IAM user or role whose request started this stack's current or last operation, null for another caller:
     * CloudFormation acts for it ("By default, CloudFormation uses a temporary session that it generates from your user
     * credentials for stack operations"), and a resource that records who created it, an EKS cluster, names it. A
     * nested stack's is its parent's. Provisioning runs after the request, so it travels with the stack.
     */
    public String getCallerPrincipalArn() { return callerPrincipalArn; }
    public void setCallerPrincipalArn(String callerPrincipalArn) { this.callerPrincipalArn = callerPrincipalArn; }
    /**
     * The role CloudFormation assumes for this stack's operations, null for none: "CloudFormation uses this role for
     * all future operations on the stack ... If you don't specify a value, CloudFormation uses the role that was
     * previously associated with the stack" ({@code CreateStack}'s {@code RoleARN}).
     */
    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }
    /**
     * Who this stack's current or last operation makes its resource handlers' calls as, captured when it was requested:
     * its role, or its caller with none. Null where none was captured, for an operation no request asked for or one
     * read back from storage, whose calls are not decided. A nested stack's is its parent's.
     */
    @JsonIgnore
    public HandlerPrincipal getHandlerPrincipal() { return handlerPrincipal; }
    @JsonIgnore
    public void setHandlerPrincipal(HandlerPrincipal handlerPrincipal) { this.handlerPrincipal = handlerPrincipal; }
    public StackUpdateSnapshot getUpdateRollbackSnapshot() { return updateRollbackSnapshot; }
    public void setUpdateRollbackSnapshot(StackUpdateSnapshot updateRollbackSnapshot) { this.updateRollbackSnapshot = updateRollbackSnapshot; }
    public List<String> getUpdateRollbackResourceIds() { return updateRollbackResourceIds; }
    public void setUpdateRollbackResourceIds(List<String> updateRollbackResourceIds) { this.updateRollbackResourceIds = updateRollbackResourceIds; }
    public List<String> getPendingUpdateResourceIds() { return pendingUpdateResourceIds; }
    public void setPendingUpdateResourceIds(List<String> pendingUpdateResourceIds) { this.pendingUpdateResourceIds = pendingUpdateResourceIds; }
    /** Whether the last update was requested with {@code DisableRollback}, to pause in UPDATE_FAILED if it fails. */
    public boolean isRollbackDisabled() { return rollbackDisabled; }
    public void setRollbackDisabled(boolean rollbackDisabled) { this.rollbackDisabled = rollbackDisabled; }
    public List<String> getRetainResources() { return retainResources; }
    public void setRetainResources(List<String> retainResources) { this.retainResources = retainResources; }
}
