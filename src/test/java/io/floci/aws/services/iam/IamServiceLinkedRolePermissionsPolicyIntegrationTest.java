package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Role;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A role {@code CreateServiceLinkedRole} makes arrives with its service's managed policy in place.
 * That is the only way the policy can get there: it lives under {@code /aws-service-role/}, which
 * {@code AttachRolePolicy} refuses, and the role refuses every attachment anyway. Each case runs in its own account, since the role name is fixed per service
 * and other classes create the same roles in the default account.
 */
@QuarkusTest
class IamServiceLinkedRolePermissionsPolicyIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "111122220001, ecs.amazonaws.com, AWSServiceRoleForECS, AmazonECSServiceRolePolicy",
            "111122220002, opensearchservice.amazonaws.com, AWSServiceRoleForAmazonOpenSearchService,"
                    + " AmazonOpenSearchServiceRolePolicy",
            "111122220003, dynamodb.application-autoscaling.amazonaws.com,"
                    + " AWSServiceRoleForApplicationAutoScaling_DynamoDBTable,"
                    + " AWSApplicationAutoscalingDynamoDBTablePolicy",
    })
    void theLinkedServicesPolicyIsAttachedToTheRole(String account, String service, String roleName,
                                                     String policyName) {
        try (IamClient iam = iam(account)) {
            Role role = iam.createServiceLinkedRole(r -> r.awsServiceName(service)).role();
            assertEquals(roleName, role.roleName());

            List<AttachedPolicy> attached = iam.listAttachedRolePolicies(r -> r.roleName(roleName))
                    .attachedPolicies();

            assertEquals(1, attached.size(), "attached policies: " + attached);
            assertEquals(policyName, attached.get(0).policyName());
            assertTrue(attached.get(0).policyArn().endsWith(":policy/aws-service-role/" + policyName),
                    attached.get(0).policyArn());
        }
    }

    @Test
    void deletingTheRoleTakesItsPolicyWithIt() {
        try (IamClient iam = iam("111122220004")) {
            iam.createServiceLinkedRole(r -> r.awsServiceName("ecs.amazonaws.com"));

            iam.deleteServiceLinkedRole(r -> r.roleName("AWSServiceRoleForECS"));

            assertThrows(NoSuchEntityException.class,
                    () -> iam.listAttachedRolePolicies(r -> r.roleName("AWSServiceRoleForECS")));
            iam.createServiceLinkedRole(r -> r.awsServiceName("ecs.amazonaws.com"));
            assertEquals(1, iam.listAttachedRolePolicies(r -> r.roleName("AWSServiceRoleForECS"))
                    .attachedPolicies().size());
        }
    }

    @Test
    void thePolicysAttachmentCountFollowsTheRole() {
        String policyArn = "arn:aws:iam::aws:policy/aws-service-role/AmazonRDSServiceRolePolicy";
        try (IamClient iam = iam("111122220006")) {
            iam.createServiceLinkedRole(r -> r.awsServiceName("rds.amazonaws.com"));
            assertEquals(1, iam.getPolicy(r -> r.policyArn(policyArn)).policy().attachmentCount());

            iam.deleteServiceLinkedRole(r -> r.roleName("AWSServiceRoleForRDS"));
            assertEquals(0, iam.getPolicy(r -> r.policyArn(policyArn)).policy().attachmentCount());
        }
    }

    @Test
    void aServiceMissingFromTheMappingHasNoAttachedPolicy() {
        try (IamClient iam = iam("111122220005")) {
            iam.createServiceLinkedRole(r -> r.awsServiceName("nopolicyprobe.amazonaws.com"));

            assertTrue(iam.listAttachedRolePolicies(r -> r.roleName("AWSServiceRoleForNopolicyprobe"))
                    .attachedPolicies().isEmpty());
        }
    }

    private static IamClient iam(String account) {
        return AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1);
    }
}
