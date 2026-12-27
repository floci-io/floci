package io.floci.aws.services.kms;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.kms.model.KmsGrant;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Whether a KMS grant allows a request, as the KMS Developer Guide says a grant does: "When you create a grant for a
 * KMS key, the grant allows the grantee principal to call the specified grant operations on the KMS key provided that
 * all conditions specified in the grant are met" ("Grants in AWS KMS"), each grant operation standing for the
 * permission of the same name ("These grant operations actually represent permission to use the operation").
 */
final class KmsGrantAuthorization {

    private static final String OPERATIONS = "Operations";
    private static final String EQUALS = "EncryptionContextEquals";
    private static final String SUBSET = "EncryptionContextSubset";
    private static final String SOURCE_ARN = "SourceArn";
    /** The Service Reference's keys holding a request's encryption context, its pairs' keys and each pair's value. */
    private static final String CONTEXT_KEYS = "kms:EncryptionContextKeys";
    private static final String CONTEXT_PAIR = "kms:EncryptionContext:";

    private KmsGrantAuthorization() {
    }

    /**
     * Whether {@code grant} allows the request for {@code action}, with the condition keys {@code context} and the JSON
     * body {@code request}, null when not known: its operations include the action's, and the request meets its
     * constraints. An encryption context constraint is met by the request's own encryption context, where the request
     * carries one ("The encryption context constraint is ignored for DescribeKey and RetireGrant operations.
     * DescribeKey and RetireGrant don't have an encryption context parameter"), and by the grant a {@code CreateGrant}
     * creates otherwise ({@link #delegates}). The {@code SourceArn} constraint "is only evaluated when the request is
     * made by an AWS service".
     */
    static boolean allows(KmsGrant grant, String action, Map<String, List<String>> context, JsonNode request) {
        String operation = operation(action);
        if (!includes(grant, operation)) {
            return false;
        }
        Map<String, Object> constraints = grant.getConstraints() == null ? Map.of() : grant.getConstraints();
        if (!sourceArnMet(constraints.get(SOURCE_ARN), context)) {
            return false;
        }
        // The request giving a grant's operations, in botocore's KMS model CreateGrant's alone, creates a child grant.
        if (KmsRequestShapes.takes(operation, OPERATIONS)) {
            return delegates(grant, constraints, request);
        }
        if (!IamConditionContextResolver.requestCarries(action, CONTEXT_KEYS)) {
            return true;
        }
        return encryptionContextMet(constraints, encryptionContext(context));
    }

    /**
     * Who may retire {@code grant}, besides the account it was created in: "The retiring principal or retiring service
     * principal specified in the grant" and "The grantee principal or grantee service principal, if the grant includes
     * the RetireGrant operation" ("Retiring and revoking grants"), the operation {@code action} is the permission of.
     */
    static List<String> retirers(KmsGrant grant, String action) {
        List<String> retirers = new ArrayList<>();
        if (grant.getRetiringPrincipal() != null && !grant.getRetiringPrincipal().isBlank()) {
            retirers.add(grant.getRetiringPrincipal());
        }
        if (grant.getGranteePrincipal() != null && includes(grant, operation(action))) {
            retirers.add(grant.getGranteePrincipal());
        }
        return retirers;
    }

    private static String operation(String action) {
        return action.substring(action.indexOf(':') + 1);
    }

    private static boolean includes(KmsGrant grant, String operation) {
        return grant.getOperations() != null && grant.getOperations().stream().anyMatch(operation::equalsIgnoreCase);
    }

    /**
     * "EncryptionContextEquals requires that the encryption context pairs in the request are an exact, case-sensitive
     * match for the encryption context pairs in the grant constraint", while "EncryptionContextSubset requires that the
     * request include all encryption context pairs in the grant constraint (an exact, case-sensitive match), but the
     * request can also have additional encryption context pairs" ("Using grant constraints").
     */
    static boolean encryptionContextMet(Map<String, Object> constraints, Map<String, String> requested) {
        Map<String, String> equals = pairs(constraints.get(EQUALS));
        Map<String, String> subset = pairs(constraints.get(SUBSET));
        return (equals == null || equals.equals(requested))
                && (subset == null || requested.entrySet().containsAll(subset.entrySet()));
    }

