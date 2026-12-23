package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.PolicyVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for {@code AWS::IAM::ManagedPolicy}, a standalone customer-managed
 * policy with an ARN that must be detached from its principals before deletion. {@code Ref} and
 * {@code Fn::GetAtt PolicyArn} return the policy ARN. A managed policy name is account-global, so
 * the physical name is honoured verbatim from {@code ManagedPolicyName} when set. Without one the
 * generated name is kept until an update replaces the policy.
 *
 * <p>On {@code UpdateStack} with an unchanged name the policy this stack provisioned already
 * exists, so {@code PolicyDocument} is applied as a new default version in place (pruning the
 * oldest versions to stay under IAM's five-version cap) and principals no longer listed are detached,
 * matching CloudFormation. A failure mid-update restores the version and attachment state this pass
 * changed rather than leaving the policy half-migrated, and {@link #rollbackUpdate} does the same
 * when a later resource fails the stack update.
 *
 * <p>{@code ManagedPolicyName}, {@code Path} and {@code Description} are create-only, so an update
 * that changes one of them creates a new policy. {@link ReplacementCleanup} deletes the old policy
 * once the update commits, or the new one when it rolls back. An update that needs a replacement
 * while keeping {@code ManagedPolicyName} is refused, as CloudFormation refuses it for any
 * custom-named resource.
 */
@ApplicationScoped
public class IamManagedPolicyCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamManagedPolicyCfnProvisioner.class);
    private static final String TYPE = "AWS::IAM::ManagedPolicy";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /**
     * The PolicyId and targets of both policies of a replacement, by policy ARN. The replacement cleanup only hands
     * back an ARN, and the public attributes describe the live policy.
     */
    private static final String REPLACEMENT_TARGETS_ATTR = "__FlociManagedPolicyReplacementTargets";
    private static final List<String> TARGET_ATTRIBUTES = List.of(
            "ManagedPolicyRoleTargets", "ManagedPolicyUserTargets", "ManagedPolicyGroupTargets",
            "ManagedPolicyRoleTargetIds", "ManagedPolicyUserTargetIds", "ManagedPolicyGroupTargetIds");
    private static final List<String> REPLACEMENT_ATTRIBUTES =
            Stream.concat(Stream.of("PolicyId"), TARGET_ATTRIBUTES.stream()).toList();

    private final IamService iamService;

    @Inject
    public IamManagedPolicyCfnProvisioner(IamService iamService) {
        this.iamService = iamService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
            // A rollback that was skipped keeps its snapshot, which this update must not undo.
            r.getAttributes().remove(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        }
        String existingArn = r.getPhysicalId();
        String existingName = AwsArnUtils.isArn(existingArn) ? AwsArnUtils.parse(existingArn).resourceId() : null;
        boolean requiresReplacement = ctx.changes(TYPE, props).requiresReplacement();
        String policyName = ctx.resolveOptional(props, "ManagedPolicyName");
        if (policyName == null || policyName.isBlank()) {
            policyName = existingName != null && !requiresReplacement
                    ? existingName : ctx.generatePhysicalName(r.getLogicalId(), 128, false);
        }
        String declaredPath = ctx.resolveOptionalWritten(props, "Path");
        String path = declaredPath == null ? "/" : declaredPath;
        String description = ctx.resolveOptionalWritten(props, "Description");
        String document = ctx.resolvePolicyDocument(props);
        checkCreateRequest(policyName, path, description, document);
        List<String> roleNames = ctx.resolveStringList(props, "Roles");
        List<String> userNames = ctx.resolveStringList(props, "Users");
        List<String> groupNames = ctx.resolveStringList(props, "Groups");
        // Compared by name alone: a stack provisioned before Path was applied owns its policy at "/".
        boolean keepsPolicyName = policyName.equals(existingName);
        boolean replaces = existingName != null && !keepsPolicyName;
        if (keepsPolicyName && requiresReplacement) {
            throw CfnExceptions.customNamedReplacement(policyName);
        }

        // Check every declared target before creating a policy or publishing a new version.
        List<IamRole> declaredRoles = roleNames.stream().map(iamService::getRole).toList();
        List<IamUser> declaredUsers = userNames.stream().map(iamService::getUser).toList();
        List<IamGroup> declaredGroups = groupNames.stream().map(iamService::getGroup).toList();
        String roleTargetIds = targetIds(declaredRoles, IamRole::getRoleId);
        String userTargetIds = targetIds(declaredUsers, IamUser::getUserId);
        String groupTargetIds = targetIds(declaredGroups, IamGroup::getGroupId);

        IamPolicy policy;
        IamService.PolicyEntities priorEntities = null;
        InPlaceUpdate inPlaceUpdate = null;
        AttachmentChanges changes = new AttachmentChanges();
        String previousRoleTargets = r.getAttributes().get("ManagedPolicyRoleTargets");
        String previousUserTargets = r.getAttributes().get("ManagedPolicyUserTargets");
        String previousGroupTargets = r.getAttributes().get("ManagedPolicyGroupTargets");
        String previousRoleTargetIds = r.getAttributes().get("ManagedPolicyRoleTargetIds");
        String previousUserTargetIds = r.getAttributes().get("ManagedPolicyUserTargetIds");
        String previousGroupTargetIds = r.getAttributes().get("ManagedPolicyGroupTargetIds");
        try {
            policy = iamService.createPolicy(policyName, path, description, document, Map.of());
        } catch (AwsException e) {
            // Stack UPDATE with an unchanged policy name: the policy this stack provisioned on a
            // previous pass already exists. PolicyDocument is a mutable property, so CloudFormation
            // updates the policy in place (a new default version) rather than replacing it. Only
            // adopt when the existing physical id is this exact policy: a collision with a policy
            // some other stack owns must still fail like AWS does.
            if (!keepsPolicyName || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            policy = iamService.getPolicy(existingArn);
            String policyId = r.getAttributes().get("PolicyId");
            // A missing PolicyId means this resource predates PolicyId tracking (an upgrade from an
            // older floci pass): its identity cannot be verified, and the ARN alone is not proof of
            // ownership, since a policy deleted and recreated under the same name reuses the same
            // ARN with a different PolicyId. Fail closed rather than adopting a policy this stack no
            // longer owns.
            if (policyId == null || !policyId.equals(policy.getPolicyId())) {
                throw e;
            }
            priorEntities = iamService.listEntitiesForPolicy(existingArn);
            String previousDefaultVersionId = policy.getDefaultVersionId();
            List<String> prunedDocuments = new ArrayList<>();
            // IAM caps a managed policy at 5 versions; prune the oldest non-default ones the way
            // CloudFormation does, so repeated stack updates never die on LimitExceeded.
            List<PolicyVersion> versions = iamService.listPolicyVersions(existingArn).stream()
                    .filter(v -> !v.isDefaultVersion())
                    .sorted(Comparator.comparingInt(v -> Integer.parseInt(v.getVersionId().substring(1))))
                    .toList();
            for (int i = 0; i <= versions.size() - 4; i++) {
                PolicyVersion pruned = versions.get(i);
                // Captured before deletion so a later failure in this same update can recreate the
                // content: the version id itself is gone for good (AWS never reissues one), but the
                // document must survive a rollback that reports COMPLETE.
                prunedDocuments.add(pruned.getDocument());
                iamService.deletePolicyVersion(existingArn, pruned.getVersionId());
            }
            PolicyVersion createdVersion = iamService.createPolicyVersion(existingArn, document, true);
            inPlaceUpdate = new InPlaceUpdate(previousDefaultVersionId, createdVersion.getVersionId(),
                    prunedDocuments, targetAttributes(r));
            // Targets this stack attached on the previous pass but no longer listed in the
            // template are detached, matching CloudFormation's update semantics.
            List<PrincipalDetachAction> detachActions = List.of(
                    new PrincipalDetachAction(IamManagedPolicyDeletes.recordedTargets(
                            previousRoleTargets, previousRoleTargetIds, priorEntities.roles(),
                            IamRole::getRoleId, IamRole::getRoleName),
                            roleNames, idsByName(priorEntities.roles(), IamRole::getRoleId, IamRole::getRoleName),
                            iamService::detachRolePolicy, changes.detachedRoles),
                    new PrincipalDetachAction(IamManagedPolicyDeletes.recordedTargets(
                            previousUserTargets, previousUserTargetIds, priorEntities.users(),
                            IamUser::getUserId, IamUser::getUserName),
                            userNames, idsByName(priorEntities.users(), IamUser::getUserId, IamUser::getUserName),
                            iamService::detachUserPolicy, changes.detachedUsers),
                    new PrincipalDetachAction(IamManagedPolicyDeletes.recordedTargets(
                            previousGroupTargets, previousGroupTargetIds, priorEntities.groups(),
                            IamGroup::getGroupId, IamGroup::getGroupName),
                            groupNames, idsByName(priorEntities.groups(), IamGroup::getGroupId, IamGroup::getGroupName),
                            iamService::detachGroupPolicy, changes.detachedGroups));
            for (PrincipalDetachAction action : detachActions) {
                for (String previousName : action.previousNames()) {
                    if (action.desiredNames().contains(previousName)) {
                        continue;
                    }
                    try {
                        action.detach().accept(previousName, existingArn);
                        action.detached().put(previousName, action.idsByName().get(previousName));
                    } catch (AwsException detachFailure) {
                        if (!"NoSuchEntity".equals(detachFailure.getErrorCode())) {
                            restoreOnUpdateFailure(detachFailure, r, existingArn, changes, inPlaceUpdate);
                            throw detachFailure;
                        }
                    }
                }
            }
        }
        if (replaces) {
            rememberTargets(r, existingArn);
        }
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        r.getAttributes().put("PolicyId", policy.getPolicyId());
        r.setPhysicalId(policy.getArn());
        // PolicyArn is the attribute CloudFormation documents for this type, and what a template
        // written against AWS asks for. Without it Fn::GetAtt does not resolve and the unresolved
        // literal reaches whatever consumed it, a role's ManagedPolicyArns typically, which then
        // fails with "policy does not exist" and rolls the stack back. "Arn" stays for callers
        // already using it.
        r.getAttributes().put("Arn", policy.getArn());
        r.getAttributes().put("PolicyArn", policy.getArn());
        r.getAttributes().put("DefaultVersionId", policy.getDefaultVersionId());
        r.getAttributes().put("ManagedPolicyRoleTargets", String.join("\n", roleNames));
        r.getAttributes().put("ManagedPolicyUserTargets", String.join("\n", userNames));
        r.getAttributes().put("ManagedPolicyGroupTargets", String.join("\n", groupNames));
        setTargetAttribute(r, "ManagedPolicyRoleTargetIds", roleTargetIds);
        setTargetAttribute(r, "ManagedPolicyUserTargetIds", userTargetIds);
        setTargetAttribute(r, "ManagedPolicyGroupTargetIds", groupTargetIds);

        String policyArn = policy.getArn();
        if (replaces) {
            rememberTargets(r, policyArn);
        }
        // On adopt, attachments from the previous pass are not this attempt's to undo.
        Set<String> previouslyAttachedRoles = priorEntities == null
                ? Set.of() : priorEntities.roles().stream()
                        .map(IamRole::getRoleName)
                        .collect(Collectors.toSet());
        Set<String> previouslyAttachedUsers = priorEntities == null
                ? Set.of() : priorEntities.users().stream()
                        .map(IamUser::getUserName)
                        .collect(Collectors.toSet());
        Set<String> previouslyAttachedGroups = priorEntities == null
                ? Set.of() : priorEntities.groups().stream()
                        .map(IamGroup::getGroupName)
                        .collect(Collectors.toSet());
        Map<String, String> roleIds = idsByName(declaredRoles, IamRole::getRoleId, IamRole::getRoleName);
        Map<String, String> userIds = idsByName(declaredUsers, IamUser::getUserId, IamUser::getUserName);
        Map<String, String> groupIds = idsByName(declaredGroups, IamGroup::getGroupId, IamGroup::getGroupName);
        try {
            for (String roleName : roleNames) {
                iamService.attachRolePolicy(roleName, policyArn);
                if (!previouslyAttachedRoles.contains(roleName)) {
                    changes.attachedRoles.put(roleName, roleIds.get(roleName));
                }
            }
            for (String userName : userNames) {
                iamService.attachUserPolicy(userName, policyArn);
                if (!previouslyAttachedUsers.contains(userName)) {
                    changes.attachedUsers.put(userName, userIds.get(userName));
                }
            }
            for (String groupName : groupNames) {
                iamService.attachGroupPolicy(groupName, policyArn);
                if (!previouslyAttachedGroups.contains(groupName)) {
                    changes.attachedGroups.put(groupName, groupIds.get(groupName));
                }
            }
        } catch (RuntimeException failure) {
            restoreOnUpdateFailure(failure, r, policyArn, changes, inPlaceUpdate);
            if (replaces && r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR)) {
                ReplacementCleanup.recordOrphan(r, policyArn, TYPE, ctx.region());
            }
            throw failure;
        }
        if (inPlaceUpdate != null) {
            keepSnapshot(r, changes, inPlaceUpdate);
        }
    }

    /** Holds the template's values to the constraints IAM declares for {@code CreatePolicy}. */
    private static void checkCreateRequest(String policyName, String path, String description, String document) {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("PolicyName", policyName);
        params.putSingle("PolicyDocument", document);
        params.putSingle("Path", path);
        if (description != null) {
            params.putSingle("Description", description);
        }
        IamRequestShapes.check("CreatePolicy", params);
    }

    /**
     * Undoes a provision that failed partway: shared by the attach loop and the obsolete-target detach
     * loops, since a detach failure can escape before the attach loop even runs. An undo that did not
     * complete is surfaced, so the stack reports UPDATE_ROLLBACK_FAILED instead of assuming this
     * resource is fully restored.
     */
    private void restoreOnUpdateFailure(RuntimeException failure, StackResource r, String policyArn,
                                        AttachmentChanges changes, InPlaceUpdate inPlaceUpdate) {
        if (!undo(failure, r, policyArn, changes, inPlaceUpdate)) {
            String reason = failure.getMessage() != null
                    ? failure.getMessage()
                    : failure.getClass().getSimpleName();
            r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        }
    }

    /**
     * Undoes what a provision did to the managed policy: deletes the policy it created, or, given an
     * {@code inPlaceUpdate}, puts back the version and attachments it changed. Returns false when a
     * step failed, which is added to {@code failure} as suppressed; an in-place update then keeps a
     * snapshot of what is left to undo.
     */
    private boolean undo(RuntimeException failure, StackResource r, String policyArn,
                         AttachmentChanges changes, InPlaceUpdate inPlaceUpdate) {
        boolean cleanupSucceeded = true;
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "group", changes.attachedGroups,
                (name, id) -> toleratingGone(() -> iamService.detachGroupPolicy(currentGroupName(name, id), policyArn)),
                "detach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "user", changes.attachedUsers,
                (name, id) -> toleratingGone(() -> iamService.detachUserPolicy(currentUserName(name, id), policyArn)),
                "detach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "role", changes.attachedRoles,
                (name, id) -> toleratingGone(() -> iamService.detachRolePolicy(currentRoleName(name, id), policyArn)),
                "detach");
        if (inPlaceUpdate == null
                && !CfnRollback.attemptIamCleanup(failure, "delete policy " + policyArn,
                        () -> iamService.deletePolicy(policyArn))) {
            cleanupSucceeded = false;
        }
        // An adopted update may already have detached targets and replaced the default version.
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "group", changes.detachedGroups,
                (name, id) -> iamService.attachGroupPolicy(currentGroupName(name, id), policyArn), "reattach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "user", changes.detachedUsers,
                (name, id) -> iamService.attachUserPolicy(currentUserName(name, id), policyArn), "reattach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "role", changes.detachedRoles,
                (name, id) -> iamService.attachRolePolicy(currentRoleName(name, id), policyArn), "reattach");
        if (inPlaceUpdate != null) {
            String restoredVersionId = inPlaceUpdate.previousDefaultVersionId();
            String restoreDescription = "restore default policy version " + restoredVersionId + " on " + policyArn;
            cleanupSucceeded &= CfnRollback.attemptIamCleanup(failure, restoreDescription,
                    () -> iamService.setDefaultPolicyVersion(policyArn, restoredVersionId));
            String strayVersionId = inPlaceUpdate.createdVersionId();
            String pruneDescription = "delete stray policy version " + strayVersionId + " on " + policyArn;
            cleanupSucceeded &= CfnRollback.attemptIamCleanup(failure, pruneDescription,
                    () -> toleratingGone(() -> iamService.deletePolicyVersion(policyArn, strayVersionId)));
            // Versions pruned to stay under IAM's 5-version cap before publishing this attempt's new
            // default are gone for good under their original version id, but the document itself
            // must not be: restoring only the default and deleting the stray version above frees
            // exactly the slot(s) needed to recreate their content now, so a "successful" rollback
            // does not quietly destroy policy history that predates this update. A document put back
            // leaves the list, so a retry does not store it twice.
            inPlaceUpdate.prunedDocuments().removeIf(document -> CfnRollback.attemptIamCleanup(failure,
                    "restore pruned policy version content on " + policyArn,
                    () -> iamService.restorePolicyVersion(policyArn, document, false)));
            cleanupSucceeded &= inPlaceUpdate.prunedDocuments().isEmpty();
        }
        if (inPlaceUpdate == null) {
            if (cleanupSucceeded) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
            }
        } else if (cleanupSucceeded) {
            TARGET_ATTRIBUTES.forEach(key ->
                    setTargetAttribute(r, key, inPlaceUpdate.previousTargets().get(key)));
            r.getAttributes().put("DefaultVersionId", inPlaceUpdate.previousDefaultVersionId());
            r.getAttributes().remove(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        } else {
            keepSnapshot(r, changes, inPlaceUpdate);
        }
        return cleanupSucceeded;
    }

    /** Runs one undo step whose entity may be gone already, as on a retry of an undo that failed partway. */
    private static void toleratingGone(Runnable step) {
        try {
            step.run();
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Nothing left to undo: {0}", e.getMessage());
        }
    }

    private static Map<String, String> targetAttributes(StackResource resource) {
        Map<String, String> targets = new HashMap<>();
        for (String key : TARGET_ATTRIBUTES) {
            String value = resource.getAttributes().get(key);
            if (value != null) {
                targets.put(key, value);
            }
        }
        return targets;
    }

    private static void keepSnapshot(StackResource resource, AttachmentChanges changes, InPlaceUpdate update) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("previousDefaultVersionId", update.previousDefaultVersionId());
        snapshot.put("createdVersionId", update.createdVersionId());
        snapshot.set("prunedDocuments", MAPPER.valueToTree(update.prunedDocuments()));
        snapshot.set("previousTargets", MAPPER.valueToTree(update.previousTargets()));
        changes.byKind().forEach((kind, principals) -> snapshot.set(kind, MAPPER.valueToTree(principals)));
        resource.getAttributes().put(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    /** Puts back the version and attachments an in-place update changed, or returns false when it kept no snapshot. */
    private boolean rollbackInPlaceUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        String policyArn = resource.getPhysicalId();
        if (!ownsPolicy(policyArn, resource.getAttributes().get("PolicyId"))) {
            throw new IllegalStateException("Could not roll back " + policyArn
                    + ": it is no longer the policy the stack updated");
        }
        List<String> prunedDocuments = new ArrayList<>();
        snapshot.path("prunedDocuments").forEach(document -> prunedDocuments.add(JsonNodes.asText(document)));
        Map<String, String> previousTargets = new HashMap<>();
        snapshot.path("previousTargets").properties().forEach(target ->
                previousTargets.put(target.getKey(), JsonNodes.asText(target.getValue())));
        AttachmentChanges changes = new AttachmentChanges();
        changes.byKind().forEach((kind, principals) ->
                snapshot.path(kind).properties().forEach(principal ->
                        principals.put(principal.getKey(), CfnRollback.snapshotText(snapshot.path(kind), principal.getKey()))));
        IllegalStateException failure = new IllegalStateException("Could not roll back " + policyArn);
        if (!undo(failure, resource, policyArn, changes, new InPlaceUpdate(
                CfnRollback.snapshotText(snapshot, "previousDefaultVersionId"),
                CfnRollback.snapshotText(snapshot, "createdVersionId"), prunedDocuments, previousTargets))) {
            throw new IllegalStateException(failure.getMessage() + ": "
                    + failure.getSuppressed()[0].getMessage(), failure);
        }
        return true;
    }

    private static void setTargetAttribute(StackResource resource, String key, String value) {
        if (value == null) {
            resource.getAttributes().remove(key);
        } else {
            resource.getAttributes().put(key, value);
        }
    }

    private static <T> String targetIds(List<T> entities, Function<T, String> idGetter) {
        if (entities.isEmpty()
                || entities.stream().anyMatch(entity -> entity == null || idGetter.apply(entity) == null)) {
            return null;
        }
        return entities.stream().map(idGetter).collect(Collectors.joining("\n"));
    }

    private static <T> Map<String, String> idsByName(List<T> entities, Function<T, String> idGetter,
                                                     Function<T, String> nameGetter) {
        Map<String, String> ids = new HashMap<>();
        for (T entity : entities) {
            if (entity != null) {
                ids.put(nameGetter.apply(entity), idGetter.apply(entity));
            }
        }
        return ids;
    }

    private String currentRoleName(String name, String id) {
        return currentName("role", name, id, () -> iamService.listRoles("/"), IamRole::getRoleId, IamRole::getRoleName);
    }

    private String currentUserName(String name, String id) {
        return currentName("user", name, id, () -> iamService.listUsers("/"), IamUser::getUserId, IamUser::getUserName);
    }

    private String currentGroupName(String name, String id) {
        return currentName("group", name, id, () -> iamService.listGroups("/"), IamGroup::getGroupId, IamGroup::getGroupName);
    }

    /**
     * The name the principal with {@code id} has now. It can have been renamed since the update, and another
     * principal can have taken its old name, which must not get the policy or lose it.
     */
    private static <T> String currentName(String type, String name, String id, Supplier<List<T>> listPrincipals,
                                          Function<T, String> idGetter, Function<T, String> nameGetter) {
        if (id == null) {
            return name;
        }
        return listPrincipals.get().stream()
                .filter(principal -> id.equals(idGetter.apply(principal)))
                .map(nameGetter)
                .findFirst()
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "The " + type + " with name " + name + " cannot be found.", 404));
    }

    private static boolean attemptPrincipalCleanup(RuntimeException failure, String policyArn, String type,
                                                   Map<String, String> idsByName, BiConsumer<String, String> action,
                                                   String operation) {
        boolean succeeded = true;
        List<String> reversed = new ArrayList<>(idsByName.keySet());
        Collections.reverse(reversed);
        for (String name : reversed) {
            String preposition = "reattach".equals(operation) ? " to " : " from ";
            String description = operation + " policy " + policyArn + preposition + type + " " + name;
            if (!CfnRollback.attemptIamCleanup(failure, description, () -> action.accept(name, idsByName.get(name)))) {
                succeeded = false;
            }
        }
        return succeeded;
    }

    /** The principals a provision attached and detached: the ID of each by the name it had. */
    private static final class AttachmentChanges {
        private final Map<String, String> attachedRoles = new LinkedHashMap<>();
        private final Map<String, String> attachedUsers = new LinkedHashMap<>();
        private final Map<String, String> attachedGroups = new LinkedHashMap<>();
        private final Map<String, String> detachedRoles = new LinkedHashMap<>();
        private final Map<String, String> detachedUsers = new LinkedHashMap<>();
        private final Map<String, String> detachedGroups = new LinkedHashMap<>();

        private Map<String, Map<String, String>> byKind() {
            return Map.of("attachedRoles", attachedRoles, "attachedUsers", attachedUsers,
                    "attachedGroups", attachedGroups, "detachedRoles", detachedRoles,
                    "detachedUsers", detachedUsers, "detachedGroups", detachedGroups);
        }
    }

    /** What an update that kept its policy replaced on it, apart from the attachments. */
    private record InPlaceUpdate(String previousDefaultVersionId, String createdVersionId,
                                 List<String> prunedDocuments, Map<String, String> previousTargets) {
    }

    private record PrincipalDetachAction(List<String> previousNames, List<String> desiredNames,
                                         Map<String, String> idsByName, BiConsumer<String, String> detach,
                                         Map<String, String> detached) {
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, (type, policyArn, region) -> deleteReplaced(resource, policyArn));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
        keepOwedTargets(resource, replacementTargets(resource));
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        boolean rolledBack = ReplacementCleanup.rollback(resource,
                (type, policyArn, region) -> deleteReplaced(resource, policyArn));
        keepOwedTargets(resource, replacementTargets(resource));
        return rolledBack || rollbackInPlaceUpdate(resource);
    }

    /**
     * Carries a new policy the failed update could not remove, with the targets its delete detaches, and
     * the snapshot of an in-place update it could not undo.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        ReplacementCleanup.mergeDisplaced(previous, attempted);
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        ObjectNode targets = replacementTargets(previous);
        replacementTargets(attempted).properties().forEach(entry -> targets.set(entry.getKey(), entry.getValue()));
        keepOwedTargets(previous, targets);
    }

    private static ObjectNode replacementTargets(StackResource resource) {
        JsonNode stored = CfnRollback.updateSnapshot(resource, REPLACEMENT_TARGETS_ATTR);
        return stored == null ? MAPPER.createObjectNode() : (ObjectNode) stored;
    }

    private static void rememberTargets(StackResource resource, String policyArn) {
        ObjectNode byArn = replacementTargets(resource);
        ObjectNode targets = byArn.putObject(policyArn);
        for (String key : REPLACEMENT_ATTRIBUTES) {
            String value = resource.getAttributes().get(key);
            if (value != null) {
                targets.put(key, value);
            }
        }
        resource.getAttributes().put(REPLACEMENT_TARGETS_ATTR, byArn.toString());
    }

    /** Stores only the targets of policies the replacement cleanup still owes a delete. */
    private static void keepOwedTargets(StackResource resource, ObjectNode byArn) {
        byArn.retain(ReplacementCleanup.owedPhysicalIds(resource));
        if (byArn.isEmpty()) {
            resource.getAttributes().remove(REPLACEMENT_TARGETS_ATTR);
        } else {
            resource.getAttributes().put(REPLACEMENT_TARGETS_ATTR, byArn.toString());
        }
    }

    /**
     * Deletes one policy of a replacement, detaching the targets recorded for that policy. A policy
     * recreated under the same ARN has another PolicyId and is left alone, as an update in place does.
     */
    private void deleteReplaced(StackResource resource, String policyArn) {
        StackResource policy = new StackResource();
        policy.setLogicalId(resource.getLogicalId());
        policy.setResourceType(TYPE);
        policy.setPhysicalId(policyArn);
        replacementTargets(resource).path(policyArn).properties().forEach(target ->
                policy.getAttributes().put(target.getKey(), JsonNodes.asText(target.getValue())));
        String policyId = policy.getAttributes().get("PolicyId");
        if (policyId != null && !ownsPolicy(policyArn, policyId)) {
            LOG.debugv("IAM policy {0} is no longer the one the stack created, treating as deleted", policyArn);
            return;
        }
        IamManagedPolicyDeletes.detachAndDeletePolicy(iamService, policy);
    }

    private boolean ownsPolicy(String policyArn, String policyId) {
        try {
            return policyId.equals(iamService.getPolicy(policyArn).getPolicyId());
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    @Override
    public void delete(StackResource resource, String region) {
        IamManagedPolicyDeletes.detachAndDeletePolicy(iamService, resource);
    }
}
