package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.IamManagedPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamRoleCfnProvisioner;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testutil.IamInlinePolicyMock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CloudFormationIamAttachmentProvisionerTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String EXISTING_POLICY = "arn:aws:iam::aws:policy/ReadOnlyAccess";
    private static final String NEW_POLICY = "arn:aws:iam::aws:policy/SecurityAudit";
    private static final String MISSING_POLICY = "arn:aws:iam::aws:policy/Missing";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private IamService iamService;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        iamService = mock(IamService.class);
        IamInlinePolicyMock.configure(iamService);
        IamInlinePolicyMock.runVerifiedRoleChanges(iamService);
        when(iamService.canonicalPolicyArn(anyString())).thenAnswer(returnsFirstArg());
        provisioner = CfnProvisionerFixture.builder()
                .iam(iamService)
                .objectMapper(mapper)
                .provisioners(new IamRoleCfnProvisioner(iamService), new IamPolicyCfnProvisioner(iamService),
                        new IamManagedPolicyCfnProvisioner(iamService))
                .build();
    }

    /** Attaches and detaches on {@code role}, as the undo compares what it wrote with the live role. */
    private void applyAttachments(IamRole role) {
        doAnswer(call -> role.getAttachedPolicyArns().add(call.getArgument(1)))
                .when(iamService).attachRolePolicy(eq(role.getRoleName()), anyString());
        doAnswer(call -> role.getAttachedPolicyArns().remove(call.<String>getArgument(1)))
                .when(iamService).detachRolePolicy(eq(role.getRoleName()), anyString());
    }

    @Test
    void newRoleAttachmentFailureDetachesPolicyThenDeletesRole() {
        IamRole role = role("new-role");
        when(iamService.createRole("new-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenReturn(role);
        when(iamService.getRole("new-role")).thenReturn(role);
        applyAttachments(role);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iamService).attachRolePolicy("new-role", MISSING_POLICY);

        StackResource result = provisionRole("new-role", List.of(NEW_POLICY, MISSING_POLICY));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("missing policy", result.getStatusReason());
        InOrder cleanup = inOrder(iamService);
        cleanup.verify(iamService).detachRolePolicy("new-role", NEW_POLICY);
        cleanup.verify(iamService).deleteRole("new-role", role.getRoleId());
    }

    @Test
    void sameStackRoleRetryPreservesOriginalPoliciesAndRole() {
        IamRole role = role("existing-role");
        role.getAttachedPolicyArns().add(EXISTING_POLICY);
        when(iamService.createRole("existing-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iamService.getRole("existing-role")).thenReturn(role);
        applyAttachments(role);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iamService).attachRolePolicy("existing-role", MISSING_POLICY);

        StackResource result = provisionRole(
                "existing-role", List.of(EXISTING_POLICY, NEW_POLICY, MISSING_POLICY),
                "existing-role", Map.of("RoleId", role.getRoleId()));

        assertEquals("CREATE_FAILED", result.getStatus());
        verify(iamService).detachRolePolicy("existing-role", NEW_POLICY);
        verify(iamService, never()).detachRolePolicy("existing-role", EXISTING_POLICY);
        verify(iamService, never()).deleteRole(eq("existing-role"), any());
    }

    @Test
    void sameStackRoleUpdateAppliesChangedTrustPolicy() throws Exception {
        // github.com/floci-io/floci/issues/2084 — adopting an existing role on update must still
        // apply this template's current AssumeRolePolicyDocument, or a changed trust policy is
        // silently dropped while the stack still reports UPDATE_COMPLETE.
        IamRole role = role("existing-role");
        String newTrustPolicyJson =
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        when(iamService.createRole(eq("existing-role"), eq("/"), anyString(), eq(null), eq(3600), eq(Map.of()), eq(null)))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iamService.getRole("existing-role")).thenReturn(role);

        StackResource result = provision("Role", "AWS::IAM::Role", """
                {"RoleName":"existing-role","AssumeRolePolicyDocument":%s}
                """.formatted(newTrustPolicyJson), "existing-role", Map.of("RoleId", role.getRoleId()));

        assertEquals("CREATE_COMPLETE", result.getStatus());
        ArgumentCaptor<String> docCaptor = ArgumentCaptor.forClass(String.class);
        verify(iamService).updateAssumeRolePolicy(eq("existing-role"), docCaptor.capture(), eq(role.getRoleId()));
        assertEquals(mapper.readTree(newTrustPolicyJson), mapper.readTree(docCaptor.getValue()));
    }

    @Test
    void sameStackRoleUpdateFailureRestoresPriorTrustPolicy() throws Exception {
        // Companion to sameStackRoleUpdateAppliesChangedTrustPolicy: if a later step in this same
        // attempt fails (e.g. a bad ManagedPolicyArns entry), the whole resource update fails and
        // CloudFormation reports UPDATE_ROLLBACK_COMPLETE. The trust policy must actually roll back
        // too, not stay on the new value while the stack claims nothing changed.
        IamRole role = role("existing-role");
        String priorTrustPolicy = role.getAssumeRolePolicyDocument();
        String newTrustPolicyJson =
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        when(iamService.createRole(eq("existing-role"), eq("/"), anyString(), eq(null), eq(3600), eq(Map.of()), eq(null)))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iamService.getRole("existing-role")).thenReturn(role);
        doAnswer(call -> {
            role.setAssumeRolePolicyDocument(call.getArgument(1));
            return null;
        }).when(iamService).updateAssumeRolePolicy(eq("existing-role"), anyString(), eq(role.getRoleId()));
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iamService).attachRolePolicy("existing-role", MISSING_POLICY);

        StackResource result = provision("Role", "AWS::IAM::Role", """
                {"RoleName":"existing-role","AssumeRolePolicyDocument":%s,"ManagedPolicyArns":["%s"]}
                """.formatted(newTrustPolicyJson, MISSING_POLICY), "existing-role", Map.of("RoleId", role.getRoleId()));

        assertEquals("CREATE_FAILED", result.getStatus());
        // Both the primary write and the failure-triggered restore use the ID-verified overload,
        // guarding against a role replaced under the same name mid-attempt in either direction.
        // The restore goes through the seam that does not hold the document to being a policy:
        // putting back what the store already held is not a new write.
        ArgumentCaptor<String> docCaptor = ArgumentCaptor.forClass(String.class);
        verify(iamService).updateAssumeRolePolicy(
                eq("existing-role"), docCaptor.capture(), eq(role.getRoleId()));
        assertEquals(mapper.readTree(newTrustPolicyJson), mapper.readTree(docCaptor.getValue()),
                "the write applies the template's new trust policy");
        ArgumentCaptor<String> restoreCaptor = ArgumentCaptor.forClass(String.class);
        verify(iamService).restoreAssumeRolePolicy(
                eq("existing-role"), restoreCaptor.capture(), eq(role.getRoleId()));
        assertEquals(priorTrustPolicy, restoreCaptor.getValue(),
                "the restore puts the role's pre-update trust policy back after the failure");
        verify(iamService, never()).updateAssumeRolePolicy(anyString(), anyString());
    }

    @Test
    void freshRoleCreationDoesNotRedundantlyUpdateTrustPolicy() {
        IamRole role = role("new-role");
        when(iamService.createRole("new-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenReturn(role);

        provisionRole("new-role", List.of());

        verify(iamService, never()).updateAssumeRolePolicy(anyString(), anyString());
        verify(iamService, never()).updateAssumeRolePolicy(anyString(), anyString(), anyString());
    }

    @Test
    void freshRoleCollisionDoesNotAdoptUserOwnedRole() {
        when(iamService.createRole("external-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));

        StackResource result = provisionRole("external-role", List.of(NEW_POLICY));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertNull(result.getPhysicalId());
        verify(iamService, never()).getRole("external-role");
        verify(iamService, never()).attachRolePolicy("external-role", NEW_POLICY);
        verify(iamService, never()).deleteRole(eq("external-role"), any());
    }

    @Test
    void generatedRoleNameRemainsStableOnUpdate() {
        IamRole role = role("generated-role");
        when(iamService.createRole("generated-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iamService.getRole("generated-role")).thenReturn(role);

        StackResource result = provision(
                "Role", "AWS::IAM::Role", "{}", "generated-role",
                Map.of("RoleId", role.getRoleId()));

        assertEquals("CREATE_COMPLETE", result.getStatus());
        assertEquals("generated-role", result.getPhysicalId());
    }

    @Test
    void sameNameRoleWithDifferentIdIsNotAdopted() {
        IamRole replacement = role("same-name");
        when(iamService.createRole("same-name", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iamService.getRole("same-name")).thenReturn(replacement);

        StackResource result = provision(
                "Role", "AWS::IAM::Role", """
                        {"RoleName":"same-name","ManagedPolicyArns":["%s"]}
                        """.formatted(NEW_POLICY), "same-name",
                Map.of("RoleId", "AROAOLD", CfnRollback.ROLLBACK_OWNED_ATTR, "true"));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("already exists", result.getStatusReason());
        assertNull(result.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        verify(iamService, never()).attachRolePolicy("same-name", NEW_POLICY);
        verify(iamService, never()).deleteRole(eq("same-name"), any());
    }

    @Test
    void roleNameChangeFailsBeforeCreatingReplacement() {
        StackResource result = provision(
                "Role", "AWS::IAM::Role", "{\"RoleName\":\"new-role\"}",
                "old-role", Map.of());

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("Updating RoleName requires resource replacement, which is not supported.",
                result.getStatusReason());
        verify(iamService, never()).createRole(
                "new-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null);
    }

    @Test
    void unexpectedRoleCreationFailureIsNotTreatedAsAnExistingRole() {
        when(iamService.createRole("denied-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenThrow(new AwsException("AccessDenied", "denied", 403));

        StackResource result = provisionRole("denied-role", List.of());

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("denied", result.getStatusReason());
        verify(iamService, never()).getRole("denied-role");
    }

    @Test
    void managedPolicyAttachmentFailureDetachesRolesThenDeletesPolicy() {
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/test-policy";
        IamPolicy policy = new IamPolicy(
                "ANPATEST", "test-policy", "/", policyArn, null, "{}");
        when(iamService.createPolicy("test-policy", "/", null, policyDocument(), Map.of()))
                .thenReturn(policy);
        doThrow(new AwsException("NoSuchEntity", "missing role", 404))
                .when(iamService).attachRolePolicy("missing-role", policyArn);

        StackResource result = provision("ManagedPolicy", "AWS::IAM::ManagedPolicy", """
                {
                  "ManagedPolicyName": "test-policy",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["existing-role", "missing-role"]
                }
                """);

        assertEquals("CREATE_FAILED", result.getStatus());
        InOrder cleanup = inOrder(iamService);
        cleanup.verify(iamService).detachRolePolicy("existing-role", policyArn);
        cleanup.verify(iamService).deletePolicy(policyArn);
        verify(iamService, never()).deleteRole(eq("existing-role"), any());
    }

    @Test
    void managedPolicyExposesPolicyArnForGetAtt() {
        // PolicyArn is the attribute CloudFormation documents for AWS::IAM::ManagedPolicy. Without
        // it Fn::GetAtt does not resolve and the unresolved literal reaches the consuming resource.
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/test-policy";
        IamPolicy policy = new IamPolicy();
        policy.setArn(policyArn);
        when(iamService.createPolicy("test-policy", "/", null, policyDocument(), Map.of()))
                .thenReturn(policy);

        StackResource result = provision("ManagedPolicy", "AWS::IAM::ManagedPolicy", """
                {
                  "ManagedPolicyName": "test-policy",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                }
                """);

        assertEquals(policyArn, result.getAttributes().get("PolicyArn"));
        assertEquals(policyArn, result.getAttributes().get("Arn"));
        assertEquals(policyArn, result.getPhysicalId());
    }

    @Test
    void cleanupFailureDoesNotMaskPrimaryFailureOrSkipDeletion() {
        IamRole role = role("cleanup-role");
        when(iamService.createRole("cleanup-role", "/", emptyTrustPolicy(), null, 3600, Map.of(), null))
                .thenReturn(role);
        when(iamService.getRole("cleanup-role")).thenReturn(role);
        applyAttachments(role);
        doThrow(new AwsException("NoSuchEntity", "primary failure", 404))
                .when(iamService).attachRolePolicy("cleanup-role", MISSING_POLICY);
        doThrow(new AwsException("ServiceFailure", "cleanup failure", 500))
                .when(iamService).detachRolePolicy("cleanup-role", NEW_POLICY);

        StackResource result = provisionRole("cleanup-role", List.of(NEW_POLICY, MISSING_POLICY));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("primary failure", result.getStatusReason());
        verify(iamService).detachRolePolicy("cleanup-role", NEW_POLICY);
        verify(iamService).deleteRole("cleanup-role", role.getRoleId());
    }

    @Test
    void inlinePolicyAttachmentFailurePreservesSuccessfulTargetsForRollback() {
        String policyName = "test-inline-policy";
        doThrow(new AwsException("NoSuchEntity", "missing role", 404))
                .when(iamService).putRolePolicy("missing-role", policyName, policyDocument());

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyName": "%s",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["existing-role", "missing-role"]
                }
                """.formatted(policyName));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("existing-role", result.getAttributes().get("InlineRoleTargets"));
        assertEquals("true", result.getAttributes().get(
                CfnRollback.ROLLBACK_OWNED_ATTR));

        provisioner.delete(result, "us-east-1");

        verify(iamService).deleteRolePolicy("existing-role", policyName);
        verify(iamService, never()).deleteRolePolicy("missing-role", policyName);
    }

    @Test
    void inlinePolicyUpdateDetachesRemovedTargetsAcrossPrincipalTypes() {
        String policyName = "test-inline-policy";

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyName": "%s",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["retained-role", "added-role"],
                  "Users": ["added-user"],
                  "Groups": ["retained-group"]
                }
                """.formatted(policyName), policyName, Map.of(
                        "InlineRoleTargets", "removed-role\nretained-role",
                        "InlineUserTargets", "removed-user",
                        "InlineGroupTargets", "removed-group\nretained-group"));

        assertEquals("CREATE_COMPLETE", result.getStatus());
        assertEquals("retained-role\nadded-role", result.getAttributes().get("InlineRoleTargets"));
        assertEquals("added-user", result.getAttributes().get("InlineUserTargets"));
        assertEquals("retained-group", result.getAttributes().get("InlineGroupTargets"));
        verify(iamService).deleteRolePolicy("removed-role", policyName);
        verify(iamService, never()).deleteRolePolicy("retained-role", policyName);
        verify(iamService).deleteUserPolicy("removed-user", policyName);
        verify(iamService).deleteGroupPolicy("removed-group", policyName);
        verify(iamService, never()).deleteGroupPolicy("retained-group", policyName);
    }

    @Test
    void inlinePolicyNameChangeDeletesOldPolicyFromRetainedTargets() {
        String previousPolicyName = "previous-inline-policy";
        String currentPolicyName = "current-inline-policy";

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyName": "%s",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["retained-role"],
                  "Users": ["retained-user"],
                  "Groups": ["retained-group"]
                }
                """.formatted(currentPolicyName), previousPolicyName, Map.of(
                        "InlineRoleTargets", "retained-role",
                        "InlineUserTargets", "retained-user",
                        "InlineGroupTargets", "retained-group"));

        assertEquals("CREATE_COMPLETE", result.getStatus());
        assertEquals(currentPolicyName, result.getPhysicalId());
        verify(iamService).deleteRolePolicy("retained-role", previousPolicyName);
        verify(iamService).deleteUserPolicy("retained-user", previousPolicyName);
        verify(iamService).deleteGroupPolicy("retained-group", previousPolicyName);
    }

    @Test
    void inlinePolicyUpdateFailurePreservesPreviousTargetsAndRemovesNewAttachments() {
        String policyName = "test-inline-policy";
        doThrow(new AwsException("NoSuchEntity", "missing user", 404))
                .when(iamService).putUserPolicy("missing-user", policyName, policyDocument());

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyName": "%s",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["new-role"],
                  "Users": ["missing-user"]
                }
                """.formatted(policyName), policyName, Map.of(
                        "InlineRoleTargets", "old-role",
                        "InlineUserTargets", "old-user",
                        "InlineGroupTargets", "old-group"));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals(policyName, result.getPhysicalId());
        assertEquals("old-role", result.getAttributes().get("InlineRoleTargets"));
        assertEquals("old-user", result.getAttributes().get("InlineUserTargets"));
        assertEquals("old-group", result.getAttributes().get("InlineGroupTargets"));
        assertEquals("true", result.getAttributes().get(
                CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        verify(iamService).deleteRolePolicy("new-role", policyName);
        verify(iamService, never()).deleteRolePolicy("old-role", policyName);
    }

    @Test
    void inlinePolicyNameChangeFailureRemovesNewNameAndPreservesOldMetadata() {
        String previousPolicyName = "previous-inline-policy";
        String currentPolicyName = "current-inline-policy";
        String previousDocument = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        when(iamService.getRolePolicy("retained-role", previousPolicyName)).thenReturn(previousDocument);
        doThrow(new AwsException("NoSuchEntity", "missing user", 404))
                .when(iamService).putUserPolicy("missing-user", currentPolicyName, policyDocument());

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyName": "%s",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["retained-role"],
                  "Users": ["missing-user"]
                }
                """.formatted(currentPolicyName), previousPolicyName, Map.of(
                        "InlineRoleTargets", "retained-role",
                        "InlineUserTargets", "",
                        "InlineGroupTargets", ""));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals(previousPolicyName, result.getPhysicalId());
        assertEquals("retained-role", result.getAttributes().get("InlineRoleTargets"));
        verify(iamService).deleteRolePolicy("retained-role", currentPolicyName);
        verify(iamService).deleteRolePolicy("retained-role", previousPolicyName);
        verify(iamService).putRolePolicy("retained-role", previousPolicyName, previousDocument);
        assertEquals("true", result.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
    }

    @Test
    void generatedInlinePolicyNameRemainsStableOnUpdate() {
        String policyName = "generated-inline-policy";

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["retained-role"]
                }
                """, policyName, Map.of("InlineRoleTargets", "retained-role"));

        assertEquals("CREATE_COMPLETE", result.getStatus());
        assertEquals(policyName, result.getPhysicalId());
        verify(iamService).putRolePolicy("retained-role", policyName, policyDocument());
    }

    @Test
    void legacyManagedInlinePolicyMigratesDuringUpdate() {
        String legacyPolicyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/legacy-policy";
        IamRole oldRole = role("old-role");
        oldRole.getAttachedPolicyArns().add(legacyPolicyArn);
        when(iamService.listRoles("/")).thenReturn(List.of(oldRole));

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["new-role"]
                }
                """, legacyPolicyArn, Map.of("Arn", legacyPolicyArn));

        assertEquals("CREATE_COMPLETE", result.getStatus());
        assertFalse(result.getPhysicalId().startsWith("arn:"));
        assertNull(result.getAttributes().get("Arn"));
        InOrder migration = inOrder(iamService);
        migration.verify(iamService).putRolePolicy("new-role", result.getPhysicalId(), policyDocument());
        migration.verify(iamService).detachRolePolicy("old-role", legacyPolicyArn);
        migration.verify(iamService).deletePolicy(legacyPolicyArn);
    }

    @Test
    void failedLegacyMigrationPreservesManagedPolicyForRetry() {
        String legacyPolicyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/legacy-policy";
        doThrow(new AwsException("NoSuchEntity", "missing user", 404))
                .when(iamService).putUserPolicy(eq("missing-user"), anyString(), eq(policyDocument()));

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Users": ["missing-user"]
                }
                """, legacyPolicyArn, Map.of("Arn", legacyPolicyArn));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals(legacyPolicyArn, result.getPhysicalId());
        assertEquals(legacyPolicyArn, result.getAttributes().get("Arn"));
        verify(iamService, never()).deletePolicy(legacyPolicyArn);
    }

    @Test
    void legacyMigrationRestoresDetachedRoleWhenPolicyDeletionFails() {
        String legacyPolicyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/legacy-policy";
        IamRole oldRole = role("old-role");
        oldRole.getAttachedPolicyArns().add(legacyPolicyArn);
        when(iamService.listRoles("/")).thenReturn(List.of(oldRole));
        doThrow(new AwsException("ServiceFailure", "delete failed", 500))
                .when(iamService).deletePolicy(legacyPolicyArn);

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["new-role"]
                }
                """, legacyPolicyArn, Map.of("Arn", legacyPolicyArn));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals(legacyPolicyArn, result.getPhysicalId());
        assertEquals(legacyPolicyArn, result.getAttributes().get("Arn"));
        InOrder rollback = inOrder(iamService);
        rollback.verify(iamService).putRolePolicy(eq("new-role"), anyString(), eq(policyDocument()));
        rollback.verify(iamService).detachRolePolicy("old-role", legacyPolicyArn);
        rollback.verify(iamService).deletePolicy(legacyPolicyArn);
        rollback.verify(iamService).attachRolePolicy("old-role", legacyPolicyArn);
        rollback.verify(iamService).deleteRolePolicy(eq("new-role"), anyString());
    }

    @Test
    void inlinePolicyUpdateTracksFailedCleanupForStackDeletion() {
        String policyName = "test-inline-policy";
        doThrow(new AwsException("NoSuchEntity", "missing user", 404))
                .when(iamService).putUserPolicy("missing-user", policyName, policyDocument());
        doThrow(new AwsException("AccessDenied", "cleanup denied", 403))
                .doNothing()
                .when(iamService).deleteRolePolicy("new-role", policyName);

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyName": "%s",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["new-role"],
                  "Users": ["missing-user"]
                }
                """.formatted(policyName), policyName,
                Map.of("InlineRoleTargets", "old-role"));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("old-role", result.getAttributes().get("InlineRoleTargets"));

        provisioner.delete(result, "us-east-1");

        verify(iamService, times(2)).deleteRolePolicy("new-role", policyName);
        verify(iamService).deleteRolePolicy("old-role", policyName);
    }

    @Test
    void inlinePolicyRemovalFailureDoesNotCommitTheNewTargetLedger() {
        String policyName = "test-inline-policy";
        doThrow(new AwsException("AccessDenied", "cannot remove old role", 403))
                .when(iamService).deleteRolePolicy("old-role", policyName);

        StackResource result = provision("InlinePolicy", "AWS::IAM::Policy", """
                {
                  "PolicyName": "%s",
                  "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                  "Roles": ["new-role"]
                }
                """.formatted(policyName), policyName,
                Map.of("InlineRoleTargets", "old-role"));

        assertEquals("CREATE_FAILED", result.getStatus());
        assertEquals("old-role", result.getAttributes().get("InlineRoleTargets"));
        verify(iamService).deleteRolePolicy("old-role", policyName);
        verify(iamService).deleteRolePolicy("new-role", policyName);
    }

    @Test
    void inlinePolicyDeletionIgnoresAlreadyMissingPrincipal() {
        String policyName = "test-inline-policy";
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::IAM::Policy");
        resource.setPhysicalId(policyName);
        resource.setAttributes(Map.of("InlineRoleTargets", "missing-role"));
        doThrow(new AwsException("NoSuchEntity", "already gone", 404))
                .when(iamService).deleteRolePolicy("missing-role", policyName);

        provisioner.delete(resource, "us-east-1");

        verify(iamService).deleteRolePolicy("missing-role", policyName);
    }

    @Test
    void inlinePolicyDeletionPropagatesUnexpectedFailure() {
        String policyName = "test-inline-policy";
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::IAM::Policy");
        resource.setPhysicalId(policyName);
        resource.setAttributes(Map.of("InlineRoleTargets", "role-a"));
        doThrow(new AwsException("AccessDenied", "denied", 403))
                .when(iamService).deleteRolePolicy("role-a", policyName);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(resource, "us-east-1"));

        assertEquals("AccessDenied", failure.getErrorCode());
    }

    @Test
    void legacyManagedInlinePolicyIsDetachedAndDeleted() {
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/legacy-policy";
        IamRole role = role("legacy-role");
        role.getAttachedPolicyArns().add(policyArn);
        when(iamService.listRoles("/")).thenReturn(List.of(role));
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::IAM::Policy");
        resource.setPhysicalId(policyArn);
        resource.setAttributes(Map.of("Arn", policyArn));

        provisioner.delete(resource, "us-east-1");

        InOrder deletion = inOrder(iamService);
        deletion.verify(iamService).detachRolePolicy("legacy-role", policyArn);
        deletion.verify(iamService).deletePolicy(policyArn);
    }

    @Test
    void managedPolicyDeletionDetachesStoredRolesBeforeDeletingPolicy() {
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/test-policy";
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::IAM::ManagedPolicy");
        resource.setPhysicalId(policyArn);
        resource.setAttributes(Map.of("ManagedPolicyRoleTargets", "role-a\nrole-b"));

        provisioner.delete(resource, "us-east-1");

        InOrder deletion = inOrder(iamService);
        deletion.verify(iamService).detachRolePolicy("role-a", policyArn);
        deletion.verify(iamService).detachRolePolicy("role-b", policyArn);
        deletion.verify(iamService).deletePolicy(policyArn);
    }

    @Test
    void managedPolicyDeletionIgnoresAlreadyMissingAttachments() {
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/test-policy";
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::IAM::ManagedPolicy");
        resource.setPhysicalId(policyArn);
        resource.setAttributes(Map.of("ManagedPolicyRoleTargets", "missing-role"));
        doThrow(new AwsException("NoSuchEntity", "already gone", 404))
                .when(iamService).detachRolePolicy("missing-role", policyArn);

        provisioner.delete(resource, "us-east-1");

        verify(iamService).deletePolicy(policyArn);
    }

    @Test
    void managedPolicyDeletionDiscoversTargetsForOlderPersistedStacks() {
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/test-policy";
        IamRole role = role("legacy-role");
        role.getAttachedPolicyArns().add(policyArn);
        when(iamService.listRoles("/")).thenReturn(List.of(role));
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::IAM::ManagedPolicy");
        resource.setPhysicalId(policyArn);
        resource.setAttributes(Map.of());

        provisioner.delete(resource, "us-east-1");

        InOrder deletion = inOrder(iamService);
        deletion.verify(iamService).detachRolePolicy("legacy-role", policyArn);
        deletion.verify(iamService).deletePolicy(policyArn);
    }

    @Test
    void managedPolicyDeletionPropagatesUnexpectedDetachFailure() {
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/test-policy";
        StackResource resource = new StackResource();
        resource.setResourceType("AWS::IAM::ManagedPolicy");
        resource.setPhysicalId(policyArn);
        resource.setAttributes(Map.of("ManagedPolicyRoleTargets", "role-a"));
        doThrow(new AwsException("AccessDenied", "denied", 403))
                .when(iamService).detachRolePolicy("role-a", policyArn);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(resource, "us-east-1"));

        assertEquals("AccessDenied", failure.getErrorCode());
        verify(iamService, never()).deletePolicy(policyArn);
    }

    private StackResource provisionRole(String roleName, List<String> policyArns) {
        return provisionRole(roleName, policyArns, null);
    }

    private StackResource provisionRole(String roleName, List<String> policyArns,
                                        String existingPhysicalId) {
        return provisionRole(roleName, policyArns, existingPhysicalId, Map.of());
    }

    private StackResource provisionRole(String roleName, List<String> policyArns,
                                        String existingPhysicalId,
                                        Map<String, String> existingAttributes) {
        String policies = policyArns.stream()
                .map(value -> "\"" + value + "\"")
                .reduce((left, right) -> left + "," + right)
                .orElse("");
        return provision("Role", "AWS::IAM::Role", """
                {"RoleName":"%s","ManagedPolicyArns":[%s]}
                """.formatted(roleName, policies), existingPhysicalId, existingAttributes);
    }

    private StackResource provision(String logicalId, String type, String json) {
        return provision(logicalId, type, json, null, Map.of());
    }

    private StackResource provision(String logicalId, String type, String json,
                                    String existingPhysicalId, Map<String, String> existingAttributes) {
        return provisioner.provision(logicalId, type, props(json), engine(),
                "us-east-1", ACCOUNT_ID, "test-stack", existingPhysicalId, existingAttributes);
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine(
                ACCOUNT_ID, "us-east-1", "test-stack", "stack/id",
                Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }

    private JsonNode props(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static IamRole role(String name) {
        return new IamRole("AROA" + name, name, "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/" + name, emptyTrustPolicy());
    }

    private static String emptyTrustPolicy() {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    }

    private static String policyDocument() {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    }
}
