package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.Group;
import software.amazon.awssdk.services.iam.model.Tag;
import software.amazon.awssdk.services.iam.model.User;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update that changes an {@code AWS::IAM::User} in place and then fails on a later resource leaves
 * the user with the permissions, groups, path and tags it had before.
 */
@QuarkusTest
class CloudFormationIamUserRollbackIntegrationTest {

    private static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String POWER_USER = "arn:aws:iam::aws:policy/PowerUserAccess";
    private static final String ADMIN = "arn:aws:iam::aws:policy/AdministratorAccess";
    private static final String OUTSIDE = "arn:aws:iam::aws:policy/SecurityAudit";
    private static final String MANAGED = managed(READ_ONLY, POWER_USER);
    private static final String INLINE = inline(policy("kept", "s3:GetObject"), policy("dropped", "s3:ListBucket"));
    private static final String BOUNDARY = boundary(READ_ONLY);
    private static final String GROUPS = groups("kept", "dropped");
    private static final String PATH = "\"Path\": \"/before/\"";
    private static final String TAGS = tags("kept", "before", "dropped", "before");
    private static final List<String> GROUP_NAMES = List.of("kept", "dropped", "added", "outside");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-user-rollback");

    /** Floci has no {@code AWS::IAM::Group}, so the groups come from IAM. */
    @BeforeEach
    void createGroups() {
        GROUP_NAMES.forEach(group -> iam().createGroup(r -> r.groupName(stack.name() + "-" + group)));
    }

