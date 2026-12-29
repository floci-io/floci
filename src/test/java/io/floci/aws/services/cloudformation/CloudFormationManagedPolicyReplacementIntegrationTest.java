package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ResourceStatus;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Group;
import software.amazon.awssdk.services.iam.model.ListEntitiesForPolicyResponse;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Policy;
import software.amazon.awssdk.services.iam.model.PolicyGroup;
import software.amazon.awssdk.services.iam.model.PolicyRole;
import software.amazon.awssdk.services.iam.model.PolicyScopeType;
import software.amazon.awssdk.services.iam.model.PolicyUser;
import software.amazon.awssdk.services.iam.model.PolicyVersion;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Updates of an {@code AWS::IAM::ManagedPolicy} that keep or replace its policy: a document change
 * keeps the generated name, and a create-only change moves to a new policy and removes the old one.
 * When a later resource fails the update, the document and the attachments are as they were.
 */
@QuarkusTest
class CloudFormationManagedPolicyReplacementIntegrationTest {

    private static final String OTHER_PATH = "\"Path\": \"/other/\",";
    private static final String ROLE_AND_USER = "\"Roles\": [{\"Ref\": \"Role\"}], \"Users\": [{\"Ref\": \"User\"}]";
    /** The groups are made outside the stack: Floci has no provisioner for {@code AWS::IAM::Group}. */
    private static final String TARGETS = ROLE_AND_USER + ", \"Groups\": [{\"Fn::Sub\": \"${AWS::StackName}-Group\"}]";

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

