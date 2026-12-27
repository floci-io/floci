package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

/**
 * CloudFormation provisioning for {@code AWS::IAM::Role}, moved out of the
 * former CloudFormation monolith's switch. The other IAM types (User, AccessKey, Policy,
 * ManagedPolicy, InstanceProfile) still live there and share {@link CfnRollback} with this class.
 */
@ApplicationScoped
public class IamRoleCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamRoleCfnProvisioner.class);

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String DURATION_SNAPSHOT_ATTR = "__FlociRoleDurationSnapshot";

    private static final String INLINE_NAMES_ATTR = "__FlociInlinePolicyNames";
    private static final String MANAGED_ARNS_ATTR = "__FlociManagedPolicyArns";
    private static final String TAG_KEYS_ATTR = "__FlociRoleTagKeys";

    private final IamService iamService;

    @Inject
    public IamRoleCfnProvisioner(IamService iamService) {
        this.iamService = iamService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::IAM::Role");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        String existingRoleName = r.getPhysicalId();
        String roleName = ctx.resolveOptional(props, "RoleName");
        if (roleName == null || roleName.isBlank()) {
            roleName = existingRoleName != null && !existingRoleName.isBlank()
                    ? existingRoleName
                    : ctx.generatePhysicalName(r.getLogicalId(), 64, false);
        }
        final String resolvedRoleName = roleName;
        if (existingRoleName != null && !existingRoleName.equals(resolvedRoleName)) {
            throw new AwsException("ValidationError",
                    "Updating RoleName requires resource replacement, which is not supported.", 400);
        }
        JsonNode assumeDocNode = props != null ? props.get("AssumeRolePolicyDocument") : null;
        String resolvedAssumeDoc = assumeDocNode != null ? ctx.engine().resolveJsonAttributeStrict(assumeDocNode) : null;
        String assumeDoc = resolvedAssumeDoc != null
                ? resolvedAssumeDoc
                : "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        String path = ctx.resolveOptional(props, "Path");
        if (path == null) {
            path = "/";
        }
        String description = ctx.resolveOptional(props, "Description");
        // An update that drops the description clears it. One the stack never declared stays.
        String updatedDescription = description == null && ctx.previouslyDeclared("Description") ? "" : description;
        Integer declaredDuration = ctx.resolveOptionalInt(props, "MaxSessionDuration");
        int maxSessionDuration = declaredDuration != null ? declaredDuration : 3600;
        MultivaluedMap<String, String> durationParams = new MultivaluedHashMap<>();
        durationParams.putSingle("RoleName", resolvedRoleName);
        durationParams.putSingle("MaxSessionDuration", Integer.toString(maxSessionDuration));
        IamRequestShapes.check("UpdateRole", durationParams);
        List<String> managedPolicyArns = ctx.resolveStringList(props, "ManagedPolicyArns");
        // Blank means absent: Fn::If with Ref AWS::NoValue resolves to "" (CDK bootstrap does this).
        String templateBoundary = ctx.resolveOrDefault(props, "PermissionsBoundary", null);
        // A stack a delegation created caps every role it provisions, the guide limiting roles
        // "created or managed through temporary access". The cap is the customer's registration
        // rather than a choice of the template, so it wins over a boundary the template names, the
        // same way it wins over one a CreateRole call names.
        String permissionsBoundary = ctx.delegatedRoleBoundaryArn() != null
                ? ctx.delegatedRoleBoundaryArn() : templateBoundary;
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        checkTemplateTags(resolvedRoleName, tags);

        IamRole role;
        boolean createdRole = false;
        // The tag keys the previous deployment recorded as the stack's, set only on the adoption path.
        Set<String> ownedTagKeys = null;
        // The adopted role's values before this attempt, which tell what the attempt changes.
        String priorAssumeRolePolicyDocument = null;
        String priorPermissionsBoundary = null;
        int priorMaxSessionDuration = 3600;
        // What the role had before this attempt changed anything. The attempt adds what it writes.
        ObjectNode snapshot;
        try {
            role = iamService.createRole(resolvedRoleName, path, assumeDoc, description, maxSessionDuration, tags,
                    permissionsBoundary);
            createdRole = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            snapshot = takeSnapshot(r, role, Set.of());
        } catch (AwsException e) {
            boolean stackAlreadyOwnsRole = existingRoleName != null
                    && existingRoleName.equals(resolvedRoleName);
            if (!stackAlreadyOwnsRole || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            // Same-stack update/retry: both the physical name and immutable role ID must match.
            // A role deleted out of band and recreated under the same name belongs to its new owner.
            role = iamService.getRole(resolvedRoleName);
            String existingRoleId = r.getAttributes().get("RoleId");
            if (existingRoleId == null || existingRoleId.isBlank()
                    || !existingRoleId.equals(role.getRoleId())) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                throw e;
            }
            // createRole() only runs on first create; adopting an existing role on update must
            // still apply this template's current AssumeRolePolicyDocument, or a changed trust
            // policy is silently dropped while the stack still reports UPDATE_COMPLETE.
            //
            // Deliberately not re-fetching the role afterward: everything read from `role` below
            // (Arn, RoleId, AttachedPolicyArns) is unaffected by a trust-policy update, and a
            // failing re-fetch here would escape before the failure-cleanup block below can
            // restore the trust policy, leaving the new document active despite a rolled-back
            // update.
            // Pass existingRoleId through so IamService re-verifies identity atomically with the
            // write, closing the gap between the check above and this call: a role deleted and
            // recreated under the same name in between would otherwise silently receive an update
            // meant for the role this stack actually owns.
            ownedTagKeys = Ec2Tags.ownedKeys(r, TAG_KEYS_ATTR, ctx);
            Set<String> touchedTagKeys = Ec2Tags.touched(ownedTagKeys, tags);
            // One a skipped rollback left still describes the state to go back to.
            snapshot = requiresUpdateRecovery(r) ? continueSnapshot(r, role, touchedTagKeys)
                    : takeSnapshot(r, role, touchedTagKeys);
            storeSnapshot(r, snapshot);
            priorAssumeRolePolicyDocument = role.getAssumeRolePolicyDocument();
            priorPermissionsBoundary = role.getPermissionsBoundaryArn();
            priorMaxSessionDuration = role.getMaxSessionDuration();
            iamService.updateAssumeRolePolicy(resolvedRoleName, assumeDoc, existingRoleId);
        }

        r.setPhysicalId(resolvedRoleName);
        r.getAttributes().put("Arn", role.getArn());
        r.getAttributes().put("RoleId", role.getRoleId());

        // What the previous execution of this resource wrote, so an update can take out what the
        // template stopped declaring. Only these names are removed, which leaves inline policies and
        // attachments added out of band alone.
        Set<String> previousInlineNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        Set<String> previousManagedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);

        String roleId = role.getRoleId();
        Set<String> originalPolicyArns = new HashSet<>(role.getAttachedPolicyArns());
        List<String> canonicalPolicyArns = new ArrayList<>();
        LinkedHashSet<String> attachedByThisAttempt = new LinkedHashSet<>();
        ObjectNode attachedPolicyIds = MAPPER.createObjectNode();
        LinkedHashSet<String> detachedByThisAttempt = new LinkedHashSet<>();
        Map<String, String> originalInlinePolicies = new HashMap<>(role.getInlinePolicies());
        LinkedHashSet<String> inlineWrittenByThisAttempt = new LinkedHashSet<>();
        // The documents this attempt changed, null for a policy it removed.
        Map<String, String> inlineChanges = new LinkedHashMap<>();
        String changedTrust = createdRole || Objects.equals(assumeDoc, priorAssumeRolePolicyDocument)
                ? null : assumeDoc;
        Set<String> ownedTags = ownedTagKeys;
        boolean boundaryChangedByThisAttempt = false;
        try {
            if (!createdRole && updatedDescription != null) {
                updateDescription(snapshot, resolvedRoleName, updatedDescription, roleId);
            }
            if (!createdRole && maxSessionDuration != priorMaxSessionDuration) {
                iamService.updateRole(resolvedRoleName, null, maxSessionDuration, roleId);
            }
            // createRole() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the role has one and the template dropped it.
            // ID-verified like the trust-policy write, here and in the rollback restore.
            if (!createdRole && !Objects.equals(permissionsBoundary, priorPermissionsBoundary)) {
                applyPermissionsBoundary(resolvedRoleName, permissionsBoundary, roleId);
                boundaryChangedByThisAttempt = true;
            }

            // Tags run inside the same protected block: on an update that adopts the role they are
            // driven to what the template declares, untagging only the keys the previous execution
            // recorded as the stack's, so a tag added outside the stack stays.
            if (ownedTags != null) {
                changeRole(resolvedRoleName, roleId, () -> reconcileTags(resolvedRoleName, ownedTags, tags));
            }

            for (String policyArn : managedPolicyArns) {
                String canonicalArn = iamService.canonicalPolicyArn(policyArn);
                iamService.withVerifiedRole(resolvedRoleName, roleId, current -> {
                    boolean alreadyAttached = current.getAttachedPolicyArns().contains(canonicalArn);
                    iamService.attachRolePolicy(resolvedRoleName, canonicalArn);
                    if (!alreadyAttached && !originalPolicyArns.contains(canonicalArn)) {
                        attachedByThisAttempt.add(canonicalArn);
                        IamUpdateUndo.putPolicyIds(attachedPolicyIds, iamService, List.of(canonicalArn), null);
                    }
                    return current;
                });
                canonicalPolicyArns.add(canonicalArn);
            }

            // Inline policies run inside the same protected block: a failure here used to leave
            // the created role, its managed attachments and any earlier inline writes behind,
            // because rollback only deletes resources that reached CREATE_COMPLETE.
            Map<String, String> desiredInlinePolicies = new LinkedHashMap<>();
            if (props != null && props.has("Policies")) {
                for (JsonNode policy : props.get("Policies")) {
                    String declaredName = ctx.resolveOptional(policy, "PolicyName");
                    if (declaredName == null || declaredName.isBlank()) {
                        // PolicyName is a required property of AWS::IAM::Role Policies. Generating
                        // one produced a fresh name on every execution, so an update accumulated
                        // copies of the same policy instead of replacing it.
                        throw new AwsException("ValidationError",
                                "An inline policy on role " + resolvedRoleName + " has no PolicyName.", 400);
                    }
                    final String policyName = declaredName;
                    JsonNode document = policy.get("PolicyDocument");
                    if (document == null || document.isNull()) {
                        // Skipping it and reporting CREATE_COMPLETE without the declared policy is
                        // the same class of bug as #1952 itself.
                        throw new AwsException("ValidationError",
                                "Inline policy '" + policyName + "' on role " + resolvedRoleName
                                + " has no PolicyDocument.", 400);
                    }
                    desiredInlinePolicies.put(policyName, ctx.engine().resolveJsonAttributeStrict(document));
                }
            }

            // Anything the previous execution wrote and this template no longer declares. Without
            // this the role keeps permissions the stack stopped declaring while the stack still
            // reports UPDATE_COMPLETE, which is the failure mode #1952 is about one level over.
            // A tracked policy that is already gone is skipped rather than deleted again. Both IAM
            // calls raise NoSuchEntity on an absent target, which would fail an update whose desired
            // end state, the policy not being on the role, already holds.
            for (String stale : previousInlineNames) {
                if (!desiredInlinePolicies.containsKey(stale)
                        && originalInlinePolicies.containsKey(stale)) {
                    changeRole(resolvedRoleName, roleId, () -> iamService.deleteRolePolicy(resolvedRoleName, stale));
                    inlineChanges.put(stale, null);
                }
            }
            // Free the quota held by renamed policies before writing their replacements.
            for (Map.Entry<String, String> policy : desiredInlinePolicies.entrySet()) {
                changeRole(resolvedRoleName, roleId,
                        () -> iamService.putRolePolicy(resolvedRoleName, policy.getKey(), policy.getValue()));
                inlineWrittenByThisAttempt.add(policy.getKey());
                if (!policy.getValue().equals(originalInlinePolicies.get(policy.getKey()))) {
                    inlineChanges.put(policy.getKey(), policy.getValue());
                }
            }
            for (String stale : previousManagedArns) {
                if (!canonicalPolicyArns.contains(stale) && originalPolicyArns.contains(stale)) {
                    changeRole(resolvedRoleName, roleId, () -> iamService.detachRolePolicy(resolvedRoleName, stale));
                    detachedByThisAttempt.add(stale);
                }
            }
        } catch (RuntimeException failure) {
            recordChanges(snapshot, inlineChanges, attachedByThisAttempt, attachedPolicyIds, detachedByThisAttempt,
                    changedTrust, boundaryChangedByThisAttempt, permissionsBoundary);
            JsonNode written = snapshot;
            boolean undone = CfnRollback.attemptIamCleanup(failure,
                    "undo the changes to role " + resolvedRoleName, () -> undoUpdate(written));
            if (createdRole) {
                undone &= CfnRollback.attemptIamCleanup(failure, "delete role " + resolvedRoleName,
                        () -> iamService.deleteRole(resolvedRoleName, roleId));
                if (undone) {
                    r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                }
            } else {
                if (undone) {
                    // Nothing is left for the stack rollback, which must not take a later edit for the update's.
                    snapshot.set("changes", MAPPER.createObjectNode());
                }
                storeSnapshot(r, snapshot);
            }
            throw failure;
        }

        if (!createdRole) {
            recordChanges(snapshot, inlineChanges, attachedByThisAttempt, attachedPolicyIds, detachedByThisAttempt,
                    changedTrust, boundaryChangedByThisAttempt, permissionsBoundary);
            storeSnapshot(r, snapshot);
        }

        // What the next execution compares its template against.
        CfnTrackedSets.write(r, INLINE_NAMES_ATTR, inlineWrittenByThisAttempt);
        CfnTrackedSets.write(r, MANAGED_ARNS_ATTR, canonicalPolicyArns);
        Ec2Tags.recordKeys(r, TAG_KEYS_ATTR, tags);
    }

    /** What {@code role} and its resource have before an update, for {@link #undoUpdate}. */
    private ObjectNode takeSnapshot(StackResource resource, IamRole role, Set<String> managedTagKeys) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", role.getRoleName());
        snapshot.put("id", role.getRoleId());
        snapshot.put("duration", role.getMaxSessionDuration());
        snapshot.set("otherConfiguration", otherConfiguration(role));
        IamUpdateUndo.putPolicyIds(snapshot.putObject("policyIds"), iamService, role.getAttachedPolicyArns(),
                role.getPermissionsBoundaryArn());
        CfnRollback.putTagSnapshot(snapshot, managedTagKeys, role.getTags());
        snapshot.set("attributes", MAPPER.valueToTree(resource.getAttributes()));
        return snapshot;
    }

    /** The snapshot a skipped rollback left, with the tags that only the update now starting touches. */
    private static ObjectNode continueSnapshot(StackResource resource, IamRole role, Set<String> managedTagKeys) {
        ObjectNode snapshot = (ObjectNode) readSnapshot(resource);
        List<String> earlierKeys = CfnRollback.snapshotTagKeys(snapshot);
        Map<String, String> tags = new HashMap<>(role.getTags());
        tags.keySet().removeAll(earlierKeys);
        tags.putAll(CfnRollback.snapshotTags(snapshot));
        Set<String> keys = new LinkedHashSet<>(managedTagKeys);
        keys.addAll(earlierKeys);
        CfnRollback.putTagSnapshot(snapshot, keys, tags);
        return snapshot;
    }

    private static void storeSnapshot(StackResource resource, ObjectNode snapshot) {
        resource.getAttributes().put(DURATION_SNAPSHOT_ATTR, snapshot.toString());
    }

    /** Runs a write to the role of this resource, refused when another role took its name since. */
    private void changeRole(String roleName, String roleId, Runnable write) {
        iamService.withVerifiedRole(roleName, roleId, role -> {
            write.run();
            return role;
        });
    }

    /**
     * Adds what an update wrote to its snapshot, so the rollback undoes only that and can tell it
     * from a later write. A snapshot a skipped rollback left keeps the changes it already lists.
     */
    private void recordChanges(ObjectNode snapshot, Map<String, String> inline, Collection<String> attached,
                               ObjectNode attachedPolicyIds, Collection<String> detached, String changedTrust,
                               boolean boundaryChanged, String boundary) {
        // Apart from the IDs from before the update, as it can attach the policy that was the boundary.
        snapshot.withObject("/attachedPolicyIds").setAll(attachedPolicyIds);
        ObjectNode changes = snapshot.withObject("/changes");
        ObjectNode inlineChanges = changes.withObject("/inline");
        inline.forEach((name, document) -> inlineChanges.put(name, document));
        Set<String> managed = new TreeSet<>(attached);
        managed.addAll(detached);
        changes.path("managed").forEach(arn -> managed.add(JsonNodes.asText(arn)));
        changes.set("managed", MAPPER.valueToTree(managed));
        if (changedTrust != null) {
            changes.put("trust", changedTrust);
        }
        if (boundaryChanged) {
            changes.put("boundary", boundary == null ? null : iamService.canonicalPolicyArn(boundary));
        }
    }

    /**
     * Sets the description of the verified role and records in the update's snapshot what it wrote, and what
     * it replaced unless the snapshot has an older one. IAM can only clear a description to the empty string,
     * so a role without one counts as having an empty one.
     */
    private void updateDescription(ObjectNode snapshot, String roleName, String description, String roleId) {
        iamService.withVerifiedRole(roleName, roleId, role -> {
            if (description.equals(role.getDescription())) {
                return role;
            }
            String prior = Objects.requireNonNullElse(role.getDescription(), "");
            iamService.updateRole(roleName, description, 0, roleId);
            if (!snapshot.has("description")) {
                snapshot.put("description", prior);
            }
            snapshot.withObject("/changes").put("description", description);
            return role;
        });
    }

    private void restoreDescription(String roleName, String prior, String written, String roleId) {
        iamService.withVerifiedRole(roleName, roleId, role -> {
            if (IamUpdateUndo.needsRestore("role", roleName, "description", prior, written,
                    Objects.requireNonNullElse(role.getDescription(), ""))) {
                iamService.updateRole(roleName, prior, 0, roleId);
            }
            return role;
        });
    }

    private static JsonNode readSnapshot(StackResource resource) {
        try {
            return MAPPER.readTree(resource.getAttributes().get(DURATION_SNAPSHOT_ATTR));
        } catch (JacksonException e) {
            throw new IllegalStateException("Invalid IAM role rollback snapshot", e);
        }
    }

    /**
     * Holds the template's tags to the constraints IAM's {@code TagRole} request shape declares, the
     * same reading a {@code TagRole} request gets: a key or value outside its pattern, or more tags
     * than the 50 the list allows, fails the resource before anything exists, the way
     * {@code CreateRole} fails the whole request when one tag is invalid. The per-role 50-tag quota
     * itself stays with {@code createRole} and {@code tagRole}, which count the tags the role
     * already carries.
     */
    private void checkTemplateTags(String roleName, Map<String, String> tags) {
        if (tags.isEmpty()) {
            return;
        }
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("RoleName", roleName);
        int index = 1;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            String member = "Tags.member." + index;
            params.putSingle(member + ".Key", tag.getKey());
            params.putSingle(member + ".Value", tag.getValue());
            index++;
        }
        IamRequestShapes.check("TagRole", params);
    }

    /**
     * Drives a role's tags to {@code desired} through the role's own {@code UntagRole} and
     * {@code TagRole}: the one path an update and its rollback take. Only {@code managedKeys}
     * absent from {@code desired} are removed, so a tag added outside the stack stays.
     */
    private void reconcileTags(String roleName, Collection<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> iamService.untagRole(roleName, dropped),
                added -> iamService.tagRole(roleName, added));
    }

    private JsonNode otherConfiguration(IamRole role) {
        ObjectNode configuration = MAPPER.createObjectNode();
        configuration.put("trust", role.getAssumeRolePolicyDocument());
        configuration.put("boundary", role.getPermissionsBoundaryArn());
        configuration.set("inline", MAPPER.valueToTree(role.getInlinePolicies()));
        configuration.set("managed", MAPPER.valueToTree(new TreeSet<>(role.getAttachedPolicyArns())));
        return configuration;
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!requiresUpdateRecovery(resource)) {
            return false;
        }
        JsonNode snapshot = readSnapshot(resource);
        if (!undoUpdate(snapshot)) {
            return false;
        }
        resource.getAttributes().clear();
        snapshot.path("attributes").properties().forEach(attribute ->
                resource.getAttributes().put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        return true;
    }

    /**
     * Undoes an update that finished or failed halfway, under one lock and only on the role it changed.
     * Returns whether nothing the update may have changed is left.
     */
    private boolean undoUpdate(JsonNode snapshot) {
        String roleName = JsonNodes.asText(snapshot.path("name"));
        String roleId = JsonNodes.asText(snapshot.path("id"));
        return iamService.withVerifiedRole(roleName, roleId, role -> {
            IamUpdateUndo undo = new IamUpdateUndo(iamService, "role", roleName, snapshot.path("otherConfiguration"),
                    snapshot.path("changes"), snapshot.path("policyIds"));
            undo.attempt(() -> iamService.updateRole(roleName, null,
                    JsonNodes.asInt(snapshot.path("duration"), 0), roleId));
            if (snapshot.path("changes").has("description")) {
                undo.attempt(() -> restoreDescription(roleName, CfnRollback.snapshotText(snapshot, "description"),
                        CfnRollback.snapshotText(snapshot.path("changes"), "description"), roleId));
            }
            // Tags are put back from the snapshot the update took, like the duration: the touched keys
            // that the role had get their prior value again, and one the update added is removed.
            undo.attempt(() -> reconcileTags(roleName, CfnRollback.snapshotTagKeys(snapshot),
                    CfnRollback.snapshotTags(snapshot)));
            restoreOtherConfiguration(undo, snapshot, role);
            undo.throwFirstFailure();
            // A snapshot without the update's changes cannot tell them from a later edit, so any
            // difference that is left may be a change the rollback did not undo.
            return snapshot.has("changes") || snapshot.path("otherConfiguration").equals(otherConfiguration(role));
        });
    }

    /**
     * Undoes the changes the update recorded to the trust policy, managed policies, boundary and
     * inline policies, in the order of {@link IamUpdateUndo#restoreUnderBoundary}.
     */
    private void restoreOtherConfiguration(IamUpdateUndo undo, JsonNode snapshot, IamRole role) {
        String roleName = role.getRoleName();
        String roleId = role.getRoleId();
        JsonNode prior = snapshot.path("otherConfiguration");
        JsonNode changes = snapshot.path("changes");
        Set<String> liveArns = Set.copyOf(role.getAttachedPolicyArns());
        Map<String, IamUpdateUndo.InlineChange> inline = new LinkedHashMap<>();
        changes.path("inline").propertyNames().forEach(name -> inline.put(name, new IamUpdateUndo.InlineChange(
                CfnRollback.snapshotText(prior.path("inline"), name),
                CfnRollback.snapshotText(changes.path("inline"), name))));

        undo.restoreValue("trust", "trust policy", role.getAssumeRolePolicyDocument(),
                trust -> iamService.restoreAssumeRolePolicy(roleName, trust, roleId));
        undo.removeAdded("managed", liveArns, policyArn -> {
            undo.requireSamePolicy(snapshot.path("attachedPolicyIds"), policyArn, "detach it from");
            iamService.detachRolePolicy(roleName, policyArn);
        });
        if (!undo.restoreUnderBoundary(snapshot.path("policyIds"), inline,
                boundedRole(undo, inline, roleName, roleId))) {
            return;
        }
        undo.addRemoved("managed", liveArns, policyArn -> {
            undo.requireSamePolicy(policyArn, "restore it on");
            iamService.attachRolePolicy(roleName, policyArn);
        });
    }

    private IamUpdateUndo.BoundedPrincipal boundedRole(IamUpdateUndo undo,
                                                       Map<String, IamUpdateUndo.InlineChange> inline,
                                                       String roleName, String roleId) {
        return new IamUpdateUndo.BoundedPrincipal() {
            @Override
            public String boundary() {
                return iamService.getRole(roleName).getPermissionsBoundaryArn();
            }

            @Override
            public void applyBoundary(String boundaryArn) {
                applyPermissionsBoundary(roleName, boundaryArn, roleId);
            }

            @Override
            public Map<String, String> inlinePolicies() {
                return iamService.getRole(roleName).getInlinePolicies();
            }

            @Override
            public boolean hasOtherGrantOfUpdate() {
                return !undo.added("managed", iamService.getRole(roleName).getAttachedPolicyArns()).isEmpty();
            }

            @Override
            public void undoInline(String name) {
                IamUpdateUndo.InlineChange change = inline.get(name);
                if (undo.needsRestore("inline policy " + name, change.before(), change.after(),
                        inlinePolicies().get(name))) {
                    putBackInlinePolicy(roleName, name, change.before());
                }
            }

            @Override
            public void reinstateInline(String name, String document, String current) {
                putBackInlinePolicy(roleName, name, document);
            }
        };
    }

    private void putBackInlinePolicy(String roleName, String name, String document) {
        if (document == null) {
            iamService.deleteRolePolicy(roleName, name);
        } else {
            iamService.restoreRolePolicy(roleName, name, document);
        }
    }

    private void applyPermissionsBoundary(String roleName, String boundaryArn, String roleId) {
        if (boundaryArn == null) {
            iamService.deleteRolePermissionsBoundary(roleName, roleId);
        } else {
            iamService.putRolePermissionsBoundary(roleName, boundaryArn, roleId);
        }
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return requiresUpdateRecovery(resource);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return resource.getAttributes().containsKey(DURATION_SNAPSHOT_ATTR);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        clearUpdate(resource);
        return UpdateCleanupResult.notApplicable();
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(DURATION_SNAPSHOT_ATTR);
    }

    /**
     * Deletes the role this resource created. Another one that took its name since is left alone, and the
     * resource counts as deleted, as its own role is gone. A resource stored without a role ID goes by name,
     * and so does every Cloud Control delete, which has no logical ID: DeleteResource must not report
     * success while the role it names is still there.
     */
    @Override
    public void delete(StackResource resource, String region) {
        String roleId = resource.getLogicalId() == null ? null : resource.getAttributes().get("RoleId");
        deleteRole(resource.getPhysicalId(), roleId == null || roleId.isBlank() ? null : roleId);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        deleteRole(physicalId, null);
    }

    private void deleteRole(String roleName, String expectedRoleId) {
        try {
            iamService.getRole(roleName);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM role already gone, treating as deleted: {0}", roleName);
            return;
        }
        // EntityAlreadyExists is how IamService refuses a role with another ID.
        CfnDeletes.safeDelete("IAM role", roleName,
                () -> iamService.withVerifiedRole(roleName, expectedRoleId, role -> {
                    clearAndDelete(role, expectedRoleId);
                    return role;
                }), "EntityAlreadyExists");
    }

    private void clearAndDelete(IamRole role, String expectedRoleId) {
        String roleName = role.getRoleName();
        // Asked before anything is cleared: the delete can be refused for an instance profile
        // this stack does not own, and nothing takes a role out of one on the caller's behalf, so
        // detaching first would leave a role that is still there and no longer has its policies.
        iamService.requireNotHeldByAnInstanceProfile(roleName);
        for (String policyArn : new ArrayList<>(role.getAttachedPolicyArns())) {
            iamService.detachRolePolicy(roleName, policyArn);
        }
        for (String policyName : new ArrayList<>(role.getInlinePolicies().keySet())) {
            iamService.deleteRolePolicy(roleName, policyName);
        }
        iamService.deleteRole(roleName, expectedRoleId);
    }
}
