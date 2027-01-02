package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.PolicyVersion;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::IAM::ManagedPolicy} in isolation: a create publishes the ARN for Ref and Fn::GetAtt
 * PolicyArn, attaches the declared roles, and a delete detaches the roles before removing the
 * policy, tolerating an already-gone attachment while propagating real failures. The rollback of an
 * update in place is covered where a step of it fails, is retried or is skipped; the adopt-on-update,
 * version-pruning and plain rollback paths are exercised by
 * {@code CloudFormationIamAttachmentProvisionerTest} and the managed-policy integration tests.
 */
class IamManagedPolicyCfnProvisionerTest {

    private static final String TYPE = "AWS::IAM::ManagedPolicy";
    private static final String ARN = "arn:aws:iam::000000000000:policy/app-policy";

    private final IamService iam = mock(IamService.class);
    private final IamManagedPolicyCfnProvisioner provisioner = new IamManagedPolicyCfnProvisioner(iam);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @TempDir
    Path storageDirectory;

    @Test
    void createPublishesTheArnAndAttachesRoles() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v1");
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of()))).thenReturn(policy);

        StackResource r = resource();
        provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx(null));

        assertEquals(ARN, r.getPhysicalId());
        assertEquals(ARN, r.getAttributes().get("PolicyArn"));
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals("v1", r.getAttributes().get("DefaultVersionId"));
        verify(iam).attachRolePolicy("web-role", ARN);
    }

    @Test
    void missingGroupFailsBeforeCreatingThePolicy() throws Exception {
        when(iam.getGroup("missing-group"))
                .thenThrow(new AwsException("NoSuchEntity", "missing group", 404));

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Users": ["app-user"], "Groups": ["missing-group"]}
                """), ctx(null)));

        assertEquals("NoSuchEntity", failure.getErrorCode());
        verify(iam, never()).createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of()));
    }

    @Test
    void failedAttachmentSnapshotDoesNotMutateAnExistingPolicy() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenThrow(new AwsException("ServiceFailure", "snapshot failed", 500));
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Users": ["app-user"]}
                """), ctx(ARN)));

        verify(iam, never()).createPolicyVersion(eq(ARN), any(), eq(true));
        verify(iam, never()).detachUserPolicy("app-user", ARN);
    }

    @Test
    void updateDetachesExplicitLegacyUserAndGroupTargets() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v1");
        when(iam.getPolicyVersion(ARN, "v1")).thenReturn(new PolicyVersion("v1", "{}", true));
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenReturn(new IamService.PolicyEntities(List.of(), List.of(), List.of()));
        when(iam.listPolicyVersions(ARN)).thenReturn(List.of());
        when(iam.createPolicyVersion(eq(ARN), any(), eq(true))).thenReturn(new PolicyVersion("v2", "{}", true));
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");
        r.getAttributes().put("ManagedPolicyUserTargets", "legacy-user");
        r.getAttributes().put("ManagedPolicyGroupTargets", "legacy-group");

        provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), ctx(ARN));

        verify(iam).detachUserPolicy("legacy-user", ARN);
        verify(iam).detachGroupPolicy("legacy-group", ARN);
        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
        assertEquals("", r.getAttributes().get("ManagedPolicyUserTargets"));
        assertEquals("", r.getAttributes().get("ManagedPolicyGroupTargets"));
    }

    /** A stack provisioned before {@code Path} was applied owns its pathed policy at the root path. */
    @Test
    void unchangedPathAdoptsAPolicyStoredAtTheRootPath() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v2");
        when(iam.getPolicyVersion(ARN, "v2")).thenReturn(new PolicyVersion("v2", "{}", true));
        when(iam.createPolicy(eq("app-policy"), eq("/team/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenReturn(new IamService.PolicyEntities(List.of(), List.of(), List.of()));
        when(iam.listPolicyVersions(ARN)).thenReturn(List.of());
        when(iam.createPolicyVersion(eq(ARN), any(), eq(true))).thenReturn(new PolicyVersion("v3", "{}", true));
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");
        JsonNode properties = props("""
                {"ManagedPolicyName": "app-policy", "Path": "/team/",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """);

        provisioner.provision(r, properties, new ProvisionContext(ctx(ARN).engine(), "us-east-1", "000000000000",
                "my-stack", ARN, event -> { }, properties));

        verify(iam).createPolicyVersion(eq(ARN), any(), eq(true));
        assertEquals(ARN, r.getPhysicalId());
    }

    @Test
    void pathWithoutSlashesIsRefusedBeforeCreatingThePolicy() throws Exception {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"ManagedPolicyName": "app-policy", "Path": "team",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), ctx(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        // AWS's evaluation suite records CreatePolicy answering a path outside its pattern in IAM's own sentence.
        assertEquals("The specified value for path is invalid. It must begin and end with / and contain only"
                + " alphanumeric characters and/or / characters.", failure.getMessage());
        verify(iam, never()).createPolicy(any(), any(), any(), any(), any());
    }

    @Test
    void failedGroupAttachUndoesNewRoleAndUserAttachments() throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of()))).thenReturn(policy);
        doThrow(new AwsException("ServiceFailure", "group attach failed", 500))
                .when(iam).attachGroupPolicy("app-group", ARN);

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["app-role"], "Users": ["app-user"], "Groups": ["app-group"]}
                """), ctx(null)));

        InOrder order = inOrder(iam);
        order.verify(iam).attachRolePolicy("app-role", ARN);
        order.verify(iam).attachUserPolicy("app-user", ARN);
        order.verify(iam).attachGroupPolicy("app-group", ARN);
        order.verify(iam).detachUserPolicy("app-user", ARN);
        order.verify(iam).detachRolePolicy("app-role", ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    /** The engine restores the previous resource after a failed update and keeps only the merged tracking. */
    @Test
    void newPolicyAFailedUpdateCannotRemoveIsDeletedByTheNextCleanup() throws Exception {
        String newArn = "arn:aws:iam::000000000000:policy/renamed-policy";
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(newArn);
        when(iam.createPolicy(eq("renamed-policy"), eq("/"), eq(null), any(), eq(Map.of()))).thenReturn(policy);
        doThrow(new AwsException("ServiceFailure", "user attach failed", 500))
                .when(iam).attachUserPolicy("app-user", newArn);
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doNothing().when(iam).detachRolePolicy("new-role", newArn);
        doThrow(new AwsException("DeleteConflict", "still attached", 409))
                .doNothing().when(iam).deletePolicy(newArn);
        StackResource previous = resource();
        previous.setPhysicalId(ARN);
        previous.getAttributes().put("ManagedPolicyRoleTargets", "old-role");
        StackResource attempted = resource();
        attempted.setPhysicalId(ARN);
        attempted.setAttributes(new HashMap<>(previous.getAttributes()));

        assertThrows(AwsException.class, () -> provisioner.provision(attempted, props("""
                {"ManagedPolicyName": "renamed-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["new-role"], "Users": ["app-user"]}
                """), ctx(ARN)));
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertEquals(newArn, provisioner.updateCleanupPhysicalId(previous));
        assertTrue(provisioner.completeUpdate(previous).complete());
        provisioner.clearUpdate(previous);

        verify(iam, times(2)).detachRolePolicy("new-role", newArn);
        verify(iam, times(2)).deletePolicy(newArn);
        verify(iam, never()).detachRolePolicy(eq("old-role"), any());
        verify(iam, never()).deletePolicy(ARN);
        assertEquals(Map.of("ManagedPolicyRoleTargets", "old-role"), previous.getAttributes());
    }

    /** A later resource failed the update, and one step of the rollback fails before ContinueUpdateRollback retries it. */
    @Test
    void retriedRollbackFinishesWithoutPublishingThePreviousDocumentAgain() throws Exception {
        StackResource r = updatedInPlace();
        Map<String, String> before = Map.of("PolicyId", "AID1", "ManagedPolicyRoleTargets", "old-role");
        doThrow(new AwsException("ServiceFailure", "attach failed", 500))
                .doNothing().when(iam).attachRolePolicy("old-role", ARN);

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));
        assertEquals("Could not roll back " + ARN + ": attach failed", failure.getMessage());
        doThrow(new AwsException("NoSuchEntity", "gone", 404)).when(iam).detachRolePolicy("new-role", ARN);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam, times(2)).attachRolePolicy("old-role", ARN);
        verify(iam, times(2)).detachRolePolicy("new-role", ARN);
        verify(iam, times(1)).restorePolicyVersion(ARN, "document-5", true);
        verify(iam, times(1)).deletePolicyVersion(ARN, "v1");
        verify(iam, times(1)).deletePolicyVersion(ARN, "v2");
        verify(iam, times(2)).deletePolicyVersion(any(), any());
        assertEquals("v7", r.getAttributes().get("DefaultVersionId"));
        before.forEach((key, value) -> assertEquals(value, r.getAttributes().get(key)));
        assertFalse(r.getAttributes().containsKey("ManagedPolicyUserTargets"));
        assertFalse(r.getAttributes().containsKey(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR));
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void retriedRollbackPublishesThePreviousDocumentTheFirstOneCouldNot() throws Exception {
        StackResource r = updatedInPlace();
        when(iam.restorePolicyVersion(ARN, "document-5", true))
                .thenThrow(new AwsException("ServiceFailure", "publish failed", 500))
                .thenReturn(new PolicyVersion("v7", "document-5", true));

        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));
        assertEquals("Could not roll back " + ARN + ": publish failed", failure.getMessage());
        assertEquals("v6", r.getAttributes().get("DefaultVersionId"));

        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("v7", r.getAttributes().get("DefaultVersionId"));
    }

    /** The update itself fails and cannot undo everything, so the engine restores the previous resource. */
    @Test
    void undoAFailedUpdateCouldNotFinishIsRetriedOnTheRestoredResource() throws Exception {
        doThrow(new AwsException("ServiceFailure", "attach failed", 500)).when(iam).attachRolePolicy("new-role", ARN);
        doThrow(new AwsException("ServiceFailure", "reattach failed", 500))
                .doNothing().when(iam).attachRolePolicy("old-role", ARN);
        StackResource attempted = ownedPolicy();
        StackResource previous = ownedPolicy();
        assertThrows(AwsException.class, () -> updateInPlace(attempted));

        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertEquals("v7", previous.getAttributes().get("DefaultVersionId"));

        assertTrue(provisioner.rollbackUpdate(previous));
        verify(iam, times(2)).attachRolePolicy("old-role", ARN);
        verify(iam, times(1)).restorePolicyVersion(ARN, "document-5", true);
        assertEquals("v7", previous.getAttributes().get("DefaultVersionId"));
        assertFalse(previous.getAttributes().containsKey(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void committedUpdateIsNotRolledBack() throws Exception {
        StackResource r = updatedInPlace();

        provisioner.completeUpdate(r);

        assertFalse(provisioner.rollbackUpdate(r));
        verify(iam, never()).restorePolicyVersion(any(), any(), anyBoolean());
    }

    /** A rollback skipped with ResourcesToSkip leaves its snapshot; an update that fails before writing must not use it. */
    @Test
    void nextUpdateDropsTheSnapshotOfASkippedRollback() throws Exception {
        StackResource r = updatedInPlace();
        when(iam.getRole("missing-role")).thenThrow(new AwsException("NoSuchEntity", "missing role", 404));

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}, "Roles": ["missing-role"]}
                """), ctx(ARN)));

        assertFalse(provisioner.rollbackUpdate(r));
        verify(iam, never()).restorePolicyVersion(any(), any(), anyBoolean());
    }

    /** The rollback goes to the policy the ARN names, the type's primaryIdentifier, whatever its PolicyId. */
    @Test
    void rollbackGoesToThePolicyTheArnNamesNow() throws Exception {
        StackResource r = updatedInPlace();
        IamPolicy recreated = mock(IamPolicy.class);
        when(recreated.getPolicyId()).thenReturn("AID2");
        when(iam.getPolicy(ARN)).thenReturn(recreated);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).restorePolicyVersion(ARN, "document-5", true);
        verify(iam).detachRolePolicy("new-role", ARN);
        verify(iam, times(1)).attachRolePolicy("old-role", ARN);
    }

    /** The rollback detaches from the name the update attached to: the user renamed since keeps the policy. */
    @Test
    void rollbackDetachesFromTheNameTheUpdateAttachedTo() throws Exception {
        IamService service = inMemoryIam();
        IamManagedPolicyCfnProvisioner provisioner = new IamManagedPolicyCfnProvisioner(service);
        StackResource r = movedToAnotherUser(service, provisioner);
        service.updateUser("new-user", "renamed-user", null);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(List.of(ARN), service.getUser("renamed-user").getAttachedPolicyArns());
        assertEquals(List.of(ARN), service.getUser("old-user").getAttachedPolicyArns());
    }

    /** The template names its users by name, so the policy goes back to the user that holds the name now. */
    @Test
    void rollbackReattachesTheUserTheNameNamesNow() throws Exception {
        IamService service = inMemoryIam();
        IamManagedPolicyCfnProvisioner provisioner = new IamManagedPolicyCfnProvisioner(service);
        StackResource r = movedToAnotherUser(service, provisioner);
        service.updateUser("old-user", "renamed-user", null);
        service.createUser("old-user", "/");

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(List.of(), service.getUser("renamed-user").getAttachedPolicyArns());
        assertEquals(List.of(ARN), service.getUser("old-user").getAttachedPolicyArns());
    }

    @Test
    void rollbackAttachesToTheUserRecreatedUnderTheName() throws Exception {
        IamService service = inMemoryIam();
        IamManagedPolicyCfnProvisioner provisioner = new IamManagedPolicyCfnProvisioner(service);
        StackResource r = movedToAnotherUser(service, provisioner);
        service.deleteUser("old-user");
        service.createUser("old-user", "/");

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(List.of(ARN), service.getUser("old-user").getAttachedPolicyArns());
        assertEquals(List.of(), service.getUser("new-user").getAttachedPolicyArns());
    }

    /** An in-place update's snapshot stored before holds each principal with its ID, which is not read. */
    @Test
    void rollbackReadsASnapshotStoredWithPrincipalIds() throws Exception {
        StackResource r = updatedInPlace();
        ObjectNode snapshot = (ObjectNode) mapper.readTree(
                r.getAttributes().get(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR));
        snapshot.putObject("attachedRoles").put("new-role", "AROAOTHERROLEID");
        snapshot.putObject("detachedRoles").put("old-role", "AROAOTHERROLEID");
        r.getAttributes().put(CfnRollback.MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR, snapshot.toString());

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).detachRolePolicy("new-role", ARN);
        verify(iam, times(1)).attachRolePolicy("old-role", ARN);
    }

    private IamService inMemoryIam() {
        EmulatorConfig config = StorageFactories.config(storageDirectory, "000000000000");
        return new IamService(StorageFactories.open(config, "memory"), config,
                new RegionResolver("us-east-1", "000000000000"), Clock.systemUTC());
    }

    private StackResource movedToAnotherUser(IamService service, IamManagedPolicyCfnProvisioner provisioner)
            throws Exception {
        service.createUser("old-user", "/");
        service.createUser("new-user", "/");
        String properties = """
                {"ManagedPolicyName": "app-policy", "Users": ["%s"],
                 "PolicyDocument": {"Version": "2012-10-17",
                   "Statement": [{"Effect": "Allow", "Action": "s3:GetObject", "Resource": "*"}]}}
                """;
        StackResource r = resource();
        provisioner.provision(r, props(properties.formatted("old-user")), ctx(null));
        provisioner.provision(r, props(properties.formatted("new-user")), ctx(ARN));
        return r;
    }

    /** A policy with five versions, moved from old-role to new-role with a new document. */
    private StackResource updatedInPlace() throws Exception {
        StackResource r = ownedPolicy();
        updateInPlace(r);
        return r;
    }

    private static StackResource ownedPolicy() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("PolicyId", "AID1");
        r.getAttributes().put("DefaultVersionId", "v5");
        r.getAttributes().put("ManagedPolicyRoleTargets", "old-role");
        return r;
    }

    private void updateInPlace(StackResource r) throws Exception {
        IamPolicy policy = mock(IamPolicy.class);
        when(policy.getArn()).thenReturn(ARN);
        when(policy.getPolicyId()).thenReturn("AID1");
        when(policy.getDefaultVersionId()).thenReturn("v5");
        when(iam.getPolicyVersion(ARN, "v5")).thenReturn(new PolicyVersion("v5", "document-5", true));
        when(iam.createPolicy(eq("app-policy"), eq("/"), eq(null), any(), eq(Map.of())))
                .thenThrow(new AwsException("EntityAlreadyExists", "already exists", 409));
        when(iam.getPolicy(ARN)).thenReturn(policy);
        when(iam.listEntitiesForPolicy(ARN))
                .thenReturn(new IamService.PolicyEntities(List.of(), List.of(), List.of()));
        when(iam.listPolicyVersions(ARN)).thenReturn(versions(1, 5), versions(2, 6));
        when(iam.createPolicyVersion(eq(ARN), any(), eq(true))).thenReturn(new PolicyVersion("v6", "document-6", true));
        when(iam.restorePolicyVersion(ARN, "document-5", true)).thenReturn(new PolicyVersion("v7", "document-5", true));
        provisioner.provision(r, props("""
                {"ManagedPolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}, "Roles": ["new-role"]}
                """), ctx(ARN));
    }

    /** Consecutive versions of which the newest is the default. */
    private static List<PolicyVersion> versions(int first, int last) {
        return IntStream.rangeClosed(first, last)
                .mapToObj(number -> new PolicyVersion("v" + number, "document-" + number, number == last)).toList();
    }

    @Test
    void deleteDetachesRolesThenRemovesThePolicy() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");

        provisioner.delete(r, "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("web-role", ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    /**
     * The versions an update left on the policy go before the delete that would otherwise be
     * refused over them, and after the detaches, which is the order AWS's steps for deleting a
     * managed policy are written in.
     */
    @Test
    void deleteClearsTheVersionsAnUpdateLeftBeforeRemovingThePolicy() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");

        provisioner.delete(r, "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("web-role", ARN);
        order.verify(iam).clearNonDefaultPolicyVersions(ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    @Test
    void deleteDetachesEveryStoredPrincipalBeforeRemovingThePolicy() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "app-role");
        r.getAttributes().put("ManagedPolicyUserTargets", "app-user");
        r.getAttributes().put("ManagedPolicyGroupTargets", "app-group");

        provisioner.delete(r, "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("app-role", ARN);
        order.verify(iam).detachUserPolicy("app-user", ARN);
        order.verify(iam).detachGroupPolicy("app-group", ARN);
        order.verify(iam).deletePolicy(ARN);
    }

    /** A resource stored before holds its targets' IDs, which are not read: the delete goes by the names. */
    @Test
    void deleteDetachesTheStoredNamesWhateverIdsWereStored() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "app-role");
        r.getAttributes().put("ManagedPolicyUserTargets", "app-user");
        r.getAttributes().put("ManagedPolicyGroupTargets", "app-group");
        r.getAttributes().put("ManagedPolicyRoleTargetIds", "AROAOTHERROLE");
        r.getAttributes().put("ManagedPolicyUserTargetIds", "AIDAOTHERUSER");
        r.getAttributes().put("ManagedPolicyGroupTargetIds", "AGPAOTHERGROUP");

        provisioner.delete(r, "us-east-1");

        verify(iam).detachRolePolicy("app-role", ARN);
        verify(iam).detachUserPolicy("app-user", ARN);
        verify(iam).detachGroupPolicy("app-group", ARN);
        verify(iam, never()).listRoles("/");
        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
        verify(iam).deletePolicy(ARN);
    }

    @Test
    void deleteUsesExplicitLegacyUserAndGroupTargetsWithoutScanning() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyUserTargets", "legacy-user");
        r.getAttributes().put("ManagedPolicyGroupTargets", "legacy-group");

        provisioner.delete(r, "us-east-1");

        verify(iam).detachUserPolicy("legacy-user", ARN);
        verify(iam).detachGroupPolicy("legacy-group", ARN);
        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
        verify(iam).deletePolicy(ARN);
    }

    @Test
    void legacyPolicyDeletePreservesUnrecordedUserAndGroupAttachments() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        when(iam.listRoles("/")).thenReturn(List.of());
        IamUser outsideUser = mock(IamUser.class);
        when(outsideUser.getAttachedPolicyArns()).thenReturn(new ArrayList<>(List.of(ARN)));
        when(outsideUser.getUserName()).thenReturn("outside-user");
        when(iam.listUsers("/")).thenReturn(List.of(outsideUser));
        IamGroup outsideGroup = mock(IamGroup.class);
        when(outsideGroup.getAttachedPolicyArns()).thenReturn(new ArrayList<>(List.of(ARN)));
        when(outsideGroup.getGroupName()).thenReturn("outside-group");
        when(iam.listGroups("/")).thenReturn(List.of(outsideGroup));
        doThrow(new AwsException("DeleteConflict", "policy still attached", 409))
                .when(iam).deletePolicy(ARN);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));

        assertEquals("DeleteConflict", failure.getErrorCode());
        verify(iam, never()).detachUserPolicy("outside-user", ARN);
        verify(iam, never()).detachGroupPolicy("outside-group", ARN);
        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
    }

    @Test
    void emptyRecordedPrincipalTargetsDoNotScanOrDetach() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyUserTargets", "\n");
        r.getAttributes().put("ManagedPolicyGroupTargets", "\n");

        provisioner.delete(r, "us-east-1");

        verify(iam, never()).listUsers("/");
        verify(iam, never()).listGroups("/");
        verify(iam, never()).detachUserPolicy(any(), eq(ARN));
        verify(iam, never()).detachGroupPolicy(any(), eq(ARN));
        verify(iam).deletePolicy(ARN);
    }

    @Test
    void deleteToleratesAnAlreadyDetachedRole() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");
        doThrow(new AwsException("NoSuchEntity", "gone", 404))
                .when(iam).detachRolePolicy("web-role", ARN);

        assertDoesNotThrow(() -> provisioner.delete(r, "us-east-1"));
        verify(iam).deletePolicy(ARN);
    }

    @Test
    void deletePropagatesANonNotFoundDetachFailure() {
        StackResource r = resource();
        r.setPhysicalId(ARN);
        r.getAttributes().put("ManagedPolicyRoleTargets", "web-role");
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(iam).detachRolePolicy("web-role", ARN);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));
        assertEquals("AccessDenied", failure.getErrorCode());
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : node.toString();
        });
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            List<String> out = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(element -> out.add(element.asString()));
            }
            return out;
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack", priorPhysicalId);
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Policy");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }
}