    /** Runs before the extension deletes the stack, whose user delete accepts a group it is no longer in. */
    @AfterEach
    void deleteGroups() {
        for (String group : GROUP_NAMES) {
            String name = stack.name() + "-" + group;
            iam().getGroup(r -> r.groupName(name)).users().forEach(user ->
                    iam().removeUserFromGroup(r -> r.groupName(name).userName(user.userName())));
            iam().deleteGroup(r -> r.groupName(name));
        }
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("inPlaceChanges")
    void failedUpdateRestoresAUserChangedInPlace(String change, String changed) {
        String userName = userName(stack.create(template(base(), "")));
        iam().attachUserPolicy(r -> r.userName(userName).policyArn(OUTSIDE));
        iam().addUserToGroup(r -> r.userName(userName).groupName(stack.name() + "-outside"));
        UserState original = state(userName);
        assertEquals(Set.of(READ_ONLY, POWER_USER, OUTSIDE), original.managedPolicies());
        assertEquals(Set.of("kept", "dropped", "outside"), original.groups());

        Stack rolledBack = stack.update(template(changed, CfnStackWaits.failingResourceAfter("User")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(original, state(userName));
        assertEquals(original.arn(), CfnStackWaits.output(rolledBack, "UserArn"));
    }

    private static Stream<Arguments> inPlaceChanges() {
        return Stream.of(
                Arguments.of("managed policies added and removed",
                        properties(managed(READ_ONLY, ADMIN), INLINE, BOUNDARY, GROUPS, PATH, TAGS)),
                Arguments.of("managed policy attached outside the stack declared as well",
                        properties(managed(OUTSIDE, ADMIN), INLINE, BOUNDARY, GROUPS, PATH, TAGS)),
                Arguments.of("inline policies added, changed and removed",
                        properties(MANAGED, inline(policy("kept", "s3:*"), policy("added", "iam:*")),
                                BOUNDARY, GROUPS, PATH, TAGS)),
                Arguments.of("permissions boundary changed",
                        properties(MANAGED, INLINE, boundary(ADMIN), GROUPS, PATH, TAGS)),
                Arguments.of("permissions boundary removed",
                        properties(MANAGED, INLINE, GROUPS, PATH, TAGS)),
                Arguments.of("groups added and removed",
                        properties(MANAGED, INLINE, BOUNDARY, groups("kept", "added", "outside"), PATH, TAGS)),
                Arguments.of("path changed",
                        properties(MANAGED, INLINE, BOUNDARY, GROUPS, "\"Path\": \"/after/\"", TAGS)),
                Arguments.of("tags added, changed and removed",
                        properties(MANAGED, INLINE, BOUNDARY, GROUPS, PATH, tags("kept", "after", "added", "after"))),
                Arguments.of("everything dropped from the template", ""));
    }

    /** What the stack recorded as its own is rolled back too, or the next update would remove the wrong grants. */
    @Test
    void updateAfterTheRollbackRemovesOnlyWhatTheStackAdded() {
        String userName = userName(stack.create(template(base(), "")));
        iam().attachUserPolicy(r -> r.userName(userName).policyArn(OUTSIDE));
        iam().addUserToGroup(r -> r.userName(userName).groupName(stack.name() + "-outside"));
        stack.update(template(properties(managed(OUTSIDE, ADMIN), inline(policy("added", "iam:*")),
                groups("outside", "added")), CfnStackWaits.failingResourceAfter("User")), "UPDATE_ROLLBACK_COMPLETE");

        stack.update(template("", ""), "UPDATE_COMPLETE");

        UserState updated = state(userName);
        assertEquals(Set.of(OUTSIDE), updated.managedPolicies());
        assertEquals(Set.of("outside"), updated.groups());
        assertEquals(Map.of(), updated.inlinePolicies());
    }

    /**
     * {@code Overlap} writes over the user's inline policy after the update and is deleted by the rollback,
     * so the user's policy is no longer what the update left. The rest of the user is restored anyway.
     */
    @Test
    void continuedRollbackFinishesOnceTheOverwrittenPolicyIsBack() {
        String userName = userName(stack.create(template(properties(managed(READ_ONLY),
                inline(policy("app", "s3:GetObject"))), "")));
        String original = state(userName).inlinePolicies().get("app");
        stack.update(template(properties(managed(ADMIN), inline(policy("app", "s3:*"))), """
                ,
                  "Overlap": {"Type": "AWS::IAM::Policy", "Properties": {"Users": [{"Ref": "User"}], %s}}%s"""
                .formatted(policy("app", "s3:ListBucket").strip().replaceAll("^\\{|}$", ""),
                        CfnStackWaits.failingResourceAfter("Overlap"))), "UPDATE_ROLLBACK_FAILED");
        assertEquals(Set.of(READ_ONLY), state(userName).managedPolicies());
        assertEquals(Map.of(), state(userName).inlinePolicies());

        iam().putUserPolicy(r -> r.userName(userName).policyName("app").policyDocument(original));
        CfnStackWaits.continueUpdateRollback(stack.name(), null);

        CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("app", original), state(userName).inlinePolicies());
        assertEquals(Set.of(READ_ONLY), state(userName).managedPolicies());
    }

    private record UserState(String userId, String arn, String boundary, Set<String> managedPolicies,
                             Map<String, String> inlinePolicies, Set<String> groups, Map<String, String> tags) {
    }

    private UserState state(String userName) {
        User user = iam().getUser(r -> r.userName(userName)).user();
        return new UserState(user.userId(), user.arn(),
                user.permissionsBoundary() == null ? null : user.permissionsBoundary().permissionsBoundaryArn(),
                iam().listAttachedUserPolicies(r -> r.userName(userName)).attachedPolicies().stream()
                        .map(AttachedPolicy::policyArn).collect(Collectors.toSet()),
                iam().listUserPolicies(r -> r.userName(userName)).policyNames().stream()
                        .collect(Collectors.toMap(Function.identity(), name -> iam().getUserPolicy(
                                r -> r.userName(userName).policyName(name)).policyDocument())),
                iam().listGroupsForUser(r -> r.userName(userName)).groups().stream().map(Group::groupName)
                        .map(name -> name.substring(stack.name().length() + 1)).collect(Collectors.toSet()),
                iam().listUserTags(r -> r.userName(userName)).tags().stream()
                        .collect(Collectors.toMap(Tag::key, Tag::value)));
    }

    private IamClient iam() {
        return stack.client(IamClient.builder());
    }

    private static String userName(Stack current) {
        return CfnStackWaits.output(current, "UserName");
    }

    private static String base() {
        return properties(MANAGED, INLINE, BOUNDARY, GROUPS, PATH, TAGS);
    }

    private static String properties(String... properties) {
        return String.join(", ", properties);
    }

    private static String managed(String... arns) {
        return "\"ManagedPolicyArns\": [\"" + String.join("\", \"", arns) + "\"]";
    }

    private static String inline(String... policies) {
        return "\"Policies\": [" + String.join(", ", policies) + "]";
    }

    private static String policy(String name, String action) {
        return """
                {"PolicyName": "%s", "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                  {"Effect": "Allow", "Action": "%s", "Resource": "*"}]}}""".formatted(name, action);
    }

    private static String boundary(String arn) {
        return "\"PermissionsBoundary\": \"" + arn + "\"";
    }

    private static String groups(String... names) {
        return Stream.of(names).map(name -> "{\"Fn::Sub\": \"${AWS::StackName}-" + name + "\"}")
                .collect(Collectors.joining(", ", "\"Groups\": [", "]"));
    }

    private static String tags(String firstKey, String firstValue, String secondKey, String secondValue) {
        return """
                "Tags": [{"Key": "%s", "Value": "%s"}, {"Key": "%s", "Value": "%s"}]"""
                .formatted(firstKey, firstValue, secondKey, secondValue);
    }

    private static String template(String userProperties, String laterResource) {
        return """
                {"Resources": {
                  "User": {"Type": "AWS::IAM::User", "Properties": {%s}}%s
                },
                "Outputs": {
                  "UserName": {"Value": {"Ref": "User"}},
                  "UserArn": {"Value": {"Fn::GetAtt": ["User", "Arn"]}}
                }}""".formatted(userProperties, laterResource);
    }
}
