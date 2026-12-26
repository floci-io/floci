package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.IamRoleCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamUserCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.RecreatedIamRole;
import io.floci.aws.testutil.RecreatedIamUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.assertReportedDeleted;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.deploy;
import static io.floci.aws.services.cloudformation.CloudFormationServiceFixture.stack;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * An {@code AWS::IAM::Role} or {@code AWS::IAM::User} that someone deleted and created again under the same
 * name: its resource counts as deleted, and the new one stays as it is. {@link Role} and {@link User} say
 * what differs, and {@link Scenarios} runs once for each.
 */
class CloudFormationRecreatedIamPrincipalTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String READ_ONLY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String STACK = "recreated";

    @Nested
    class Role extends Scenarios {

        Role() {
            super("Role", "app-role", "RoleId", """
                    {"RoleName": "app-role", "AssumeRolePolicyDocument": %s, "ManagedPolicyArns": ["%s"]}"""
                    .formatted(EMPTY_POLICY_DOCUMENT, READ_ONLY));
        }

        @Override
        CfnResourceProvisioner provisioner() {
            return new IamRoleCfnProvisioner(iam);
        }

        @Override
        Runnable recreate() {
            return RecreatedIamRole.replace(iam, name)::assertUntouched;
        }

        @Override
        String createEmpty() {
            return iam.createRole(name, "/", EMPTY_POLICY_DOCUMENT, null, 3600, Map.of(), null).getRoleId();
        }

        @Override
        void deleteEmpty() {
            iam.deleteRole(name);
        }

        @Override
        String currentId() {
            return iam.getRole(name).getRoleId();
        }

        @Override
        List<String> cleanupErrorsWhenRecreated() {
            return List.of("EntityAlreadyExists", "EntityAlreadyExists");
        }

        @Override
        void onFirstAttach(Answer<Void> answer) {
            doAnswer(answer).doCallRealMethod().when(iam).attachRolePolicy(name, READ_ONLY);
        }
    }

    @Nested
    class User extends Scenarios {

        User() {
            super("User", "app-user", "__FlociUserId", """
                    {"UserName": "app-user", "ManagedPolicyArns": ["%s"]}""".formatted(READ_ONLY));
        }

        @Override
        CfnResourceProvisioner provisioner() {
            return new IamUserCfnProvisioner(iam);
        }

        @Override
        Runnable recreate() {
            return RecreatedIamUser.replace(iam, name)::assertUntouched;
        }

        @Override
        String createEmpty() {
            return iam.createUser(name, "/").getUserId();
        }

        @Override
        void deleteEmpty() {
            iam.deleteUser(name);
        }

        @Override
        String currentId() {
            return iam.getUser(name).getUserId();
        }

        /** Only the undo's: the delete compares the ID itself and skips the new user. */
        @Override
        List<String> cleanupErrorsWhenRecreated() {
            return List.of("EntityAlreadyExists");
        }

        @Override
        void onFirstAttach(Answer<Void> answer) {
            doAnswer(answer).doCallRealMethod().when(iam).attachUserPolicy(name, READ_ONLY);
        }
    }

    abstract static class Scenarios {

        final IamService iam =
                spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "seed", EMPTY_POLICY_DOCUMENT));
        final String name;
        private final String logicalId;
        private final String idAttribute;
        private final String properties;
        private CfnResourceProvisioner provisioner;
        private CloudFormationService cfn;

        Scenarios(String logicalId, String name, String idAttribute, String properties) {
            this.logicalId = logicalId;
            this.name = name;
            this.idAttribute = idAttribute;
            this.properties = properties;
        }

        abstract CfnResourceProvisioner provisioner();

        /** Replaces it by one with policies of its own, and returns the check that this one is untouched. */
        abstract Runnable recreate();

        /** Creates one of that name that has nothing yet, and returns its ID. */
        abstract String createEmpty();

        abstract void deleteEmpty();

        /** The ID of the one that has the name now. Throws NoSuchEntity when there is none. */
        abstract String currentId();

        /** The errors a failed create adds to its own when another one has the name: the undo's, then the delete's. */
        abstract List<String> cleanupErrorsWhenRecreated();

        /** Runs {@code answer} instead of the first attach of the template's managed policy. */
        abstract void onFirstAttach(Answer<Void> answer);

        @BeforeEach
        void setUp() {
            provisioner = provisioner();
            cfn = CloudFormationServiceFixture.create(provisioner);
        }

        // Through the stack engine.

        @Test
        void stackDeleteDeletesTheOneTheStackCreated() throws Exception {
            Stack stack = createStack();

            cfn.deleteStackResources(stack, REGION, ACCOUNT);

            assertGone();
            assertEquals("DELETE_COMPLETE", stack.getStatus());
        }

        @Test
        void stackDeleteLeavesTheNewOneAlone() throws Exception {
            Stack stack = createStack();
            assertEquals("CREATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
            Runnable assertUntouched = recreate();

            cfn.deleteStackResources(stack, REGION, ACCOUNT);

            assertUntouched.run();
            assertEquals("DELETE_COMPLETE", stack.getStatus());
            assertReportedDeleted(stack, logicalId);
        }

        @Test
        void updateThatDropsTheResourceLeavesTheNewOneAlone() throws Exception {
            Stack stack = createStack();
            Runnable assertUntouched = recreate();

            deploy(cfn, STACK, "UPDATE", template("Other").replace(name, "other-name"));

            assertUntouched.run();
            assertEquals("UPDATE_COMPLETE", stack.getStatus(), stack.getStatusReason());
            assertReportedDeleted(stack, logicalId);
        }

        @Test
        void rollbackOfAFailedCreateLeavesTheNewOneAlone() throws Exception {
            AtomicReference<Runnable> assertUntouched = new AtomicReference<>();
            onFirstAttach(call -> {
                assertUntouched.set(recreate());
                throw new AwsException("ServiceFailure", "attach failed", 500);
            });

            Stack stack = createStack();

            assertUntouched.get().run();
            assertEquals("ROLLBACK_COMPLETE", stack.getStatus(), stack.getStatusReason());
            assertReportedDeleted(stack, logicalId);
        }

        // On the provisioner alone.

        /**
         * Someone deletes it while its creation fails, and in one case creates another one of that name. The
         * new one has nothing yet, so only its ID keeps the cleanup from deleting it.
         */
        @ParameterizedTest
        @ValueSource(booleans = {true, false})
        void failedCreateDoesNotDeleteOneThatReplacedItsOwn(boolean recreated) {
            AtomicReference<String> newId = new AtomicReference<>();
            onFirstAttach(call -> {
                deleteEmpty();
                if (recreated) {
                    newId.set(createEmpty());
                }
                throw new AwsException("ServiceFailure", "attach failed", 500);
            });
            StackResource resource = resource();

            AwsException failure = assertThrows(AwsException.class, () -> provision(resource));

            assertEquals("attach failed", failure.getMessage());
            assertEquals(recreated ? cleanupErrorsWhenRecreated() : List.of("NoSuchEntity", "NoSuchEntity"), Stream.of(failure.getSuppressed())
                    .map(suppressed -> ((AwsException) suppressed).getErrorCode()).toList());
            assertEquals("true", resource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
            // The resource stays owned, so the stack rollback deletes it next.
            provisioner.delete(resource, REGION);
            if (recreated) {
                assertEquals(newId.get(), currentId());
            }
        }

        /** A stored resource without the ID has nothing to compare, so its delete goes by name. */
        @ParameterizedTest
        @NullAndEmptySource
        void deleteWithoutARecordedIdGoesByName(String recordedId) {
            StackResource resource = resource();
            provision(resource);
            recreate();
            resource.getAttributes().put(idAttribute, recordedId);

            provisioner.delete(resource, REGION);

            assertGone();
        }

        /** Cloud Control deletes have no logical ID. DeleteResource must not succeed with what it names still there. */
        @Test
        void cloudControlDeletesTheOneItsCallerNames() {
            StackResource resource = resource();
            provision(resource);
            recreate();
            resource.setLogicalId(null);

            provisioner.delete(resource, REGION);

            assertGone();
        }

        private Stack createStack() throws Exception {
            deploy(cfn, STACK, "CREATE", template(logicalId));
            return stack(cfn, STACK);
        }

        private String template(String resourceId) {
            return "{\"Resources\": {\"%s\": {\"Type\": \"AWS::IAM::%s\", \"Properties\": %s}}}"
                    .formatted(resourceId, logicalId, properties);
        }

        private StackResource resource() {
            StackResource resource = new StackResource();
            resource.setLogicalId(logicalId);
            resource.setResourceType("AWS::IAM::" + logicalId);
            resource.setAttributes(new HashMap<>());
            return resource;
        }

        private void provision(StackResource resource) {
            provisioner.provision(resource, ProvisionContexts.json(properties),
                    ProvisionContexts.standalone(null, null));
        }

        private void assertGone() {
            assertEquals("NoSuchEntity", assertThrows(AwsException.class, this::currentId).getErrorCode());
        }
    }
}
