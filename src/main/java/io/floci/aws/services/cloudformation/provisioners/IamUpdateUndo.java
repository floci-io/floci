package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamQuotas;
import io.floci.aws.services.iam.IamService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * The part of undoing a failed stack update that an {@code AWS::IAM::Role} and an {@code AWS::IAM::User}
 * have in common. It undoes the {@code changes} an update recorded back to the {@code prior} values,
 * comparing each with the live principal, so a retry continues where an earlier rollback stopped. A
 * step that is refused does not keep the others from running.
 */
final class IamUpdateUndo {

    /** What an update did to an inline policy: {@code before} is null when it added it, {@code after} when it removed it. */
    record InlineChange(String before, String after) {

        boolean added() {
            return before == null;
        }
    }

    /** The principal whose boundary and inline policies {@link #restoreUnderBoundary} puts back. */
    interface BoundedPrincipal {

        String boundary();

        /** Sets the boundary, or removes it for null. */
        void applyBoundary(String boundaryArn);

        Map<String, String> inlinePolicies();

        /** Whether a grant of the update other than an inline policy is still there. */
        boolean hasOtherGrantOfUpdate();

        /** Undoes the change of the update to the inline policy {@code name}. */
        void undoInline(String name);

        /** Makes {@code document}, null for none, the inline policy {@code name} that is now {@code current}. */
        void reinstateInline(String name, String document, String current);
    }

    private final IamService iamService;
    private final String kind;
    private final String principal;
    private final JsonNode prior;
    private final JsonNode changes;
    private final JsonNode policyIds;
    private final List<RuntimeException> failures = new ArrayList<>();

    /** {@code kind} is {@code role} or {@code user}, and {@code policyIds} what {@link #putPolicyIds} stored. */
    IamUpdateUndo(IamService iamService, String kind, String principal, JsonNode prior, JsonNode changes,
                  JsonNode policyIds) {
        this.iamService = iamService;
        this.kind = kind;
        this.principal = principal;
        this.prior = prior;
        this.changes = changes;
        this.policyIds = policyIds;
    }

    /** Stores the IDs of the customer managed policies a principal has before an update, by ARN. */
    static void putPolicyIds(ObjectNode policyIds, IamService iamService, Collection<String> attachedArns,
                             String boundaryArn) {
        Set<String> policyArns = new TreeSet<>(attachedArns);
        if (boundaryArn != null) {
            policyArns.add(boundaryArn);
        }
        policyArns.forEach(arn -> iamService.customerPolicyId(arn).ifPresent(id -> policyIds.put(arn, id)));
    }

