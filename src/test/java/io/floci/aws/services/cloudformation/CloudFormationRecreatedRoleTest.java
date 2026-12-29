package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.provisioners.IamRoleCfnProvisioner;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.RecreatedIamRole;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deploy;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.stack;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * The real stack engine over an {@code AWS::IAM::Role} that someone deleted and created again under
 * the same name: AWS's handlers are given the schema's primaryIdentifier (RoleName) only, so the stack
 * deletes the role the name names now, and its resource is reported deleted.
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
    private final CloudFormationService cfn = CloudFormationServiceFixture.create(new IamRoleCfnProvisioner(iam));

    @Test
    void stackDeleteDeletesTheRoleTheStackCreated() throws Exception {
        Stack stack = createStack();

        cfn.deleteStackResources(stack, REGION, ACCOUNT);

        assertThrows(AwsException.class, () -> iam.getRole("app-role"));
        assertEquals("DELETE_COMPLETE", stack.getStatus());
    }

    @Test
    void stackDeleteDeletesTheRoleTheNameNamesNow() throws Exception {
        Stack stack = createStack();
        assertEquals("CREATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        RecreatedIamRole recreated = RecreatedIamRole.replace(iam, "app-role");

        cfn.deleteStackResources(stack, REGION, ACCOUNT);

        recreated.assertDeleted();
        assertEquals("DELETE_COMPLETE", stack.getStatus());
        assertRoleReportedDeleted(stack);
    }

    @Test
    void updateThatDropsTheRoleDeletesTheRoleTheNameNamesNow() throws Exception {
        Stack stack = createStack();
        RecreatedIamRole recreated = RecreatedIamRole.replace(iam, "app-role");

        deploy(cfn, "recreated-role", "UPDATE",
                TEMPLATE.replace("\"Role\":", "\"Other\":").replace("app-role", "other-role"));

        recreated.assertDeleted();
        assertEquals("UPDATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
        assertRoleReportedDeleted(stack);
    }

    @Test
    void rollbackOfAFailedCreateDeletesTheRoleThatHoldsTheName() throws Exception {
        AtomicReference<RecreatedIamRole> recreated = new AtomicReference<>();
        doAnswer(call -> {
            recreated.set(RecreatedIamRole.replace(iam, "app-role"));
            throw new AwsException("ServiceFailure", "attach failed", 500);
        }).doCallRealMethod().when(iam).attachRolePolicy("app-role", READ_ONLY);

        Stack stack = createStack();

        recreated.get().assertDeleted();
        assertEquals("ROLLBACK_COMPLETE", stack.getStatus(), stack.getStatusReason());
        assertRoleReportedDeleted(stack);
    }

    private Stack createStack() throws Exception {
        deploy(cfn, "recreated-role", "CREATE", TEMPLATE);
        return stack(cfn, "recreated-role");
    }

    private static void assertRoleReportedDeleted(Stack stack) {
        StackEvent last = stack.getEvents().stream().filter(event -> "Role".equals(event.getLogicalResourceId()))
                .toList().getLast();
        assertEquals("DELETE_COMPLETE", last.getResourceStatus());
        assertNull(last.getResourceStatusReason());
    }
}