    /**
     * A policy recreated under the old name has the old ARN, the schema's primaryIdentifier and all the handler is
     * given, so the replacement's cleanup detaches it from the roles the template names and deletes it, whatever its
     * PolicyId.
     */
    @Test
    void replacementDeletesAPolicyRecreatedUnderTheOldName() {
        String name = "\"ManagedPolicyName\": {\"Fn::Sub\": \"${AWS::StackName}-%s\"},";
        Stack created = stack.create(rolesTemplate(name.formatted("first"), "s3:GetObject", "Role", ""));
        String original = policyArn(created);
        String roleName = CfnStackWaits.output(created, "RoleName");
        deleteDetached(original);
        iam().createPolicy(r -> r.policyName(stack.name() + "-first").policyDocument("""
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sqs:SendMessage", "Resource": "*"}]}
                """));
        try {
            iam().attachRolePolicy(r -> r.roleName(roleName).policyArn(original));

            Stack updated = stack.update(rolesTemplate(name.formatted("second"), "s3:GetObject", "Role", ""),
                    "UPDATE_COMPLETE");

            assertThrows(NoSuchEntityException.class, () -> policy(original));
            assertEquals(List.of(policyArn(updated)), attachedTo(updated, "RoleName"));
        } finally {
            try {
                deleteDetached(original);
            } catch (NoSuchEntityException expected) {
                // The replacement's cleanup deleted it.
            }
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

    @ParameterizedTest
    @MethodSource("inPlaceChanges")
    void failedUpdateRestoresAPolicyChangedInPlace(String properties, String action, String targets,
                                                      Set<String> expectedLogicalIds) {
        List<String> groups = List.of(stack.name() + "-Group", stack.name() + "-OtherGroup");
        try {
            groups.forEach(group -> iam().createGroup(r -> r.groupName(group)));
            String arn = policyArn(stack.create(targetsTemplate(properties, "s3:GetObject", TARGETS, "")));
            PolicyState original = state(arn);
            assertEquals(Set.of("Role", "User", "Group"), logicalIds(original));

            Stack rolledBack = stack.update(targetsTemplate(properties, action, targets,
                    CfnStackWaits.failingResourceAfter("Policy")), "UPDATE_ROLLBACK_COMPLETE");

            assertEquals(arn, policyArn(rolledBack));
            String document = original.document();
            assertEquals(new PolicyState("v3",
                    Map.of("v1", document, "v2", document.replace("s3:GetObject", action), "v3", document),
                    original.attachedTo()), state(arn));
            assertEquals(List.of(arn), stackPolicyArns());

            Stack updated = stack.update(targetsTemplate(properties, action, targets, ""), "UPDATE_COMPLETE");
            assertEquals(arn, policyArn(updated));
            PolicyState changed = state(arn);
            assertTrue(changed.document().contains(action), changed.document());
            assertEquals(expectedLogicalIds, logicalIds(changed));
        } finally {
            iam().listGroups().groups().stream().map(Group::groupName).filter(groups::contains)
                    .forEach(this::deleteGroup);
        }
    }

    private void deleteGroup(String group) {
        iam().listAttachedGroupPolicies(r -> r.groupName(group)).attachedPolicies().forEach(policy ->
                iam().detachGroupPolicy(r -> r.groupName(group).policyArn(policy.policyArn())));
        iam().deleteGroup(r -> r.groupName(group));
    }

    private static Stream<Arguments> inPlaceChanges() {
        String named = "\"ManagedPolicyName\": {\"Fn::Sub\": \"${AWS::StackName}-named\"},";
        return Stream.of("", named).flatMap(properties -> Stream.of(
                Arguments.of(properties, "s3:PutObject", TARGETS, Set.of("Role", "User", "Group")),
                Arguments.of(properties, "s3:GetObject", TARGETS.replace("\"Role\"", "\"OtherRole\""),
                        Set.of("OtherRole", "User", "Group")),
                Arguments.of(properties, "s3:GetObject", TARGETS.replace("\"User\"", "\"OtherUser\""),
                        Set.of("Role", "OtherUser", "Group")),
                Arguments.of(properties, "s3:GetObject", TARGETS.replace("-Group", "-OtherGroup"),
                        Set.of("Role", "User", "OtherGroup")),
                Arguments.of(properties, "s3:PutObject", "\"Roles\": [{\"Ref\": \"Role\"}, {\"Ref\": \"OtherRole\"}]",
                        Set.of("Role", "OtherRole"))));
    }

    /** The failed update and its rollback each delete the oldest of five versions to publish their own. */
    @Test
    void failedUpdateOfAPolicyAtTheVersionLimitStaysWithinIt() {
        String arn = policyArn(stack.create(template("", "s3:Get1", "")));
        for (int version = 2; version <= 5; version++) {
            stack.update(template("", "s3:Get" + version, ""), "UPDATE_COMPLETE");
        }
        PolicyState original = state(arn);
        assertEquals(Set.of("v1", "v2", "v3", "v4", "v5"), original.versions().keySet());
        String document = original.document();
        String failed = document.replace("s3:Get5", "s3:PutObject");

        stack.update(template("", "s3:PutObject", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(new PolicyState("v7", Map.of("v3", original.versions().get("v3"),
                "v4", original.versions().get("v4"), "v5", document, "v6", failed, "v7", document),
                original.attachedTo()), state(arn));

        stack.update(template("", "s3:PutObject", CfnStackWaits.failingResourceAfter("Policy")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(new PolicyState("v9",
                Map.of("v5", document, "v6", failed, "v7", document, "v8", failed, "v9", document),
                original.attachedTo()), state(arn));
    }

    /** The policy's documents by version ID, and the names of the principals it is attached to. */
    private record PolicyState(String defaultVersionId, Map<String, String> versions, Set<String> attachedTo) {

        private String document() {
            return versions.get(defaultVersionId);
        }
    }

    /** The logical ids in the principals' names, which are {@code <stack>-<logical id>} and a generated suffix. */
    private Set<String> logicalIds(PolicyState state) {
        return state.attachedTo().stream()
                .map(name -> name.substring(stack.name().length() + 1).split("-")[0]).collect(Collectors.toSet());
    }

    private PolicyState state(String arn) {
        ListEntitiesForPolicyResponse entities = iam().listEntitiesForPolicy(r -> r.policyArn(arn));
        Map<String, String> versions = iam().listPolicyVersions(r -> r.policyArn(arn)).versions().stream()
                .map(PolicyVersion::versionId)
                .collect(Collectors.toMap(Function.identity(), versionId -> document(arn, versionId)));
        Set<String> attachedTo = Stream.of(
                        entities.policyRoles().stream().map(PolicyRole::roleName),
                        entities.policyUsers().stream().map(PolicyUser::userName),
                        entities.policyGroups().stream().map(PolicyGroup::groupName))
                .flatMap(Function.identity()).collect(Collectors.toSet());
        return new PolicyState(policy(arn).defaultVersionId(), versions, attachedTo);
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
        return document(arn, policy(arn).defaultVersionId());
    }

    private String document(String arn, String versionId) {
        return URLDecoder.decode(iam().getPolicyVersion(r -> r.policyArn(arn).versionId(versionId))
                .policyVersion().document(), StandardCharsets.UTF_8);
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

    private static String targetsTemplate(String properties, String action, String targets, String laterResource) {
        return template(properties, action, "Role", "", laterResource).replace(ROLE_AND_USER, targets);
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
                    "OtherUser": {"Type": "AWS::IAM::User"},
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
