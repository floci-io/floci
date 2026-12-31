package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext.NamedChange;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.model.RepositoryCreationTemplate.ExclusionFilter;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.JsonNodeType;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::ECR::Repository}.
 *
 * <p>A create whose name already belongs to a repository fails, as it does on CloudFormation:
 * {@code RepositoryAlreadyExistsException} propagates and the stack reports the failure instead of
 * adopting a repository it does not own (and would later delete). The earlier adopt-on-conflict
 * path existed for CDK bootstrap re-runs, but a re-run is an UpdateStack of the existing
 * {@code CDKToolkit} stack, where the prior physical id already equals the fixed repository name
 * and the update path below reconciles it in place.
 */
@ApplicationScoped
public class EcrCfnProvisioner implements CfnResourceProvisioner {

    private static final String REPOSITORY = "AWS::ECR::Repository";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final int REPOSITORY_NAME_MAX_LENGTH = 256;
    /** What CreateRepository applies when ImageTagMutability is omitted. */
    private static final String DEFAULT_IMAGE_TAG_MUTABILITY = "MUTABLE";

    private final EcrService ecrService;

    public EcrCfnProvisioner(EcrService ecrService) {
        this.ecrService = ecrService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(REPOSITORY);
    }

    @Override
    public boolean serviceDisabled() {
        return ecrService.isDisabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.ecr.enabled";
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
        resource.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (type, id, region) ->
                CfnDeletes.safeDelete("ECR repository", id,
                        () -> ecrService.deleteRepository(id, null, false, region),
                        "RepositoryNotFoundException"));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * An in-place update that failed after its snapshot may already have changed the repository, so
     * the engine keeps that attempt for {@link #rollbackUpdate} instead of putting the previous
     * resource back over it.
     */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return ReplacementCleanup.rollback(resource, this::delete);
        }
        String name = resource.getPhysicalId();
        String region = snapshot.path("region").asText();
        Repository current = ecrService.describeRepositories(List.of(name), null, region).getFirst();
        boolean scanOnPush = snapshot.path("scanOnPush").asBoolean();
        if (scanOnPush != current.isScanOnPush()) {
            ecrService.putImageScanningConfiguration(name, null, scanOnPush, region);
        }
        putOrDeleteLifecyclePolicy(name, CfnRollback.snapshotText(snapshot, "lifecyclePolicy"), true, region);
        putOrDeleteRepositoryPolicy(name, CfnRollback.snapshotText(snapshot, "repositoryPolicy"), true, region);
        CfnRollback.reconcileTags(CfnRollback.snapshotTagKeys(snapshot), CfnRollback.snapshotTags(snapshot),
                keys -> ecrService.untagResource(name, null, keys, region),
                tags -> ecrService.tagResource(name, null, tags, region));
        String mutability = snapshot.path("mutability").asText();
        List<ExclusionFilter> filters = snapshot.has("filters")
                ? List.of(MAPPER.convertValue(snapshot.get("filters"), ExclusionFilter[].class)) : List.of();
        if (!mutability.equals(current.getImageTagMutability())
                || !filters.equals(current.getImageTagMutabilityExclusionFilters())) {
            ecrService.putImageTagMutability(name, null, mutability, filters, region);
        }
        resource.getAttributes().put(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR, String.valueOf(snapshot.path("emptyOnDelete").asBoolean()));
        resource.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        r.getAttributes().remove(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            // Rolling this update back undoes it alone; only ContinueUpdateRollback retries the
            // delete the last rollback could not make.
            ReplacementCleanup.endRollbackRetry(r);
        }
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        // The engine's change decides whether the update replaces the repository: RepositoryName and
        // EncryptionConfiguration are create-only in the registry. A named repository cannot be
        // replaced under the same name. CDK bootstrap requires lower-case repository names, and
        // CFN-generated suffixes can include upper-case characters, so the name is lower-cased.
        NamedChange change = ctx.changes(REPOSITORY, props, ctx.resolveOptional(props, "RepositoryName"),
                r.getLogicalId(), REPOSITORY_NAME_MAX_LENGTH, true, String::toLowerCase);
        String repoName = change.name();
        boolean emptyOnDelete = Boolean.TRUE.equals(ctx.resolveOptionalBoolean(props, "EmptyOnDelete"));

        String mutability = ctx.resolveOptional(props, "ImageTagMutability");
        List<ExclusionFilter> filters = exclusionFilters(props, ctx);
        Boolean scanOnPush = scanOnPush(props, ctx);
        Map<String, String> tags = parseCfnTags(props != null ? props.get("Tags") : null, ctx);
        String region = ctx.region();
        String lifecyclePolicy = lifecyclePolicyText(props, ctx);
        if (lifecyclePolicy != null) {
            EcrService.validateLifecyclePolicyDocument(lifecyclePolicy);
        }

