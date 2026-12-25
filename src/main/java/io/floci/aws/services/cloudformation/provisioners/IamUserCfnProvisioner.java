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
import java.util.HashSet;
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
        String priorPath = null;
        String priorUserId = null;
        // Set only on the adoption path, to what the user had before this attempt changed anything.
        ObjectNode snapshot = null;
        try {
            user = iamService.createUser(resolvedUserName, resolvedPath, permissionsBoundary);
            createdUser = true;
            r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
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
            JsonNode prior = snapshot.path("prior");
            priorPath = snapshot.path("changes").has("path") ? CfnRollback.snapshotText(prior, "path") : null;
            priorUserId = existingUserId;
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

        String userId = user.getUserId();
        final String pathToRestore = priorPath;
        final String userIdToRestore = priorUserId;
        boolean boundaryChangedByThisAttempt = false;

        try {
            // createUser() only applies PermissionsBoundary on first create. On adoption, set a
            // changed boundary, and remove one only if the user has one and the template dropped it.
            // ID-verified like the path write, here and in the rollback restore.
            if (!createdUser) {
                boundaryChangedByThisAttempt =
                        changeBoundary(snapshot, resolvedUserName, permissionsBoundary, userIdToRestore);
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
            boolean cleanupSucceeded = true;

            for (String policyArn : attachedByThisAttempt.sequencedKeySet().reversed()) {
                String cleanupDescription = "detach policy " + policyArn + " from user " + resolvedUserName;
                if (!CfnRollback.attemptIamCleanup(failure, cleanupDescription,
                        () -> iamService.detachUserPolicy(resolvedUserName, policyArn))) {
                    cleanupSucceeded = false;
                }
            }

            for (String groupName : groupsAddedByThisAttempt.sequencedKeySet().reversed()) {
                String cleanupDescription = "remove user " + resolvedUserName + " from group " + groupName;
                if (!CfnRollback.attemptIamCleanup(failure, cleanupDescription,
                        () -> iamService.removeUserFromGroup(groupName, resolvedUserName))) {
                    cleanupSucceeded = false;
                }
            }

            // An update removes documents before it writes any, so undoing the writes first is the reverse order.
            List<InlinePolicyUndo> inlineLeft = new ArrayList<>();
            Set<String> refusedInline = new HashSet<>();
            cleanupSucceeded &= undoInline(failure, resolvedUserName,
                    inlineChanges.stream().filter(change -> change.document() != null).toList(),
                    inlineLeft, refusedInline);

            // After what this attempt granted is gone, and before anything the boundary limited is back. A
            // boundary this attempt added stays while a policy written under it is left; rollbackUpdate retries.
            String boundaryToRestore = boundaryChangedByThisAttempt
                    ? CfnRollback.snapshotText(snapshot.path("prior"), "boundary") : null;
            if (boundaryChangedByThisAttempt && (boundaryToRestore != null || inlineLeft.isEmpty())) {
                if (!CfnRollback.attemptIamCleanup(failure,
                        "restore prior permissions boundary on user " + resolvedUserName,
                        () -> applyPermissionsBoundary(resolvedUserName, boundaryToRestore, userIdToRestore))) {
                    cleanupSucceeded = false;
                }
            }

            cleanupSucceeded &= undoInline(failure, resolvedUserName,
                    inlineChanges.stream().filter(change -> change.document() == null).toList(),
                    inlineLeft, refusedInline);

            for (String groupName : groupsRemovedByThisAttempt.keySet()) {
                if (!CfnRollback.attemptIamCleanup(failure,
                        "re-add user " + resolvedUserName + " to group " + groupName,
                        () -> iamService.addUserToGroup(groupName, resolvedUserName))) {
                    cleanupSucceeded = false;
                }
            }
            for (String policyArn : detachedByThisAttempt.keySet()) {
                if (!CfnRollback.attemptIamCleanup(failure,
                        "reattach policy " + policyArn + " to user " + resolvedUserName,
                        () -> iamService.attachUserPolicy(resolvedUserName, policyArn))) {
                    cleanupSucceeded = false;
                }
            }

            List<String> introducedTagKeys = new ArrayList<>();
            Map<String, String> tagsToRestore = new LinkedHashMap<>();
            tagsBefore.forEach((key, value) -> {
                if (value == null) {
                    introducedTagKeys.add(key);
                } else {
                    tagsToRestore.put(key, value);
                }
            });
            if (!introducedTagKeys.isEmpty()
                    && !CfnRollback.attemptIamCleanup(failure,
                    "remove newly applied tags from user " + resolvedUserName,
                    () -> iamService.untagUser(resolvedUserName, introducedTagKeys))) {
                cleanupSucceeded = false;
            }
            if (!tagsToRestore.isEmpty()
                    && !CfnRollback.attemptIamCleanup(failure,
                    "restore prior tags on user " + resolvedUserName,
                    () -> iamService.tagUser(resolvedUserName, tagsToRestore))) {
                cleanupSucceeded = false;
            }

            if (pathToRestore != null) {
                if (!CfnRollback.attemptIamCleanup(failure, "restore prior path on user " + resolvedUserName,
                        () -> iamService.updateUser(resolvedUserName, null, pathToRestore, userIdToRestore))) {
                    cleanupSucceeded = false;
                }
            }

            if (createdUser) {
                if (!CfnRollback.attemptIamCleanup(failure, "delete user " + resolvedUserName,
                        () -> iamService.deleteUser(resolvedUserName))) {
                    cleanupSucceeded = false;
                }
                if (cleanupSucceeded) {
                    r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
                }
            }
            if (!createdUser && !cleanupSucceeded) {
                putInlineChanges(snapshot, inlineLeft, inlineChanges, refusedInline);
                recordChanges(r, snapshot, boundaryChangedByThisAttempt, permissionsBoundary, attachedByThisAttempt,
                        detachedByThisAttempt, groupsAddedByThisAttempt, groupsRemovedByThisAttempt,
                        tagsBefore, tagChanges);
                r.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        "Could not restore user after failed update: " + failure.getMessage());
            }
            throw failure;
        }

        if (!createdUser) {
            putInlineChanges(snapshot, inlineChanges, inlineChanges, Set.of());
            recordChanges(r, snapshot, boundaryChangedByThisAttempt, permissionsBoundary, attachedByThisAttempt,
                    detachedByThisAttempt, groupsAddedByThisAttempt, groupsRemovedByThisAttempt,
                    tagsBefore, tagChanges);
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

    /** Sets another boundary, or none, and records the one it replaces in the same step. */
    private boolean changeBoundary(ObjectNode snapshot, String userName, String boundary, String userId) {
        return iamService.withVerifiedUser(userName, userId, user -> {
            String before = user.getPermissionsBoundaryArn();
            if (Objects.equals(boundary, before)) {
                return false;
            }
            snapshot.withObject("/prior").put("boundary", before);
            // Apart from the IDs of the attached policies, as the update can attach the policy that was the boundary.
            IamUpdateUndo.putPolicyIds(snapshot.putObject("boundaryIds"), iamService, List.of(), before);
            applyPermissionsBoundary(userName, boundary, userId);
            return true;
        });
    }

    /** Makes the user's tags {@code desired}, and records in the same step what that replaces and writes. */
    private void changeTags(String userName, String userId, Map<String, String> desired, Map<String, String> before,
                            Map<String, String> written) {
        iamService.withVerifiedUser(userName, userId, user -> {
            Map<String, String> live = new HashMap<>(user.getTags());
            Map<String, String> updates = new HashMap<>();
            desired.forEach((key, value) -> {
                if (!value.equals(live.get(key))) {
                    updates.put(key, value);
                    written.put(IamService.storedTagKey(live, key).orElse(key), value);
                }
            });
            List<String> removals = live.keySet().stream().filter(key -> !desired.containsKey(key)).toList();
            removals.forEach(key -> written.put(key, null));
            written.keySet().forEach(key -> before.put(key, live.get(key)));
            if (!updates.isEmpty()) {
                iamService.tagUser(userName, updates);
            }
            if (!removals.isEmpty()) {
                iamService.untagUser(userName, removals);
            }
            return user;
        });
    }

    /**
     * Adds what the update wrote to its snapshot, so the rollback undoes only that and can tell it
     * from a later write. Groups are kept by ID, as one can be renamed or recreated before the rollback.
     */
    private void recordChanges(StackResource resource, ObjectNode snapshot, boolean boundaryChanged, String boundary,
                               Map<String, String> attached, Map<String, String> detached,
                               Map<String, String> groupsAdded, Map<String, String> groupsRemoved,
                               Map<String, String> tagsBefore, Map<String, String> tags) {
        ObjectNode prior = snapshot.withObject("/prior");
        ObjectNode changes = snapshot.withObject("/changes");
        if (boundaryChanged) {
            changes.put("boundary", boundary == null ? null : iamService.canonicalPolicyArn(boundary));
        }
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
        resource.getAttributes().put(SNAPSHOT_ATTR, snapshot.toString());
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

    /** Undoes {@code changes}, the last one first, and adds those it could not undo to {@code left}. */
    private static boolean undoInline(RuntimeException failure, String userName, List<InlinePolicyUndo> changes,
                                      List<InlinePolicyUndo> left, Set<String> refused) {
        boolean undone = true;
        for (InlinePolicyUndo undo : changes.reversed()) {
            String operation = undo.change().previousDocument() == null ? "remove" : "restore";
            if (!CfnRollback.attemptIamCleanup(failure,
                    operation + " inline policy " + undo.name() + " on user " + userName, undo.change().rollback())) {
                undone = false;
                left.addFirst(undo);
                if (failure.getSuppressed()[failure.getSuppressed().length - 1] instanceof AwsException cause
                        && "ConcurrentModification".equals(cause.getErrorCode())) {
                    refused.add(undo.name());
                }
            }
        }
        return undone;
    }

    /**
     * Stores one change per inline policy in {@code left}, as an update can remove a policy before it
     * writes it again. A document can return as long as the user has no more than before {@code all}.
     */
    private static void putInlineChanges(ObjectNode snapshot, List<InlinePolicyUndo> left,
                                         List<InlinePolicyUndo> all, Set<String> refused) {
        Map<String, StoredInlinePolicyChange> byName = new LinkedHashMap<>();
        for (InlinePolicyUndo undo : left) {
            StoredInlinePolicyChange earlier = byName.get(undo.name());
            byName.put(undo.name(), new StoredInlinePolicyChange(undo.change().principalId(),
                    earlier == null ? undo.change().previousDocument() : earlier.before(), undo.document(),
                    all.getFirst().change().previousSize(), refused.contains(undo.name())));
        }
        snapshot.withObject("/changes").set("inline", MAPPER.valueToTree(byName));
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
        iamService.withVerifiedUser(JsonNodes.asText(snapshot.path("name")), JsonNodes.asText(snapshot.path("id")),
                user -> {
                    undoUpdate(snapshot, user);
                    return user;
                });
        resource.getAttributes().clear();
        snapshot.path("attributes").properties().forEach(attribute ->
                resource.getAttributes().put(attribute.getKey(), JsonNodes.asText(attribute.getValue())));
        return true;
    }

    /**
     * Undoes the changes the update recorded. The policies and groups it added go first, and the
     * boundary is back before anything else is. One the update added goes only once the inline policies
     * have their old documents, and stays while one still has the document the update wrote under it.
     */
    private void undoUpdate(JsonNode snapshot, IamUser user) {
        String userName = user.getUserName();
        String userId = user.getUserId();
        JsonNode changes = snapshot.path("changes");
        IamUpdateUndo undo = new IamUpdateUndo(iamService, "user", userName, snapshot.path("prior"), changes,
                snapshot.path("policyIds"));
        Set<String> liveArns = Set.copyOf(user.getAttachedPolicyArns());
        List<String> liveGroups = iamService.listGroupsForUser(userName).stream().map(IamGroup::getGroupId).toList();

        undo.removeAdded("managed", liveArns, policyArn -> {
            undo.requireSamePolicy(policyArn, "detach it from");
            iamService.detachUserPolicy(userName, policyArn);
        });
        undo.removeAdded("groups", liveGroups, groupId ->
                iamService.removeUserFromGroup(currentGroupName(snapshot, groupId), userName));
        Map<String, StoredInlinePolicyChange> inline = MAPPER.convertValue(changes.path("inline"),
                new TypeReference<LinkedHashMap<String, StoredInlinePolicyChange>>() {});
        undoInlineChanges(undo, inline, userName, change -> change.before() == null);
        Runnable restoreBoundary = () -> undo.restoreBoundary(user.getPermissionsBoundaryArn(),
                snapshot.path("boundaryIds"), boundary -> applyPermissionsBoundary(userName, boundary, userId));
        boolean boundaryAdded = CfnRollback.snapshotText(snapshot.path("prior"), "boundary") == null;
        if (!boundaryAdded) {
            restoreBoundary.run();
        }
        undoInlineChanges(undo, inline, userName, change -> change.before() != null);
        if (boundaryAdded && !hasReplacedDocument(iamService.getUser(userName), inline)) {
            restoreBoundary.run();
        }
        undo.addRemoved("managed", liveArns, policyArn -> {
            undo.requireSamePolicy(policyArn, "restore it on");
            iamService.attachUserPolicy(userName, policyArn);
        });
        undo.addRemoved("groups", liveGroups, groupId ->
                iamService.addUserToGroup(currentGroupName(snapshot, groupId), userName));
        undo.restoreValue("path", "path", user.getPath(),
                path -> iamService.updateUser(userName, null, path, userId));
        restoreTags(undo, snapshot.path("prior").path("tags"), changes.path("tags"), user);
        undo.throwFirstFailure();
    }

    /** Whether an inline policy of {@code user} still has the document the update put in place of another. */
    private static boolean hasReplacedDocument(IamUser user, Map<String, StoredInlinePolicyChange> inline) {
        return inline.entrySet().stream().anyMatch(entry -> {
            StoredInlinePolicyChange change = entry.getValue();
            return change.before() != null && change.after() != null && !change.after().equals(change.before())
                    && change.after().equals(user.getInlinePolicies().get(entry.getKey()));
        });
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
