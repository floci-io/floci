package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.PolicyNotAttachableException;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class IamServiceRolePolicyAttachIntegrationTest {

    private static final String SERVICE_ROLE_POLICY_ARN =
            "arn:aws:iam::aws:policy/aws-service-role/APIGatewayServiceRolePolicy";
    private static final String DOCUMENTED_DESCRIPTION = "The request failed because AWS service role policies "
            + "can only be attached to the service-linked role for that service.";
    private static final String ORDINARY_POLICY_ARN = "arn:aws:iam::aws:policy/AmazonS3ReadOnlyAccess";
    private static final String POLICY_DOCUMENT =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:List*\",\"Resource\":\"*\"}]}";
    private static final String TRUST_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
            "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}
            """;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Test
    void attachingAServiceRolePolicyIsRefusedForEveryIdentity() {
        String name = "service-role-policy-" + UUID.randomUUID().toString().substring(0, 8);
        IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint);
        cleanup.register(iam::close);
        iam.createUser(request -> request.userName(name));
        cleanup.register(() -> iam.deleteUser(request -> request.userName(name)));
        iam.createGroup(request -> request.groupName(name));
        cleanup.register(() -> iam.deleteGroup(request -> request.groupName(name)));
        iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument(TRUST_POLICY));
        cleanup.register(() -> iam.deleteRole(request -> request.roleName(name)));

        PolicyNotAttachableException user = assertThrows(PolicyNotAttachableException.class,
                () -> iam.attachUserPolicy(request -> request.userName(name).policyArn(SERVICE_ROLE_POLICY_ARN)));
        assertEquals(400, user.statusCode());
        assertEquals("PolicyNotAttachable", user.awsErrorDetails().errorCode());
        assertEquals(DOCUMENTED_DESCRIPTION, user.awsErrorDetails().errorMessage());

        PolicyNotAttachableException group = assertThrows(PolicyNotAttachableException.class,
                () -> iam.attachGroupPolicy(request -> request.groupName(name)
                        .policyArn(SERVICE_ROLE_POLICY_ARN)));
        assertEquals(400, group.statusCode());
        assertEquals("PolicyNotAttachable", group.awsErrorDetails().errorCode());
        assertEquals(DOCUMENTED_DESCRIPTION, group.awsErrorDetails().errorMessage());

        PolicyNotAttachableException role = assertThrows(PolicyNotAttachableException.class,
                () -> iam.attachRolePolicy(request -> request.roleName(name).policyArn(SERVICE_ROLE_POLICY_ARN)));
        assertEquals(400, role.statusCode());
        assertEquals("PolicyNotAttachable", role.awsErrorDetails().errorCode());
        assertEquals("Cannot attach a Service Role Policy to a Customer Role", role.awsErrorDetails().errorMessage());

        assertEquals(List.of(), iam.listAttachedUserPolicies(request -> request.userName(name))
                .attachedPolicies());
        assertEquals(List.of(), iam.listAttachedGroupPolicies(request -> request.groupName(name))
                .attachedPolicies());
        assertEquals(List.of(), iam.listAttachedRolePolicies(request -> request.roleName(name))
                .attachedPolicies());

        String customerArn = iam.createPolicy(request -> request.policyName(name).path("/aws-service-role/")
                .policyDocument(POLICY_DOCUMENT)).policy().arn();
        cleanup.register(() -> iam.deletePolicy(request -> request.policyArn(customerArn)));
        iam.attachUserPolicy(request -> request.userName(name).policyArn(customerArn));
        cleanup.register(() -> iam.detachUserPolicy(request -> request.userName(name).policyArn(customerArn)));
        iam.attachGroupPolicy(request -> request.groupName(name).policyArn(customerArn));
        cleanup.register(() -> iam.detachGroupPolicy(request -> request.groupName(name).policyArn(customerArn)));
        iam.attachRolePolicy(request -> request.roleName(name).policyArn(customerArn));
        cleanup.register(() -> iam.detachRolePolicy(request -> request.roleName(name).policyArn(customerArn)));

        iam.attachRolePolicy(request -> request.roleName(name).policyArn(ORDINARY_POLICY_ARN));
        cleanup.register(() -> iam.detachRolePolicy(request -> request.roleName(name).policyArn(ORDINARY_POLICY_ARN)));
        assertEquals(List.of(customerArn),
                iam.listAttachedUserPolicies(request -> request.userName(name)).attachedPolicies().stream()
                        .map(AttachedPolicy::policyArn).toList());
        assertEquals(List.of(customerArn),
                iam.listAttachedGroupPolicies(request -> request.groupName(name)).attachedPolicies().stream()
                        .map(AttachedPolicy::policyArn).toList());
        assertEquals(List.of(customerArn, ORDINARY_POLICY_ARN),
                iam.listAttachedRolePolicies(request -> request.roleName(name)).attachedPolicies().stream()
                        .map(AttachedPolicy::policyArn).toList());
    }
}