        // provision is also the update path. Only the repository this resource already owns is
        // reconciled in place; a replacing update derives a different name and creates, and a name
        // that already belongs to another repository fails the create as on CloudFormation.
        boolean reusing = ctx.reusesPriorEntity(repoName);
        // EncryptionConfiguration is create-only, so it is read only when the repository is created.
        JsonNode encryption = props != null ? props.get("EncryptionConfiguration") : null;
        Repository repo = reusing
                ? reconcileExisting(r, repoName, mutability, filters, scanOnPush, tags, region)
                : ecrService.createRepository(repoName, null, mutability, filters, scanOnPush,
                        ctx.resolveOptional(encryption, "EncryptionType"), ctx.resolveOptional(encryption, "KmsKey"),
                        tags, region);
        if (!reusing) {
            r.setPhysicalId(repoName);
        }

        // A repository this provision created and could not finish setting up is removed, or left
        // to the create rollback or the next cleanup when that fails too.
        CfnRollback.guarded(r, ctx, !reusing, () -> ecrService.deleteRepository(repoName, null, true, region),
                () -> { }, () -> {
            // Both policies are updatable: a template that declares one sets it, and on the update
            // path a template that no longer declares one deletes it, tolerating "none set".
            putOrDeleteLifecyclePolicy(repoName, lifecyclePolicy, reusing, region);
            putOrDeleteRepositoryPolicy(repoName, repositoryPolicyText(props, ctx), reusing, region);
        });

