package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.PublicAccessConditions;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

final class S3PublicAccessEvaluator {

    private static final Logger LOG = Logger.getLogger(S3PublicAccessEvaluator.class);

    /**
     * The condition keys that, pinned to a fixed value, keep a statement with a wildcard
     * principal out of Block Public Access's definition of public.
     */
    private static final Set<String> NON_PUBLIC_CONDITION_KEYS = Set.of(
            "aws:principalarn",
            "aws:principalaccount",
            "aws:principalorgid",
            "aws:principalorgpaths",
            "aws:sourcearn",
            "aws:sourcevpc",
            "aws:sourcevpce",
            "aws:sourceowner",
            "aws:sourceaccount",
            "aws:userid",
            "s3:dataaccesspointarn",
            "s3:dataaccesspointaccount");

    /** Recognised like the keys above, but the value additionally has to be a narrow range. */
    private static final String SOURCE_IP_CONDITION_KEY = "aws:sourceip";
    private static final String DATA_ACCESS_POINT_ARN_CONDITION_KEY = "s3:dataaccesspointarn";
    private static final String PRINCIPAL_ARN_CONDITION_KEY = "aws:principalarn";
    private static final Pattern BUCKET_POLICY_ACCESS_POINT_ARN = Pattern.compile(
            "arn:[a-z0-9-]+:s3:[a-z0-9-]+:[0-9]{12}:accesspoint/[a-zA-Z0-9*?._-]+");

    enum PublicAccessDecision {
        ALLOW,
        DENY,
        NEUTRAL
    }

    private S3PublicAccessEvaluator() {
    }

    /**
     * The effect a statement states, or the empty string when it states neither of them. The two
     * words are the words as written, the IAM User Guide saying of the element that "The {@code
     * Effect} value is case sensitive", which is the reading the policy evaluator makes of the same
     * element, so a signed request and an unsigned one answer one bucket policy alike.
     */
    private static String effectOf(JsonNode statement) {
        String effect = JsonNodes.asText(statement.path("Effect"), "");
        return "Allow".equals(effect) || "Deny".equals(effect) ? effect : "";
    }

    /**
     * Whether a principal element names anybody at all. Each entry is written as a string, so an
     * element whose entries are no strings names nobody, an empty list and a typed map whose types
     * name nothing among them. An exclusion that names nobody carves nobody out, so a statement
     * whose {@code NotPrincipal} names nobody covers nobody rather than everyone, which is again
     * the policy evaluator's reading of the element.
     *
     * <p>This gates the readers that decide a request. The Block Public Access status does not ask
     * it, that one answering S3's own rule rather than who the statement covers; see
     * {@link #grantsToEveryone(JsonNode)}.
     */
    private static boolean namesAnyPrincipal(JsonNode principal) {
        if (principal == null || principal.isMissingNode() || principal.isNull()) {
            return false;
        }
        if (principal.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = principal.properties().iterator();
            while (fields.hasNext()) {
                if (namesPrincipalValue(fields.next().getValue())) {
                    return true;
                }
            }
            return false;
        }
        return namesPrincipalValue(principal);
    }

