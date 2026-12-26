package io.floci.aws.testing;

import io.floci.aws.services.iam.ResourcePolicyProvider;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * A KMS key's policy and grants as KMS serves them to IAM enforcement ({@link ResourcePolicyProvider}), for the classes
 * that check a service's own requests on a key: a grant to the service, and a key policy that denies it one of them.
 */
public final class KmsKeyFixtures {

    private KmsKeyFixtures() {
    }

    /** The default key policy, which leaves every request to the account's IAM policies and names no service. */
    public static String defaultPolicy(String account) {
        return """
                {"Version":"2012-10-17","Statement":[%s]}""".formatted(rootStatement(account));
    }

    /**
     * The default key policy with a statement denying {@code service} the {@code action} on the key where the request's
     * encryption context gives {@code contextKey} the value {@code value}.
     */
    public static String denying(String account, String service, String action, String contextKey, String value) {
        return """
                {"Version":"2012-10-17","Statement":[%s,
                  {"Effect":"Deny","Principal":{"Service":"%s"},"Action":"%s","Resource":"*",
                  "Condition":{"StringEquals":{"kms:EncryptionContext:%s":"%s"}}}]}"""
                .formatted(rootStatement(account), service, action, contextKey, value);
    }

    /**
     * A provider serving {@code policy} as the policy of {@code key}, of {@code account}, which carries a grant to
     * {@code grantee} for {@code operations}.
     */
    public static ResourcePolicyProvider keyWithGrant(String key, String account, String policy, String grantee,
                                                      List<String> operations) {
        return new ResourcePolicyProvider() {
            @Override
            public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
                return key.equals(resourceArn) ? List.of(new ResourcePolicy(policy, account)) : List.of();
            }

            @Override
            public List<String> grantees(String resourceArn, String action, Map<String, List<String>> context,
                                         Supplier<JsonNode> request) {
                return key.equals(resourceArn) && operations.contains(action.substring(action.indexOf(':') + 1))
                        ? List.of(grantee) : List.of();
            }
        };
    }

    private static String rootStatement(String account) {
        return """
                {"Sid":"Enable IAM User Permissions","Effect":"Allow",
                  "Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}""".formatted(account);
    }
}
