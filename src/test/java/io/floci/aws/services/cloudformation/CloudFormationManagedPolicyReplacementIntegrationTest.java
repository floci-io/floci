package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.ListEntitiesForPolicyResponse;
import software.amazon.awssdk.services.iam.model.Policy;
import software.amazon.awssdk.services.iam.model.PolicyScopeType;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Updates of an {@code AWS::IAM::ManagedPolicy} that keep or replace its policy: a document change
 * keeps the generated name, and a create-only change moves to a new policy and removes the old one.
 */
@QuarkusTest
class CloudFormationManagedPolicyReplacementIntegrationTest {

    private static final String OTHER_PATH = "\"Path\": \"/other/\",";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-mp-replace");

    @ParameterizedTest
    @ValueSource(strings = {"", "\"Path\": \"/other/\", \"Description\": \"Unchanged\","})
    void documentUpdateKeepsTheGeneratedPolicy(String properties) {
        String arn = policyArn(stack.create(template(properties, "s3:GetObject", "")));

        Stack updated = stack.update(template(properties, "s3:PutObject", ""), "UPDATE_COMPLETE");

        assertEquals(arn, policyArn(updated));
        assertEquals("v2", policy(arn).defaultVersionId());
        assertTrue(document(arn).contains("s3:PutObject"), document(arn));
        assertEquals(List.of(arn), stackPolicyArns());
        assertAttached(updated, arn);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            OTHER_PATH,
            "\"Description\": \"Something else\",",
            "\"ManagedPolicyName\": {\"Fn::Sub\": \"${AWS::StackName}-renamed\"},"})
    void createOnlyChangeReplacesThePolicyAndDeletesTheOldOne(String changedProperty) {
        String original = policyArn(stack.create(template("", "s3:GetObject", "")));
        // The old policy also has an earlier version to clear.
        assertEquals(original, policyArn(stack.update(template("", "s3:PutObject", ""), "UPDATE_COMPLETE")));

        Stack updated = stack.update(template(changedProperty, "s3:PutObject", ""), "UPDATE_COMPLETE");

        String replacement = policyArn(updated);
        assertNotEquals(original, replacement);
        assertEquals(List.of(replacement), stackPolicyArns());
        assertAttached(updated, replacement);
        assertEquals(1, stackEvents(original, ResourceStatus.DELETE_COMPLETE).size());
    }

    @Test
    void renamingANamedPolicyDeletesTheOldOne() {
        String name = "\"ManagedPolicyName\": {\"Fn::Sub\": \"${AWS::StackName}-%s\"},";
        String original = policyArn(stack.create(template(name.formatted("first"), "s3:GetObject", "")));

        Stack updated = stack.update(template(name.formatted("second"), "s3:GetObject", ""), "UPDATE_COMPLETE");

        String replacement = policyArn(updated);
        assertNotEquals(original, replacement);
        assertEquals(List.of(replacement), stackPolicyArns());
        assertAttached(updated, replacement);
    }

    /** A policy recreated under the old name has the old ARN and another PolicyId, so the stack does not own it. */
    @Test
    void replacementLeavesAPolicyRecreatedUnderTheOldNameInPlace() {
        String name = "\"ManagedPolicyName\": {\"Fn::Sub\": \"${AWS::StackName}-%s\"},";
        Stack created = stack.create(rolesTemplate(name.formatted("first"), "s3:GetObject", "Role", ""));
        String original = policyArn(created);
        String roleName = CfnStackWaits.output(created, "RoleName");
        deleteDetached(original);
        String recreatedId = iam().createPolicy(r -> r.policyName(stack.name() + "-first").policyDocument("""
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sqs:SendMessage", "Resource": "*"}]}
                """)).policy().policyId();
        try {
            iam().attachRolePolicy(r -> r.roleName(roleName).policyArn(original));

            Stack updated = stack.update(rolesTemplate(name.formatted("second"), "s3:GetObject", "Role", ""),
                    "UPDATE_COMPLETE");

            assertEquals(recreatedId, policy(original).policyId());
            assertEquals(Set.of(original, policyArn(updated)), Set.copyOf(attachedTo(updated, "RoleName")));
        } finally {
            deleteDetached(original);
        }
    }

    /** The old policy is attached only to a role the new template no longer lists. */
    @Test
    void replacementThatMovesToAnotherRoleDeletesTheOldPolicy() {
        String original = policyArn(stack.create(rolesTemplate("", "s3:GetObject", "Role", "")));

        Stack updated = stack.update(rolesTemplate(OTHER_PATH, "s3:GetObject", "OtherRole", ""), "UPDATE_COMPLETE");

        String replacement = policyArn(updated);
        assertNotEquals(original, replacement);
        assertEquals(List.of(replacement), stackPolicyArns());
        assertEquals(List.of(), attachedTo(updated, "RoleName"));
        assertEquals(List.of(replacement), attachedTo(updated, "OtherRoleName"));
    }

    @Test
    void retainKeepsTheOldPolicyWithItsAttachment() {
        String original = policyArn(stack.create(rolesTemplate("", "s3:GetObject", "Role", "")));
        try {
            Stack updated = stack.update(rolesTemplate(OTHER_PATH, "s3:GetObject", "OtherRole", "")
                    .replace("\"Type\": \"AWS::IAM::ManagedPolicy\"",
                            "\"Type\": \"AWS::IAM::ManagedPolicy\", \"UpdateReplacePolicy\": \"Retain\""),
                    "UPDATE_COMPLETE");

            assertEquals(Set.of(original, policyArn(updated)), Set.copyOf(stackPolicyArns()));
            assertEquals(List.of(original), attachedTo(updated, "RoleName"));
        } finally {
            deleteDetached(original);
        }
    }

    @Test
    void oldPolicyAttachedOutsideTheStackIsLeftInPlace() {
        Stack created = stack.create(rolesTemplate("", "s3:GetObject", "Role", ""));
        String original = policyArn(created);
        iam().attachRolePolicy(r -> r.roleName(CfnStackWaits.output(created, "OtherRoleName")).policyArn(original));
        try {
            Stack updated = stack.update(rolesTemplate(OTHER_PATH, "s3:GetObject", "Role", ""), "UPDATE_COMPLETE");

            assertEquals(Set.of(original, policyArn(updated)), Set.copyOf(stackPolicyArns()));
            assertEquals(List.of(original), attachedTo(updated, "OtherRoleName"));
            assertEquals("Cannot delete a policy attached to entities.", stackEvents(original, ResourceStatus.DELETE_FAILED)
                    .getFirst().resourceStatusReason());
        } finally {
            deleteDetached(original);
        }
    }

    @Test
    void failedUpdateKeepsTheOldPolicyAndDeletesTheNewOne() {
        String original = policyArn(stack.create(rolesTemplate("", "s3:GetObject", "Role", "")));

        Stack rolledBack = stack.update(rolesTemplate(OTHER_PATH, "s3:PutObject", "OtherRole",
                CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(original, policyArn(rolledBack));
        assertEquals(List.of(original), stackPolicyArns());
        assertEquals("v1", policy(original).defaultVersionId());
        assertTrue(document(original).contains("s3:GetObject"), document(original));
        assertUserAttached(rolledBack, original);
        assertEquals(List.of(original), attachedTo(rolledBack, "RoleName"));
        assertEquals(List.of(), attachedTo(rolledBack, "OtherRoleName"));

        Stack updated = stack.update(rolesTemplate(OTHER_PATH, "s3:PutObject", "OtherRole", ""), "UPDATE_COMPLETE");
        String replacement = policyArn(updated);
        assertEquals(List.of(replacement), stackPolicyArns());
        assertEquals(List.of(replacement), attachedTo(updated, "OtherRoleName"));
    }

    private void assertUserAttached(Stack current, String arn) {
        assertEquals(List.of(arn), iam().listAttachedUserPolicies(r -> r.userName(CfnStackWaits.output(current, "UserName")))
                .attachedPolicies().stream().map(AttachedPolicy::policyArn).toList());
    }

    private void assertAttached(Stack current, String arn) {
        assertUserAttached(current, arn);
        assertEquals(List.of(arn), attachedTo(current, "RoleName"));
        assertEquals(List.of(arn), attachedTo(current, "OtherRoleName"));
    }

    private List<StackEvent> stackEvents(String physicalId, ResourceStatus status) {
        return stack.client(CloudFormationClient.builder())
                .describeStackEvents(r -> r.stackName(stack.name())).stackEvents().stream()
                .filter(event -> physicalId.equals(event.physicalResourceId()) && event.resourceStatus() == status)
                .toList();
    }

    /** Removes a policy the stack no longer owns, which the stack delete leaves behind. */
    private void deleteDetached(String arn) {
        ListEntitiesForPolicyResponse entities = iam().listEntitiesForPolicy(r -> r.policyArn(arn));
        entities.policyRoles().forEach(e -> iam().detachRolePolicy(r -> r.roleName(e.roleName()).policyArn(arn)));
        entities.policyUsers().forEach(e -> iam().detachUserPolicy(r -> r.userName(e.userName()).policyArn(arn)));
        iam().deletePolicy(r -> r.policyArn(arn));
    }

    private IamClient iam() {
        return stack.client(IamClient.builder());
    }

    private Policy policy(String arn) {
        return iam().getPolicy(r -> r.policyArn(arn)).policy();
    }

    private String document(String arn) {
        return URLDecoder.decode(iam().getPolicyVersion(r -> r.policyArn(arn)
                .versionId(policy(arn).defaultVersionId())).policyVersion().document(), StandardCharsets.UTF_8);
    }

    private static String policyArn(Stack stack) {
        String arn = CfnStackWaits.output(stack, "PolicyRef");
        assertEquals(arn, CfnStackWaits.output(stack, "PolicyArn"));
        return arn;
    }

    private List<String> stackPolicyArns() {
        return iam().listPoliciesPaginator(r -> r.scope(PolicyScopeType.LOCAL)).policies().stream()
                .filter(policy -> policy.policyName().startsWith(stack.name()))
                .map(Policy::arn).toList();
    }

    private List<String> attachedTo(Stack current, String roleOutput) {
        return iam().listAttachedRolePolicies(r -> r.roleName(CfnStackWaits.output(current, roleOutput)))
                .attachedPolicies().stream().map(AttachedPolicy::policyArn).toList();
    }

    /** The policy lists {@code Role} in {@code Roles}, and {@code OtherRole} attaches it by {@code Ref}. */
    private static String template(String properties, String action, String laterResource) {
        return template(properties, action, "Role", "\"ManagedPolicyArns\": [{\"Ref\": \"Policy\"}],", laterResource);
    }

    /** The policy lists only {@code role} in {@code Roles}. */
    private static String rolesTemplate(String properties, String action, String role, String laterResource) {
        return template(properties, action, role, "", laterResource);
    }

    private static String template(String properties, String action, String role, String otherRoleProperties,
                                   String laterResource) {
        String trust = """
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}""";
        return """
                {
                  "Resources": {
                    "Policy": {"Type": "AWS::IAM::ManagedPolicy", "Properties": {
                      %s
                      "PolicyDocument": {"Version": "2012-10-17",
                        "Statement": [{"Effect": "Allow", "Action": "%s", "Resource": "*"}]},
                      "Roles": [{"Ref": "%s"}], "Users": [{"Ref": "User"}]
                    }},
                    "User": {"Type": "AWS::IAM::User"},
                    "Role": {"Type": "AWS::IAM::Role", "Properties": {%s}},
                    "OtherRole": {"Type": "AWS::IAM::Role", "Properties": {%s %s}}%s
                  },
                  "Outputs": {
                    "PolicyRef": {"Value": {"Ref": "Policy"}},
                    "PolicyArn": {"Value": {"Fn::GetAtt": ["Policy", "PolicyArn"]}},
                    "UserName": {"Value": {"Ref": "User"}},
                    "RoleName": {"Value": {"Ref": "Role"}},
                    "OtherRoleName": {"Value": {"Ref": "OtherRole"}}
                  }
                }
                """.formatted(properties, action, role, trust, otherRoleProperties, trust, laterResource);
    }
}