    void attempt(Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            failures.add(e);
        }
    }

    /** Throws the first failure, with the others suppressed, once every step was tried. */
    void throwFirstFailure() {
        if (failures.isEmpty()) {
            return;
        }
        RuntimeException first = failures.removeFirst();
        failures.forEach(first::addSuppressed);
        throw first;
    }

    /** Puts {@code field} back through {@code restore}, which gets null when there was no value. */
    void restoreValue(String field, String what, String live, Consumer<String> restore) {
        if (!changes.has(field)) {
            return;
        }
        attempt(() -> {
            String before = CfnRollback.snapshotText(prior, field);
            if (needsRestore(what, before, CfnRollback.snapshotText(changes, field), live)) {
                restore.accept(before);
            }
        });
    }

    /**
     * Undoes the changes to the inline policies and the boundary, without giving the principal rights it
     * had neither before nor after the update:
     * <ul>
     * <li>What the update removed or replaced returns only once the boundary that limited it is back.</li>
     * <li>The boundary the update set stays while a grant the update made is still there.</li>
     * </ul>
     * {@code boundaryIds} holds the ID of the boundary policy from before the update, by ARN. Returns
     * whether the other grants the update removed can return too.
     */
    boolean restoreUnderBoundary(JsonNode boundaryIds, Map<String, InlineChange> inline, BoundedPrincipal target) {
        String before = changes.has("boundary") ? CfnRollback.snapshotText(prior, "boundary") : null;
        String written = CfnRollback.snapshotText(changes, "boundary");
        String live = target.boundary();
        Predicate<InlineChange> replaced = change -> !change.added();

        undoInline(inline, InlineChange::added, target);
        if (before == null) {
            // Without a boundary before, or with one the update did not change, no old policy has to wait.
            undoInline(inline, replaced, target);
            restoreBoundary(hasGrantOfUpdate(inline, change -> true, target), boundaryIds, target);
            return true;
        }
        restoreBoundary(hasGrantOfUpdate(inline, InlineChange::added, target), boundaryIds, target);
        if (!before.equals(target.boundary())) {
            return false;
        }
        Map<String, String> updated = new HashMap<>(target.inlinePolicies());
        undoInline(inline, replaced, target);
        if (written == null || !written.equals(live) || !hasGrantOfUpdate(inline, change -> true, target)) {
            return true;
        }
        // The old and the new documents cannot share one boundary, so the update's come back whole.
        attempt(() -> {
            target.applyBoundary(written);
            reinstateInline(inline.keySet(), updated, target);
        });
        return false;
    }

    /** Puts the boundary back, but keeps one the update set while a grant of the update is left. */
    private void restoreBoundary(boolean grantLeft, JsonNode boundaryIds, BoundedPrincipal target) {
        if (grantLeft && CfnRollback.snapshotText(changes, "boundary") != null) {
            return;
        }
        restoreValue("boundary", "permissions boundary", target.boundary(), before -> {
            requireSamePolicy(boundaryIds, before, "restore it on");
            target.applyBoundary(before);
        });
    }

    /** Whether the principal still has a grant of the update, counting only the {@code selected} inline policies. */
    private static boolean hasGrantOfUpdate(Map<String, InlineChange> inline, Predicate<InlineChange> selected,
                                            BoundedPrincipal target) {
        Map<String, String> live = target.inlinePolicies();
        return target.hasOtherGrantOfUpdate()
                || inline.entrySet().stream().anyMatch(entry -> selected.test(entry.getValue())
                        && entry.getValue().after() != null
                        && !entry.getValue().after().equals(entry.getValue().before())
                        && entry.getValue().after().equals(live.get(entry.getKey())));
    }

    private void undoInline(Map<String, InlineChange> inline, Predicate<InlineChange> selected,
                            BoundedPrincipal target) {
        inline.entrySet().stream()
                .filter(change -> selected.test(change.getValue()))
                .sorted(Comparator.comparingLong(change ->
                        growth(change.getValue().before(), change.getValue().after())))
                .forEach(change -> attempt(() -> target.undoInline(change.getKey())));
    }

    private static void reinstateInline(Collection<String> names, Map<String, String> documents,
                                        BoundedPrincipal target) {
        Map<String, String> live = new HashMap<>(target.inlinePolicies());
        names.stream()
                .filter(name -> !Objects.equals(documents.get(name), live.get(name)))
                .sorted(Comparator.comparingLong(name -> growth(documents.get(name), live.get(name))))
                .forEach(name -> target.reinstateInline(name, documents.get(name), live.get(name)));
    }

    /** Takes out what the update added to the set {@code field} and is still there. */
    void removeAdded(String field, Collection<String> live, Consumer<String> remove) {
        added(field, live).forEach(member -> attempt(() -> remove.accept(member)));
    }

    /** What the update added to the set {@code field} and is in {@code live}. */
    List<String> added(String field, Collection<String> live) {
        Set<String> before = new HashSet<>(texts(prior.path(field)));
        return texts(changes.path(field)).stream()
                .filter(member -> live.contains(member) && !before.contains(member)).toList();
    }

    /** Puts back what the update took out of the set {@code field} and is still missing. */
    void addRemoved(String field, Collection<String> live, Consumer<String> add) {
        Set<String> before = new HashSet<>(texts(prior.path(field)));
        for (String member : texts(changes.path(field))) {
            if (!live.contains(member) && before.contains(member)) {
                attempt(() -> add.accept(member));
            }
        }
    }

    /**
     * Whether a value the update wrote still has to be put back. One that is neither what the update
     * wrote nor what it replaced was changed by someone else since, and is not overwritten.
     */
    boolean needsRestore(String what, String before, String written, String live) {
        return needsRestore(kind, principal, what, before, written, live);
    }

    static boolean needsRestore(String kind, String principal, String what, String before, String written,
                                String live) {
        if (Objects.equals(live, before)) {
            return false;
        }
        if (!Objects.equals(live, written)) {
            throw new AwsException("ConcurrentModification", "Cannot restore the " + what + " of " + kind + " "
                    + principal + " because it was changed after the update.", 409);
        }
        return true;
    }

    /**
     * Refuses {@code action} for a policy that was deleted and recreated under its ARN since the
     * snapshot: the new one can grant what the principal never had, and one attached since is not the
     * update's to detach. A policy the snapshot stored no ID of is not checked.
     */
    void requireSamePolicy(String policyArn, String action) {
        requireSamePolicy(policyIds, policyArn, action);
    }

    /** As {@link #requireSamePolicy(String, String)}, against the IDs that {@code ids} holds by ARN. */
    void requireSamePolicy(JsonNode ids, String policyArn, String action) {
        String priorId = policyArn == null ? null : CfnRollback.snapshotText(ids, policyArn);
        if (priorId == null) {
            return;
        }
        iamService.customerPolicyId(policyArn).filter(id -> !id.equals(priorId)).ifPresent(id -> {
            throw new AwsException("EntityAlreadyExists", "Policy " + policyArn
                    + " was replaced by a different policy of the same ARN; refusing to " + action + " " + kind
                    + " " + principal + ".", 409);
        });
    }

    /**
     * How much putting {@code before} back over {@code live} adds to the inline policy quota. The
     * documents that shrink go first, so the principal stays within it.
     */
    private static long growth(String before, String live) {
        return documentSize(before) - documentSize(live);
    }

    private static long documentSize(String document) {
        return document == null ? 0 : IamQuotas.policySize(document);
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(text -> texts.add(JsonNodes.asText(text)));
        return texts;
    }
}
