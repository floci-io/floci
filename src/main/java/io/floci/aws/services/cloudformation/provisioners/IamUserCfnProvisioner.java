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
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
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
    private static final String USER_ID_ATTR = "__FlociUserId";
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
            user = iamService.getUser(resolvedUserName);
            String existingUserId = r.getAttributes().get(USER_ID_ATTR);
            if (existingUserId == null || existingUserId.isBlank()
                    || !existingUserId.equals(user.getUserId())) {
                r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                throw e;
            }
            snapshot = iamService.withVerifiedUser(resolvedUserName, existingUserId, current -> {
                ObjectNode taken = snapshot(r, current);
                if (!resolvedPath.equals(current.getPath())) {
                    iamService.updateUser(resolvedUserName, null, resolvedPath, existingUserId);
                    taken.withObject("/changes").put("path", iamService.getUser(resolvedUserName).getPath());
                }
                return taken;
            });
            user = iamService.getUser(resolvedUserName);
        }

        r.setPhysicalId(resolvedUserName);
        r.getAttributes().put("Arn", user.getArn());
        r.getAttributes().put(USER_ID_ATTR, user.getUserId());

        Set<String> previousInlineNames = CfnTrackedSets.read(r, INLINE_NAMES_ATTR);
        Set<String> previousManagedArns = CfnTrackedSets.read(r, MANAGED_ARNS_ATTR);
        Set<String> previousGroups = CfnTrackedSets.read(r, GROUPS_ATTR);

        Map<String, String> originalInlinePolicies = new HashMap<>(user.getInlinePolicies());
        // By the key IAM has each tag under: the value from before the write and the one written, null for none.
        Map<String, String> tagsBefore = new LinkedHashMap<>();
        Map<String, String> tagChanges = new LinkedHashMap<>();

        // By name or ARN, with the ID the group or customer managed policy had at that moment.
        LinkedHashMap<String, String> groupsAddedByThisAttempt = new LinkedHashMap<>();
        LinkedHashMap<String, String> groupsRemovedByThisAttempt = new LinkedHashMap<>();
        List<String> canonicalPolicyArns = new ArrayList<>();
        LinkedHashMap<String, String> attachedByThisAttempt = new LinkedHashMap<>();
        LinkedHashMap<String, String> detachedByThisAttempt = new LinkedHashMap<>();
        LinkedHashSet<String> inlineWrittenByThisAttempt = new LinkedHashSet<>();
        List<InlinePolicyUndo> inlineChanges = new ArrayList<>();

        String userId = JsonNodes.asText(snapshot.path("id"));

        try {
            // createUser() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the user has one and the template dropped it.
            // ID-verified like the path write, here and in the rollback restore.
            if (!createdUser) {
                changeBoundary(snapshot, resolvedUserName, permissionsBoundary, userId);
            }

            for (String groupName : groups) {
                iamService.withVerifiedUser(resolvedUserName, userId, current -> {
                    if (!current.getGroupNames().contains(groupName)) {
                        iamService.addUserToGroup(groupName, resolvedUserName);
                        groupsAddedByThisAttempt.put(groupName, iamService.getGroup(groupName).getGroupId());
                    }
                    return current;
                });
            }

            for (String policyArn : managedPolicyArns) {
                String canonicalArn = iamService.canonicalPolicyArn(policyArn);
                iamService.withVerifiedUser(resolvedUserName, userId, current -> {
                    if (!current.getAttachedPolicyArns().contains(canonicalArn)) {
                        iamService.attachUserPolicy(resolvedUserName, canonicalArn);
                        attachedByThisAttempt.put(canonicalArn, iamService.customerPolicyId(canonicalArn).orElse(null));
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
                    iamService.withVerifiedUser(resolvedUserName, userId, current -> {
                        if (current.getAttachedPolicyArns().contains(stale)) {
                            iamService.detachUserPolicy(resolvedUserName, stale);
                            detachedByThisAttempt.put(stale, iamService.customerPolicyId(stale).orElse(null));
                        }
                        return current;
                    });
                }
            }
            for (String stale : previousGroups) {
                if (!groups.contains(stale)) {
                    iamService.withVerifiedUser(resolvedUserName, userId, current -> {
                        if (current.getGroupNames().contains(stale)) {
                            iamService.removeUserFromGroup(stale, resolvedUserName);
                            groupsRemovedByThisAttempt.put(stale, iamService.getGroup(stale).getGroupId());
                        }
                        return current;
                    });
                }
            }
            if (!createdUser || !tags.isEmpty()) {
                changeTags(resolvedUserName, userId, tags, tagsBefore, tagChanges);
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
        snapshot.put("id", user.getUserId());
        ObjectNode prior = snapshot.putObject("prior");
        prior.put("path", user.getPath());
        snapshot.set("attributes", MAPPER.valueToTree(resource.getAttributes()));
        return snapshot;
    }

    /** Sets another boundary, or none, and records it and the one it replaces in the same step. */
    private void changeBoundary(ObjectNode snapshot, String userName, String boundary, String userId) {
        iamService.withVerifiedUser(userName, userId, user -> {
            String before = user.getPermissionsBoundaryArn();
            if (Objects.equals(boundary, before)) {
                return user;
            }
            snapshot.withObject("/prior").put("boundary", before);
            // Apart from the IDs of the attached policies, as the update can attach the policy that was the boundary.
            IamUpdateUndo.putPolicyIds(snapshot.putObject("boundaryIds"), iamService, List.of(), before);
            applyPermissionsBoundary(userName, boundary, userId);
            snapshot.withObject("/changes").put("boundary",
                    iamService.getUser(userName).getPermissionsBoundaryArn());
            return user;
        });
    }

    /** Makes the user's tags {@code desired}, and records what that replaces and writes after each call. */
    private void changeTags(String userName, String userId, Map<String, String> desired, Map<String, String> before,
                            Map<String, String> written) {
        iamService.withVerifiedUser(userName, userId, user -> {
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
     * from a later write. Groups are kept by ID, as one can be renamed or recreated before the rollback.
     */
    private static void recordChanges(ObjectNode snapshot, List<InlinePolicyUndo> inline,
                                      Map<String, String> attached, Map<String, String> detached,
                                      Map<String, String> groupsAdded, Map<String, String> groupsRemoved,
                                      Map<String, String> tagsBefore, Map<String, String> tags) {
        ObjectNode prior = snapshot.withObject("/prior");
        ObjectNode changes = snapshot.withObject("/changes");
        changes.set("inline", MAPPER.valueToTree(storedInlineChanges(inline)));
        prior.set("managed", MAPPER.valueToTree(detached.keySet()));
        changes.set("managed", MAPPER.valueToTree(union(attached.keySet(), detached.keySet())));
        ObjectNode policyIds = snapshot.withObject("/policyIds");
        policyIds.setAll(ids(attached));
        policyIds.setAll(ids(detached));
        prior.set("groups", MAPPER.valueToTree(groupsRemoved.values()));
        changes.set("groups", MAPPER.valueToTree(union(groupsAdded.values(), groupsRemoved.values())));
        ObjectNode groupNames = snapshot.putObject("groupNames");
        groupsAdded.forEach((name, id) -> groupNames.put(id, name));
        groupsRemoved.forEach((name, id) -> groupNames.put(id, name));
        ObjectNode priorTags = prior.putObject("tags");
        tagsBefore.forEach(priorTags::put);
        ObjectNode tagChanges = changes.putObject("tags");
        tags.forEach(tagChanges::put);
    }

    /** The IDs of the customer managed policies among {@code policies}; an AWS managed one has none. */
    private static ObjectNode ids(Map<String, String> policies) {
        ObjectNode ids = MAPPER.createObjectNode();
        policies.forEach((policyArn, id) -> {
            if (id != null) {
                ids.put(policyArn, id);
            }
        });
        return ids;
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
            byName.put(undo.name(), new StoredInlinePolicyChange(undo.change().principalId(),
                    continues ? earlier.before() : replaced, undo.document(),
                    changes.getFirst().change().previousSize(), false));
        }
        return byName;
    }

    private static List<String> union(Collection<String> added, Collection<String> removed) {
        return Stream.concat(added.stream(), removed.stream()).toList();
    }

    private void applyPermissionsBoundary(String userName, String boundaryArn, String userId) {
        if (boundaryArn == null) {
            iamService.deleteUserPermissionsBoundary(userName, userId);
        } else {
            iamService.putUserPermissionsBoundary(userName, boundaryArn, userId);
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

    /** Undoes an update that finished or failed halfway, under one lock and only on the user it changed. */
    private void undoUpdate(JsonNode snapshot) {
        iamService.withVerifiedUser(JsonNodes.asText(snapshot.path("name")), JsonNodes.asText(snapshot.path("id")),
                user -> {
                    undoUpdate(snapshot, user);
                    return user;
                });
    }

    /**
     * Undoes the changes the update recorded, the grants it added first. A step that fails does not stop
     * the others, except where the user would get rights it had neither before nor after the update:
     * <ul>
     * <li>What the update removed or replaced returns only once the boundary that limited it is back.</li>
     * <li>The boundary the update set stays while a grant the update made is still there.</li>
     * </ul>
     */
    private void undoUpdate(JsonNode snapshot, IamUser user) {
        String userName = user.getUserName();
        String userId = user.getUserId();
        JsonNode changes = snapshot.path("changes");
        IamUpdateUndo undo = new IamUpdateUndo(iamService, "user", userName, snapshot.path("prior"), changes,
                snapshot.path("policyIds"));
        Set<String> liveArns = Set.copyOf(user.getAttachedPolicyArns());
        List<String> liveGroups = groupIdsOf(userName);

        undo.removeAdded("managed", liveArns, policyArn -> {
            undo.requireSamePolicy(policyArn, "detach it from");
            iamService.detachUserPolicy(userName, policyArn);
        });
        undo.removeAdded("groups", liveGroups, groupId ->
                iamService.removeUserFromGroup(currentGroupName(snapshot, groupId), userName));
        Map<String, StoredInlinePolicyChange> inline = MAPPER.convertValue(changes.path("inline"),
                new TypeReference<LinkedHashMap<String, StoredInlinePolicyChange>>() {});
        undoInlineChanges(undo, inline, userName, change -> change.before() == null);
        if (restoreUnderBoundary(undo, snapshot, inline, user)) {
            undo.addRemoved("managed", liveArns, policyArn -> {
                undo.requireSamePolicy(policyArn, "restore it on");
                iamService.attachUserPolicy(userName, policyArn);
            });
            undo.addRemoved("groups", liveGroups, groupId ->
                    iamService.addUserToGroup(currentGroupName(snapshot, groupId), userName));
        }
        undo.restoreValue("path", "path", user.getPath(),
                path -> iamService.updateUser(userName, null, path, userId));
        restoreTags(undo, snapshot.path("prior").path("tags"), changes.path("tags"), user);
        undo.throwFirstFailure();
    }

    /**
     * Puts back the boundary and the inline policies the update removed or replaced. Returns whether the
     * other grants the update removed can return too.
     */
    private boolean restoreUnderBoundary(IamUpdateUndo undo, JsonNode snapshot,
                                         Map<String, StoredInlinePolicyChange> inline, IamUser user) {
        String userName = user.getUserName();
        JsonNode changes = snapshot.path("changes");
        String before = changes.has("boundary") ? CfnRollback.snapshotText(snapshot.path("prior"), "boundary") : null;
        String written = CfnRollback.snapshotText(changes, "boundary");
        String live = user.getPermissionsBoundaryArn();
        Map<String, String> liveInline = new HashMap<>(user.getInlinePolicies());
        Predicate<StoredInlinePolicyChange> addedOnly = change -> change.before() == null;

        if (before == null) {
            // Without a boundary before, or with one the update did not change, no old policy has to wait.
            undoInlineChanges(undo, inline, userName, addedOnly.negate());
            return restoreBoundary(undo, snapshot, user, hasGrantOfUpdate(undo, inline, userName, change -> true));
        }
        if (!restoreBoundary(undo, snapshot, user, hasGrantOfUpdate(undo, inline, userName, addedOnly))) {
            return false;
        }
        undoInlineChanges(undo, inline, userName, addedOnly.negate());
        if (written == null || !written.equals(live) || !hasGrantOfUpdate(undo, inline, userName, change -> true)) {
            return true;
        }
        Map<String, String> restored = iamService.getUser(userName).getInlinePolicies();
        Map<String, StoredInlinePolicyChange> undone = new LinkedHashMap<>();
        inline.keySet().forEach(name ->
                undone.put(name, reinstating(user.getUserId(), liveInline.get(name), restored.get(name))));
        undo.attempt(() -> reinstateUpdate(userName, user.getUserId(), written, undone));
        return false;
    }

    private boolean restoreBoundary(IamUpdateUndo undo, JsonNode snapshot, IamUser user, boolean grantLeft) {
        String userName = user.getUserName();
        return undo.restoreBoundary(grantLeft, () -> iamService.getUser(userName).getPermissionsBoundaryArn(),
                snapshot.path("boundaryIds"),
                boundary -> applyPermissionsBoundary(userName, boundary, user.getUserId()));
    }

    /** Whether the user still has a policy, group or selected inline document the update gave it. */
    private boolean hasGrantOfUpdate(IamUpdateUndo undo, Map<String, StoredInlinePolicyChange> inline,
                                     String userName, Predicate<StoredInlinePolicyChange> selected) {
        IamUser user = iamService.getUser(userName);
        return !undo.added("managed", user.getAttachedPolicyArns()).isEmpty()
                || !undo.added("groups", groupIdsOf(userName)).isEmpty()
                || inline.entrySet().stream().anyMatch(entry -> selected.test(entry.getValue())
                        && entry.getValue().after() != null
                        && !entry.getValue().after().equals(entry.getValue().before())
                        && entry.getValue().after().equals(user.getInlinePolicies().get(entry.getKey())));
    }

    /**
     * Takes back the undo of {@code boundary} and of the {@code undone} inline policies, for when another
     * document of the update could not be undone: the old and the new documents cannot share one boundary.
     */
    private void reinstateUpdate(String userName, String userId, String boundary,
                                 Map<String, StoredInlinePolicyChange> undone) {
        applyPermissionsBoundary(userName, boundary, userId);
        undone.forEach((name, change) -> iamService.undoInlinePolicyChange("User", userName, name, change));
    }

    /** A change back to {@code document}, which the user had a moment ago, so it needs no room in the quota. */
    private static StoredInlinePolicyChange reinstating(String userId, String document, String current) {
        return new StoredInlinePolicyChange(userId, document, current, Long.MAX_VALUE, false);
    }

    private List<String> groupIdsOf(String userName) {
        return iamService.listGroupsForUser(userName).stream().map(IamGroup::getGroupId).toList();
    }

    private void undoInlineChanges(IamUpdateUndo undo, Map<String, StoredInlinePolicyChange> changes, String userName,
                                   Predicate<StoredInlinePolicyChange> selected) {
        changes.entrySet().stream()
                .filter(change -> selected.test(change.getValue()))
                .sorted(Comparator.comparingLong(change ->
                        IamUpdateUndo.growth(change.getValue().before(), change.getValue().after())))
                .forEach(change -> undo.attempt(() -> iamService.undoInlinePolicyChange("User", userName,
                        change.getKey(), change.getValue())));
    }

    /** The name the group has now. One deleted since is not found, also when another took its name. */
    private String currentGroupName(JsonNode snapshot, String groupId) {
        return iamService.getGroupById(groupId, CfnRollback.snapshotText(snapshot.path("groupNames"), groupId))
                .getGroupName();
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
