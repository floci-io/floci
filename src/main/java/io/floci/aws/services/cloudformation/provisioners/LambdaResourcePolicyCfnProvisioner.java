package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.lambda.LambdaArnUtils;
import io.floci.aws.services.lambda.LambdaService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions {@code AWS::Lambda::ResourcePolicy}, attaching a complete JSON resource-based policy
 * to a Lambda function, version, or alias.
 *
 * <p>{@code ResourceArn} is both create-only and the registry primary identifier, so {@code Ref}
 * returns the canonical target ARN. Replacing {@code ResourceArn} writes the policy on the new
 * target and leaves the displaced policy to {@link ReplacementCleanup}, which deletes it once the
 * stack update commits or deletes the new policy on rollback.
 *
 * <p>{@code PolicyDocument} updates in place by replacing the target's full resource-based policy.
 * Creating a resource policy on a function that already carries statements (such as retained
 * {@code AWS::Lambda::Permission} statements during a migration) overwrites those statements,
 * matching AWS. What a write overwrote is kept so a rollback puts it back rather than deleting it:
 * an in-place update or a replacement keeps it for {@link #rollbackUpdate}, and a create keeps it
 * in {@link CfnRollback#CREATE_UNDO_SNAPSHOT_ATTR} until the stack operation commits, so deleting
 * the resource as the rollback of its create restores the retained grants.
 *
 * <p>Statements keep the target they are attached to in their {@code Resource}, so a statement
 * must name the target (an unqualified function also takes {@code *} and {@code <function>:*}),
 * and {@code NotResource} is refused. AWS stores the policy on the target itself and does not need
 * either restriction.
 *
 * <p>The schema declares no read-only properties, so there is nothing for {@code Fn::GetAtt}.
 */
@ApplicationScoped
public class LambdaResourcePolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::Lambda::ResourcePolicy";
    private static final String SNAPSHOT = CfnRollback.LAMBDA_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR;
    private static final String CREATE_UNDO = CfnRollback.CREATE_UNDO_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final LambdaService lambdaService;

    @Inject
    public LambdaResourcePolicyCfnProvisioner(LambdaService lambdaService) {
        this.lambdaService = lambdaService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        resource.getAttributes().remove(SNAPSHOT);
        resource.getAttributes().remove(CREATE_UNDO);
        JsonNode resolved = CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        String resourceArn = JsonNodes.asText(resolved.path("ResourceArn"));
        String policyDocument = ctx.engine().resolveJsonAttributeStrict(props.path("PolicyDocument"));
        if (policyDocument == null || policyDocument.isBlank()) {
            throw CfnPropertyTypes.modelValidation("#: required key [PolicyDocument] not found");
        }
        String region = ctx.region();
        if (ctx.isUpdate() && namesTheSameTarget(ctx.priorPhysicalId(), resourceArn)) {
            PropertyChanges changes = ctx.changes(TYPE, props);
            String priorPolicy = readCurrentPolicy(region, ctx.priorPhysicalId());
            // The stored form (GetPolicy adds an Id and fills each Resource) rarely equals the template
            // text, so this mostly rewrites; the write is idempotent, and an intrinsic can resolve to a
            // new value with no template change.
            if (!changes.added().isEmpty() || !changes.changed().isEmpty() || !changes.dropped().isEmpty()
                    || !Objects.equals(priorPolicy, policyDocument)) {
                lambdaService.putResourcePolicy(region, resourceArn, policyDocument);
                saveSnapshot(resource, SNAPSHOT, region, ctx.priorPhysicalId(), priorPolicy);
            }
            resource.setPhysicalId(ctx.priorPhysicalId());
        } else {
            String priorDestinationPolicy = readCurrentPolicy(region, resourceArn);
            String canonicalArn = lambdaService.putResourcePolicy(region, resourceArn, policyDocument);
            if (priorDestinationPolicy != null) {
                saveSnapshot(resource, ctx.isUpdate() ? SNAPSHOT : CREATE_UNDO, region, canonicalArn,
                        priorDestinationPolicy);
            }
            resource.setPhysicalId(canonicalArn);
        }
    }

    /** Deleting a create the stack is rolling back puts back the policy that create overwrote. */
    @Override
    public void delete(StackResource resource, String region) {
        JsonNode undo = CfnRollback.updateSnapshot(resource, CREATE_UNDO);
        if (undo != null && Objects.equals(resource.getPhysicalId(), JsonNodes.asText(undo.path("resourceArn")))) {
            lambdaService.putResourcePolicy(JsonNodes.asText(undo.path("region")), resource.getPhysicalId(),
                    JsonNodes.asText(undo.path("policy")));
            resource.getAttributes().remove(CREATE_UNDO);
            return;
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        UpdateCleanupResult replaced = ReplacementCleanup.complete(resource, this::delete);
        if (replaced.applicable()) {
            resource.getAttributes().remove(SNAPSHOT);
            return replaced;
        }
        if (resource.getAttributes().containsKey(SNAPSHOT)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return replaced;
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(SNAPSHOT);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource,
                (type, id, reg) -> revertReplacedPolicy(resource, type, id, reg))) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return true;
        }
        String region = JsonNodes.asText(snapshot.path("region"));
        String targetArn = JsonNodes.asText(snapshot.path("resourceArn"));
        JsonNode priorPolicyNode = snapshot.path("policy");
        if (priorPolicyNode.isMissingNode() || priorPolicyNode.isNull()) {
            CfnDeletes.safeDelete("Lambda resource policy", targetArn,
                    () -> lambdaService.deleteResourcePolicy(region, targetArn), "ResourceNotFoundException");
        } else {
            lambdaService.putResourcePolicy(region, targetArn, JsonNodes.asText(priorPolicyNode));
        }
        resource.getAttributes().remove(SNAPSHOT);
        return true;
    }

    private void revertReplacedPolicy(StackResource resource, String resourceType, String physicalId, String region) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot != null && physicalId.equals(JsonNodes.asText(snapshot.path("resourceArn")))) {
            JsonNode priorPolicyNode = snapshot.path("policy");
            if (!priorPolicyNode.isMissingNode() && !priorPolicyNode.isNull()) {
                lambdaService.putResourcePolicy(region, physicalId, JsonNodes.asText(priorPolicyNode));
                resource.getAttributes().remove(SNAPSHOT);
                return;
            }
        }
        delete(resourceType, physicalId, region);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (physicalId == null || physicalId.isBlank()) {
            return;
        }
        CfnDeletes.safeDelete("Lambda resource policy", physicalId,
                () -> lambdaService.deleteResourcePolicy(region, physicalId), "ResourceNotFoundException");
    }

    /**
     * Whether the prior physical id addresses the same function and qualifier as {@code resourceArn}.
     * Treating an equivalent reference (such as a short name and a full ARN for the same function) as
     * a replacement would cause replacement cleanup to delete the policy that the update just wrote.
     */
    private static boolean namesTheSameTarget(String priorPhysicalId, String resourceArn) {
        if (priorPhysicalId == null || resourceArn == null) {
            return false;
        }
        if (priorPhysicalId.equals(resourceArn)) {
            return true;
        }
        try {
            LambdaArnUtils.ResolvedFunctionRef prior = LambdaArnUtils.resolve(priorPhysicalId);
            LambdaArnUtils.ResolvedFunctionRef current = LambdaArnUtils.resolve(resourceArn);
            return prior.name().equals(current.name())
                    && Objects.equals(prior.qualifier(), current.qualifier())
                    && (prior.account() == null || current.account() == null
                        || prior.account().equals(current.account()))
                    && (prior.region() == null || current.region() == null
                        || prior.region().equals(current.region()));
        } catch (AwsException ignored) {
            // A prior id from an earlier dispatcher stub is not a function ARN; treat it as a replacement.
            return false;
        }
    }

    private String readCurrentPolicy(String region, String targetArn) {
        try {
            Map<String, Object> data = lambdaService.getPolicy(region, targetArn, null);
            Object policy = data == null ? null : data.get("policy");
            return policy == null ? null : MAPPER.writeValueAsString(policy);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw e;
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize Lambda resource policy snapshot", e);
        }
    }

    private static void saveSnapshot(StackResource resource, String attribute, String region, String targetArn,
                                     String priorPolicy) {
        ObjectNode snapshot = MAPPER.createObjectNode()
                .put("region", region)
                .put("resourceArn", targetArn);
        if (priorPolicy == null) {
            snapshot.putNull("policy");
        } else {
            snapshot.put("policy", priorPolicy);
        }
        resource.getAttributes().put(attribute, snapshot.toString());
    }
}
