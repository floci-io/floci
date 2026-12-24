package io.floci.aws.services.s3;

import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.PublicAccessConditions;
import io.floci.aws.services.iam.PublicAccessTrustedKeys;
import io.floci.aws.services.iam.PublicAccessTrustedKeys.TrustedKey;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.s3.model.S3AccessPoint;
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
    /** The same keys as an access point policy reads them, a key naming a set of access points no longer pinning. */
    private static final Map<String, TrustedKey> ACCESS_POINT_CONDITION_KEYS =
            PublicAccessTrustedKeys.ofAccessPointPolicyAnyCase("s3");
    /** The network origins whose access point is never public, whatever its policy says. */
    private static final Set<String> NON_PUBLIC_NETWORK_ORIGINS =
            PublicAccessTrustedKeys.accessPointPoliciesOf("s3").nonPublicNetworkOrigins();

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
        return isPublic(objectMapper, policy, NON_PUBLIC_CONDITION_KEYS);
    }

    /**
     * Whether Block Public Access considers {@code accessPoint}'s policy public. The S3 user guide reads it as a bucket
     * policy except where its block public access page lists otherwise: an access point of a network origin it names
     * is never public, and a key whose value names a set of access points no longer keeps the policy private.
     */
    static boolean accessPointPolicyIsPublic(ObjectMapper objectMapper, S3AccessPoint accessPoint, String policy) {
        return !NON_PUBLIC_NETWORK_ORIGINS.contains(accessPoint.getNetworkOrigin())
                && isPublic(objectMapper, policy, ACCESS_POINT_CONDITION_KEYS);
    }

    private static boolean isPublic(ObjectMapper objectMapper, String policy, Map<String, TrustedKey> trusted) {
        if (policy == null || policy.isBlank()) {
            return false;
        }
        try {
            for (JsonNode statement : PolicyDocument.statementsOf(objectMapper.readTree(policy))) {
                if (statementIsPublic(statement, trusted)) {
                    return true;
                }
            }
            return false;
        } catch (JacksonException e) {
            LOG.debugv("Failed to evaluate S3 bucket policy status: {0}", e.getMessage());
            return false;
        }
    }

    private static boolean statementIsPublic(JsonNode statement, Map<String, TrustedKey> trusted) {
        if (statement == null || !statement.isObject()) {
            return false;
        }
        if (!"Allow".equals(effectOf(statement))) {
            return false;
        }
        if (!PolicyDocument.grantsToEveryone(statement)) {
            return false;
        }
        return !conditionPinsToFixedValues(statement.path("Condition"), trusted);
    }

    private static boolean conditionPinsToFixedValues(JsonNode conditions, Map<String, TrustedKey> trusted) {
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
                TrustedKey key = trusted.get(entry.getKey().toLowerCase(Locale.ROOT));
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
