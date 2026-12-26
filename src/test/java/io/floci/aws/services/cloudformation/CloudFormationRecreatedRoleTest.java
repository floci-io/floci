package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.cloudformation.provisioners.IamRoleCfnProvisioner;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * The real stack engine over an {@code AWS::IAM::Role} that someone deleted and created again under
 * the same name: its resource is reported deleted, and the new role stays as it is.
 */
class CloudFormationRecreatedRoleTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String TEMPLATE = """
            {"Resources": {"Role": {"Type": "AWS::IAM::Role", "Properties": {
              "RoleName": "app-role", "AssumeRolePolicyDocument": %s, "ManagedPolicyArns": ["%s"]}}}}
            """.formatted(DOCUMENT, READ_ONLY);

    private final IamService iam =
            spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", DOCUMENT));
    private final CloudFormationService cfn = CloudFormationServiceFixture.create(new CfnResourceDispatcher(
            JacksonConfig.jsonMapper(),
            new CloudFormationResourceRegistry(List.of(new IamRoleCfnProvisioner(iam))), null, null));

    @Test
    void stackDeleteDeletesTheRoleTheStackCreated() throws Exception {
        Stack stack = createStack();

        cfn.deleteStackResources(stack, REGION, ACCOUNT);

        assertThrows(AwsException.class, () -> iam.getRole("app-role"));
        assertEquals("DELETE_COMPLETE", stack.getStatus());
    }

    @Test
    void stackDeleteLeavesTheNewRoleAlone() throws Exception {
        Stack stack = createStack();
        assertEquals("CREATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        iam.detachRolePolicy("app-role", READ_ONLY);
        recreateRole();

        cfn.deleteStackResources(stack, REGION, ACCOUNT);

        assertNewRoleIsUntouched();
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertRoleReportedDeleted(stack);
    }

    @Test
    void updateThatDropsTheRoleLeavesTheNewRoleAlone() throws Exception {
        Stack stack = createStack();
        iam.detachRolePolicy("app-role", READ_ONLY);
        recreateRole();

        execute("UPDATE", TEMPLATE.replace("\"Role\":", "\"Other\":").replace("app-role", "other-role"));

        assertNewRoleIsUntouched();
        assertEquals("UPDATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        assertRoleReportedDeleted(stack);
    }

    @Test
    void rollbackOfAFailedCreateLeavesTheNewRoleAlone() throws Exception {
        doAnswer(call -> {
            recreateRole();
            throw new AwsException("ServiceFailure", "attach failed", 500);
        }).doCallRealMethod().when(iam).attachRolePolicy("app-role", READ_ONLY);

        Stack stack = createStack();

        assertNewRoleIsUntouched();
        assertEquals("ROLLBACK_COMPLETE", stack.getStatus(), stack.getStatusReason());
        assertRoleReportedDeleted(stack);
    }

    private Stack createStack() throws Exception {
        execute("CREATE", TEMPLATE);
        return cfn.describeStacks("recreated-role", REGION, ACCOUNT).getFirst();
    }

    private void execute(String type, String template) throws Exception {
        cfn.createChangeSet("recreated-role", type, type, template, null, Map.of(), List.of(), Map.of(),
                REGION, ACCOUNT);
        cfn.executeChangeSet("recreated-role", type, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
    }

    private void recreateRole() {
        iam.deleteRole("app-role");
        iam.createRole("app-role", "/", DOCUMENT, "another", 3600, Map.of(), null);
        iam.putRolePolicy("app-role", "theirs", DOCUMENT);
    }

    private void assertNewRoleIsUntouched() {
        IamRole role = iam.getRole("app-role");
        assertEquals("another", role.getDescription());
        assertEquals(Map.of("theirs", DOCUMENT), role.getInlinePolicies());
    }

    private static void assertRoleReportedDeleted(Stack stack) {
        StackEvent last = stack.getEvents().stream().filter(event -> "Role".equals(event.getLogicalResourceId()))
                .toList().getLast();
        assertEquals("DELETE_COMPLETE", last.getResourceStatus());
        assertNull(last.getResourceStatusReason());
    }
}