        r.setPhysicalId(repoName);
        r.getAttributes().put(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR, String.valueOf(emptyOnDelete));
        r.getAttributes().put("Arn", repo.getRepositoryArn());
        r.getAttributes().put("RepositoryUri", repo.getRepositoryUri());
        // The repository the prior physical id named is deleted once the update commits, but only
        // when it is empty, as completeUpdate deletes it. A create under an existing name fails, so
        // a replacement here is always one this update created.
        ReplacementCleanup.record(r, ctx, attributesBefore, change.replaces());
    }

    /** Sets the policy, or deletes it when {@code text} is null and {@code deleteWhenAbsent}, tolerating "none set". */
    private void putOrDeleteLifecyclePolicy(String repoName, String text, boolean deleteWhenAbsent, String region) {
        if (text != null) {
            ecrService.putLifecyclePolicy(repoName, null, text, region);
        } else if (deleteWhenAbsent) {
            CfnDeletes.safeDelete("ECR lifecycle policy", repoName,
                    () -> ecrService.deleteLifecyclePolicy(repoName, null, region),
                    "LifecyclePolicyNotFoundException");
        }
    }

    /** Sets the policy, or deletes it when {@code text} is null and {@code deleteWhenAbsent}, tolerating "none set". */
    private void putOrDeleteRepositoryPolicy(String repoName, String text, boolean deleteWhenAbsent, String region) {
        if (text != null) {
            ecrService.setRepositoryPolicy(repoName, null, text, region);
        } else if (deleteWhenAbsent) {
            CfnDeletes.safeDelete("ECR repository policy", repoName,
                    () -> ecrService.deleteRepositoryPolicy(repoName, null, region),
                    "RepositoryPolicyNotFoundException");
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteRepository(physicalId, false, region);
    }

    /** A repository that holds images goes only when the template set {@code EmptyOnDelete}, as on CloudFormation. */
    @Override
    public void delete(StackResource resource, String region) {
        deleteRepository(resource.getPhysicalId(),
                Boolean.parseBoolean(resource.getAttributes().get(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR)), region);
    }

    private void deleteRepository(String repositoryName, boolean force, String region) {
        CfnDeletes.safeDelete("ECR repository", repositoryName,
                () -> ecrService.deleteRepository(repositoryName, null, force, region),
                "RepositoryNotFoundException");
    }

    /**
     * The update path for the repository this resource already owns. Tags are driven to the
     * template's desired state (TagResource alone leaves unspecified tags in place, so dropped
     * keys are untagged first), and so is ImageTagMutability: a template that no longer declares
     * it means the MUTABLE default the API applies when the parameter is omitted, not "keep the
     * previous value". ImageScanningConfiguration is applied only when declared, leaving the
     * stored setting intact if an update drops it.
     */
    private Repository reconcileExisting(StackResource r, String repoName, String mutability,
                                         List<ExclusionFilter> filters, Boolean scanOnPush,
                                         Map<String, String> tags, String region) {
        Map<String, String> currentTags = ecrService.listTagsForResource(repoName, null, region);
        Repository current = ecrService.describeRepositories(List.of(repoName), null, region).getFirst();
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", region);
        synchronized (current) {
            snapshot.put("mutability", current.getImageTagMutability());
            snapshot.set("filters", MAPPER.valueToTree(current.getImageTagMutabilityExclusionFilters()));
        }
        snapshot.put("scanOnPush", current.isScanOnPush());
        snapshot.put("lifecyclePolicy", current.getLifecyclePolicyText());
        snapshot.put("repositoryPolicy", current.getRepositoryPolicyText());
        snapshot.put("emptyOnDelete", Boolean.parseBoolean(r.getAttributes().get(CfnRollback.ECR_EMPTY_ON_DELETE_ATTR)));
        Set<String> touchedKeys = new HashSet<>(currentTags.keySet());
        touchedKeys.addAll(tags.keySet());
        CfnRollback.putTagSnapshot(snapshot, touchedKeys, currentTags);
        r.getAttributes().put(CfnRollback.ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
        List<String> stale = ProvisionContext.staleTagKeys(currentTags, tags);
        if (!stale.isEmpty()) {
            ecrService.untagResource(repoName, null, stale, region);
        }
        if (!tags.isEmpty()) {
            ecrService.tagResource(repoName, null, tags, region);
        }
        Repository repo = ecrService.putImageTagMutability(repoName, null,
                mutability != null ? mutability : DEFAULT_IMAGE_TAG_MUTABILITY, filters, region);
        if (scanOnPush != null) {
            repo = ecrService.putImageScanningConfiguration(repoName, null, scanOnPush, region);
        }
        return repo;
    }

    private static List<ExclusionFilter> exclusionFilters(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.hasNonNull("ImageTagMutabilityExclusionFilters")) {
            return List.of();
        }
        JsonNode resolved = ctx.engine().resolveNodeOmittingNoValue(props.get("ImageTagMutabilityExclusionFilters"));
        if (resolved == null || resolved.isMissingNode()) {
            return List.of();
        }
        CfnPropertyTypes.requireType("ImageTagMutabilityExclusionFilters", resolved, JsonNodeType.ARRAY);
        List<ExclusionFilter> filters = new ArrayList<>();
        for (JsonNode filter : resolved) {
            filters.add(new ExclusionFilter(ctx.resolveOptional(filter, "ImageTagMutabilityExclusionFilterType"),
                    ctx.resolveOptional(filter, "ImageTagMutabilityExclusionFilterValue")));
        }
        EcrService.validateTagExclusionFilters(filters);
        return filters;
    }

    /** {@code ImageScanningConfiguration.ScanOnPush}, or null when the template declares none. */
    private static Boolean scanOnPush(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("ImageScanningConfiguration")) {
            return null;
        }
        JsonNode config = ctx.engine().resolveNode(props.get("ImageScanningConfiguration"));
        if (config == null || config.isNull() || config.isMissingNode() || !config.has("ScanOnPush")) {
            return null;
        }
        JsonNode value = ctx.engine().resolveNode(config.get("ScanOnPush"));
        if (value == null || value.isNull() || value.isMissingNode()) {
            return null;
        }
        if (value.isBoolean()) {
            return value.booleanValue();
        }
        String text = JsonNodes.asText(value, null);
        if (text == null || text.isBlank()) {
            return null;
        }
        if ("true".equalsIgnoreCase(text)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(text)) {
            return Boolean.FALSE;
        }
        return null;
    }

    /** {@code LifecyclePolicy.LifecyclePolicyText}, or null when the template declares none. */
    private static String lifecyclePolicyText(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("LifecyclePolicy")) {
            return null;
        }
        JsonNode lp = ctx.engine().resolveNode(props.get("LifecyclePolicy"));
        String policyText = JsonNodes.asText(lp.path("LifecyclePolicyText"), null);
        return policyText;
    }

    /** {@code RepositoryPolicyText} as a JSON string, or null when the template declares none. */
    private static String repositoryPolicyText(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.has("RepositoryPolicyText")) {
            return null;
        }
        String policyText = ctx.engine().resolveJsonAttribute(props.get("RepositoryPolicyText"));
        return policyText == null || policyText.isEmpty() ? null : policyText;
    }

    /** See {@code KmsCfnProvisioner#parseCfnTags} for why this is copied rather than shared. */
    private Map<String, String> parseCfnTags(JsonNode tagsNode, ProvisionContext ctx) {
        tagsNode = ctx.engine().resolveNode(tagsNode);
        Map<String, String> out = new HashMap<>();
        if (tagsNode == null || tagsNode.isNull() || !tagsNode.isArray()) {
            return out;
        }
        for (JsonNode entry : tagsNode) {
            JsonNode resolved = ctx.engine().resolveNode(entry);
            String key = JsonNodes.asText(resolved.path("Key"), null);
            String value = JsonNodes.asText(resolved.path("Value"), "");
            if (key != null) {
                out.put(key, value);
            }
        }
        return out;
    }
}
