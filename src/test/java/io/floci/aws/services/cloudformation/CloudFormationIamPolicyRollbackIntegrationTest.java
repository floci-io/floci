package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Capability;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update that changes an {@code AWS::IAM::Policy} and then fails on a later resource leaves every
 * role, user and group with the inline policies it had before.
 */
@QuarkusTest
class CloudFormationIamPolicyRollbackIntegrationTest {

    private static final String BASE = policy("app", "s3:GetObject", "RoleA", "UserA", "GroupA");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-policy-rollback");

    @ParameterizedTest(name = "{0}")
    @MethodSource("changes")
    void failedUpdateRestoresTheInlinePolicies(String change, String changed, String action, Set<String> policies) {
        Stack created = create();
        Map<String, String> original = inlinePolicies(created);
        assertEquals(3, original.size(), original.toString());

        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String failing = template(changed, CfnStackWaits.failingResourceAfter("Policy"));
        cloudFormation.updateStack(r -> r.stackName(stack.name()).templateBody(failing)
                .capabilities(Capability.CAPABILITY_NAMED_IAM));
        String status = CfnStackWaits.awaitTerminal(stack.name()).status();

        assertEquals(original, inlinePolicies(created));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", status);
        assertEquals("app", cloudFormation.describeStackResource(r -> r.stackName(stack.name())
                .logicalResourceId("Policy")).stackResourceDetail().physicalResourceId());

        Stack updated = stack.update(template(changed, ""), "UPDATE_COMPLETE");
        Map<String, String> applied = inlinePolicies(updated);
        assertEquals(policies, applied.keySet());
        applied.forEach((name, document) -> assertTrue(document.contains(action), name + ": " + document));
    }

    private static Stream<Arguments> changes() {
        return Stream.of(
                Arguments.of("document changed", policy("app", "s3:*", "RoleA", "UserA", "GroupA"),
                        "s3:*", Set.of("RoleA/app", "UserA/app", "GroupA/app")),
                Arguments.of("principals added", policy("app", "s3:GetObject",
                        "RoleA\"}, {\"Ref\": \"RoleB", "UserA\"}, {\"Ref\": \"UserB",
                        "GroupA\"}, {\"Fn::Sub\": \"${AWS::StackName}-GroupB"),
                        "s3:GetObject", Set.of("RoleA/app", "RoleB/app", "UserA/app", "UserB/app",
                                "GroupA/app", "GroupB/app")),
                Arguments.of("principals swapped", policy("app", "s3:*", "RoleB", "UserB", "GroupB"),
                        "s3:*", Set.of("RoleB/app", "UserB/app", "GroupB/app")),
                Arguments.of("policy renamed", policy("renamed", "s3:*", "RoleA", "UserA", "GroupA"),
                        "s3:*", Set.of("RoleA/renamed", "UserA/renamed", "GroupA/renamed")),
                Arguments.of("policy renamed and principals swapped",
                        policy("renamed", "s3:*", "RoleB", "UserB", "GroupB"),
                        "s3:*", Set.of("RoleB/renamed", "UserB/renamed", "GroupB/renamed")));
    }

    /** What the stack recorded as its own is rolled back too, or the next update would remove the wrong policies. */
    @Test
    void updateAfterTheRollbackRemovesThePolicyFromTheOriginalPrincipals() {
        create();
        stack.update(template(policy("renamed", "s3:*", "RoleB", "UserB", "GroupB"),
                CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

        Stack updated = stack.update(template("""
                "PolicyName": "app", "Roles": [{"Ref": "RoleB"}], "PolicyDocument": %s"""
                .formatted(document("s3:*")), ""), "UPDATE_COMPLETE");

        Map<String, String> policies = inlinePolicies(updated);
        assertEquals(1, policies.size(), policies.toString());
        assertEquals("RoleB/app", policies.keySet().iterator().next());
    }

    @AfterEach
    void deleteGroups() {
        // Runs before the extension deletes the stack, whose policy delete accepts a group that is gone.
        IamClient iam = stack.client(IamClient.builder());
        for (String group : List.of(groupName("GroupA"), groupName("GroupB"))) {
            iam.listGroupPolicies(r -> r.groupName(group)).policyNames()
                    .forEach(name -> iam.deleteGroupPolicy(r -> r.groupName(group).policyName(name)));
            iam.deleteGroup(r -> r.groupName(group));
        }
    }

    /** Creates the stack. Floci has no {@code AWS::IAM::Group}, so the groups come from IAM. */
    private Stack create() {
        IamClient iam = stack.client(IamClient.builder());
        iam.createGroup(r -> r.groupName(groupName("GroupA")));
        iam.createGroup(r -> r.groupName(groupName("GroupB")));
        return stack.create(template(BASE, ""));
    }

    private String groupName(String group) {
        return stack.name() + "-" + group;
    }

    /** Every inline policy document on the stack's principals, by principal output and policy name. */
    private Map<String, String> inlinePolicies(Stack current) {
        IamClient iam = stack.client(IamClient.builder());
        Map<String, String> policies = new TreeMap<>();
        for (String output : List.of("RoleA", "RoleB")) {
            String role = CfnStackWaits.output(current, output);
            iam.listRolePolicies(r -> r.roleName(role)).policyNames().forEach(name -> policies.put(
                    output + "/" + name,
                    iam.getRolePolicy(r -> r.roleName(role).policyName(name)).policyDocument()));
        }
        for (String output : List.of("UserA", "UserB")) {
            String user = CfnStackWaits.output(current, output);
            iam.listUserPolicies(r -> r.userName(user)).policyNames().forEach(name -> policies.put(
                    output + "/" + name,
                    iam.getUserPolicy(r -> r.userName(user).policyName(name)).policyDocument()));
        }
        for (String output : List.of("GroupA", "GroupB")) {
            String group = groupName(output);
            iam.listGroupPolicies(r -> r.groupName(group)).policyNames().forEach(name -> policies.put(
                    output + "/" + name,
                    iam.getGroupPolicy(r -> r.groupName(group).policyName(name)).policyDocument()));
        }
        return policies;
    }

    private static String policy(String name, String action, String role, String user, String group) {
        return """
                "PolicyName": "%s", "PolicyDocument": %s,
                "Roles": [{"Ref": "%s"}], "Users": [{"Ref": "%s"}], "Groups": [{"Fn::Sub": "${AWS::StackName}-%s"}]"""
                .formatted(name, document(action), role, user, group);
    }

    private static String document(String action) {
        return """
                {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "%s", "Resource": "*"}]}""".formatted(action);
    }

    private static String template(String policyProperties, String laterResource) {
        String role = """
                {"Type": "AWS::IAM::Role", "Properties": {"AssumeRolePolicyDocument": {"Version": "2012-10-17",
                  "Statement": [{"Effect": "Allow", "Principal": {"Service": "lambda.amazonaws.com"},
                  "Action": "sts:AssumeRole"}]}}}""";
        return """
                {"Resources": {
                  "RoleA": %1$s, "RoleB": %1$s,
                  "UserA": {"Type": "AWS::IAM::User"}, "UserB": {"Type": "AWS::IAM::User"},
                  "Policy": {"Type": "AWS::IAM::Policy", "Properties": {%2$s}}%3$s
                },
                "Outputs": {
                  "RoleA": {"Value": {"Ref": "RoleA"}}, "RoleB": {"Value": {"Ref": "RoleB"}},
                  "UserA": {"Value": {"Ref": "UserA"}}, "UserB": {"Value": {"Ref": "UserB"}}
                }}""".formatted(role, policyProperties, laterResource);
    }
}
