package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.services.iam.IamService.StoredInlinePolicyChange;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamUser;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

/**
 * CloudFormation provisioning for {@code AWS::IAM::User}, moved out of the
 * former CloudFormation monolith's switch.
 */
@ApplicationScoped
public class IamUserCfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(IamUserCfnProvisioner.class);

    private static final String INLINE_NAMES_ATTR = "__FlociInlinePolicyNames";
    private static final String MANAGED_ARNS_ATTR = "__FlociManagedPolicyArns";
    private static final String GROUPS_ATTR = "__FlociGroups";
    private static final String SNAPSHOT_ATTR = CfnRollback.USER_UPDATE_SNAPSHOT_ATTR;

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final IamService iamService;

    @Inject
    public IamUserCfnProvisioner(IamService iamService) {
        this.iamService = iamService;
    }

    /** {@code document} is what the change left, null when it removed the policy. */
    private record InlinePolicyUndo(String name, String document, InlinePolicyChange change) {}

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::IAM::User");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one a skipped rollback left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        String userName = ctx.stablePhysicalName(ctx.resolveOptional(props, "UserName"),
                r.getLogicalId(), 64, false);
        final String resolvedUserName = userName;
        if (ctx.isUpdate() && !ctx.priorPhysicalId().equals(resolvedUserName)) {
            throw new AwsException("ValidationError",
                    "Updating UserName requires resource replacement, which is not supported.", 400);
        }

        String path = ctx.resolveOptional(props, "Path");
        if (path == null) {
            path = "/";
        }
        final String resolvedPath = path;

        List<String> managedPolicyArns = ctx.resolveStringList(props, "ManagedPolicyArns");
        List<String> groups = ctx.resolveStringList(props, "Groups");
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        // Blank means absent: Fn::If with Ref AWS::NoValue resolves to "" (CDK bootstrap does this).
        String permissionsBoundary = ctx.resolveOrDefault(props, "PermissionsBoundary", null);

        IamUser user;
        boolean createdUser = false;
        // What the user had before this attempt changed anything. The attempt adds what it writes.
        ObjectNode snapshot;
        try {
            user = iamService.createUser(resolvedUserName, resolvedPath, permissionsBoundary);
            createdUser = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
            snapshot = snapshot(r, user);
        } catch (AwsException e) {
            if (!ctx.reusesPriorEntity(resolvedUserName) || !"EntityAlreadyExists".equals(e.getErrorCode())) {
                throw e;
            }
            // The stack acts on the user its physical name names, as AWS's handlers go by the schema's
            // primaryIdentifier (UserName); the schema gives a user no ID at all.
            snapshot = iamService.withUser(resolvedUserName, current -> {
                ObjectNode taken = snapshot(r, current);
                if (!resolvedPath.equals(current.getPath())) {
                    iamService.updateUser(resolvedUserName, null, resolvedPath);
                    taken.withObject("/changes").put("path", iamService.getUser(resolvedUserName).getPath());
                }
                return taken;
            });
            user = iamService.getUser(resolvedUserName);
        }

        r.setPhysicalId(resolvedUserName);
        r.getAttributes().put("Arn", user.getArn());

        Set<String> previousInlineNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        Set<String> previousManagedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);
        Set<String> previousGroups = CfnTrackedSets.read(r, GROUPS_ATTR);

        Map<String, String> originalInlinePolicies = new HashMap<>(user.getInlinePolicies());
        // By the key IAM has each tag under: the value from before the write and the one written, null for none.
        Map<String, String> tagsBefore = new LinkedHashMap<>();
        Map<String, String> tagChanges = new LinkedHashMap<>();

        // Groups by name and managed policies by ARN, as the type names them.
        LinkedHashSet<String> groupsAddedByThisAttempt = new LinkedHashSet<>();
        LinkedHashSet<String> groupsRemovedByThisAttempt = new LinkedHashSet<>();
        List<String> canonicalPolicyArns = new ArrayList<>();
        LinkedHashSet<String> attachedByThisAttempt = new LinkedHashSet<>();
        LinkedHashSet<String> detachedByThisAttempt = new LinkedHashSet<>();
        LinkedHashSet<String> inlineWrittenByThisAttempt = new LinkedHashSet<>();
        List<InlinePolicyUndo> inlineChanges = new ArrayList<>();

        try {
            // createUser() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the user has one and the template dropped it.
            if (!createdUser) {
                changeBoundary(snapshot, resolvedUserName, permissionsBoundary);
            }

            for (String groupName : groups) {
                iamService.withUser(resolvedUserName, current -> {
                    if (!current.getGroupNames().contains(groupName)) {
                        iamService.addUserToGroup(groupName, resolvedUserName);
                        groupsAddedByThisAttempt.add(groupName);
                    }
                    return current;
                });
            }

            for (String policyArn : managedPolicyArns) {
                String canonicalArn = iamService.canonicalPolicyArn(policyArn);
                iamService.withUser(resolvedUserName, current -> {
                    if (!current.getAttachedPolicyArns().contains(canonicalArn)) {
                        iamService.attachUserPolicy(resolvedUserName, canonicalArn);
                        attachedByThisAttempt.add(canonicalArn);
                    }
                    return current;
                });
                canonicalPolicyArns.add(canonicalArn);
            }

            Map<String, String> desiredInlinePolicies = new LinkedHashMap<>();
            if (props != null && props.has("Policies")) {
                for (JsonNode policy : props.get("Policies")) {
                    String declaredName = ctx.resolveOptional(policy, "PolicyName");
                    if (declaredName == null || declaredName.isBlank()) {
                        throw new AwsException("ValidationError",
                                "An inline policy on user " + resolvedUserName + " has no PolicyName.", 400);
                    }
                    final String policyName = declaredName;
                    JsonNode document = policy.get("PolicyDocument");
                    if (document == null || document.isNull()) {
                        throw new AwsException("ValidationError",
                                "Inline policy '" + policyName + "' on user " + resolvedUserName
                                        + " has no PolicyDocument.", 400);
                    }
                    desiredInlinePolicies.put(policyName, ctx.engine().resolveJsonAttributeStrict(document));
                }
            }

            for (String stale : previousInlineNames) {
                if (originalInlinePolicies.containsKey(stale)
                        && !originalInlinePolicies.get(stale).equals(desiredInlinePolicies.get(stale))) {
                    inlineChanges.add(new InlinePolicyUndo(stale, null,
                            iamService.deleteUserPolicyWithRollback(resolvedUserName, stale)));
                }
            }
            // Release replaced documents before writing, including policies that retain their names.
            for (Map.Entry<String, String> policy : desiredInlinePolicies.entrySet()) {
                inlineChanges.add(new InlinePolicyUndo(policy.getKey(), policy.getValue(),
                        iamService.putUserPolicyWithRollback(resolvedUserName, policy.getKey(), policy.getValue())));
                inlineWrittenByThisAttempt.add(policy.getKey());
            }
            for (String stale : previousManagedArns) {
                if (!canonicalPolicyArns.contains(stale)) {
                    iamService.withUser(resolvedUserName, current -> {
                        if (current.getAttachedPolicyArns().contains(stale)) {
                            iamService.detachUserPolicy(resolvedUserName, stale);
                            detachedByThisAttempt.add(stale);
                        }
                        return current;
                    });
                }
            }
            for (String stale : previousGroups) {
                if (!groups.contains(stale)) {
                    iamService.withUser(resolvedUserName, current -> {
                        if (current.getGroupNames().contains(stale)) {
                            iamService.removeUserFromGroup(stale, resolvedUserName);
                            groupsRemovedByThisAttempt.add(stale);
                        }
                        return current;
                    });
                }
            }
            if (!createdUser || !tags.isEmpty()) {
                changeTags(resolvedUserName, tags, tagsBefore, tagChanges);
            }
        } catch (RuntimeException failure) {
            recordChanges(snapshot, inlineChanges, attachedByThisAttempt, detachedByThisAttempt,
                    groupsAddedByThisAttempt, groupsRemovedByThisAttempt, tagsBefore, tagChanges);
            JsonNode written = snapshot;
            boolean cleanupSucceeded = CfnRollback.attemptIamCleanup(failure,
                    "undo the changes to user " + resolvedUserName, () -> undoUpdate(written));
            if (createdUser) {
                cleanupSucceeded &= CfnRollback.attemptIamCleanup(failure, "delete user " + resolvedUserName,
                        () -> iamService.deleteUser(resolvedUserName));
                if (cleanupSucceeded) {
                    r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                }
            } else if (!cleanupSucceeded) {
                r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
                r.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        "Could not restore user after failed update: " + failure.getMessage());
            }
            throw failure;
        }

        if (!createdUser) {
            recordChanges(snapshot, inlineChanges, attachedByThisAttempt, detachedByThisAttempt,
                    groupsAddedByThisAttempt, groupsRemovedByThisAttempt, tagsBefore, tagChanges);
            r.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
        }
        CfnTrackedSets.write(r, INLINE_NAMES_ATTR, inlineWrittenByThisAttempt);
        CfnTrackedSets.write(r, MANAGED_ARNS_ATTR, canonicalPolicyArns);
        CfnTrackedSets.write(r, GROUPS_ATTR, groups);
    }

    /** What {@code user} and its resource have before an update, for {@link #rollbackUpdate}. */
    private ObjectNode snapshot(StackResource resource, IamUser user) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", user.getUserName());
        ObjectNode prior = snapshot.putObject("prior");
        prior.put("path", user.getPath());
        snapshot.set("attributes", MAPPER.valueToTree(resource.getAttributes()));
        return snapshot;
    }

    /** Sets another boundary, or none, and records it and the one it replaces in the same step. */
    private void changeBoundary(ObjectNode snapshot, String userName, String boundary) {
        iamService.withUser(userName, user -> {
            String before = user.getPermissionsBoundaryArn();
            if (Objects.equals(boundary, before)) {
                return user;
            }
            snapshot.withObject("/prior").put("boundary", before);
            applyPermissionsBoundary(userName, boundary);
            snapshot.withObject("/changes").put("boundary",
                    iamService.getUser(userName).getPermissionsBoundaryArn());
            return user;
        });
    }

    /** Makes the user's tags {@code desired}, and records what that replaces and writes after each call. */
    private void changeTags(String userName, Map<String, String> desired, Map<String, String> before,
                            Map<String, String> written) {
        iamService.withUser(userName, user -> {
            Map<String, String> live = new HashMap<>(user.getTags());
            Map<String, String> updates = new HashMap<>();
            desired.forEach((key, value) -> {
                if (!value.equals(live.get(key))) {
                    updates.put(key, value);
                }
            });
            List<String> removals = live.keySet().stream().filter(key -> !desired.containsKey(key)).toList();
            if (!updates.isEmpty()) {
                iamService.tagUser(userName, updates);
                updates.forEach((key, value) -> {
                    String storedKey = IamService.storedTagKey(live, key).orElse(key);
                    before.put(storedKey, live.get(storedKey));
                    written.put(storedKey, value);
                });
            }
            if (!removals.isEmpty()) {
                iamService.untagUser(userName, removals);
                removals.forEach(key -> {
                    before.put(key, live.get(key));
                    written.put(key, null);
                });
            }
            return user;
        });
    }

    /**
     * Adds what the update wrote to its snapshot, so the rollback undoes only that and can tell it
     * from a later write. Groups are kept by name, as the type's {@code Groups} names them: the
     * rollback goes to the group the name names then.
     */
    private static void recordChanges(ObjectNode snapshot, List<InlinePolicyUndo> inline,
                                      Collection<String> attached, Collection<String> detached,
                                      Collection<String> groupsAdded, Collection<String> groupsRemoved,
                                      Map<String, String> tagsBefore, Map<String, String> tags) {
        ObjectNode prior = snapshot.withObject("/prior");
        ObjectNode changes = snapshot.withObject("/changes");
        changes.set("inline", MAPPER.valueToTree(storedInlineChanges(inline)));
        prior.set("managed", MAPPER.valueToTree(detached));
        changes.set("managed", MAPPER.valueToTree(union(attached, detached)));
        prior.set("groups", MAPPER.valueToTree(groupsRemoved));
        changes.set("groups", MAPPER.valueToTree(union(groupsAdded, groupsRemoved)));
        ObjectNode priorTags = prior.putObject("tags");
        tagsBefore.forEach(priorTags::put);
        ObjectNode tagChanges = changes.putObject("tags");
        tags.forEach(tagChanges::put);
    }

    /**
     * One change per inline policy, as an update can remove a policy before it writes it again. If someone
     * else wrote it in between, that document is the one to put back. A document can return as long as the
     * user has no more than before the first change.
     */
    private static Map<String, StoredInlinePolicyChange> storedInlineChanges(List<InlinePolicyUndo> changes) {
        Map<String, StoredInlinePolicyChange> byName = new LinkedHashMap<>();
        for (InlinePolicyUndo undo : changes) {
            StoredInlinePolicyChange earlier = byName.get(undo.name());
            String replaced = undo.change().previousDocument();
            boolean continues = earlier != null && Objects.equals(earlier.after(), replaced);
            byName.put(undo.name(), new StoredInlinePolicyChange(continues ? earlier.before() : replaced,
                    undo.document(), changes.getFirst().change().previousSize(), false));
        }
        return byName;
    }

    private static List<String> union(Collection<String> added, Collection<String> removed) {
        return Stream.concat(added.stream(), removed.stream()).toList();
    }

    private void applyPermissionsBoundary(String userName, String boundaryArn) {
        if (boundaryArn == null) {
            iamService.deleteUserPermissionsBoundary(userName);
        } else {
            iamService.putUserPermissionsBoundary(userName, boundaryArn);
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return CfnResourceProvisioner.super.rollbackUpdate(resource);
        }
        undoUpdate(snapshot);
        resource.getAttributes().clear();
        snapshot.path("attributes").properties().forEach(attribute ->
                resource.getAttributes().put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        return true;
    }

    /** Undoes an update that finished or failed halfway, under one lock, on the user of the name it changed. */
    private void undoUpdate(JsonNode snapshot) {
        iamService.withUser(JsonNodes.asText(snapshot.path("name")), user -> {
            undoUpdate(snapshot, user);
            return user;
        });
    }

    /**
     * Undoes the changes the update recorded, the grants it added first. A step that fails does not stop
     * the others, except where {@link IamUpdateUndo#restoreUnderBoundary} holds them back.
     */
    private void undoUpdate(JsonNode stored, IamUser user) {
        String userName = user.getUserName();
        JsonNode snapshot = groupsByName(stored);
        JsonNode changes = snapshot.path("changes");
        IamUpdateUndo undo = new IamUpdateUndo("user", userName, snapshot.path("prior"), changes);
        Set<String> liveArns = Set.copyOf(user.getAttachedPolicyArns());
        List<String> liveGroups = groupNamesOf(userName);

        undo.removeAdded("managed", liveArns, policyArn -> iamService.detachUserPolicy(userName, policyArn));
        undo.removeAdded("groups", liveGroups, groupName -> iamService.removeUserFromGroup(groupName, userName));
        Map<String, StoredInlinePolicyChange> inline = MAPPER.convertValue(changes.path("inline"),
                new TypeReference<LinkedHashMap<String, StoredInlinePolicyChange>>() {});
        Map<String, IamUpdateUndo.InlineChange> inlineChanges = new LinkedHashMap<>();
        inline.forEach((name, change) ->
                inlineChanges.put(name, new IamUpdateUndo.InlineChange(change.before(), change.after())));
        if (undo.restoreUnderBoundary(inlineChanges, boundedUser(undo, inline, userName))) {
            undo.addRemoved("managed", liveArns, policyArn -> iamService.attachUserPolicy(userName, policyArn));
            undo.addRemoved("groups", liveGroups, groupName -> iamService.addUserToGroup(groupName, userName));
        }
        undo.restoreValue("path", "path", user.getPath(),
                path -> iamService.updateUser(userName, null, path));
        restoreTags(undo, snapshot.path("prior").path("tags"), changes.path("tags"), user);
        undo.throwFirstFailure();
    }

    private IamUpdateUndo.BoundedPrincipal boundedUser(IamUpdateUndo undo,
                                                       Map<String, StoredInlinePolicyChange> inline,
                                                       String userName) {
        return new IamUpdateUndo.BoundedPrincipal() {
            @Override
            public String boundary() {
                return iamService.getUser(userName).getPermissionsBoundaryArn();
            }

            @Override
            public void applyBoundary(String boundaryArn) {
                applyPermissionsBoundary(userName, boundaryArn);
            }

            @Override
            public Map<String, String> inlinePolicies() {
                return iamService.getUser(userName).getInlinePolicies();
            }

            @Override
            public boolean hasOtherGrantOfUpdate() {
                return !undo.added("managed", iamService.getUser(userName).getAttachedPolicyArns()).isEmpty()
                        || !undo.added("groups", groupNamesOf(userName)).isEmpty();
            }

            @Override
            public void undoInline(String name) {
                iamService.undoInlinePolicyChange("User", userName, name, inline.get(name));
            }

            @Override
            public void reinstateInline(String name, String document, String current) {
                // The user had this document a moment ago, so it needs no room in the quota.
                iamService.undoInlinePolicyChange("User", userName, name,
                        new StoredInlinePolicyChange(document, current, Long.MAX_VALUE, false));
            }
        };
    }

    private List<String> groupNamesOf(String userName) {
        return iamService.listGroupsForUser(userName).stream().map(IamGroup::getGroupName).toList();
    }

    /**
     * The snapshot with its groups by name. One stored before holds each group by its ID, with the name it had
     * in {@code groupNames}: the rollback goes to the group of that name.
     */
    private static JsonNode groupsByName(JsonNode snapshot) {
        JsonNode names = snapshot.path("groupNames");
        if (names.isMissingNode()) {
            return snapshot;
        }
        ObjectNode byName = (ObjectNode) snapshot.deepCopy();
        for (String part : List.of("prior", "changes")) {
            if (byName.path(part).has("groups")) {
                ArrayNode groups = ((ObjectNode) byName.get(part)).putArray("groups");
                snapshot.path(part).path("groups").forEach(id ->
                        groups.add(CfnRollback.snapshotText(names, JsonNodes.asText(id))));
            }
        }
        return byName;
    }

    private void restoreTags(IamUpdateUndo undo, JsonNode prior, JsonNode written, IamUser user) {
        String userName = user.getUserName();
        List<String> added = new ArrayList<>();
        Map<String, String> replaced = new LinkedHashMap<>();
        for (String key : written.propertyNames()) {
            undo.attempt(() -> {
                String before = CfnRollback.snapshotText(prior, key);
                String live = IamService.storedTagKey(user.getTags(), key).map(user.getTags()::get).orElse(null);
                if (!undo.needsRestore("tag " + key, before, CfnRollback.snapshotText(written, key), live)) {
                    return;
                }
                if (before == null) {
                    added.add(key);
                } else {
                    replaced.put(key, before);
                }
            });
        }
        // Before the tags are put back, so the user stays within its tag quota.
        if (!added.isEmpty()) {
            undo.attempt(() -> iamService.untagUser(userName, added));
        }
        if (!replaced.isEmpty()) {
            undo.attempt(() -> iamService.tagUser(userName, replaced));
        }
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return CfnResourceProvisioner.super.completeUpdate(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        CfnResourceProvisioner.super.clearUpdate(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        IamUser user;
        try {
            user = iamService.getUser(physicalId);
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM user already gone, treating as deleted: {0}", physicalId);
            return;
        }

        for (String policyArn : new ArrayList<>(user.getAttachedPolicyArns())) {
            CfnDeletes.safeDelete("attached policy " + policyArn + " on user", physicalId,
                    () -> iamService.detachUserPolicy(physicalId, policyArn), "NoSuchEntity");
        }

        for (String policyName : new ArrayList<>(user.getInlinePolicies().keySet())) {
            CfnDeletes.safeDelete("inline policy " + policyName + " on user", physicalId,
                    () -> iamService.deleteUserPolicy(physicalId, policyName), "NoSuchEntity");
        }

        for (String groupName : new ArrayList<>(user.getGroupNames())) {
            CfnDeletes.safeDelete("user " + physicalId + " membership in group " + groupName, physicalId,
                    () -> iamService.removeUserFromGroup(groupName, physicalId), "NoSuchEntity");
        }

        try {
            for (AccessKey key : iamService.listAccessKeys(physicalId)) {
                CfnDeletes.safeDelete("access key " + key.getAccessKeyId() + " on user", physicalId,
                        () -> iamService.deleteAccessKey(physicalId, key.getAccessKeyId()), "NoSuchEntity");
            }
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("IAM user access keys already gone, treating as deleted: {0}", physicalId);
        }

        CfnDeletes.safeDelete("login profile on user", physicalId,
                () -> iamService.deleteLoginProfile(physicalId), "NoSuchEntity");

        CfnDeletes.safeDelete("IAM user", physicalId,
                () -> iamService.deleteUser(physicalId), "NoSuchEntity");
    }
}
