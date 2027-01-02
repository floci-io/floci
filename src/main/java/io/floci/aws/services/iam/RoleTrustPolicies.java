package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * The trust policy of each role AWS creates itself, read from the table
 * {@code tools/aws/regen_role_trust_policies.py} generates from the policies AWS's documentation prints: a
 * service-linked role's, that of the role AWS Organizations creates in a new account, and that of the role IAM
 * Identity Center creates for a permission set.
 */
public final class RoleTrustPolicies {

    private static final JsonNode TABLE = VendoredResources.read("aws/role-trust-policies.json",
            "role trust policies", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                for (String policy : List.of("serviceLinked", "managementAccount", "samlProvider")) {
                    if (!document.path("policies").path(policy).isObject()) {
                        throw new IllegalStateException("Malformed role trust policy table: no " + policy);
                    }
                }
                for (String policy : List.of("serviceLinked", "managementAccount")) {
                    onlyAction(document.path("policies").path(policy), policy);
                }
                if (!document.path("audiences").path("aws").isString()
                        || !document.path("identityCenterProvider").isString()
                        || !document.path("identityCenterRolePrefix").isString()) {
                    throw new IllegalStateException("Malformed role trust policy table: no Identity Center role");
                }
                return document;
            });

    private RoleTrustPolicies() {
    }

    /** The trust policy of the service-linked role of the service {@code principal}. */
    public static String serviceLinked(String principal) {
        return policy("serviceLinked", Map.of("{service}", principal));
    }

    /** The trust policy of a member account's role trusting the management account {@code rootArn} is the root of. */
    public static String managementAccount(String rootArn) {
        return policy("managementAccount", Map.of("{account}", rootArn));
    }

    /**
     * The trust policy of the roles the IAM Identity Center instance {@code instanceArn}, whose primary Region is
     * {@code region}, creates in {@code accountId}: for the SAML provider it signs users in through, and
     * the sign-in URL of the instance's partition. The guide gives the provider's name with a wildcard, where the
     * instance's own ID is written. The URL is the one the partition's IAM user guide prints in the policy, or
     * else the one {@link AwsRegionFacts} has for it; a partition with neither takes the {@code aws} one.
     */
    public static String identityCenter(String instanceArn, String region, String accountId) {
        AwsArnUtils.Arn instance = AwsArnUtils.parse(instanceArn);
        String resource = instance.resource();
        String provider = TABLE.path("identityCenterProvider").asString()
                .replace("{id}", resource.substring(resource.lastIndexOf('-') + 1));
        String url = audience(instance.partition());
        return policy("samlProvider", Map.of(
                "{provider}", AwsArnUtils.Arn.global(instance.partition(), "iam", accountId,
                        "saml-provider/" + provider).toString(),
                "{audience}", url.replace("{region}", region)));
    }

    /**
     * The one action the trust policy AWS writes for a service-linked role lets its service assume the role with, as
     * the AWS CLI reference prints it ({@code sts:AssumeRole}): the action a service principal assumes a role as.
     */
    public static String serviceAssumeAction() {
        return onlyAction(TABLE.path("policies").path("serviceLinked"), "serviceLinked");
    }

    /**
     * The one action the trust policy of a role trusting another account's principal lets that principal assume it
     * with, as the AWS Control Tower guide prints it for a member account's role ({@code sts:AssumeRole}): the action
     * an AWS principal assumes a role as.
     */
    public static String principalAssumeAction() {
        return onlyAction(TABLE.path("policies").path("managementAccount"), "managementAccount");
    }

    /** How the name of every role IAM Identity Center creates starts. */
    public static String identityCenterRolePrefix() {
        return TABLE.path("identityCenterRolePrefix").asString();
    }

    private static String audience(String partition) {
        JsonNode printed = TABLE.path("audiences").path(partition);
        if (printed.isString()) {
            return printed.asString();
        }
        return AwsRegionFacts.samlRegionalSignInUrl(partition).or(() -> AwsRegionFacts.samlSignOnUrl(partition))
                .orElseGet(() -> TABLE.path("audiences").path("aws").asString());
    }

    /**
     * The one action {@code policy}'s one statement names, a string or a list of one; a table naming more is refused.
     */
    private static String onlyAction(JsonNode policy, String name) {
        JsonNode statements = policy.path("Statement");
        JsonNode statement = statements.isArray() && statements.size() == 1 ? statements.get(0) : statements;
        JsonNode action = statement.path("Action");
        JsonNode only = action.isArray() && action.size() == 1 ? action.get(0) : action;
        if (!statement.isObject() || !only.isString()) {
            throw new IllegalStateException("Malformed role trust policy table: " + name + " names no one action");
        }
        return only.asString();
    }

    private static String policy(String name, Map<String, String> values) {
        return filled(TABLE.path("policies").path(name), values).toString();
    }

    /** {@code node} with each string that is a name of {@code values} replaced by its value. */
    private static JsonNode filled(JsonNode node, Map<String, String> values) {
        if (node.isObject()) {
            ObjectNode object = JacksonConfig.jsonMapper().createObjectNode();
            node.properties().forEach(member -> object.set(member.getKey(), filled(member.getValue(), values)));
            return object;
        }
        if (node.isArray()) {
            ArrayNode array = JacksonConfig.jsonMapper().createArrayNode();
            node.forEach(item -> array.add(filled(item, values)));
            return array;
        }
        String value = node.isString() ? values.get(node.asString()) : null;
        return value == null ? node : JacksonConfig.jsonMapper().getNodeFactory().stringNode(value);
    }
}
