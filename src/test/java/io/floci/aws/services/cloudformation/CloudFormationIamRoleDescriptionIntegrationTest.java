package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An update applies the {@code Description} of an {@code AWS::IAM::Role} to the role it already has,
 * next to {@code MaxSessionDuration}, and a failed update puts the previous one back.
 */
@QuarkusTest
class CloudFormationIamRoleDescriptionIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-role-description");

    @Test
    void updateChangesTheDescriptionAndTheDurationOfTheSameRole() {
        String roleName = create("before", 7200);
        Role original = role(roleName);
        assertEquals("before", original.description());

        stack.update(template("after", 14400, ""), "UPDATE_COMPLETE");

        assertEquals("after", role(roleName).description());
        assertEquals(14400, role(roleName).maxSessionDuration());
        assertEquals(original.roleId(), role(roleName).roleId());
    }

    @Test
    void updateAddsADescription() {
        String roleName = create(null, 7200);
        assertNull(role(roleName).description());

        stack.update(template("added", 7200, ""), "UPDATE_COMPLETE");

        assertEquals("added", role(roleName).description());
    }

    @Test
    void updateThatRemovesTheDescriptionClearsIt() {
        String roleName = create("before", 7200);

        stack.update(template(null, 7200, ""), "UPDATE_COMPLETE");

        assertEquals("", role(roleName).description());
        assertEquals(7200, role(roleName).maxSessionDuration());
    }

    @Test
    void updateKeepsADescriptionTheTemplateNeverDeclared() {
        String roleName = create(null, 7200);
        iam().updateRole(r -> r.roleName(roleName).description("set outside the stack"));

        stack.update(template(null, 14400, ""), "UPDATE_COMPLETE");

        assertEquals("set outside the stack", role(roleName).description());
        assertEquals(14400, role(roleName).maxSessionDuration());
    }

    @Test
    void laterResourceFailureRestoresTheDescription() {
        String roleName = create("before", 7200);

        stack.update(template("after", 14400, CfnStackWaits.failingResourceAfter("Role")),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("before", role(roleName).description());
        assertEquals(7200, role(roleName).maxSessionDuration());
    }

    @Test
    void laterResourceFailureRestoresARemovedDescription() {
        String roleName = create("before", 7200);

        stack.update(template(null, 7200, CfnStackWaits.failingResourceAfter("Role")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("before", role(roleName).description());
    }

    private String create(String description, int duration) {
        Stack created = stack.create(template(description, duration, ""));
        return CfnStackWaits.output(created, "RoleName");
    }

    private Role role(String roleName) {
        return iam().getRole(r -> r.roleName(roleName)).role();
    }

    private IamClient iam() {
        return stack.client(IamClient.builder());
    }

    private static String template(String description, int duration, String laterResource) {
        ObjectNode properties = JacksonConfig.jsonMapper().createObjectNode().put("MaxSessionDuration", duration);
        if (description != null) {
            properties.put("Description", description);
        }
        properties.putObject("AssumeRolePolicyDocument").put("Version", "2012-10-17").putArray("Statement");
        return """
                {"Resources": {
                  "Role": {"Type": "AWS::IAM::Role", "Properties": %s}%s
                },
                "Outputs": {"RoleName": {"Value": {"Ref": "Role"}}}}""".formatted(properties, laterResource);
    }
}
