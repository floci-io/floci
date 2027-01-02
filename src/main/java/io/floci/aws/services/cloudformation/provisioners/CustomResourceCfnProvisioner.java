package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.CustomResourceResponseStore;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.core.docker.ContainerReachableEndpoint;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Provisions {@code AWS::CloudFormation::CustomResource} and every {@code Custom::*} type, moved out
 * of the former CloudFormation monolith.
 *
 * <p>A custom resource is backed by a Lambda named by its {@code ServiceToken}. CloudFormation
 * invokes that Lambda with a request event and the Lambda PUTs its result to the event's
 * {@code ResponseURL} (it does NOT return it). Floci points {@code ResponseURL} at
 * {@code CfnResponseController} and, because the invoke is synchronous, reads the captured response
 * as soon as the handler returns. Pattern 1 only: single-Lambda synchronous handlers (e.g. CDK
 * BucketDeployment). The async Provider framework (onEvent/isComplete polling) is not emulated.
 *
 * <p>The {@code Custom::*} prefix is not enumerable, so it is not listed in {@link #resourceTypes()};
 * {@link CloudFormationResourceRegistry#forType} routes any unmatched {@code Custom::} type here.
 */
@ApplicationScoped
public class CustomResourceCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(CustomResourceCfnProvisioner.class);

    /** Reserved attribute keys used to carry custom-resource state to the later Delete invocation. */
    private static final String CR_SERVICE_TOKEN_ATTR = "__FlociServiceToken";
    private static final String CR_PROPERTIES_ATTR = "__FlociResourceProperties";
    private static final String CR_STACK_ID_ATTR = "__FlociStackId";
    /** Prefix of every attribute Floci keeps for itself; the others are the handler's {@code Data}. */
    private static final String RESERVED_ATTR_PREFIX = "__Floci";
    /**
     * How long to wait for the Lambda's ResponseURL callback after the synchronous invoke returns.
     * The invoke already blocks until the handler finishes, so this only covers a PUT that lands
     * fractionally after the container returns control.
     */
    private static final Duration CR_RESPONSE_TIMEOUT = Duration.ofSeconds(10);

    private final LambdaService lambdaService;
    private final ObjectMapper objectMapper;
    private final CustomResourceResponseStore customResourceResponseStore;
    private final ContainerReachableEndpoint reachableEndpoint;

    @Inject
    public CustomResourceCfnProvisioner(LambdaService lambdaService, ObjectMapper objectMapper,
                                        CustomResourceResponseStore customResourceResponseStore,
                                        ContainerReachableEndpoint reachableEndpoint) {
        this.lambdaService = lambdaService;
        this.objectMapper = objectMapper;
        this.customResourceResponseStore = customResourceResponseStore;
        this.reachableEndpoint = reachableEndpoint;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::CloudFormation::CustomResource");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        if (props == null || !props.has("ServiceToken")) {
            throw new AwsException("ValidationError",
                    "Custom resource " + r.getLogicalId() + " is missing ServiceToken", 400);
        }
        String serviceToken = engine.resolve(props.get("ServiceToken"));
        if (serviceToken == null || serviceToken.isBlank()) {
            throw new AwsException("ValidationError",
                    "Custom resource " + r.getLogicalId() + " has an unresolved ServiceToken", 400);
        }

        // Resolve intrinsics to concrete values. CloudFormation keeps ServiceToken inside
        // ResourceProperties (and also surfaces it at the top level of the event), so we leave it
        // in place here. CloudFormation stringifies every scalar in ResourceProperties
        // (true -> "true", 5 -> "5") while preserving list/map structure; handlers (e.g. CDK's)
        // rely on this and call String methods on the values, so we must match it.
        JsonNode resolvedProps = engine.resolveNode(props);
        ObjectNode resolved = resolvedProps.isObject()
                ? ((ObjectNode) resolvedProps).deepCopy()
                : objectMapper.createObjectNode();
        ObjectNode resourceProperties = (ObjectNode) stringifyScalars(resolved);

        boolean isUpdate = r.getPhysicalId() != null;
        String requestType = isUpdate ? "Update" : "Create";
        String priorPhysicalId = isUpdate ? r.getPhysicalId() : null;

        // On Update, CloudFormation includes the previous ResourceProperties so the handler can diff.
        // The prior values were stashed at the last create/update; read them before we overwrite below.
        ObjectNode oldResourceProperties = isUpdate ? readStashedProperties(r) : null;

        // CloudFormation invokes a custom resource's Update handler only when its resolved
        // properties changed (UserGuide/template-custom-resources-sns.md: "During a stack update,
        // if no changes are made to a custom resource, CloudFormation will not send any requests
        // to it."). Replaying every custom resource during an unrelated stack update can repeat
        // non-idempotent side effects. The prior resolved properties are already stashed on the
        // resource, so an exact match is a safe no-op that preserves physical ID and attributes.
        if (oldResourceProperties != null && oldResourceProperties.equals(resourceProperties)) {
            return;
        }

        // CloudFormation fails this update before sending anything, so no handler owes a rollback.
        String priorServiceToken = isUpdate ? r.getAttributes().get(CR_SERVICE_TOKEN_ATTR) : null;
        if (priorServiceToken != null && !priorServiceToken.equals(serviceToken)) {
            throw new AwsException("ValidationError", "Modifying service token is not allowed.", 400);
        }

        String stackId = stackIdOrMinted(engine.stackId(), region, ctx.accountId(), ctx.stackName());
        // Kept before the handler runs, so the rollback of a failed Update sends the same stack id.
        r.getAttributes().put(CR_STACK_ID_ATTR, stackId);
        // A resource stashed without its properties has none to roll back to.
        if (oldResourceProperties != null) {
            snapshotBeforeUpdate(r, oldResourceProperties, resourceProperties, region);
        }
        JsonNode response = invokeCustomResourceHandler(serviceToken, requestType, r.getLogicalId(),
                r.getResourceType(), priorPhysicalId, resourceProperties, oldResourceProperties,
                region, stackId);
        requireSuccess(response);

        String returnedPhysicalId = JsonNodes.asText(response.path("PhysicalResourceId"), null);
        if (returnedPhysicalId != null && !returnedPhysicalId.isBlank()) {
            r.setPhysicalId(returnedPhysicalId);
        } else if (priorPhysicalId != null) {
            r.setPhysicalId(priorPhysicalId);
        } else {
            r.setPhysicalId(r.getLogicalId() + "-" + UUID.randomUUID().toString().substring(0, 12));
        }

        // Data.* become Fn::GetAtt attributes on the custom resource.
        putData(r, response.path("Data"));

        // Stash what a later Delete invocation needs (delete() only gets the StackResource).
        r.getAttributes().put(CR_SERVICE_TOKEN_ATTR, serviceToken);
        r.getAttributes().put(CR_PROPERTIES_ATTR, resourceProperties.toString());
    }

    @Override
    public void delete(StackResource r, String region) {
        ObjectNode stashed = readStashedProperties(r);
        deleteWith(r, stashed != null ? stashed : objectMapper.createObjectNode(), region);
    }

    private void deleteWith(StackResource r, ObjectNode resourceProperties, String region) {
        String serviceToken = r.getAttributes().get(CR_SERVICE_TOKEN_ATTR);
        if (serviceToken == null || serviceToken.isBlank()) {
            LOG.debugv("Custom resource {0} has no stored ServiceToken; skipping Delete", r.getLogicalId());
            return;
        }
        try {
            JsonNode response = invokeDelete(r, r.getPhysicalId(), resourceProperties, region);
            if (!"SUCCESS".equals(JsonNodes.asText(response.path("Status"), "FAILED"))) {
                LOG.warnv("Custom resource {0} Delete reported FAILED: {1}",
                        r.getLogicalId(), JsonNodes.asText(response.path("Reason"), "(no reason given)"));
            }
        } catch (Exception e) {
            // Best-effort, consistent with the rest of the delete path.
            LOG.debugv("Custom resource {0} Delete invocation failed: {1}", r.getLogicalId(), e.getMessage());
        }
    }

    private JsonNode invokeDelete(StackResource r, String physicalId, ObjectNode resourceProperties, String region) {
        String serviceToken = r.getAttributes().get(CR_SERVICE_TOKEN_ATTR);
        // A resource stashed before the stack id was recorded has none, and delete() has no stack.
        String stackId = stackIdOrMinted(r.getAttributes().get(CR_STACK_ID_ATTR), region,
                accountFromArn(serviceToken), "");
        return invokeCustomResourceHandler(serviceToken, "Delete", r.getLogicalId(), r.getResourceType(),
                physicalId, resourceProperties, null, region, stackId);
    }

    /** An update whose handler answered a new PhysicalResourceId replaced the resource. */
    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return replacedPhysicalId(resource) != null;
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return "Retain".equals(resource.getUpdateReplacePolicy()) ? null : replacedPhysicalId(resource);
    }

    /**
     * Sends the id a committed update replaced a Delete with the properties it had, as CloudFormation
     * does in UPDATE_COMPLETE_CLEANUP_IN_PROGRESS. One attempt per call: the count lives on the
     * snapshot, and a handler that keeps failing leaves the update committed.
     */
    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return UpdateCleanupResult.notApplicable();
        }
        String replacedId = updateCleanupPhysicalId(resource);
        if (replacedId == null) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        try {
            requireSuccess(invokeDelete(resource, replacedId, (ObjectNode) snapshot.get("properties"),
                    JsonNodes.asText(snapshot.path("region"))));
            return new UpdateCleanupResult(true, true, replacedId, 0, null);
        } catch (AwsException e) {
            int attempts = JsonNodes.asInt(snapshot.path("cleanupAttempts"), 0) + 1;
            ((ObjectNode) snapshot).put("cleanupAttempts", attempts);
            resource.getAttributes().put(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            return new UpdateCleanupResult(true, false, replacedId, attempts, e.getMessage());
        }
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
    }

    /** The physical id the update replaced, or null when there is no update or it kept its id. */
    private static String replacedPhysicalId(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        String priorPhysicalId = snapshot == null ? null : CfnRollback.snapshotText(snapshot, "physicalId");
        return priorPhysicalId == null || priorPhysicalId.equals(resource.getPhysicalId()) ? null : priorPhysicalId;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return rollbackUpdate(resource, event -> { });
    }

    /**
     * An Update that reached the handler and then failed keeps its copy for {@link #rollbackUpdate},
     * because CloudFormation sends that handler the old properties back too.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
    }

    /**
     * Undoes an update that reached the handler, as CloudFormation does, whether the handler applied
     * it or failed it. An update that replaced the resource gets a Delete for the replacement, and
     * the resource points back at the one it displaced. One that kept the physical id gets a second
     * Update carrying the old properties, with the attempted ones as OldResourceProperties. A
     * handler that fails that Update fails the rollback, and the snapshot stays for another attempt.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource, Consumer<StackEvent> progress) {
        String raw = resource.getAttributes().get(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return true;
        }
        JsonNode snapshot;
        try {
            snapshot = objectMapper.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the custom resource update snapshot for "
                    + resource.getLogicalId(), e);
        }
        String priorPhysicalId = JsonNodes.asText(snapshot.path("physicalId"));
        ObjectNode oldProperties = (ObjectNode) snapshot.get("properties");
        ObjectNode attemptedProperties = (ObjectNode) snapshot.get("attempted");
        String region = JsonNodes.asText(snapshot.path("region"));
        String currentPhysicalId = resource.getPhysicalId();
        // CloudFormation holds the rollback target as the resource's properties even when the handler
        // fails it: a later Delete, or the next update's OldResourceProperties, carries them.
        resource.getAttributes().put(CR_PROPERTIES_ATTR, oldProperties.toString());
        if (!priorPhysicalId.equals(currentPhysicalId)) {
            deleteWith(resource, attemptedProperties, region);
            resource.setPhysicalId(priorPhysicalId);
            replaceData(resource, snapshot.path("attributes"));
        } else {
            ProvisionContext.report(progress, currentPhysicalId, "UPDATE_IN_PROGRESS", null);
            String serviceToken = resource.getAttributes().get(CR_SERVICE_TOKEN_ATTR);
            String stackId = stackIdOrMinted(resource.getAttributes().get(CR_STACK_ID_ATTR), region,
                    accountFromArn(serviceToken), "");
            JsonNode response = invokeCustomResourceHandler(serviceToken, "Update", resource.getLogicalId(),
                    resource.getResourceType(), currentPhysicalId, oldProperties, attemptedProperties,
                    region, stackId);
            requireSuccess(response);
            String returnedPhysicalId = JsonNodes.asText(response.path("PhysicalResourceId"), null);
            if (returnedPhysicalId != null && !returnedPhysicalId.isBlank()
                    && !returnedPhysicalId.equals(currentPhysicalId)) {
                // Floci has no rollback cleanup phase, so the id the rollback displaced goes now.
                deleteWith(resource, attemptedProperties, region);
                resource.setPhysicalId(returnedPhysicalId);
            }
            replaceData(resource, response.path("Data"));
        }
        resource.getAttributes().remove(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    /**
     * Keeps what the resource has before an Update reaches its handler, so {@link #rollbackUpdate}
     * can send the old properties back: the physical id, the old and the attempted properties, the
     * region and the {@code Data} attributes.
     */
    private void snapshotBeforeUpdate(StackResource r, ObjectNode oldResourceProperties,
                                      ObjectNode attemptedProperties, String region) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.put("physicalId", r.getPhysicalId());
        snapshot.set("properties", oldResourceProperties);
        snapshot.set("attempted", attemptedProperties);
        snapshot.put("region", region);
        ObjectNode attributes = snapshot.putObject("attributes");
        r.getAttributes().forEach((key, value) -> {
            if (!key.startsWith(RESERVED_ATTR_PREFIX)) {
                attributes.put(key, value);
            }
        });
        r.getAttributes().put(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private static void requireSuccess(JsonNode response) {
        if (!"SUCCESS".equals(JsonNodes.asText(response.path("Status"), "FAILED"))) {
            throw new AwsException("CustomResourceFailed",
                    "Custom resource handler reported FAILED: "
                            + JsonNodes.asText(response.path("Reason"), "(no reason given)"), 400);
        }
    }

    private static void putData(StackResource r, JsonNode data) {
        if (data.isObject()) {
            data.properties().iterator().forEachRemaining(e -> {
                if (!e.getKey().startsWith(RESERVED_ATTR_PREFIX)) {
                    r.getAttributes().put(e.getKey(), nodeToAttributeValue(e.getValue()));
                }
            });
        }
    }

    private static void replaceData(StackResource r, JsonNode data) {
        r.getAttributes().keySet().removeIf(key -> !key.startsWith(RESERVED_ATTR_PREFIX));
        putData(r, data);
    }

    // Reads the ResourceProperties stashed at the last create/update (CR_PROPERTIES_ATTR).
    // Returns null when nothing is stashed or it cannot be parsed.
    private ObjectNode readStashedProperties(StackResource r) {
        String stored = r.getAttributes().get(CR_PROPERTIES_ATTR);
        if (stored == null) {
            return null;
        }
        try {
            JsonNode parsed = objectMapper.readTree(stored);
            return parsed.isObject() ? (ObjectNode) parsed : null;
        } catch (Exception e) {
            LOG.debugv("Could not parse stored properties for custom resource {0}: {1}",
                    r.getLogicalId(), e.getMessage());
            return null;
        }
    }

    private JsonNode invokeCustomResourceHandler(String serviceToken, String requestType, String logicalId,
                                                 String resourceType, String physicalId,
                                                 ObjectNode resourceProperties, ObjectNode oldResourceProperties,
                                                 String region, String stackId) {
        String token = customResourceResponseStore.register();
        try {
            ObjectNode event = objectMapper.createObjectNode();
            event.put("RequestType", requestType);
            // AWS hands a handler a presigned Amazon S3 URL (CloudFormation User Guide, custom resource request and
            // response reference, ResponseURL), so one that PUTs with Node's https module, as AWS's own cfn-response
            // does, refuses an http URL. Launched containers trust Floci's CA, so https works where the certificate
            // names the host.
            event.put("ResponseURL", reachableEndpoint.preferHttpsBaseUrl() + "/cfn-response/" + token);
            event.put("StackId", stackId);
            event.put("RequestId", UUID.randomUUID().toString());
            event.put("ResourceType", resourceType);
            event.put("LogicalResourceId", logicalId);
            if (physicalId != null) {
                event.put("PhysicalResourceId", physicalId);
            }
            event.put("ServiceToken", serviceToken);
            event.set("ResourceProperties", resourceProperties);
            if (oldResourceProperties != null) {
                event.set("OldResourceProperties", oldResourceProperties);
            }

            byte[] payload = objectMapper.writeValueAsBytes(event);
            InvokeResult result = lambdaService.invoke(region, serviceToken, payload,
                    InvocationType.RequestResponse);
            if (result.getFunctionError() != null) {
                String body = result.getPayload() != null
                        ? new String(result.getPayload(), StandardCharsets.UTF_8) : "";
                throw new AwsException("CustomResourceFailed",
                        "Custom resource handler errored (" + result.getFunctionError() + "): " + body, 400);
            }

            return customResourceResponseStore.await(token, CR_RESPONSE_TIMEOUT, serviceToken, region);
        } catch (AwsException e) {
            throw e;
        } catch (TimeoutException e) {
            throw new AwsException("CustomResourceTimeout",
                    "Timed out waiting for custom resource " + logicalId
                            + " to PUT its response to ResponseURL: " + e.getMessage(), 504);
        } catch (Exception e) {
            throw new AwsException("CustomResourceFailed",
                    "Failed to invoke custom resource " + logicalId + ": " + e.getMessage(), 500);
        }
    }

    private static String nodeToAttributeValue(JsonNode node) {
        if (node == null || node.isNull()) {
            return "";
        }
        return node.isValueNode() ? JsonNodes.asText(node) : node.toString();
    }

    /**
     * Mirrors CloudFormation's stringification of custom-resource ResourceProperties: every scalar
     * (boolean, number, text) becomes a string, while object and array structure is preserved.
     * Null is left as-is.
     */
    private JsonNode stringifyScalars(JsonNode node) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode out = objectMapper.createObjectNode();
            node.properties().iterator().forEachRemaining(e -> out.set(e.getKey(), stringifyScalars(e.getValue())));
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = objectMapper.createArrayNode();
            node.forEach(e -> out.add(stringifyScalars(e)));
            return out;
        }
        return objectMapper.getNodeFactory().textNode(JsonNodes.asText(node));
    }

    /**
     * The {@code StackId} a request carries: the id of the stack that contains the resource, the
     * value {@code Ref AWS::StackId} returns. A resource with no stack ARN, one provisioned through
     * Cloud Control or one stashed before the id was recorded, gets one minted in its place.
     */
    private static String stackIdOrMinted(String stackId, String region, String accountId, String stackName) {
        if (AwsArnUtils.isArn(stackId)) {
            return stackId;
        }
        return AwsArnUtils.Arn.of("cloudformation", region, accountId, "stack/"
                + (stackName == null ? "" : stackName) + "/" + UUID.randomUUID()).toString();
    }

    private static String accountFromArn(String arn) {
        String account = AwsArnUtils.accountOrDefault(arn, "000000000000");
        return account.matches("\\d{12}") ? account : "000000000000";
    }
}
