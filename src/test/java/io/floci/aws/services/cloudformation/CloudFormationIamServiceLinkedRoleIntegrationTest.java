package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Role;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class CloudFormationIamServiceLinkedRoleIntegrationTest {

    @Test
    void stackOwnsTheRoleNamedByRefAndRoleName() {
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String stackName = "linked-role-" + suffix;
        String name = "AWSServiceRoleForAutoScaling_" + suffix;
        String replacement = name + "new";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stackName).templateBody(template(suffix, "original", false))
                    .capabilitiesWithStrings("CAPABILITY_IAM"));
            try {
                Stack stack = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
                assertEquals(name, CfnStackWaits.output(stack, "Reference"));
                assertEquals(name, CfnStackWaits.output(stack, "Attribute"));
                Role original = iam.getRole(r -> r.roleName(name)).role();
                assertEquals("/aws-service-role/autoscaling.amazonaws.com/", original.path());
                assertEquals("original", original.description());
                cfn.updateStack(r -> r.stackName(stackName).templateBody(template(suffix, "changed", false))
                        .capabilitiesWithStrings("CAPABILITY_IAM"));
                CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
                Role updated = iam.getRole(r -> r.roleName(name)).role();
                assertEquals(original.roleId(), updated.roleId());
                assertEquals("changed", updated.description());

                cfn.updateStack(r -> r.stackName(stackName).templateBody(template(suffix, "temporary", true))
                        .capabilitiesWithStrings("CAPABILITY_IAM"));
                CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
                assertEquals("changed", iam.getRole(r -> r.roleName(name)).role().description());

                cfn.updateStack(r -> r.stackName(stackName).templateBody(template(suffix + "new", "trial", true))
                        .capabilitiesWithStrings("CAPABILITY_IAM"));
                CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(original.roleId(), iam.getRole(r -> r.roleName(name)).role().roleId());
                assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(replacement)));

                cfn.updateStack(r -> r.stackName(stackName).templateBody(template(suffix + "new", "replacement", false))
                        .capabilitiesWithStrings("CAPABILITY_IAM"));
                Stack replaced = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
                assertEquals(replacement, CfnStackWaits.output(replaced, "Reference"));
                assertEquals(replacement, CfnStackWaits.output(replaced, "Attribute"));
                assertEquals("replacement", iam.getRole(r -> r.roleName(replacement)).role().description());
                assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(name)));
            } finally {
                CfnStackWaits.deleteStack(cfn, stackName);
            }
            assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(replacement)));
        }
    }

    @Test
    void rollbackRestoresAnImportedDescription() {
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String producer = "description-" + suffix;
        String stackName = "consumer-" + suffix;
        String name = "AWSServiceRoleForAutoScaling_" + suffix;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(producer).templateBody("""
                    {"Resources":{"Queue":{"Type":"AWS::SQS::Queue"}},
                     "Outputs":{"Text":{"Value":"imported","Export":{"Name":"%s"}}}}
                    """.formatted(producer)));
            try {
                CfnStackWaits.awaitStatus(cfn, producer, "CREATE_COMPLETE");
                String imported = template(suffix, Map.of("Fn::ImportValue", producer), false);
                cfn.createStack(r -> r.stackName(stackName).templateBody(imported)
                        .capabilitiesWithStrings("CAPABILITY_IAM"));
                try {
                    CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
                    assertEquals("imported", iam.getRole(r -> r.roleName(name)).role().description());
                    cfn.updateStack(r -> r.stackName(stackName).templateBody(template(suffix, "temporary", true))
                            .capabilitiesWithStrings("CAPABILITY_IAM"));
                    CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
                    assertEquals("imported", iam.getRole(r -> r.roleName(name)).role().description());
                } finally {
                    CfnStackWaits.deleteStack(cfn, stackName);
                }
            } finally {
                CfnStackWaits.deleteStack(cfn, producer);
            }
        }
    }

    /** A handler is given the RoleName, the schema's primaryIdentifier, so the stack acts on the role it names now. */
    @Test
    void stackActsOnTheRoleTheNameNamesNow() {
        String suffix = UUID.randomUUID().toString().substring(0, 12);
        String stackName = "recreated-" + suffix;
        String name = "AWSServiceRoleForAutoScaling_" + suffix;
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stackName).templateBody(template(suffix, "original", false))
                    .capabilitiesWithStrings("CAPABILITY_IAM"));
            try {
                try {
                    CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
                    iam.deleteServiceLinkedRole(r -> r.roleName(name));
                    iam.createServiceLinkedRole(r -> r.awsServiceName("autoscaling.amazonaws.com")
                            .customSuffix(suffix).description("external"));
                    cfn.updateStack(r -> r.stackName(stackName).templateBody(template(suffix, "overwrite", false))
                            .capabilitiesWithStrings("CAPABILITY_IAM"));
                    CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
                    assertEquals("overwrite", iam.getRole(r -> r.roleName(name)).role().description());
                } finally {
                    CfnStackWaits.deleteStack(cfn, stackName);
                }
                assertThrows(NoSuchEntityException.class, () -> iam.getRole(r -> r.roleName(name)));
            } finally {
                try {
                    iam.deleteServiceLinkedRole(r -> r.roleName(name));
                } catch (NoSuchEntityException ignored) {
                    // Cleanup also runs when the stack already removed the role.
                }
            }
        }
    }

    private String template(String suffix, Object description, boolean failAfterRole) {
        return """
                {
                  "Resources": {
                    "Scaling": {
                      "Type": "AWS::IAM::ServiceLinkedRole",
                      "Properties": {
                        "AWSServiceName": "autoscaling.amazonaws.com",
                        "CustomSuffix": "%s",
                        "Description": %s
                      }
                    }%s
                  },
                  "Outputs": {
                    "Reference": {"Value": {"Ref": "Scaling"}},
                    "Attribute": {"Value": {"Fn::GetAtt": ["Scaling", "RoleName"]}}
                  }
                }
                """.formatted(suffix, JacksonConfig.jsonMapper().writeValueAsString(description),
                        failAfterRole ? CfnStackWaits.failingResourceAfter("Scaling") : "");
    }
}
