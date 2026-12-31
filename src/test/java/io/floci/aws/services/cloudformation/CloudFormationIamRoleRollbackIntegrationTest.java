package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AttachedPolicy;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Role;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.IamRollbackTemplates.ADMIN;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.OUTSIDE;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.POWER_USER;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.READ_ONLY;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.boundary;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.inline;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.managed;
import static io.floci.aws.services.cloudformation.IamRollbackTemplates.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update that changes an {@code AWS::IAM::Role} in place and then fails on a later resource leaves
 * the role with the permissions, trust policy and boundary it had before.
 */
@QuarkusTest
class CloudFormationIamRoleRollbackIntegrationTest {

    private static final String MANAGED = managed(READ_ONLY, POWER_USER);
    private static final String INLINE = inline(policy("kept", "s3:GetObject"), policy("dropped", "s3:ListBucket"));
    private static final String BASE = properties(MANAGED, INLINE, "lambda", READ_ONLY);

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-role-rollback");

    @ParameterizedTest(name = "{0}")
    @MethodSource("inPlaceChanges")
    void failedUpdateRestoresARoleChangedInPlace(String change, String changed, Set<String> managedPolicies,
                                                 Set<String> inlinePolicies, String service, String boundary) {
        String roleName = roleName(stack.create(template(BASE, "")));
        iam().attachRolePolicy(r -> r.roleName(roleName).policyArn(OUTSIDE));
        RoleState original = state(roleName);
        assertEquals(Set.of(READ_ONLY, POWER_USER, OUTSIDE), original.managedPolicies());

        Stack rolledBack = stack.update(template(changed, CfnStackWaits.failingResourceAfter("Role")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(roleName, roleName(rolledBack));
        assertEquals(original, state(roleName));

        stack.update(template(changed, ""), "UPDATE_COMPLETE");
        RoleState updated = state(roleName);
        assertEquals(managedPolicies, updated.managedPolicies());
        assertEquals(inlinePolicies, updated.inlinePolicies().keySet());
        assertTrue(updated.trustPolicy().contains(service), updated.trustPolicy());
        assertEquals(boundary, updated.boundary());
    }

    private static Stream<Arguments> inPlaceChanges() {
        Set<String> inlineNames = Set.of("kept", "dropped");
        Set<String> attached = Set.of(READ_ONLY, POWER_USER, OUTSIDE);
        return Stream.of(
                Arguments.of("managed policy added",
                        properties(managed(READ_ONLY, POWER_USER, ADMIN), INLINE, "lambda", READ_ONLY),
                        Set.of(READ_ONLY, POWER_USER, ADMIN, OUTSIDE), inlineNames, "lambda", READ_ONLY),
                Arguments.of("managed policy removed",
                        properties(managed(READ_ONLY), INLINE, "lambda", READ_ONLY),
                        Set.of(READ_ONLY, OUTSIDE), inlineNames, "lambda", READ_ONLY),
                Arguments.of("managed policy added and removed",
                        properties(managed(READ_ONLY, ADMIN), INLINE, "lambda", READ_ONLY),
                        Set.of(READ_ONLY, ADMIN, OUTSIDE), inlineNames, "lambda", READ_ONLY),
                Arguments.of("managed policies dropped from the template",
                        properties("", INLINE, "lambda", READ_ONLY),
                        Set.of(OUTSIDE), inlineNames, "lambda", READ_ONLY),
                Arguments.of("managed policy attached outside the stack declared as well",
                        properties(managed(OUTSIDE, ADMIN), INLINE, "lambda", READ_ONLY),
                        Set.of(OUTSIDE, ADMIN), inlineNames, "lambda", READ_ONLY),
                Arguments.of("inline policy added, changed and removed",
                        properties(MANAGED, inline(policy("kept", "s3:*"), policy("added", "iam:*")),
                                "lambda", READ_ONLY),
                        attached, Set.of("kept", "added"), "lambda", READ_ONLY),
                Arguments.of("trust policy changed",
                        properties(MANAGED, INLINE, "events", READ_ONLY),
                        attached, inlineNames, "events", READ_ONLY),
                Arguments.of("permissions boundary changed",
                        properties(MANAGED, INLINE, "lambda", ADMIN),
                        attached, inlineNames, "lambda", ADMIN),
                Arguments.of("permissions boundary removed",
                        properties(MANAGED, INLINE, "lambda", null),
                        attached, inlineNames, "lambda", null));
    }

    /** What the stack recorded as its own is rolled back too, or the next update would remove the wrong policies. */
    @Test
    void updateAfterTheRollbackRemovesOnlyWhatTheStackAttached() {
        String roleName = roleName(stack.create(template(BASE, "")));
        iam().attachRolePolicy(r -> r.roleName(roleName).policyArn(OUTSIDE));
        stack.update(template(properties(managed(OUTSIDE, ADMIN), inline(policy("added", "iam:*")), "lambda", null),
                CfnStackWaits.failingResourceAfter("Role")), "UPDATE_ROLLBACK_COMPLETE");

        stack.update(template(properties("", inline(), "lambda", null), ""), "UPDATE_COMPLETE");

        RoleState updated = state(roleName);
        assertEquals(Set.of(OUTSIDE), updated.managedPolicies());
        assertEquals(Map.of(), updated.inlinePolicies());
    }

    /** A delete handler is given the RoleName, the schema's primaryIdentifier, so it deletes the role it names now. */
    @Test
    void stackDeleteDeletesTheRoleTheNameNamesNow() {
        String roleName = roleName(stack.create(template(properties("", "", "lambda", null), "")));
        String trustPolicy = """
                {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"Service": "ec2.amazonaws.com"}, "Action": "sts:AssumeRole"}]}""";
        iam().deleteRole(r -> r.roleName(roleName));
        iam().createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trustPolicy));
        iam().attachRolePolicy(r -> r.roleName(roleName).policyArn(OUTSIDE));

        CfnStackWaits.deleteStack(stack.client(CloudFormationClient.builder()), stack.name());

        assertThrows(NoSuchEntityException.class, () -> iam().getRole(r -> r.roleName(roleName)));
    }

