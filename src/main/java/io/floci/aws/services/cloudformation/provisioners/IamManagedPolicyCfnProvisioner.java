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
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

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
 * matching CloudFormation. A failure mid-update puts back the attachments this pass changed and
 * publishes the previous document as another new default version, and {@link #rollbackUpdate} does
 * the same when a later resource fails the stack update. The published schema gives the type's update
 * handler {@code iam:CreatePolicyVersion} and {@code iam:DeletePolicyVersion} but not
 * {@code iam:SetDefaultPolicyVersion}, so a rollback cannot go back to the previous version ID.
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
     * The targets of both policies of a replacement, by policy ARN. The replacement cleanup only hands back an ARN,
     * and the public attributes describe the live policy.
     */
    private static final String REPLACEMENT_TARGETS_ATTR = "__FlociManagedPolicyReplacementTargets";
    private static final List<String> TARGET_ATTRIBUTES = List.of(
            "ManagedPolicyRoleTargets", "ManagedPolicyUserTargets", "ManagedPolicyGroupTargets");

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
        roleNames.forEach(iamService::getRole);
        userNames.forEach(iamService::getUser);
        groupNames.forEach(iamService::getGroup);

        IamPolicy policy;
        IamService.PolicyEntities priorEntities = null;
        InPlaceUpdate inPlaceUpdate = null;
        AttachmentChanges changes = new AttachmentChanges();
        String previousRoleTargets = r.getAttributes().get("ManagedPolicyRoleTargets");
        String previousUserTargets = r.getAttributes().get("ManagedPolicyUserTargets");
        String previousGroupTargets = r.getAttributes().get("ManagedPolicyGroupTargets");
        try {
            policy = iamService.createPolicy(policyName, path, description, document, Map.of());
            r.getAttributes().put("DefaultVersionId", policy.getDefaultVersionId());
        } catch (AwsException e) {
            // Stack UPDATE with an unchanged policy name: the policy this stack provisioned on a
            // previous pass already exists. PolicyDocument is a mutable property, so CloudFormation
            // updates the policy in place (a new default version) rather than replacing it. The
            // update goes to the policy the physical id names, as the type's primaryIdentifier is
            // PolicyArn: a policy recreated under that ARN is the one updated, whatever its PolicyId.
            if (!keepsPolicyName || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            policy = iamService.getPolicy(existingArn);
            priorEntities = iamService.listEntitiesForPolicy(existingArn);
            String previousDocument =
                    iamService.getPolicyVersion(existingArn, policy.getDefaultVersionId()).getDocument();
            publishDefaultVersion(r, existingArn, () -> iamService.createPolicyVersion(existingArn, document, true));
            inPlaceUpdate = new InPlaceUpdate(previousDocument, targetAttributes(r));
            // Targets this stack attached on the previous pass but no longer listed in the
            // template are detached, matching CloudFormation's update semantics.
            List<PrincipalDetachAction> detachActions = List.of(
                    new PrincipalDetachAction(IamManagedPolicyDeletes.splitTargets(previousRoleTargets),
                            roleNames, iamService::detachRolePolicy, changes.detachedRoles),
                    new PrincipalDetachAction(IamManagedPolicyDeletes.splitTargets(previousUserTargets),
                            userNames, iamService::detachUserPolicy, changes.detachedUsers),
                    new PrincipalDetachAction(IamManagedPolicyDeletes.splitTargets(previousGroupTargets),
                            groupNames, iamService::detachGroupPolicy, changes.detachedGroups));
            for (PrincipalDetachAction action : detachActions) {
                for (String previousName : action.previousNames()) {
                    if (action.desiredNames().contains(previousName)) {
                        continue;
                    }
                    try {
                        action.detach().accept(previousName, existingArn);
                        action.detached().add(previousName);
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
        r.getAttributes().put("ManagedPolicyRoleTargets", String.join("\n", roleNames));
        r.getAttributes().put("ManagedPolicyUserTargets", String.join("\n", userNames));
        r.getAttributes().put("ManagedPolicyGroupTargets", String.join("\n", groupNames));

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
        try {
            for (String roleName : roleNames) {
                iamService.attachRolePolicy(roleName, policyArn);
                if (!previouslyAttachedRoles.contains(roleName)) {
                    changes.attachedRoles.add(roleName);
                }
            }
            for (String userName : userNames) {
                iamService.attachUserPolicy(userName, policyArn);
                if (!previouslyAttachedUsers.contains(userName)) {
                    changes.attachedUsers.add(userName);
                }
            }
            for (String groupName : groupNames) {
                iamService.attachGroupPolicy(groupName, policyArn);
                if (!previouslyAttachedGroups.contains(groupName)) {
                    changes.attachedGroups.add(groupName);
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
     * {@code inPlaceUpdate}, puts back the attachments it changed and publishes the previous document.
     * Returns false when a step failed, which is added to {@code failure} as suppressed; an in-place
     * update then keeps a snapshot of what is left to undo.
     */
    private boolean undo(RuntimeException failure, StackResource r, String policyArn,
                         AttachmentChanges changes, InPlaceUpdate inPlaceUpdate) {
        boolean cleanupSucceeded = true;
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "group", changes.attachedGroups,
                name -> toleratingGone(() -> iamService.detachGroupPolicy(name, policyArn)), "detach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "user", changes.attachedUsers,
                name -> toleratingGone(() -> iamService.detachUserPolicy(name, policyArn)), "detach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "role", changes.attachedRoles,
                name -> toleratingGone(() -> iamService.detachRolePolicy(name, policyArn)), "detach");
        if (inPlaceUpdate == null
                && !CfnRollback.attemptIamCleanup(failure, "delete policy " + policyArn,
                        () -> iamService.deletePolicy(policyArn))) {
            cleanupSucceeded = false;
        }
        // An adopted update may already have detached targets.
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "group", changes.detachedGroups,
                name -> iamService.attachGroupPolicy(name, policyArn), "reattach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "user", changes.detachedUsers,
                name -> iamService.attachUserPolicy(name, policyArn), "reattach");
        cleanupSucceeded &= attemptPrincipalCleanup(failure, policyArn, "role", changes.detachedRoles,
                name -> iamService.attachRolePolicy(name, policyArn), "reattach");
        if (inPlaceUpdate == null) {
            if (cleanupSucceeded) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
            }
            return cleanupSucceeded;
        }
        String previousDocument = inPlaceUpdate.previousDocument();
        boolean documentRestored = previousDocument == null
                || CfnRollback.attemptIamCleanup(failure, "publish the previous document of " + policyArn,
                        () -> publishDefaultVersion(r, policyArn,
                                () -> iamService.restorePolicyVersion(policyArn, previousDocument, true)));
        cleanupSucceeded &= documentRestored;
        if (cleanupSucceeded) {
            TARGET_ATTRIBUTES.forEach(key ->
                    setTargetAttribute(r, key, inPlaceUpdate.previousTargets().get(key)));
            r.getAttributes().remove(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        } else {
            keepSnapshot(r, changes, documentRestored
                    ? new InPlaceUpdate(null, inPlaceUpdate.previousTargets()) : inPlaceUpdate);
        }
        return cleanupSucceeded;
    }

    /**
     * Publishes a new default version through {@code publish}. IAM caps a managed policy at five versions,
     * so the oldest non-default ones are deleted first, the way CloudFormation does.
     */
    private void publishDefaultVersion(StackResource r, String policyArn, Supplier<PolicyVersion> publish) {
        List<PolicyVersion> versions = iamService.listPolicyVersions(policyArn).stream()
                .filter(v -> !v.isDefaultVersion())
                .sorted(Comparator.comparingInt(v -> Integer.parseInt(v.getVersionId().substring(1))))
                .toList();
        for (int i = 0; i <= versions.size() - 4; i++) {
            iamService.deletePolicyVersion(policyArn, versions.get(i).getVersionId());
        }
        r.getAttributes().put("DefaultVersionId", publish.get().getVersionId());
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
        snapshot.put("previousDocument", update.previousDocument());
        snapshot.set("previousTargets", MAPPER.valueToTree(update.previousTargets()));
        changes.byKind().forEach((kind, principals) -> snapshot.set(kind, MAPPER.valueToTree(principals)));
        resource.getAttributes().put(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    /** Puts back the document and attachments an in-place update changed, or returns false when it kept no snapshot. */
    private boolean rollbackInPlaceUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        String policyArn = resource.getPhysicalId();
        Map<String, String> previousTargets = new HashMap<>();
        snapshot.path("previousTargets").properties().forEach(target ->
                previousTargets.put(target.getKey(), JsonNodes.asText(target.getValue())));
        AttachmentChanges changes = new AttachmentChanges();
        changes.byKind().forEach((kind, principals) -> principals.addAll(storedNames(snapshot.path(kind))));
        IllegalStateException failure = new IllegalStateException("Could not roll back " + policyArn);
        if (!undo(failure, resource, policyArn, changes, new InPlaceUpdate(
                CfnRollback.snapshotText(snapshot, "previousDocument"), previousTargets))) {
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

    /**
     * The names a snapshot holds of one kind of principal. One stored before holds each name with the ID it had,
     * which is not read: the rollback goes to the principal the name names.
     */
    private static List<String> storedNames(JsonNode stored) {
        List<String> names = new ArrayList<>();
        if (stored.isObject()) {
            names.addAll(stored.propertyNames());
        } else {
            stored.forEach(name -> names.add(JsonNodes.asText(name)));
        }
        return names;
    }

    private static boolean attemptPrincipalCleanup(RuntimeException failure, String policyArn, String type,
                                                   Set<String> names, Consumer<String> action, String operation) {
        boolean succeeded = true;
        List<String> reversed = new ArrayList<>(names);
        Collections.reverse(reversed);
        for (String name : reversed) {
            String preposition = "reattach".equals(operation) ? " to " : " from ";
            String description = operation + " policy " + policyArn + preposition + type + " " + name;
            if (!CfnRollback.attemptIamCleanup(failure, description, () -> action.accept(name))) {
                succeeded = false;
            }
        }
        return succeeded;
    }

    /** The principals a provision attached and detached, by name. */
    private static final class AttachmentChanges {
        private final Set<String> attachedRoles = new LinkedHashSet<>();
        private final Set<String> attachedUsers = new LinkedHashSet<>();
        private final Set<String> attachedGroups = new LinkedHashSet<>();
        private final Set<String> detachedRoles = new LinkedHashSet<>();
        private final Set<String> detachedUsers = new LinkedHashSet<>();
        private final Set<String> detachedGroups = new LinkedHashSet<>();

        private Map<String, Set<String>> byKind() {
            return Map.of("attachedRoles", attachedRoles, "attachedUsers", attachedUsers,
                    "attachedGroups", attachedGroups, "detachedRoles", detachedRoles,
                    "detachedUsers", detachedUsers, "detachedGroups", detachedGroups);
        }
    }

    /**
     * What an update that kept its policy replaced on it, apart from the attachments. The document is null
     * once an undo has published it, so that a retry does not publish it twice.
     */
    private record InPlaceUpdate(String previousDocument, Map<String, String> previousTargets) {
    }

    private record PrincipalDetachAction(List<String> previousNames, List<String> desiredNames,
                                         BiConsumer<String, String> detach, Set<String> detached) {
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
     * Carries a new policy the failed update could not remove, with the targets its delete detaches, the
     * snapshot of an in-place update it could not undo, and the default version that update left.
     */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        ReplacementCleanup.mergeDisplaced(previous, attempted);
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR);
        String defaultVersionId = attempted.getAttributes().get("DefaultVersionId");
        if (defaultVersionId != null && Objects.equals(previous.getPhysicalId(), attempted.getPhysicalId())) {
            previous.getAttributes().put("DefaultVersionId", defaultVersionId);
        }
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
        for (String key : TARGET_ATTRIBUTES) {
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
     * Deletes one policy of a replacement, detaching the targets recorded for that policy. It goes to the policy
     * the ARN names, as the delete handler's input is the type's primaryIdentifier, PolicyArn.
     */
    private void deleteReplaced(StackResource resource, String policyArn) {
        StackResource policy = new StackResource();
        policy.setLogicalId(resource.getLogicalId());
        policy.setResourceType(TYPE);
        policy.setPhysicalId(policyArn);
        replacementTargets(resource).path(policyArn).properties().forEach(target ->
                policy.getAttributes().put(target.getKey(), JsonNodes.asText(target.getValue())));
        IamManagedPolicyDeletes.detachAndDeletePolicy(iamService, policy);
    }

    @Override
    public void delete(StackResource resource, String region) {
        IamManagedPolicyDeletes.detachAndDeletePolicy(iamService, resource);
    }
}