    /**
     * Whether the grant {@code request}, a {@code CreateGrant} the grantee of {@code grant} makes, creates is one
     * {@code grant} lets it create. Principals who get the permission from a grant "can only delegate the permissions
     * that they were granted", and "the grant constraints in child grants must be as restrictive or more restrictive
     * than those in the parent grant. For example, the child grant can add pairs to an EncryptionContextSubset
     * constraint in the parent grant, but it cannot remove them. The child grant can change an EncryptionContextSubset
     * constraint to an EncryptionContextEquals constraint, but not the reverse" ("Granting CreateGrant permission").
     * So a child keeps its parent's {@code SourceArn}, which one ARN cannot narrow. A request whose body is not known
     * is not one {@code grant} is seen to allow.
     */
    static boolean delegates(KmsGrant grant, Map<String, Object> constraints, JsonNode request) {
        if (request == null) {
            return false;
        }
        for (JsonNode operation : request.path(OPERATIONS)) {
            if (!operation.isString() || !includes(grant, operation.asString())) {
                return false;
            }
        }
        JsonNode childConstraints = request.path("Constraints");
        Map<String, String> childEquals = pairs(childConstraints.path(EQUALS));
        Map<String, String> childSubset = pairs(childConstraints.path(SUBSET));
        Map<String, String> equals = pairs(constraints.get(EQUALS));
        if (equals != null && !equals.equals(childEquals)) {
            return false;
        }
        if (constraints.get(SOURCE_ARN) instanceof String sourceArn
                && !sourceArn.equals(JsonNodes.asText(childConstraints.path(SOURCE_ARN), null))) {
            return false;
        }
        Map<String, String> subset = pairs(constraints.get(SUBSET));
        return subset == null
                || childEquals != null && childEquals.entrySet().containsAll(subset.entrySet())
                || childSubset != null && childSubset.entrySet().containsAll(subset.entrySet());
    }

    /**
     * The SourceArn constraint "is effectively putting an aws:SourceArn global condition key into the grant and is only
     * evaluated when the request is made by an AWS service" ("Using grant constraints").
     */
    private static boolean sourceArnMet(Object sourceArn, Map<String, List<String>> context) {
        String key = IamGlobalConditionKeys.key(ValueSource.SOURCE_ARN);
        return !(sourceArn instanceof String arn) || !IamConditionContextResolver.forwardedCall(context)
                || IamConditionContextResolver.conditionValues(context, key).contains(arn);
    }

    /**
     * The request's encryption context, each pair of it as its condition keys give it. A pair they give no value for,
     * as they give none for a blank name, is kept without one: it is still in the request, so it meets no constraint
     * naming it, and an {@code EncryptionContextEquals} constraint is not met with it there.
     */
    private static Map<String, String> encryptionContext(Map<String, List<String>> context) {
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String key : IamConditionContextResolver.conditionValues(context, CONTEXT_KEYS)) {
            if (key == null) {
                continue;
            }
            List<String> values = key.isEmpty() ? List.of()
                    : IamConditionContextResolver.conditionValues(context, CONTEXT_PAIR + key);
            pairs.put(key, values.isEmpty() ? null : values.getFirst());
        }
        return pairs;
    }

    /** An encryption context constraint's pairs, as a stored grant or a request holds them; null when there is none. */
    private static Map<String, String> pairs(Object constraint) {
        if (constraint instanceof Map<?, ?> map) {
            Map<String, String> pairs = new LinkedHashMap<>();
            map.forEach((key, value) -> pairs.put(String.valueOf(key), String.valueOf(value)));
            return pairs;
        }
        if (constraint instanceof JsonNode node && node.isObject()) {
            Map<String, String> pairs = new LinkedHashMap<>();
            node.properties().forEach(pair -> pairs.put(pair.getKey(), pair.getValue().asString()));
            return pairs;
        }
        return null;
    }
}
