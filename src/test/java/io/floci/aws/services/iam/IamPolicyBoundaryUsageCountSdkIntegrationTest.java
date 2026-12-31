package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Policy;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * {@code PermissionsBoundaryUsageCount} of the {@code Policy} that CreatePolicy, GetPolicy and ListPolicies return:
 * the number of users and roles that use the policy as a permissions boundary, which an unmodeled count left out.
 */
@QuarkusTest
class IamPolicyBoundaryUsageCountSdkIntegrationTest {

    private static final String POLICY_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:List*\",\"Resource\":\"*\"}]}";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
            """;

    @TestHTTPResource
    URI endpoint;

    @Test
    void policyReportsHowManyUsersAndRolesUseItAsABoundary() {
        String suffix = UUID.randomUUID().toString();
        String policyName = "sdk-boundary-count-" + suffix;
        String userName = "sdk-boundary-user-" + suffix;
        String roleName = "sdk-boundary-role-" + suffix;
        String policyArn = null;
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            try {
                Policy created = iam.createPolicy(r -> r.policyName(policyName).path("/" + suffix + "/")
                                .policyDocument(POLICY_DOCUMENT))
                        .policy();
                policyArn = created.arn();
                assertEquals(0, created.permissionsBoundaryUsageCount(), "a new policy bounds nothing");
                assertBoundaryUsage(iam, policyArn, 0);

                iam.createUser(r -> r.userName(userName));
                iam.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(TRUST_POLICY));
                String boundary = policyArn;
                iam.putUserPermissionsBoundary(r -> r.userName(userName).permissionsBoundary(boundary));
                assertBoundaryUsage(iam, policyArn, 1);
                iam.putRolePermissionsBoundary(r -> r.roleName(roleName).permissionsBoundary(boundary));
                assertBoundaryUsage(iam, policyArn, 2);

                iam.deleteUserPermissionsBoundary(r -> r.userName(userName));
                assertBoundaryUsage(iam, policyArn, 1);
                iam.deleteRolePermissionsBoundary(r -> r.roleName(roleName));
                assertBoundaryUsage(iam, policyArn, 0);
            } finally {
                String arn = policyArn;
                cleanup(() -> iam.deleteUserPermissionsBoundary(r -> r.userName(userName)));
                cleanup(() -> iam.deleteRolePermissionsBoundary(r -> r.roleName(roleName)));
                cleanup(() -> iam.deleteUser(r -> r.userName(userName)));
                cleanup(() -> iam.deleteRole(r -> r.roleName(roleName)));
                if (arn != null) {
                    cleanup(() -> iam.deletePolicy(r -> r.policyArn(arn)));
                }
            }
        }
    }

    @Test
    void anAwsManagedPolicyCountsTheBoundariesOfTheCallersAccountOnly() {
        String suffix = UUID.randomUUID().toString();
        String userName = "sdk-managed-boundary-user-" + suffix;
        String managedArn = "arn:aws:iam::aws:policy/PowerUserAccess";
        try (IamClient first = AwsTestClients.create(IamClient.builder(), "730000000423", Region.US_EAST_1, endpoint);
             IamClient second = AwsTestClients.create(IamClient.builder(), "730000000424", Region.US_EAST_1, endpoint)) {
            try {
                first.createUser(r -> r.userName(userName).permissionsBoundary(managedArn));
                assertEquals(1, first.getPolicy(r -> r.policyArn(managedArn)).policy().permissionsBoundaryUsageCount());
                assertEquals(0, second.getPolicy(r -> r.policyArn(managedArn)).policy().permissionsBoundaryUsageCount());

                second.createUser(r -> r.userName(userName).permissionsBoundary(managedArn));
                assertEquals(1, first.getPolicy(r -> r.policyArn(managedArn)).policy().permissionsBoundaryUsageCount());
                assertEquals(1, second.getPolicy(r -> r.policyArn(managedArn)).policy().permissionsBoundaryUsageCount());
            } finally {
                for (IamClient iam : List.of(first, second)) {
                    cleanup(() -> iam.deleteUserPermissionsBoundary(r -> r.userName(userName)));
                    cleanup(() -> iam.deleteUser(r -> r.userName(userName)));
                }
            }
            assertEquals(0, first.getPolicy(r -> r.policyArn(managedArn)).policy().permissionsBoundaryUsageCount());
            assertEquals(0, second.getPolicy(r -> r.policyArn(managedArn)).policy().permissionsBoundaryUsageCount());
        }
    }

    private static void assertBoundaryUsage(IamClient iam, String policyArn, int expected) {
        Policy fetched = iam.getPolicy(r -> r.policyArn(policyArn)).policy();
        assertEquals(expected, fetched.permissionsBoundaryUsageCount(), "GetPolicy");
        Policy listed = iam.listPolicies(r -> r.scope("Local").pathPrefix(fetched.path())).policies().stream()
                .filter(policy -> policyArn.equals(policy.arn()))
                .findFirst()
                .orElseThrow(() -> new AssertionError(policyArn + " was not listed"));
        assertNotNull(listed.permissionsBoundaryUsageCount(), "ListPolicies leaves the count out");
        assertEquals(expected, listed.permissionsBoundaryUsageCount(), "ListPolicies");
    }

    private static void cleanup(Runnable undo) {
        try {
            undo.run();
        } catch (NoSuchEntityException expected) {
            // The resource is already gone or was never created, which is what cleanup wants.
        }
    }
}
