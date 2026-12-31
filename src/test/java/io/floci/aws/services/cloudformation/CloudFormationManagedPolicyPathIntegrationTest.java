package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Policy;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The create-only {@code Path} and {@code Description} of an {@code AWS::IAM::ManagedPolicy}. */
@QuarkusTest
class CloudFormationManagedPolicyPathIntegrationTest {

    private static final String PATH_AND_DESCRIPTION = """
            "Path": "/team/app/", "Description": "Reads the app bucket",""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-mp-path");

    @Test
    void createAppliesPathAndDescription() {
        Stack created = stack.create(template(PATH_AND_DESCRIPTION, "s3:GetObject"));

        String arn = CfnStackWaits.output(created, "PolicyRef");
        assertTrue(arn.endsWith(":policy/team/app/" + stack.name()), arn);
        assertEquals(arn, CfnStackWaits.output(created, "PolicyArn"));
        Policy policy = policy(arn);
        assertEquals(arn, policy.arn());
        assertEquals("/team/app/", policy.path());
        assertEquals("Reads the app bucket", policy.description());
        List<AttachedPolicy> attached = iam()
                .listAttachedRolePolicies(r -> r.roleName(CfnStackWaits.output(created, "RoleName")))
                .attachedPolicies();
        assertEquals(List.of(arn), attached.stream().map(AttachedPolicy::policyArn).toList());
        assertNull(policyEvent(ResourceStatus.CREATE_COMPLETE).resourceStatusReason());
    }

    @Test
    void createWithoutPathAndDescriptionUsesTheDefaults() {
        Stack created = stack.create(template("", "s3:GetObject"));

        String arn = CfnStackWaits.output(created, "PolicyRef");
        assertTrue(arn.endsWith(":policy/" + stack.name()), arn);
        assertEquals("/", policy(arn).path());
        assertNull(policy(arn).description());
    }

    @Test
    void documentUpdateKeepsThePathedPolicy() {
        String arn = CfnStackWaits.output(
                stack.create(template(PATH_AND_DESCRIPTION, "s3:GetObject")), "PolicyRef");

        Stack updated = stack.update(template(PATH_AND_DESCRIPTION, "s3:PutObject"), "UPDATE_COMPLETE");

        assertEquals(arn, CfnStackWaits.output(updated, "PolicyRef"));
        Policy policy = policy(arn);
        assertEquals("v2", policy.defaultVersionId());
        assertEquals("/team/app/", policy.path());
        assertEquals("Reads the app bucket", policy.description());
    }

    @Test
    void pathChangeOfANamedPolicyIsRefused() {
        assertReplacementRefused("""
                "Path": "/other/", "Description": "Reads the app bucket",""");
    }

    @Test
    void descriptionChangeOfANamedPolicyIsRefused() {
        assertReplacementRefused("""
                "Path": "/team/app/", "Description": "Something else",""");
    }

    @Test
    void droppingPathAndDescriptionOfANamedPolicyIsRefused() {
        assertReplacementRefused("");
    }

    private void assertReplacementRefused(String changedProperties) {
        String arn = CfnStackWaits.output(
                stack.create(template(PATH_AND_DESCRIPTION, "s3:GetObject")), "PolicyRef");

        stack.update(template(changedProperties, "s3:PutObject"), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                        + "Rename " + stack.name() + " and update the stack again.",
                policyEvent(ResourceStatus.UPDATE_FAILED).resourceStatusReason());
        Policy policy = policy(arn);
        assertEquals("/team/app/", policy.path());
        assertEquals("Reads the app bucket", policy.description());
        assertEquals("v1", policy.defaultVersionId());
        assertEquals(1, policy.attachmentCount());
    }

    private IamClient iam() {
        return stack.client(IamClient.builder());
    }

    private Policy policy(String arn) {
        return iam().getPolicy(r -> r.policyArn(arn)).policy();
    }

    private StackEvent policyEvent(ResourceStatus status) {
        return stack.client(CloudFormationClient.builder())
                .describeStackEvents(r -> r.stackName(stack.name())).stackEvents().stream()
                .filter(event -> "Policy".equals(event.logicalResourceId()) && status == event.resourceStatus())
                .findFirst().orElseThrow();
    }

    /** A named policy with {@code properties}, which a role of the stack attaches by {@code Ref}. */
    private String template(String properties, String action) {
        return """
                {
                  "Resources": {
                    "Policy": {
                      "Type": "AWS::IAM::ManagedPolicy",
                      "Properties": {
                        "ManagedPolicyName": "%s",
                        %s
                        "PolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [{"Effect": "Allow", "Action": "%s", "Resource": "*"}]
                        }
                      }
                    },
                    "Role": {
                      "Type": "AWS::IAM::Role",
                      "Properties": {
                        "AssumeRolePolicyDocument": {
                          "Version": "2012-10-17",
                          "Statement": [{
                            "Effect": "Allow",
                            "Principal": {"Service": "ec2.amazonaws.com"},
                            "Action": "sts:AssumeRole"
                          }]
                        },
                        "ManagedPolicyArns": [{"Ref": "Policy"}]
                      }
                    }
                  },
                  "Outputs": {
                    "PolicyRef": {"Value": {"Ref": "Policy"}},
                    "PolicyArn": {"Value": {"Fn::GetAtt": ["Policy", "PolicyArn"]}},
                    "RoleName": {"Value": {"Ref": "Role"}}
                  }
                }
                """.formatted(stack.name(), properties, action);
    }
}
