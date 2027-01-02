package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * How a role's trust policy statements are read, the same way on every path that assumes the role:
 * {@code sts:AssumeRole}, {@code sts:AssumeRoleWithWebIdentity} and {@code sts:AssumeRoleWithSAML}.
 *
 * <p>A statement without a valid {@code Effect}, or with a {@code Condition} that is not an object of
 * non-empty operator objects, invalidates the whole document. IAM refuses such a document when it is
 * written; Floci stores it as given, so it is refused here instead of being read as a statement with
 * no condition, or as an allow.
 */
final class TrustPolicyStatements {

    private TrustPolicyStatements() {
    }

    /** True when {@code statements}, the document's {@code Statement} element, can be read at all. */
    static boolean wellFormed(JsonNode statements) {
        if (statements.isArray()) {
            if (statements.isEmpty()) {
                return false;
            }
            for (JsonNode statement : statements) {
                if (!validStatement(statement)) {
                    return false;
                }
            }
            return true;
        }
        return validStatement(statements);
    }

    /**
     * The values a condition key reads from the keys a federated assume gives in full: the role's tags, under the keys
     * the generated table gives the role's type ({@code aws:ResourceTag/<key>}, {@code iam:ResourceTag/<key>}), and the
     * source identity the assertion or the token sets, as {@code sts:SourceIdentity}, a key matched whatever its case,
     * as AWS matches a tag key; empty for a key none of them gives a value under.
     */
    static Optional<List<String>> roleValues(String conditionKey, Map<String, List<String>> roleTags) {
        if (conditionKey == null || roleTags == null) {
            return Optional.empty();
        }
        return roleTags.entrySet().stream().filter(entry -> entry.getKey().equalsIgnoreCase(conditionKey))
                .map(Map.Entry::getValue).findFirst();
    }

    /** True when a statement of a {@linkplain #wellFormed well-formed} document is a {@code Deny}. */
    static boolean denies(JsonNode statement) {
        return "Deny".equals(JsonNodes.asText(statement.path("Effect")));
    }

    private static boolean validStatement(JsonNode statement) {
        if (!statement.isObject()) {
            return false;
        }
        String effect = JsonNodes.asText(statement.path("Effect"), "");
        if (!"Allow".equals(effect) && !"Deny".equals(effect)) {
            return false;
        }
        JsonNode condition = statement.get("Condition");
        if (condition == null) {
            return true;
        }
        if (!condition.isObject() || condition.isEmpty()) {
            return false;
        }
        for (JsonNode operator : condition) {
            if (!operator.isObject() || operator.isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /**
     * {@code context} with the key of the session name a role is assumed with, which the Service Reference gives each
     * of the assume actions, and the request condition key table reads from the {@code RoleSessionName} member of the
     * assume an AWS principal makes, the action the trust policies AWS writes for one grant
     * ({@link RoleTrustPolicies#principalAssumeAction}): the table reads no member of an assume nobody signs.
     */
    static Map<String, List<String>> withRoleSessionName(Map<String, List<String>> context, String roleSessionName) {
        return roleSessionName == null ? context : IamConditionContextResolver.withCarriedMember(context,
                RoleTrustPolicies.principalAssumeAction(), "RoleSessionName", roleSessionName);
    }
}
