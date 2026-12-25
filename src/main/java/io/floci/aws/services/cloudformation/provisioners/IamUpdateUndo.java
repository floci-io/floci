package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamQuotas;
import io.floci.aws.services.iam.IamService;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The part of undoing a failed stack update that an {@code AWS::IAM::Role} and an {@code AWS::IAM::User}
 * have in common. It undoes the {@code changes} an update recorded back to the {@code prior} values,
 * comparing each with the live principal, so a retry continues where an earlier rollback stopped. A
 * step that is refused does not keep the others from running.
 */
final class IamUpdateUndo {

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
     * Puts the boundary back, but keeps one the update set while the principal still has a grant of the
     * update ({@code grantLeft}). Returns whether what the update removed or replaced can return: only
     * once the boundary that limited it is back. {@code boundaryIds} holds the ID of the boundary policy
     * from before the update, by ARN.
     */
    boolean restoreBoundary(boolean grantLeft, Supplier<String> live, JsonNode boundaryIds, Consumer<String> restore) {
        if (!grantLeft || CfnRollback.snapshotText(changes, "boundary") == null) {
            restoreValue("boundary", "permissions boundary", live.get(), before -> {
                requireSamePolicy(boundaryIds, before, "restore it on");
                restore.accept(before);
            });
        }
        String before = changes.has("boundary") ? CfnRollback.snapshotText(prior, "boundary") : null;
        return before == null || before.equals(live.get());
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
    static long growth(String before, String live) {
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