    /** Whether one principal entry, a string or a list of them, names anybody. */
    private static boolean namesPrincipalValue(JsonNode value) {
        if (value == null) {
            return false;
        }
        if (value.isString()) {
            return true;
        }
        if (value.isArray()) {
            for (JsonNode item : value) {
                if (item.isString()) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean publicPolicyAllows(ObjectMapper objectMapper, String policy, String action, String resourceArn) {
        return publicPolicyDecision(objectMapper, policy, action, resourceArn) == PublicAccessDecision.ALLOW;
    }

    static PublicAccessDecision publicPolicyDecision(ObjectMapper objectMapper, String policy, String action, String resourceArn) {
        if (policy == null || policy.isBlank()) {
            return PublicAccessDecision.NEUTRAL;
        }
        try {
            boolean allowed = false;
            for (JsonNode statement : PolicyDocument.statementsOf(objectMapper.readTree(policy))) {
                String effect = effectOf(statement);
                if (effect.isEmpty()) {
                    continue;
                }
                if (!statementMatchesPublicPrincipalActionResource(statement, action, resourceArn)) {
                    continue;
                }
                if ("Deny".equals(effect)) {
                    return PublicAccessDecision.DENY;
                }
                if (statement.hasNonNull("Condition")) {
                    continue;
                }
                allowed = true;
            }
            return allowed ? PublicAccessDecision.ALLOW : PublicAccessDecision.NEUTRAL;
        } catch (JacksonException e) {
            LOG.debugv("Failed to evaluate S3 bucket policy for public access: {0}", e.getMessage());
            return PublicAccessDecision.NEUTRAL;
        }
    }

    static PublicAccessDecision principalPolicyDecision(
            ObjectMapper objectMapper,
            String policy,
            String principalType,
            String principalValue,
            String action,
            String resourceArn,
            Map<String, String> context) {
        if (policy == null || policy.isBlank()) {
            return PublicAccessDecision.NEUTRAL;
        }
        try {
            boolean allowed = false;
            for (JsonNode statement : PolicyDocument.statementsOf(objectMapper.readTree(policy))) {
                String effect = effectOf(statement);
                if (effect.isEmpty()) {
                    continue;
                }
                if (!principalMatches(statement, principalType, principalValue)
                        || !actionMatches(statement, action)
                        || !resourceMatches(statement, resourceArn)) {
                    continue;
                }
                if (!conditionsMatch(statement.path("Condition"), context)) {
                    continue;
                }
                if ("Deny".equals(effect)) {
                    return PublicAccessDecision.DENY;
                }
                allowed = true;
            }
            return allowed ? PublicAccessDecision.ALLOW : PublicAccessDecision.NEUTRAL;
        } catch (JacksonException e) {
            LOG.debugv("Failed to evaluate S3 bucket policy for principal access: {0}", e.getMessage());
            return PublicAccessDecision.NEUTRAL;
        }
    }

    /**
     * Whether Block Public Access considers this bucket policy public. AWS begins by assuming a
     * policy is public and then looks for a reason it is not: a statement that grants to everyone
     * is non-public only when it pins one of the recognised condition keys to a fixed value, one
     * containing neither a wildcard nor an IAM policy variable. A single public statement makes
     * the whole policy public, which is what {@code RestrictPublicBuckets} keys off.
     *
     * <p>Bucket policies can use a wildcard in the resource part of {@code aws:PrincipalArn} or
     * the access point name of {@code s3:DataAccessPointArn} when the 12-digit account is fixed.
     * Floci does not model access points, so the different access-point-policy rule does not apply.
     */
    static boolean policyIsPublic(ObjectMapper objectMapper, String policy) {
        if (policy == null || policy.isBlank()) {
            return false;
        }
        try {
            for (JsonNode statement : PolicyDocument.statementsOf(objectMapper.readTree(policy))) {
                if (statementIsPublic(statement)) {
                    return true;
                }
            }
            return false;
        } catch (JacksonException e) {
            LOG.debugv("Failed to evaluate S3 bucket policy status: {0}", e.getMessage());
            return false;
        }
    }

    private static boolean statementIsPublic(JsonNode statement) {
        if (statement == null || !statement.isObject()) {
            return false;
        }
        if (!"Allow".equals(effectOf(statement))) {
            return false;
        }
        if (!PolicyDocument.grantsToEveryone(statement)) {
            return false;
        }
        return !conditionPinsToFixedValues(statement.path("Condition"));
    }

    private static boolean conditionPinsToFixedValues(JsonNode conditions) {
        if (conditions == null || !conditions.isObject()) {
            return false;
        }
        Iterator<Map.Entry<String, JsonNode>> operators = conditions.properties().iterator();
        while (operators.hasNext()) {
            Map.Entry<String, JsonNode> operator = operators.next();
            String operatorName = operator.getKey();
            if (operatorName.regionMatches(true, 0, "ForAnyValue:", 0, "ForAnyValue:".length())) {
                operatorName = operatorName.substring("ForAnyValue:".length());
            }
            if (!operator.getValue().isObject() || !operatorNarrowsAccess(operatorName)) {
                continue;
            }
            Iterator<Map.Entry<String, JsonNode>> entries = operator.getValue().properties().iterator();
            while (entries.hasNext()) {
                Map.Entry<String, JsonNode> entry = entries.next();
                String key = entry.getKey().toLowerCase(Locale.ROOT);
                if (DATA_ACCESS_POINT_ARN_CONDITION_KEY.equals(key)
                        && allValuesFixed(entry.getValue(), S3PublicAccessEvaluator::isFixedAccountAccessPointArn)) {
                    return true;
                }
                if (NON_PUBLIC_CONDITION_KEYS.contains(key)
                        && !operatorName.equalsIgnoreCase("IpAddress")
                        && allValuesFixed(entry.getValue(), PRINCIPAL_ARN_CONDITION_KEY.equals(key)
                                ? PublicAccessConditions::isFixedAccountArn
                                : PublicAccessConditions::isFixedValue)) {
                    return true;
                }
                if (SOURCE_IP_CONDITION_KEY.equals(key)
                        && operatorName.equalsIgnoreCase("IpAddress")
                        && allSourceIpRangesNarrow(entry.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean operatorNarrowsAccess(String operator) {
        return switch (operator.toLowerCase(Locale.ROOT)) {
            case "stringequals", "stringlike", "arnequals", "arnlike", "ipaddress" -> true;
            default -> false;
        };
    }

    private static boolean allValuesFixed(JsonNode value, Predicate<String> isFixed) {
        if (value == null || value.isNull()) {
            return false;
        }
        if (value.isString()) {
            return isFixed.test(JsonNodes.asText(value));
        }
        if (value.isArray() && !value.isEmpty()) {
            for (JsonNode item : value) {
                if (!item.isString() || !isFixed.test(JsonNodes.asText(item))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean isFixedAccountAccessPointArn(String value) {
        return BUCKET_POLICY_ACCESS_POINT_ARN.matcher(value).matches();
    }

    private static boolean allSourceIpRangesNarrow(JsonNode value) {
        if (value == null || value.isNull()) {
            return false;
        }
        if (value.isString()) {
            return PublicAccessConditions.isNarrowSourceIp(JsonNodes.asText(value));
        }
        if (value.isArray() && !value.isEmpty()) {
            for (JsonNode item : value) {
                if (!item.isString() || !PublicAccessConditions.isNarrowSourceIp(JsonNodes.asText(item))) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    private static boolean statementMatchesPublicPrincipalActionResource(JsonNode statement, String action, String resourceArn) {
        return principalMatchesPublic(statement)
                && actionMatches(statement, action)
                && resourceMatches(statement, resourceArn);
    }

    private static boolean principalMatchesPublic(JsonNode statement) {
        if (statement.hasNonNull("Principal")) {
            return PolicyDocument.namesEveryone(statement.path("Principal"));
        }
        if (namesAnyPrincipal(statement.path("NotPrincipal"))) {
            return !PolicyDocument.namesEveryone(statement.path("NotPrincipal"));
        }
        return false;
    }

    private static boolean principalMatches(
            JsonNode statement, String principalType, String principalValue) {
        if (statement.hasNonNull("Principal")) {
            return principalNodeMatches(statement.path("Principal"), principalType, principalValue);
        }
        if (namesAnyPrincipal(statement.path("NotPrincipal"))) {
            return !principalNodeMatches(
                    statement.path("NotPrincipal"), principalType, principalValue);
        }
        return false;
    }

    private static boolean principalNodeMatches(
            JsonNode principal, String principalType, String principalValue) {
        if (principal == null || principal.isMissingNode() || principal.isNull()) {
            return false;
        }
        if (principal.isString() || principal.isArray()) {
            return principalValueMatches(principal, principalValue);
        }
        if (!principal.isObject()) {
            return false;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = principal.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getKey().equalsIgnoreCase(principalType)
                    && principalValueMatches(field.getValue(), principalValue)) {
                return true;
            }
        }
        return false;
    }

    private static boolean principalValueMatches(JsonNode candidate, String principalValue) {
        if (candidate == null || candidate.isNull()) {
            return false;
        }
        if (candidate.isString()) {
            String value = JsonNodes.asText(candidate);
            return "*".equals(value) || value.equals(principalValue);
        }
        if (candidate.isArray()) {
            for (JsonNode item : candidate) {
                if (principalValueMatches(item, principalValue)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean conditionsMatch(JsonNode conditions, Map<String, String> context) {
        if (conditions == null || conditions.isMissingNode() || conditions.isNull()) {
            return true;
        }
        if (!conditions.isObject()) {
            return false;
        }
        Iterator<Map.Entry<String, JsonNode>> operators = conditions.properties().iterator();
        while (operators.hasNext()) {
            Map.Entry<String, JsonNode> operator = operators.next();
            boolean glob = "StringLike".equalsIgnoreCase(operator.getKey())
                    || "ArnLike".equalsIgnoreCase(operator.getKey());
            boolean exact = "StringEquals".equalsIgnoreCase(operator.getKey())
                    || "ArnEquals".equalsIgnoreCase(operator.getKey());
            boolean bool = "Bool".equalsIgnoreCase(operator.getKey());
            if ((!glob && !exact && !bool) || !operator.getValue().isObject()) {
                return false;
            }
            Iterator<Map.Entry<String, JsonNode>> entries = operator.getValue().properties().iterator();
            while (entries.hasNext()) {
                Map.Entry<String, JsonNode> entry = entries.next();
                String actual = contextValue(context, entry.getKey());
                if (actual == null || !(bool
                        ? booleanConditionMatches(entry.getValue(), actual)
                        : conditionValueMatches(entry.getValue(), actual, glob))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static String contextValue(Map<String, String> context, String key) {
        if (context == null) {
            return null;
        }
        for (Map.Entry<String, String> entry : context.entrySet()) {
            if (entry.getKey().equalsIgnoreCase(key)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static boolean booleanConditionMatches(JsonNode expected, String actual) {
        if (!"true".equalsIgnoreCase(actual) && !"false".equalsIgnoreCase(actual)) {
            return false;
        }
        if (expected.isBoolean() || expected.isString()) {
            String value = JsonNodes.asText(expected);
            return ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value))
                    && value.equalsIgnoreCase(actual);
        }
        if (expected.isArray()) {
            for (JsonNode item : expected) {
                if (booleanConditionMatches(item, actual)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean conditionValueMatches(JsonNode expected, String actual, boolean glob) {
        if (expected == null || expected.isNull()) {
            return false;
        }
        if (expected.isString()) {
            return glob
                    ? IamPolicyEvaluator.globMatches(JsonNodes.asText(expected), actual)
                    : JsonNodes.asText(expected).equals(actual);
        }
        if (expected.isArray()) {
            for (JsonNode item : expected) {
                if (conditionValueMatches(item, actual, glob)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean actionMatches(JsonNode statement, String action) {
        if (statement.hasNonNull("Action")) {
            return nodeMatches(statement.get("Action"), action);
        }
        if (statement.hasNonNull("NotAction")) {
            JsonNode notAction = statement.get("NotAction");
            return nodeCanMatch(notAction) && !nodeMatches(notAction, action);
        }
        return false;
    }

    private static boolean resourceMatches(JsonNode statement, String resourceArn) {
        if (statement.hasNonNull("Resource")) {
            return nodeMatches(statement.get("Resource"), resourceArn);
        }
        if (statement.hasNonNull("NotResource")) {
            JsonNode notResource = statement.get("NotResource");
            return nodeCanMatch(notResource) && !nodeMatches(notResource, resourceArn);
        }
        return false;
    }

    private static boolean nodeCanMatch(JsonNode node) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isString()) {
            return true;
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item.isString()) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean nodeMatches(JsonNode node, String value) {
        if (node == null || node.isNull()) {
            return false;
        }
        if (node.isString()) {
            return IamPolicyEvaluator.globMatches(JsonNodes.asText(node), value);
        }
        if (node.isArray()) {
            for (JsonNode item : node) {
                if (item.isString() && IamPolicyEvaluator.globMatches(JsonNodes.asText(item), value)) {
                    return true;
                }
            }
        }
        return false;
    }
}