    private record RoleState(String roleId, String trustPolicy, String boundary, Set<String> managedPolicies,
                             Map<String, String> inlinePolicies) {
    }

    private RoleState state(String roleName) {
        Role role = iam().getRole(r -> r.roleName(roleName)).role();
        return new RoleState(role.roleId(), role.assumeRolePolicyDocument(),
                role.permissionsBoundary() == null ? null : role.permissionsBoundary().permissionsBoundaryArn(),
                iam().listAttachedRolePolicies(r -> r.roleName(roleName)).attachedPolicies().stream()
                        .map(AttachedPolicy::policyArn).collect(Collectors.toSet()),
                iam().listRolePolicies(r -> r.roleName(roleName)).policyNames().stream()
                        .collect(Collectors.toMap(Function.identity(), name -> iam().getRolePolicy(
                                r -> r.roleName(roleName).policyName(name)).policyDocument())));
    }

    private IamClient iam() {
        return stack.client(IamClient.builder());
    }

    private static String roleName(Stack current) {
        return CfnStackWaits.output(current, "RoleName");
    }

    private static String properties(String managedPolicies, String inlinePolicies, String trustedService,
                                     String boundary) {
        String trustPolicy = """
                "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"Service": "%s.amazonaws.com"}, "Action": "sts:AssumeRole"}]}"""
                .formatted(trustedService);
        return Stream.of(managedPolicies, inlinePolicies, boundary == null ? "" : boundary(boundary), trustPolicy)
                .filter(property -> !property.isEmpty()).collect(Collectors.joining(", "));
    }

    private static String template(String roleProperties, String laterResource) {
        return """
                {"Resources": {
                  "Role": {"Type": "AWS::IAM::Role", "Properties": {%s}}%s
                },
                "Outputs": {"RoleName": {"Value": {"Ref": "Role"}}}}""".formatted(roleProperties, laterResource);
    }
}
