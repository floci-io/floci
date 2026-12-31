package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.iot.IotService;
import io.floci.aws.services.iot.model.IotPolicy;
import io.floci.aws.services.iot.model.IotTopicRule;
import io.floci.aws.services.iot.model.Thing;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Provisions IoT Core things, policies, and topic rules. The resource name is the physical id.
 * A replacement leaves the prior entity in place until the stack update commits. If the update
 * rolls back, the prior entity is restored as the stack resource and any newly created replacement is deleted.
 */
@ApplicationScoped
public class IotCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IotCfnProvisioner.class);
    private static final String NOT_FOUND = "ResourceNotFoundException";
    private static final String THING = "AWS::IoT::Thing";
    private static final String POLICY = "AWS::IoT::Policy";
    private static final String TOPIC_RULE = "AWS::IoT::TopicRule";
    private static final int NAME_MAX_LENGTH = 128;

    private final IotService iotService;

    public IotCfnProvisioner(IotService iotService) {
        this.iotService = iotService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(THING, POLICY, TOPIC_RULE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        ProvisionResult result = switch (r.getResourceType()) {
            case THING -> provisionThing(r, props, ctx);
            case POLICY -> provisionPolicy(r, props, ctx);
            case TOPIC_RULE -> provisionTopicRule(r, props, ctx);
            default -> throw new IllegalStateException("IotCfnProvisioner cannot handle " + r.getResourceType());
        };
        ReplacementCleanup.record(r, ctx, attributesBefore, result.replaces(), result.replacementCreated());
    }

    private record ProvisionResult(boolean replaces, boolean replacementCreated) { }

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
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        switch (resourceType) {
            case THING -> CfnDeletes.safeDelete("thing", physicalId,
                    () -> iotService.deleteThing(physicalId, region), NOT_FOUND);
            case POLICY -> CfnDeletes.safeDelete("policy", physicalId,
                    () -> detachAndDeletePolicy(physicalId, region), NOT_FOUND);
            case TOPIC_RULE -> CfnDeletes.safeDelete("topic rule", physicalId,
                    () -> iotService.deleteTopicRule(physicalId, region), NOT_FOUND);
            default -> throw new IllegalStateException("IotCfnProvisioner cannot handle " + resourceType);
        }
    }

    /**
     * {@code AttributePayload.Attributes} is the whole desired attribute set: an update replaces the
     * stored attributes rather than merging into them, as the CloudFormation handler does.
     */
    private ProvisionResult provisionThing(StackResource r, JsonNode props, ProvisionContext ctx) {
        NamedChange change = ctx.changes(THING, props, ctx.resolveOptional(props, "ThingName"),
                r.getLogicalId(), NAME_MAX_LENGTH, false, UnaryOperator.identity());
        String name = change.name();
        Map<String, String> attributes = thingAttributes(props, ctx);
        String region = ctx.region();
        boolean sameThing = ctx.isUpdate() && !change.replaces();
        Thing thing;
        boolean replacementCreated = false;
        if (sameThing) {
            thing = iotService.updateThing(name, attributes, null, region);
        } else {
            replacementCreated = !thingExists(name, region);
            thing = iotService.createThing(name, attributes, region);
        }
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", thing.getThingArn());
        r.getAttributes().put("Id", thing.getThingId());
        return new ProvisionResult(change.replaces(), replacementCreated);
    }

    private boolean thingExists(String name, String region) {
        try {
            return iotService.describeThing(name, region) != null;
        } catch (AwsException e) {
            if (NOT_FOUND.equals(e.getErrorCode())) {
                return false;
            }
            throw e;
        }
    }

    /**
     * A changed document becomes a new default version, as the CloudFormation handler does; the
     * document is compared as the string the policy stores, which is what this provisioner wrote
     * on the previous execution. {@code Id} is the policy name, as on AWS.
     */
    private ProvisionResult provisionPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        NamedChange change = ctx.changes(POLICY, props, ctx.resolveOptional(props, "PolicyName"),
                r.getLogicalId(), NAME_MAX_LENGTH, false, UnaryOperator.identity());
        String name = change.name();
        String document = props == null ? null : ctx.engine().resolveJsonAttribute(props.path("PolicyDocument"));
        if (document == null || document.isBlank()) {
            throw new IllegalArgumentException(POLICY + " requires PolicyDocument");
        }
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String region = ctx.region();
        if (ctx.isUpdate() && !change.replaces()) {
            IotPolicy policy = iotService.getPolicy(name, region);
            if (!document.equals(policy.getPolicyDocument())) {
                createDefaultVersion(name, document, region);
            }
            reconcileTags(policy.getPolicyArn(), tags);
            recordPolicy(r, name, policy.getPolicyArn());
            return new ProvisionResult(false, false);
        }
        IotPolicy policy = iotService.createPolicy(name, document, region);
        recordPolicy(r, name, policy.getPolicyArn());
        finishCreate(r, ctx, () -> applyTags(policy.getPolicyArn(), tags));
        return new ProvisionResult(change.replaces(), true);
    }

    /**
     * A policy holds at most five versions. When the service refuses a sixth, this does what the
     * AWS handler does: the oldest version goes, in one step on the service's side, and the new one
     * is created again. Unlike that handler it tries more than once, because a version created by
     * another client between the delete and the retry would otherwise fail the stack update; it
     * gives up after as many attempts as a policy has versions.
     */
    private void createDefaultVersion(String name, String document, String region) {
        for (int attempt = 1; ; attempt++) {
            try {
                iotService.createPolicyVersion(name, document, true, region);
                return;
            } catch (AwsException e) {
                if (!"VersionsLimitExceededException".equals(e.getErrorCode())
                        || attempt >= IotService.MAX_POLICY_VERSIONS) {
                    throw e;
                }
                LOG.debugv("Policy {0} is at its version limit, deleting the oldest version before the new default: {1}",
                        name, e.getMessage());
            }
            iotService.makeRoomForPolicyVersion(name, region);
        }
    }

    /**
     * The template payload is handed to the service in the IoT API's own shape: the same members
     * with a lowercase first letter, all the way down into the actions. A generated name keeps only
     * the characters a rule name allows, since AWS rejects the hyphens
     * {@link ProvisionContext#generatePhysicalName} emits.
     */
    private ProvisionResult provisionTopicRule(StackResource r, JsonNode props, ProvisionContext ctx) {
        String explicitName = ctx.resolveOptional(props, "RuleName");
        UnaryOperator<String> normalizeName = explicitName == null || explicitName.isBlank()
                ? name -> name.replaceAll("[^A-Za-z0-9_]", "") : UnaryOperator.identity();
        NamedChange change = ctx.changes(TOPIC_RULE, props, explicitName, r.getLogicalId(), NAME_MAX_LENGTH,
                false, normalizeName);
        String name = change.name();
        if (props == null || !props.hasNonNull("TopicRulePayload")) {
            throw new IllegalArgumentException(TOPIC_RULE + " requires TopicRulePayload");
        }
        JsonNode payload = ApiShapeConverter.convert(ctx.engine().resolveNode(props.get("TopicRulePayload")),
                ApiShapeConverter.OMIT_NULL_PROPERTIES);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        String region = ctx.region();
        if (ctx.isUpdate() && !change.replaces()) {
            IotTopicRule rule = iotService.replaceTopicRule(name, payload, region);
            reconcileTags(rule.getRuleArn(), tags);
            recordTopicRule(r, name, rule.getRuleArn());
            return new ProvisionResult(false, false);
        }
        IotTopicRule rule = iotService.createTopicRule(name, payload, region);
        recordTopicRule(r, name, rule.getRuleArn());
        finishCreate(r, ctx, () -> applyTags(rule.getRuleArn(), tags));
        return new ProvisionResult(change.replaces(), true);
    }

    /**
     * The service refuses to delete a policy that is still attached to a principal, and on AWS the
     * stack would fail with a DeleteConflictException. Here the stack that created the policy also
     * takes its attachments with it, so a local teardown never gets stuck on a device that was
     * connected while the stack existed.
     */
    private void detachAndDeletePolicy(String policyName, String region) {
        for (String target : iotService.listTargetsForPolicy(policyName, region)) {
            iotService.detachPolicy(policyName, target, region);
        }
        iotService.deletePolicy(policyName, region);
    }

    private static void recordPolicy(StackResource r, String name, String arn) {
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("Id", name);
    }

    private static void recordTopicRule(StackResource r, String name, String arn) {
        r.setPhysicalId(name);
        r.getAttributes().put("Arn", arn);
    }

    private static Map<String, String> thingAttributes(JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributes = new LinkedHashMap<>();
        if (props == null || !props.has("AttributePayload")) {
            return attributes;
        }
        JsonNode resolved = ctx.engine().resolveNode(props.get("AttributePayload"));
        JsonNode values = resolved == null ? null : resolved.path("Attributes");
        if (values != null && values.isObject()) {
            values.properties().iterator().forEachRemaining(field ->
                    attributes.put(field.getKey(), ctx.engine().resolve(field.getValue())));
        }
        return attributes;
    }

    /**
     * Runs the calls that follow a create with the resource marked as owned by this stack, so a
     * failure among them still lets the create rollback delete the entity that now exists. When the
     * create was a replacement, the entity is removed here instead: CloudFormationService restores
     * the prior StackResource and never learns the new name, so nothing else would.
     */
    private void finishCreate(StackResource r, ProvisionContext ctx, Runnable finish) {
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        try {
            finish.run();
        } catch (RuntimeException failure) {
            if (ctx.isUpdate()) {
                unwindReplacement(r, ctx.region(), failure);
            }
            throw failure;
        }
        r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
    }

    private void unwindReplacement(StackResource r, String region, RuntimeException failure) {
        try {
            delete(r.getResourceType(), r.getPhysicalId(), region);
            r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
        } catch (RuntimeException cleanupFailure) {
            failure.addSuppressed(cleanupFailure);
            String reason = "Could not remove " + r.getPhysicalId() + ", the replacement created for "
                    + r.getLogicalId() + " by a failed update: " + cleanupFailure.getMessage();
            LOG.warn(reason);
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    private void applyTags(String arn, Map<String, String> tags) {
        if (!tags.isEmpty()) {
            iotService.tagResource(arn, tags);
        }
    }

    private void reconcileTags(String arn, Map<String, String> desired) {
        List<String> stale = ProvisionContext.staleTagKeys(iotService.listTagsForResource(arn), desired);
        if (!stale.isEmpty()) {
            iotService.untagResource(arn, stale);
        }
        applyTags(arn, desired);
    }
}
