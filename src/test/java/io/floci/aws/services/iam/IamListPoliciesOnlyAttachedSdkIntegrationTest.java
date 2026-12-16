package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ValidateSignaturesProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.ListPoliciesResponse;
import software.amazon.awssdk.services.iam.model.Policy;

import java.net.URI;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code OnlyAttached} through the SDK rather than a hand-written form body, so the request a real
 * caller signs and the pages it reads back are the ones checked: the Query protocol writes the member
 * as {@code OnlyAttached=true} and resumes with {@code Marker}, which is what the listing has to honor.
 */
@QuarkusTest
@TestProfile(ValidateSignaturesProfile.class)
class IamListPoliciesOnlyAttachedSdkIntegrationTest {

    private static final String MANAGED_POLICY_ARN = "arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess";
    private static final String POLICY_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:List*\",\"Resource\":\"*\"}]}";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
            """;

    @TestHTTPResource
    URI endpoint;

    @Test
    void onlyAttachedPagesTheSdkListingThroughAttachedPoliciesOnly() {
        String suffix = UUID.randomUUID().toString();
        String roleName = "sdk-only-attached-" + suffix;
        String attachedName = "sdk-attached-" + suffix;
        String unattachedName = "sdk-unattached-" + suffix;
        String attachedArn = null;
        String unattachedArn = null;
        Set<String> seen = new LinkedHashSet<>();
        int pages = 0;
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            try {
                iam.createRole(request -> request.roleName(roleName).assumeRolePolicyDocument(TRUST_POLICY));
                attachedArn = iam.createPolicy(request -> request.policyName(attachedName)
                        .policyDocument(POLICY_DOCUMENT)).policy().arn();
                unattachedArn = iam.createPolicy(request -> request.policyName(unattachedName)
                        .policyDocument(POLICY_DOCUMENT)).policy().arn();
                String attached = attachedArn;
                String unattached = unattachedArn;
                iam.attachRolePolicy(request -> request.roleName(roleName).policyArn(attached));
                iam.attachRolePolicy(request -> request.roleName(roleName).policyArn(MANAGED_POLICY_ARN));
                String marker = null;
                do {
                    String after = marker;
                    ListPoliciesResponse response = iam.listPolicies(request -> request.scope("All")
                            .onlyAttached(true).maxItems(1).marker(after));
                    List<Policy> policies = response.policies();
                    assertEquals(1, policies.size(), "a page of MaxItems=1 must hold one policy");
                    for (Policy policy : policies) {
                        Integer count = policy.attachmentCount();
                        assertTrue(count != null && count > 0,
                                () -> "an unattached policy reached the page: " + policy.arn());
                        assertTrue(seen.add(policy.arn()), () -> "a policy arrived on two pages: " + policy.arn());
                    }
                    marker = response.isTruncated() ? response.marker() : null;
                    assertTrue(marker != null || !response.isTruncated(),
                            "a truncated page must hand back the marker the next one is read from");
                    pages++;
                } while (marker != null && pages < 50);
                assertTrue(pages > 1, "two attached policies at MaxItems=1 must answer more than one page");
                assertEquals(pages, seen.size(), "one policy per page means one new ARN per page");
                assertTrue(seen.containsAll(List.of(attached, MANAGED_POLICY_ARN)),
                        "both attached policies must reach the filtered listing: " + seen);
                assertFalse(seen.contains(unattached), "the unattached policy must stay off the listing");

                iam.detachRolePolicy(request -> request.roleName(roleName).policyArn(attached));
                iam.detachRolePolicy(request -> request.roleName(roleName).policyArn(MANAGED_POLICY_ARN));
                Set<String> afterDetach = new LinkedHashSet<>();
                String resumed = null;
                do {
                    String after = resumed;
                    ListPoliciesResponse response = iam.listPolicies(request -> request.scope("Local")
                            .onlyAttached(true).maxItems(100).marker(after));
                    response.policies().forEach(policy -> afterDetach.add(policy.arn()));
                    resumed = response.isTruncated() ? response.marker() : null;
                } while (resumed != null);
                assertFalse(afterDetach.contains(attached),
                        "detaching must take the customer policy out of the filtered listing");
            } finally {
                String attached = attachedArn;
                String unattached = unattachedArn;
                if (attached != null) {
                    quietly(() -> iam.detachRolePolicy(request -> request.roleName(roleName).policyArn(attached)));
                    quietly(() -> iam.deletePolicy(request -> request.policyArn(attached)));
                }
                if (unattached != null) {
                    quietly(() -> iam.deletePolicy(request -> request.policyArn(unattached)));
                }
                quietly(() -> iam.detachRolePolicy(request -> request.roleName(roleName)
                        .policyArn(MANAGED_POLICY_ARN)));
                quietly(() -> iam.deleteRole(request -> request.roleName(roleName)));
            }
        }
    }

    /** The entity may never have been created or already be gone, which leaves nothing to remove. */
    private static void quietly(Runnable cleanup) {
        try {
            cleanup.run();
        } catch (RuntimeException expected) {
            // ignored on purpose: the test's assertions have already been made
        }
    }
}
