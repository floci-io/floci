package io.floci.aws.services.s3;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.PublicAccessConditions;
import io.floci.aws.services.iam.PublicAccessTrustedKeys;
import io.floci.aws.services.iam.PublicAccessTrustedKeys.TrustedKey;
import io.floci.aws.services.iam.RequestPrincipal;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

final class S3PublicAccessEvaluator {

    private static final Logger LOG = Logger.getLogger(S3PublicAccessEvaluator.class);

    /**
     * The condition keys that, pinned to a fixed value, keep a statement with a wildcard
     * principal out of Block Public Access's definition of public, by each name in lower case.
     * A key holding an IP address pins only a narrow range.
     */
    private static final Map<String, TrustedKey> NON_PUBLIC_CONDITION_KEYS = PublicAccessTrustedKeys.ofAnyCase("s3");

    /**
     * Trusted keys that keep a bucket policy non-public when delegating to an access point, but do
     * not narrow an access point's own policy because every request through that access point
     * carries those values.
     */
    private static final Set<String> BUCKET_ONLY_TRUSTED_KEYS = Set.of(
            "s3:dataaccesspointaccount",
            "s3:dataaccesspointarn");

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
     * element, so the status counts as public only a statement the evaluator would grant by.
     */
    private static String effectOf(JsonNode statement) {
        String effect = JsonNodes.asText(statement.path("Effect"), "");
        return "Allow".equals(effect) || "Deny".equals(effect) ? effect : "";
    }

    /**
     * What a bucket policy decides for an anonymous caller, evaluated as IAM evaluates any resource policy for one: a
     * statement naming everyone, {@code "*"} or {@code {"AWS": "*"}}, applies when its conditions hold for
     * {@code context}, so a grant limited by a condition allows only the requests meeting it and a deny limited by one
     * refuses only those. Block Public Access and the ACLs are the caller's to apply.
     */
    static PublicAccessDecision publicPolicyDecision(IamPolicyEvaluator evaluator, String policy, String action,
                                                     String resourceArn, Map<String, List<String>> context) {
        return policyDecision(evaluator, policy, RequestPrincipal.anonymous(), action, resourceArn, context);
    }

    /**
     * What a bucket policy decides for {@code principal} on its own, the identity policies aside: CloudFront reading
     * an origin as its service principal through an origin access control, or as an origin access identity's user.
     */
    static PublicAccessDecision policyDecision(IamPolicyEvaluator evaluator, String policy, RequestPrincipal principal,
                                               String action, String resourceArn, Map<String, List<String>> context) {
        if (policy == null || policy.isBlank()) {
            return PublicAccessDecision.NEUTRAL;
        }
        return switch (evaluator.evaluateResourcePolicyFor(List.of(policy), principal, action, resourceArn,
                context)) {
            case EXPLICIT_DENY -> PublicAccessDecision.DENY;
            case ALLOW, ALLOW_DIRECT, ALLOW_ACCOUNT -> PublicAccessDecision.ALLOW;
            case NEUTRAL, MISSING_REQUIRED_ALLOW, GRANT -> PublicAccessDecision.NEUTRAL;
        };
    }

    /**
     * Whether Block Public Access considers this bucket policy public. AWS begins by assuming a
     * policy is public and then looks for a reason it is not: a statement that grants to everyone
     * is non-public only when it pins one of the recognised condition keys to a fixed value, one
     * containing neither a wildcard nor an IAM policy variable. A single public statement makes
     * the whole policy public, which is what {@code RestrictPublicBuckets} keys off.
     *
     * <p>A key whose value may hold a wildcard as long as the account ID is fixed also pins with an
     * ARN whose 12-digit account is fixed.
     */
    static boolean policyIsPublic(ObjectMapper objectMapper, String policy) {
        return policyIsPublic(objectMapper, policy, false);
    }

    /**
     * Whether Block Public Access considers an access point policy public. VPC-origin access points
     * are never public; Internet-origin access points use the same rules as bucket policies except
     * that {@code s3:DataAccessPointArn} and {@code s3:DataAccessPointAccount} do not narrow an
     * access point's own policy.
     */
    static boolean accessPointPolicyIsPublic(ObjectMapper objectMapper, String policy, boolean vpcOrigin) {
        if (vpcOrigin) {
            return false;
        }
        return policyIsPublic(objectMapper, policy, true);
    }

    private static boolean policyIsPublic(ObjectMapper objectMapper, String policy, boolean accessPointPolicy) {
        if (policy == null || policy.isBlank()) {
            return false;
        }
        try {
            for (JsonNode statement : PolicyDocument.statementsOf(objectMapper.readTree(policy))) {
                if (statementIsPublic(statement, accessPointPolicy)) {
                    return true;
                }
            }
            return false;
        } catch (JacksonException e) {
            LOG.debugv("Failed to evaluate S3 bucket policy status: {0}", e.getMessage());
            return false;
        }
    }

    private static boolean statementIsPublic(JsonNode statement, boolean accessPointPolicy) {
        if (statement == null || !statement.isObject()) {
            return false;
        }
        if (!"Allow".equals(effectOf(statement))) {
            return false;
        }
        if (!PolicyDocument.grantsToEveryone(statement)) {
            return false;
        }
        return !conditionPinsToFixedValues(statement.path("Condition"), accessPointPolicy);
    }

    private static boolean conditionPinsToFixedValues(JsonNode conditions, boolean accessPointPolicy) {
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
                String keyLower = entry.getKey().toLowerCase(Locale.ROOT);
                if (accessPointPolicy && BUCKET_ONLY_TRUSTED_KEYS.contains(keyLower)) {
                    continue;
                }
                TrustedKey key = NON_PUBLIC_CONDITION_KEYS.get(keyLower);
                if (key == null || key.holdsIpAddress() != operatorName.equalsIgnoreCase("IpAddress")) {
                    continue;
                }
                if (key.holdsIpAddress()
                        ? allSourceIpRangesNarrow(entry.getValue())
                        : allValuesFixed(entry.getValue(), key.fixedAccount()
                                ? S3PublicAccessEvaluator::isFixedOrFixedAccountArn
                                : PublicAccessConditions::isFixedValue)) {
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

    private static boolean isFixedOrFixedAccountArn(String value) {
        return PublicAccessConditions.isFixedValue(value) || PublicAccessConditions.isFixedAccountArn(value);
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
}
