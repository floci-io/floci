package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/**
 * The role a login's {@code RoleMapping} gives it, as the Cognito Developer Guide's role-based access control page
 * describes the choice, from the claims of the login's token.
 */
final class RoleMappings {

    private static final String ROLES_CLAIM = "cognito:roles";
    private static final String PREFERRED_ROLE_CLAIM = "cognito:preferred_role";

    private RoleMappings() {
    }

    /**
     * The mapped role, {@code requested} being the request's {@code CustomRoleArn} or null: with {@code Token}, a
     * requested role the token's {@code cognito:roles} lists, else its {@code cognito:preferred_role}; with
     * {@code Rules}, the first matching rule's, or the requested one where a rule that matches gives it. Where none
     * is chosen, {@code AmbiguousRoleResolution} gives {@code authenticatedRole} or denies the login of
     * {@code provider}.
     */
    static String roleFor(JsonNode mapping, JsonNode claims, String provider, String requested,
                          String authenticatedRole) {
        List<String> allowed;
        Optional<String> chosen;
        if ("Token".equals(text(mapping, "Type"))) {
            allowed = values(claims.path(ROLES_CLAIM));
            chosen = values(claims.path(PREFERRED_ROLE_CLAIM)).stream().findFirst();
        } else {
            allowed = mapping.path("RulesConfiguration").path("Rules").valueStream()
                    .filter(rule -> matches(rule, claims)).map(rule -> text(rule, "RoleARN")).toList();
            chosen = allowed.stream().findFirst();
        }
        if (requested != null) {
            if (!allowed.contains(requested)) {
                throw new AwsException("NotAuthorizedException", "CustomRoleARN: " + requested
                        + " is not present in the token in the " + ROLES_CLAIM + " claim", 400);
            }
            return requested;
        }
        if (chosen.isPresent()) {
            return chosen.get();
        }
        if (!"AuthenticatedRole".equals(text(mapping, "AmbiguousRoleResolution"))) {
            throw new AwsException("NotAuthorizedException",
                    "The ambiguous role mapping rules for: " + provider + " denied this request.", 400);
        }
        return authenticatedRole;
    }

    // "If the match type is NotEqual and the claim doesn't exist, the rule is not evaluated."
    private static boolean matches(JsonNode rule, JsonNode claims) {
        List<String> held = values(claims.path(text(rule, "Claim")));
        String value = text(rule, "Value");
        return switch (text(rule, "MatchType")) {
            case "Equals" -> held.contains(value);
            case "Contains" -> held.stream().anyMatch(each -> each.contains(value));
            case "StartsWith" -> held.stream().anyMatch(each -> each.startsWith(value));
            case "NotEqual" -> !held.isEmpty() && !held.contains(value);
            default -> false;
        };
    }

    /** A claim's value, or each of a list's, as text; none for a claim the token leaves out. */
    static List<String> values(JsonNode claim) {
        if (claim.isArray()) {
            return claim.valueStream().filter(JsonNode::isValueNode).map(JsonNodes::asText).toList();
        }
        return claim.isValueNode() && !claim.isNull() ? List.of(JsonNodes.asText(claim)) : List.of();
    }

    private static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), "");
    }
}
