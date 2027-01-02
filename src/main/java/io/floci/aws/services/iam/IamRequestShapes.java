package io.floci.aws.services.iam;

import io.floci.aws.core.common.QueryConstraintCheck;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;

/**
 * The declared constraints IAM reads from its model rather than from a hand-written check, as
 * {@code tools/aws/regen_iam_shapes.py} vendors them into
 * {@code aws/iam-request-shapes.json}. The check runs ahead of the operation, which is where AWS's
 * validation layer runs: a request that breaks a declared constraint is a 400 {@code
 * ValidationError} whether or not the thing it names exists, the ordering #6402 settled for this
 * package.
 *
 * <p>The violations read as IAM writes them, naming the member with no value beside it, which is
 * {@link IamValidationErrors}' reading of the captures rather than the walk's own default.
 *
 * <p>The vendored file carries 162 of IAM's 180 operations, which is every one the model
 * constrains bar the two account alias operations: those answer their single member in AWS's own
 * wording, so there is nothing left for the walk to read on them. It arrived a wave at a time,
 * each wave chosen where no operation checked a declared constraint by hand, so the model added
 * the refusals AWS answers without rewording an answer already given. The managed-policy family
 * came first, with {@code AttachRolePolicy} and {@code DetachRolePolicy} as the exception and the
 * parity case, {@code IamService.validateRoleName} already answering {@code roleName} in the same
 * form. {@code GetAccountAuthorizationDetails} was the first read through the list walk, its
 * {@code Filter}, {@code MaxItems} and {@code Marker} having been read by nothing at all, and the
 * last wave took the operations whose requests nest a map or a list deeper than the walk read:
 * {@code AcquireRole}, {@code PutAccountProperties}, {@code CreateDelegationRequest} and both
 * simulators. {@code MaxItems} and {@code Marker} are held to the model here rather than by the
 * paging itself, for every paged operation.
 *
 * <p>Two hand-written checks answered a map before this read one, and the answers they gave are
 * the answers it gives: an entry's value is named under the key the entry carried, and a key
 * outside its shape's rules carries the whole set the shape declares. {@code docs/services/iam.md}
 * records what moved with them and what did not.
 */
public final class IamRequestShapes {

    private static final QueryConstraintCheck CHECK = QueryConstraintCheck.load(
            "aws/iam-request-shapes.json", "IAM request shapes", IamValidationErrors.MESSAGES);

    private IamRequestShapes() {
    }

    /** Whether the operation's generated input shape declares the member. */
    static boolean hasMember(String operation, String member) {
        return CHECK.hasMember(operation, member);
    }

    /**
     * The most tags {@code operation}'s {@code Tags} carries, the {@code max} the model gives its list. It bounds the
     * tags a resource holds after a tag call as well as the list one request sends: AWS's emulator takes "Number of
     * tags per IAM resource: 50" against the merged set, "the same bound {@code tagListType} puts on a single
     * request's list".
     */
    static int tagLimit(String operation) {
        return CHECK.maximum(operation, "Tags").orElseThrow(() -> new IllegalStateException(
                "aws/iam-request-shapes.json gives " + operation + "'s Tags no maximum"));
    }

    /** The largest value, or length, the model gives {@code operation}'s {@code member}. */
    static int maximum(String operation, String member) {
        return CHECK.maximum(operation, member).orElseThrow(() -> new IllegalStateException(
                "aws/iam-request-shapes.json gives " + operation + "'s " + member + " no maximum"));
    }

    /** The largest value, or length, the model gives {@code operation}'s top-level output {@code member}. */
    static int outputMaximum(String operation, String member) {
        return CHECK.outputMaximum(operation, member).orElseThrow(() -> new IllegalStateException(
                "aws/iam-request-shapes.json gives " + operation + "'s output " + member + " no maximum"));
    }

    /** The smallest value, or length, the model gives {@code operation}'s {@code member}. */
    static int minimum(String operation, String member) {
        return CHECK.minimum(operation, member).orElseThrow(() -> new IllegalStateException(
                "aws/iam-request-shapes.json gives " + operation + "'s " + member + " no minimum"));
    }

    /**
     * The violations {@code value} carries as {@code operation}'s {@code member}, held to what the model declares for
     * it; none for a member the operation does not declare, which is a caller defect this refuses.
     */
    static List<String> valueViolations(String operation, String member, String value) {
        if (!CHECK.hasMember(operation, member)) {
            throw new IllegalStateException("aws/iam-request-shapes.json gives " + operation + " no " + member);
        }
        return CHECK.valueViolations(operation, member, value);
    }

    /** Throws {@code ValidationError} when the request breaks a constraint the model declares. */
    public static void check(String action, MultivaluedMap<String, String> params) {
        CHECK.check(action, params);
    }

    /**
     * Throws what {@link #check} throws for {@code value} as {@code operation}'s {@code member}, the rest of the
     * request not read: a value reaching the service some other way than as the member, from a configuration or
     * another service, answered as a request naming it would be. A member the operation does not declare is a caller
     * defect this refuses.
     */
    static void checkMember(String operation, String member, String value) {
        if (!CHECK.hasMember(operation, member)) {
            throw new IllegalStateException("aws/iam-request-shapes.json gives " + operation + " no " + member);
        }
        CHECK.checkMember(operation, member, value);
    }
}
