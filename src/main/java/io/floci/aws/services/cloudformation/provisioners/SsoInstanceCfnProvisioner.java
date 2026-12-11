package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for IAM Identity Center: {@code AWS::SSO::Instance}, an account
 * instance created through SSO Admin's CreateInstance in the stack's account and Region.
 *
 * <p>The schema has no create-only property, so an update reconciles in place: a changed
 * {@code Name} through UpdateInstance and {@code Tags} through TagResource and UntagResource.
 */
@ApplicationScoped
public class SsoInstanceCfnProvisioner implements CfnResourceProvisioner {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final SsoAdminService ssoAdminService;
    private final RegionResolver regionResolver;

    @Inject
    public SsoInstanceCfnProvisioner(SsoAdminService ssoAdminService, RegionResolver regionResolver) {
        this.ssoAdminService = ssoAdminService;
        this.regionResolver = regionResolver;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::SSO::Instance");
    }

    /** An update writes Name and the whole tag set, so replaying the previous properties restores them. */
    @Override
    public boolean rollsBackByPreviousProperties(String resourceType) {
        return true;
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
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    /** Deletes the instance an update of a stubbed resource created; an in-place update replays instead. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        String name = ctx.resolveOptional(props, "Name");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        SsoInstance instance;
        // A stack written before this type had a provisioner holds the stub's made-up id, not an ARN.
        if (ctx.isUpdate() && AwsArnUtils.isArn(ctx.priorPhysicalId())) {
            instance = ssoAdminService.describeInstance(instanceRequest(ctx.priorPhysicalId()));
            if (name != null) {
                ObjectNode update = instanceRequest(instance.instanceArn());
                update.put("Name", name);
                ssoAdminService.updateInstance(update, ctx.accountId());
            }
            reconcileTags(instance.instanceArn(), tags);
        } else {
            ObjectNode create = MAPPER.createObjectNode();
            if (name != null) {
                create.put("Name", name);
            }
            create.set("Tags", tagList(tags));
            instance = ssoAdminService.createInstance(create, ctx.accountId(), ctx.region());
        }
        resource.setPhysicalId(instance.instanceArn());
        resource.getAttributes().put("InstanceArn", instance.instanceArn());
        resource.getAttributes().put("IdentityStoreId", instance.identityStoreId());
        resource.getAttributes().put("OwnerAccountId", instance.ownerAccountId());
        resource.getAttributes().put("Status", instance.status());
        ReplacementCleanup.record(resource, ctx, attributesBefore);
    }

    @Override
    public void delete(String resourceType, String instanceArn, String region) {
        if (!AwsArnUtils.isArn(instanceArn)) {
            return;
        }
        // Stack operations and Cloud Control both run in the caller's account, so DeleteInstance
        // refuses an instance that account does not own. It answers a missing instance with the
        // same AccessDeniedException, so the DescribeInstance before it tells one already gone.
        String callerAccountId = regionResolver.getAccountId();
        CfnDeletes.safeDelete("IAM Identity Center instance", instanceArn, () -> {
            ssoAdminService.describeInstance(instanceRequest(instanceArn));
            ssoAdminService.deleteInstance(instanceRequest(instanceArn), callerAccountId);
        }, "ResourceNotFoundException");
    }

    private void reconcileTags(String instanceArn, Map<String, String> desired) {
        ObjectNode list = MAPPER.createObjectNode().put("ResourceArn", instanceArn);
        PaginatedResult<Map.Entry<String, String>> current = ssoAdminService.listTagsForResource(list);
        List<String> removed = current.items().stream()
                .map(Map.Entry::getKey)
                .filter(key -> !desired.containsKey(key))
                .toList();
        if (!removed.isEmpty()) {
            ObjectNode untag = MAPPER.createObjectNode().put("ResourceArn", instanceArn);
            ArrayNode keys = untag.putArray("TagKeys");
            removed.forEach(keys::add);
            ssoAdminService.untagResource(untag);
        }
        if (!desired.isEmpty()) {
            ObjectNode tag = MAPPER.createObjectNode().put("ResourceArn", instanceArn);
            tag.set("Tags", tagList(desired));
            ssoAdminService.tagResource(tag);
        }
    }

    private static ObjectNode instanceRequest(String instanceArn) {
        return MAPPER.createObjectNode().put("InstanceArn", instanceArn);
    }

    private static ArrayNode tagList(Map<String, String> tags) {
        ArrayNode list = MAPPER.createArrayNode();
        tags.forEach((key, value) -> list.addObject().put("Key", key).put("Value", value));
        return list;
    }
}
