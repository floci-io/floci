package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testutil.IamInlinePolicyMock;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The IAM role CFN provisioner in isolation, with the inline {@code Policies} behavior of #1952.
 * Rollback and role-adoption paths are covered end to end through the public provision entry point
 * in {@code CloudFormationIamAttachmentProvisionerTest}.
 */
class IamRoleCfnProvisionerTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String EMPTY_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String MISSING_ARN = "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing";
    private static final String MANAGED_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private final IamService iam = mock(IamService.class);
    private final IamRoleCfnProvisioner provisioner = new IamRoleCfnProvisioner(iam);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void configureManagedPolicyLookup() {
        IamInlinePolicyMock.runVerifiedRoleChanges(iam);
        when(iam.canonicalPolicyArn(anyString())).thenAnswer(returnsFirstArg());
    }

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);

        when(engine.resolve(any())).thenAnswer(inv -> {
                JsonNode node = inv.getArgument(0);
                return node == null ? null : JsonNodes.asText(node);
        });

        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));

        // resolveStringList delegates to the real engine method; for the literal arrays these
        // tests use it just walks the array and calls resolve(...) per element, stubbed above.
        when(engine.resolveStringList(any())).thenCallRealMethod();

        when(engine.resolveJsonAttribute(any())).thenAnswer(inv -> resolvedDocument(inv.getArgument(0)));
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> resolvedDocument(inv.getArgument(0)));

        return new ProvisionContext(engine, "us-east-1", ACCOUNT_ID, "test-stack");
        }

    private static String resolvedDocument(JsonNode node) {
        if (node == null) {
            return null;
        }
        return node.isString() ? node.asString() : node.toString();
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("AppRole");
        r.setResourceType("AWS::IAM::Role");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private JsonNode props(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private IamRole stubCreate(String roleName) {
        IamRole role = new IamRole("AROA" + roleName, roleName, "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/" + roleName, EMPTY_TRUST);
        when(iam.createRole(eq(roleName), eq("/"), anyString(), any(), eq(3600), eq(Map.of()), any()))
                .thenReturn(role);
        when(iam.getRole(roleName)).thenReturn(role);
        return role;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "3599", "43201", "7200.5", "\"\"", "\"invalid\""})
    void invalidSessionDurationIsRejectedBeforeTouchingIam(String duration) {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":" + duration + "}"), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verifyNoInteractions(iam);
    }

    @ParameterizedTest
    @ValueSource(ints = {3599, 43201})
    void durationRangeUsesTheIamQueryValidationMessage(int duration) {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":" + duration + "}"), ctx()));

        String bound = duration < 3600 ? "greater than or equal to 3600" : "less than or equal to 43200";
        assertEquals("1 validation error detected: Value at 'maxSessionDuration' failed to satisfy constraint: "
                + "Member must have value " + bound, failure.getMessage());
        verifyNoInteractions(iam);
    }

    @Test
    void durationUpdateCannotChangeAnotherRoleThatTookTheSameName() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRole original = realIam.createRole("app-role", "/", EMPTY_TRUST, null, 7200, Map.of());
        realIam.deleteRole("app-role");
        IamRole replacement = realIam.createRole("app-role", "/", EMPTY_TRUST, "new owner", 21600, Map.of());

        AwsException failure = assertThrows(AwsException.class,
                () -> realIam.updateRole("app-role", "old owner", 43200, original.getRoleId()));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertNotEquals(original.getRoleId(), replacement.getRoleId());
        assertEquals(21600, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals("new owner", realIam.getRole("app-role").getDescription());
    }

    @Test
    void rollbackDoesNotChangeAReplacementRoleWithTheSameName() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy(
                "test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner realProvisioner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        realProvisioner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        String originalId = realIam.getRole("app-role").getRoleId();
        String policyArn = realIam.createPolicy("disappearing", "/", null, MANAGED_POLICY, Map.of()).getArn();
        doAnswer(invocation -> {
            realIam.deletePolicy(policyArn);
            realIam.deleteRole("app-role");
            realIam.createRole("app-role", "/", EMPTY_TRUST, "new owner", 21600, Map.of());
            return invocation.callRealMethod();
        }).when(realIam).attachRolePolicy("app-role", policyArn);

        AwsException failure = assertThrows(AwsException.class, () -> realProvisioner.provision(r,
                props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400,"
                        + "\"ManagedPolicyArns\":[\"" + policyArn + "\"]}"), ctx()));

        assertEquals("NoSuchEntity", failure.getErrorCode());
        assertTrue(failure.getSuppressed().length > 0, "Refused rollback must remain visible");
        assertNotEquals(originalId, realIam.getRole("app-role").getRoleId());
        assertEquals(21600, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals("new owner", realIam.getRole("app-role").getDescription());
    }

    @Test
    void stackRollbackRestoresDurationFromSerializedResource() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        assertEquals(14400, realIam.getRole("app-role").getMaxSessionDuration());
        ObjectMapper storageMapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        StackResource restored = storageMapper.readValue(storageMapper.writeValueAsString(r), StackResource.class);
        assertTrue(owner.rollbackUpdate(restored));
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals(originalAttributes, restored.getAttributes());
        assertFalse(owner.requiresUpdateRecovery(restored));
        assertFalse(owner.rollbackUpdate(restored));
    }

    @Test
    void stackRollbackRejectsReplacementAndKeepsRecoverySnapshot() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String policyArn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200,"
                + "\"ManagedPolicyArns\":[\"" + policyArn + "\"]}"), ctx());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        realIam.deleteRole("app-role");
        realIam.createRole("app-role", "/", EMPTY_TRUST, null, 21600, Map.of());
        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertEquals(21600, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertTrue(owner.requiresUpdateRecovery(r));
    }

    @Test
    void successfulCommitDiscardsOnlyTheCompletedDurationSnapshot() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        owner.completeUpdate(r);
        assertFalse(owner.requiresUpdateRecovery(r));
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":21600}"), ctx());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(14400, realIam.getRole("app-role").getMaxSessionDuration());
    }

    /** A snapshot stored before the update's changes were recorded cannot tell them from a later edit. */
    @Test
    void durationRestoreFromAnOlderSnapshotDoesNotClaimOtherPolicyChangesWereRolledBack() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        ObjectNode snapshot = (ObjectNode) mapper.readTree(r.getAttributes().get("__FlociRoleDurationSnapshot"));
        snapshot.remove("changes");
        r.getAttributes().put("__FlociRoleDurationSnapshot", snapshot.toString());
        realIam.putRolePolicy("app-role", "later", EMPTY_TRUST);
        assertFalse(owner.rollbackUpdate(r));
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertTrue(owner.requiresUpdateRecovery(r));
        realIam.deleteRolePolicy("app-role", "later");
        assertTrue(owner.rollbackUpdate(r));
    }

    /** One step of the rollback fails, and ContinueUpdateRollback runs it again. */
    @Test
    void retriedRollbackFinishesRestoringTheManagedPolicies() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String before = realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(before), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, managedPolicies(after), ctx());
        assertEquals(List.of(after), realIam.getRole("app-role").getAttachedPolicyArns());
        doThrow(new AwsException("ServiceFailure", "attach failed", 500))
                .doCallRealMethod().when(realIam).attachRolePolicy("app-role", before);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertEquals("attach failed", failure.getMessage());
        assertTrue(owner.requiresUpdateRecovery(r));

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(List.of(before), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(originalAttributes, r.getAttributes());
    }

    /** The update of the role itself fails, and its own undo leaves policies behind for the rollback. */
    @Test
    void rollbackRemovesThePoliciesAFailedUpdateCouldNotUndo() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doCallRealMethod().when(realIam).detachRolePolicy("app-role", added);
        doThrow(new AwsException("ServiceFailure", "delete failed", 500))
                .doCallRealMethod().when(realIam).deleteRolePolicy("app-role", "first");

        assertThrows(AwsException.class, () -> owner.provision(r, props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], "Policies": [
                  {"PolicyName": "first", "PolicyDocument": %s},
                  {"PolicyName": "second", "PolicyDocument": {"Statement": "invalid"}}]}
                """.formatted(added, MANAGED_POLICY)), ctx()));
        assertEquals(List.of(added), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(List.of("first"), realIam.listRolePolicies("app-role"));

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(List.of(), realIam.listRolePolicies("app-role"));
        assertEquals(originalAttributes, r.getAttributes());
    }

    /** Putting the large document back while the other one is still large would exceed the role's quota. */
    @Test
    void rollbackRestoresInlinePoliciesWithinTheQuota() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String large = MANAGED_POLICY.replace("\"Effect\"", "\"Sid\":\"" + "x".repeat(8_000) + "\",\"Effect\"");
        String template = "{\"RoleName\":\"app-role\",\"Policies\":["
                + "{\"PolicyName\":\"a\",\"PolicyDocument\":%s},{\"PolicyName\":\"b\",\"PolicyDocument\":%s}]}";
        StackResource r = resource();
        owner.provision(r, props(template.formatted(large, MANAGED_POLICY)), ctx());
        owner.provision(r, props(template.formatted(MANAGED_POLICY, large)), ctx());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Map.of("a", large, "b", MANAGED_POLICY), realIam.getRole("app-role").getInlinePolicies());
    }

    @Test
    void rollbackRestoresAnInlinePolicyTheFailedUpdateCouldNotPutBack() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String template = """
                {"RoleName": "app-role", "Policies": [{"PolicyName": "app", "PolicyDocument": %s}%s]}
                """;
        StackResource r = resource();
        owner.provision(r, props(template.formatted(MANAGED_POLICY, "")), ctx());
        String original = realIam.getRolePolicy("app-role", "app");
        doThrow(new AwsException("LimitExceeded", "update refused", 409)).when(realIam).putRolePolicy(eq("app-role"), eq("second"), any());
        doThrow(new AwsException("LimitExceeded", "restore refused", 409)).doCallRealMethod()
                .when(realIam).restoreRolePolicy("app-role", "app", original);
        assertThrows(AwsException.class, () -> owner.provision(r, props(template.formatted(
                MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject"),
                ", {\"PolicyName\": \"second\", \"PolicyDocument\": " + MANAGED_POLICY + "}")), ctx()));
        assertNotEquals(original, realIam.getRolePolicy("app-role", "app"));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(original, realIam.getRolePolicy("app-role", "app"));
    }

    @Test
    void rollbackDoesNotAttachAPolicyRecreatedUnderTheSameArn() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(arn), ctx());
        owner.provision(r, managedPolicies(), ctx());
        realIam.deletePolicy(arn);
        realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY.replace("s3:GetObject", "*"), Map.of());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on role app-role.", failure.getMessage());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertTrue(owner.requiresUpdateRecovery(r));
    }

    /** Someone deletes the role while its creation fails, and in one case creates another one of that name. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedCreateDoesNotDeleteARoleThatReplacedItsOwn(boolean recreated) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        StackResource r = resource();
        doAnswer(call -> {
            realIam.deleteRole("app-role");
            if (recreated) {
                realIam.createRole("app-role", "/", EMPTY_TRUST, "another", 3600, Map.of(), null);
            }
            throw new AwsException("ServiceFailure", "attach failed", 500);
        }).when(realIam).attachRolePolicy("app-role", MISSING_ARN);

        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);

        AwsException failure = assertThrows(AwsException.class,
                () -> owner.provision(r, managedPolicies(MISSING_ARN), ctx()));

        assertEquals("attach failed", failure.getMessage());
        String refusal = recreated ? "EntityAlreadyExists" : "NoSuchEntity";
        assertEquals(List.of(refusal, refusal), Arrays.stream(failure.getSuppressed())
                .map(suppressed -> ((AwsException) suppressed).getErrorCode()).toList());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        // The resource stays owned, so the stack rollback deletes it next.
        owner.delete(r, "us-east-1");
        if (recreated) {
            assertEquals("another", realIam.getRole("app-role").getDescription());
        }
    }

    /** Someone attached another policy of the same ARN after the update, which is not the update's to detach. */
    @Test
    void rollbackKeepsAPolicyRecreatedAndAttachedAfterTheUpdate() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        owner.provision(r, described("after", 14400, arn), ctx());
        reattachRecreated(realIam, "added", arn);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to detach it from role app-role.", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(arn), role.getAttachedPolicyArns());
        assertEquals("before", role.getDescription());
        assertEquals(7200, role.getMaxSessionDuration());
        assertTrue(owner.requiresUpdateRecovery(r));
    }

    /** Someone attaches the policy while the update runs, so the update finds it there and adds nothing. */
    @Test
    void rollbackKeepsAPolicyAttachedByAnotherCallerWhileTheUpdateRan() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("same", 7200), ctx());
        doAnswer(call -> {
            realIam.attachRolePolicy("app-role", arn);
            return call.callRealMethod();
        }).doCallRealMethod().when(realIam).updateRole(eq("app-role"), isNull(), eq(14400), any());
        owner.provision(r, described("same", 14400, arn), ctx());

        assertTrue(owner.rollbackUpdate(r));

        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(arn), role.getAttachedPolicyArns());
        assertEquals(7200, role.getMaxSessionDuration());
    }

    private static void reattachRecreated(IamService iam, String name, String arn) {
        iam.detachRolePolicy("app-role", arn);
        iam.deletePolicy(arn);
        iam.createPolicy(name, "/", null, MANAGED_POLICY, Map.of());
        iam.attachRolePolicy("app-role", arn);
    }

    /** A snapshot an older version stored has no ID to check, so the attached policy is detached as before. */
    @Test
    void rollbackFromASnapshotWithoutAttachedPolicyIdsDetachesThePolicy() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        owner.provision(r, managedPolicies(arn), ctx());
        ObjectNode snapshot = (ObjectNode) mapper.readTree(r.getAttributes().get("__FlociRoleDurationSnapshot"));
        assertEquals(realIam.getPolicy(arn).getPolicyId(),
                JsonNodes.asText(snapshot.path("attachedPolicyIds").path(arn)));
        snapshot.remove("attachedPolicyIds");
        r.getAttributes().put("__FlociRoleDurationSnapshot", snapshot.toString());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /** Without the boundary the update set, the recreated policy would grant more than when it was attached. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackKeepsTheBoundaryOfTheUpdateWhileARecreatedPolicyIsAttached(boolean hadBoundary) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String removed = realIam.createPolicy("removed", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String before = hadBoundary
                ? realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, limitedRole(removed, before, "old"), ctx());
        owner.provision(r, limitedRole(added, after, "new"), ctx());
        reattachRecreated(realIam, "added", added);

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        IamRole role = realIam.getRole("app-role");
        assertEquals(after, role.getPermissionsBoundaryArn());
        // What had no boundary before the update does not have to wait for one.
        assertEquals(hadBoundary ? List.of(added) : List.of(added, removed), role.getAttachedPolicyArns());
        assertEquals(hadBoundary ? List.of() : List.of("old"), realIam.listRolePolicies("app-role"));

        realIam.detachRolePolicy("app-role", added);
        assertTrue(owner.rollbackUpdate(r));
        assertRestored(realIam, before, removed);
    }

    /** The policies the boundary limited would grant more under another boundary, or under none. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackHoldsRemovedPoliciesBackUntilTheirBoundaryIsRestored(boolean replacedBoundary) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String removed = realIam.createPolicy("removed", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String before = realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String after = replacedBoundary
                ? realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        StackResource r = resource();
        owner.provision(r, limitedRole(removed, before, "old"), ctx());
        owner.provision(r, limitedRole(added, after, "new"), ctx());
        doThrow(new AwsException("ServiceFailure", "boundary refused", 500)).doCallRealMethod()
                .when(realIam).putRolePermissionsBoundary(eq("app-role"), eq(before), any());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("boundary refused", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(after, role.getPermissionsBoundaryArn());
        assertEquals(List.of(), role.getAttachedPolicyArns());
        assertEquals(List.of(), realIam.listRolePolicies("app-role"));

        assertTrue(owner.rollbackUpdate(r));
        assertRestored(realIam, before, removed);
    }

    private JsonNode limitedRole(String managedArn, String boundary, String inlineName) {
        return props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], "PermissionsBoundary": "%s", "Policies": [
                  {"PolicyName": "%s", "PolicyDocument": %s}]}
                """.formatted(managedArn, boundary == null ? "" : boundary, inlineName, MANAGED_POLICY));
    }

    private static void assertRestored(IamService iam, String boundary, String managedArn) {
        IamRole role = iam.getRole("app-role");
        assertEquals(boundary, role.getPermissionsBoundaryArn());
        assertEquals(List.of(managedArn), role.getAttachedPolicyArns());
        assertEquals(List.of("old"), iam.listRolePolicies("app-role"));
    }

    private JsonNode inlinePolicies(String name, String document) {
        return props("""
                {"RoleName": "app-role", "Policies": [{"PolicyName": "%s", "PolicyDocument": %s}]}
                """.formatted(name, document));
    }

    private JsonNode boundedRole(String boundary, String managedArn) {
        return props("""
                {"RoleName": "app-role", "PermissionsBoundary": "%s", "ManagedPolicyArns": [%s]}
                """.formatted(boundary, managedArn.isEmpty() ? "" : "\"" + managedArn + "\""));
    }

    /** Someone replaces the role and attaches the same policy to the new one, just before a write of the update. */
    @Test
    void failedUpdateLeavesARoleRecreatedUnderTheSameNameAlone() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();
        // The first two writes, of the tags and the attachment, still find the original role.
        doCallRealMethod().doCallRealMethod().doAnswer(call -> {
            realIam.detachRolePolicy("app-role", arn);
            realIam.deleteRole("app-role");
            realIam.createRole("app-role", "/", EMPTY_TRUST, null, 3600, Map.of(), null);
            realIam.attachRolePolicy("app-role", arn);
            return call.callRealMethod();
        }).doCallRealMethod().when(realIam).withVerifiedRole(eq("app-role"), eq(roleId), any());

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r, props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}]}
                """.formatted(arn, MANAGED_POLICY)), ctx()));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        IamRole recreated = realIam.getRole("app-role");
        assertNotEquals(roleId, recreated.getRoleId());
        assertEquals(List.of(arn), recreated.getAttachedPolicyArns());
        assertEquals(Map.of(), recreated.getInlinePolicies());
        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertEquals(List.of(arn), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    @Test
    void failedUpdateKeepsAPolicyRecreatedAndAttachedWhileItRan() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        doAnswer(call -> {
            reattachRecreated(realIam, "shared", arn);
            throw new AwsException("ServiceFailure", "attach failed", 500);
        }).when(realIam).attachRolePolicy("app-role", MISSING_ARN);

        AwsException failure = assertThrows(AwsException.class,
                () -> owner.provision(r, described("after", 14400, arn, MISSING_ARN), ctx()));

        assertEquals("attach failed", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(arn), role.getAttachedPolicyArns());
        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to detach it from role app-role.", failure.getSuppressed()[0].getMessage());
        assertEquals("before", role.getDescription());
        assertEquals(7200, role.getMaxSessionDuration());

        realIam.detachRolePolicy("app-role", arn);
        assertTrue(owner.rollbackUpdate(r));
    }

    /** The failed update already undid itself, so a policy attached afterwards is not its own. */
    @Test
    void rollbackKeepsAPolicyAttachedAfterTheFailedUpdateUndidItself() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        assertThrows(AwsException.class, () -> owner.provision(r, managedPolicies(arn, MISSING_ARN), ctx()));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        realIam.attachRolePolicy("app-role", arn);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of(arn), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /** The document the update wrote would grant more without the boundary the update set. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackKeepsTheBoundaryOfTheUpdateWhileAnInlinePolicyCannotBePutBack(boolean hadBoundary) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String before = hadBoundary
                ? realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String removed = realIam.createPolicy("removed", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", "PermissionsBoundary": "%s", "ManagedPolicyArns": [%s], "Policies": [
                  {"PolicyName": "a", "PolicyDocument": %s}, {"PolicyName": "b", "PolicyDocument": %s}]}
                """;
        String updated = MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject");
        StackResource r = resource();
        owner.provision(r, props(template.formatted(hadBoundary ? before : "", "\"" + removed + "\"",
                MANAGED_POLICY, MANAGED_POLICY)), ctx());
        Map<String, String> original = Map.copyOf(realIam.getRole("app-role").getInlinePolicies());
        owner.provision(r, props(template.formatted(after, "", updated, updated)), ctx());
        Map<String, String> written = Map.copyOf(realIam.getRole("app-role").getInlinePolicies());
        doThrow(new AwsException("LimitExceeded", "restore refused", 409)).doCallRealMethod()
                .when(realIam).restoreRolePolicy("app-role", "b", original.get("b"));

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("restore refused", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(after, role.getPermissionsBoundaryArn());
        assertEquals(hadBoundary ? written : Map.of("a", original.get("a"), "b", written.get("b")),
                role.getInlinePolicies());
        assertEquals(hadBoundary ? List.of() : List.of(removed), role.getAttachedPolicyArns());

        assertTrue(owner.rollbackUpdate(r));
        role = realIam.getRole("app-role");
        assertEquals(before, role.getPermissionsBoundaryArn());
        assertEquals(original, role.getInlinePolicies());
        assertEquals(List.of(removed), role.getAttachedPolicyArns());
    }

    /** As for the stack rollback, when the update fails on the role itself. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedUpdateKeepsItsBoundaryWhileAnInlinePolicyCannotBePutBack(boolean hadBoundary) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String before = hadBoundary
                ? realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", "PermissionsBoundary": "%s", "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}%s]}
                """;
        StackResource r = resource();
        owner.provision(r, props(template.formatted(hadBoundary ? before : "", MANAGED_POLICY, "")), ctx());
        String original = realIam.getRolePolicy("app-role", "app");
        doThrow(new AwsException("LimitExceeded", "update refused", 409))
                .when(realIam).putRolePolicy(eq("app-role"), eq("second"), any());
        doThrow(new AwsException("LimitExceeded", "restore refused", 409)).doCallRealMethod()
                .when(realIam).restoreRolePolicy("app-role", "app", original);

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r, props(template.formatted(
                after, MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject"),
                ", {\"PolicyName\": \"second\", \"PolicyDocument\": " + MANAGED_POLICY + "}")), ctx()));

        assertEquals("update refused", failure.getMessage());
        assertEquals("restore refused", failure.getSuppressed()[0].getMessage());
        assertEquals(after, realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertTrue(realIam.getRolePolicy("app-role", "app").contains("s3:PutObject"));

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(before, realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertEquals(original, realIam.getRolePolicy("app-role", "app"));
    }

    /** The second update adds a tag key the snapshot of the first, whose rollback was skipped, does not list. */
    @Test
    void failedUpdateAfterASkippedRollbackRemovesTheTagsItAdded() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String template = """
                {"RoleName": "app-role", "Tags": [%s], "ManagedPolicyArns": [%s]}
                """;
        StackResource r = resource();
        owner.provision(r, props(template.formatted("{\"Key\": \"team\", \"Value\": \"first\"}", "")), ctx());
        owner.provision(r, props(template.formatted("{\"Key\": \"team\", \"Value\": \"skipped\"}", "")), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r, props(template.formatted(
                "{\"Key\": \"env\", \"Value\": \"prod\"}", "\"" + MISSING_ARN + "\"")), ctx()));

        assertEquals(Map.of("team", "first"), realIam.listRoleTags("app-role"));
    }

    /** The update removes the boundary, and attaches the same policy once another caller recreated it. */
    @Test
    void rollbackDoesNotUseABoundaryRecreatedBeforeTheUpdateAttachedIt() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"PermissionsBoundary\":\"" + arn + "\"}"), ctx());
        doAnswer(call -> {
            call.callRealMethod();
            realIam.deletePolicy(arn);
            return realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of());
        }).when(realIam).deleteRolePermissionsBoundary(eq("app-role"), any());
        owner.provision(r, managedPolicies(arn), ctx());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on role app-role.", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(), role.getAttachedPolicyArns());
        assertNull(role.getPermissionsBoundaryArn());
    }

    @Test
    void rollbackDoesNotUseABoundaryRecreatedUnderTheSameArn() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("boundary", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String other = realIam.createPolicy("other", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = "{\"RoleName\":\"app-role\",\"PermissionsBoundary\":\"%s\"}";
        StackResource r = resource();
        owner.provision(r, props(template.formatted(arn)), ctx());
        owner.provision(r, props(template.formatted(other)), ctx());
        realIam.deletePolicy(arn);
        realIam.createPolicy("boundary", "/", null, MANAGED_POLICY.replace("s3:GetObject", "*"), Map.of());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on role app-role.", failure.getMessage());
        assertEquals(other, realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    /** A policy that cannot be put back must not leave the role without its boundary. */
    @Test
    void rollbackRestoresTheBoundaryWhenAPolicyIsRefused() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String boundary = realIam.createPolicy("boundary", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], "PermissionsBoundary": "%s"}
                """.formatted(arn, boundary)), ctx());
        owner.provision(r, managedPolicies(), ctx());
        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
        realIam.deletePolicy(arn);
        realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertEquals(boundary, realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    @Test
    void rollbackKeepsChangesMadeAfterTheUpdateAndUndoesTheRest() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", "ManagedPolicyArns": [%s], "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}]}
                """;
        String later = MANAGED_POLICY.replace("s3:GetObject", "s3:ListBucket");
        StackResource r = resource();
        owner.provision(r, props(template.formatted("", MANAGED_POLICY)), ctx());
        owner.provision(r, props(template.formatted("\"" + added + "\"",
                MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject"))), ctx());
        realIam.putRolePolicy("app-role", "app", later);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore the inline policy app of role app-role because it was changed after the update.",
                failure.getMessage());
        assertEquals(later, realIam.getRolePolicy("app-role", "app"));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /** The update changed only the duration, so the policies someone edits meanwhile are not its to restore. */
    @Test
    void rollbackLeavesPoliciesTheUpdateDidNotChangeAlone() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", "MaxSessionDuration": %d, "ManagedPolicyArns": ["%s"], "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}]}
                """;
        String later = MANAGED_POLICY.replace("s3:GetObject", "s3:ListBucket");
        StackResource r = resource();
        owner.provision(r, props(template.formatted(7200, arn, MANAGED_POLICY)), ctx());
        owner.provision(r, props(template.formatted(14400, arn, MANAGED_POLICY)), ctx());
        realIam.putRolePolicy("app-role", "app", later);
        realIam.detachRolePolicy("app-role", arn);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals(later, realIam.getRolePolicy("app-role", "app"));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /** Other tags took the room of the one the update removed, so IAM refuses to put it back. */
    @Test
    void rollbackDetachesThePolicyWhenATagCannotBeRestored() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("""
                {"RoleName": "app-role", "MaxSessionDuration": 7200, "Tags": [{"Key": "team", "Value": "prior"}]}
                """), ctx());
        owner.provision(r, managedPolicies(arn), ctx());
        Map<String, String> others = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            others.put("other-" + i, "value");
        }
        realIam.tagRole("app-role", others);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("LimitExceeded", failure.getErrorCode());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());

        realIam.untagRole("app-role", List.of("other-0"));
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("prior", realIam.listRoleTags("app-role").get("team"));
    }

    @Test
    void rollbackKeepsADescriptionChangedAfterTheUpdateAndUndoesTheRest() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        owner.provision(r, described("after", 14400, added), ctx());
        realIam.updateRoleDescription("app-role", "later");

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore the description of role app-role because it was changed after the update.",
                failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals("later", role.getDescription());
        assertEquals(7200, role.getMaxSessionDuration());
        assertEquals(List.of(), role.getAttachedPolicyArns());
        assertTrue(owner.requiresUpdateRecovery(r));
    }

    @Test
    void rollbackLeavesADescriptionTheUpdateDidNotChangeAlone() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, described("same", 7200), ctx());
        owner.provision(r, described("same", 14400), ctx());
        realIam.updateRoleDescription("app-role", "later");

        assertTrue(owner.rollbackUpdate(r));

        assertEquals("later", realIam.getRole("app-role").getDescription());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
    }

    /** IAM has no call that removes a description, so undoing an added one leaves it empty. */
    @Test
    void retriedRollbackAcceptsTheEmptyDescriptionTheFirstOneLeft() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described(null, 7200), ctx());
        owner.provision(r, described("added", 7200, added), ctx());
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doCallRealMethod().when(realIam).detachRolePolicy("app-role", added);

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertEquals("", realIam.getRole("app-role").getDescription());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals("", realIam.getRole("app-role").getDescription());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    @Test
    void failedUpdateOfTheRoleItselfRestoresTheDescription() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r, described("after", 14400,
                "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing"), ctx()));

        assertEquals("before", realIam.getRole("app-role").getDescription());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("before", realIam.getRole("app-role").getDescription());
    }

    /** The failed update could not put the description back, so the stack rollback does. */
    @Test
    void rollbackRestoresTheDescriptionAFailedUpdateCouldNotPutBack() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();
        doThrow(new AwsException("ServiceFailure", "restore failed", 500))
                .doCallRealMethod().when(realIam).updateRole("app-role", "before", 0, roleId);

        assertThrows(AwsException.class, () -> owner.provision(r, described("after", 7200,
                "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing"), ctx()));
        assertEquals("after", realIam.getRole("app-role").getDescription());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals("before", realIam.getRole("app-role").getDescription());
    }

    /** The snapshot of a skipped rollback stays, so the description to go back to is older than the last update. */
    @Test
    void rollbackAfterASkippedOneRestoresTheOldestDescription() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, described("first", 7200), ctx());
        owner.provision(r, described("skipped", 7200), ctx());
        assertThrows(AwsException.class, () -> owner.provision(r, described("failed", 7200,
                "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing"), ctx()));
        assertEquals("first", realIam.getRole("app-role").getDescription());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals("first", realIam.getRole("app-role").getDescription());
    }

    @Test
    void updateToAnEmptyDescriptionSetsItOnARoleWithoutOne() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, described(null, 7200), ctx());

        owner.provision(r, described("", 7200), ctx());

        assertEquals("", realIam.getRole("app-role").getDescription());
        assertTrue(owner.rollbackUpdate(r));
    }

    private JsonNode described(String description, int duration, String... managedPolicyArns) {
        ObjectNode properties = mapper.createObjectNode().put("RoleName", "app-role")
                .put("MaxSessionDuration", duration);
        if (description != null) {
            properties.put("Description", description);
        }
        properties.set("ManagedPolicyArns", mapper.valueToTree(managedPolicyArns));
        return properties;
    }

    private JsonNode managedPolicies(String... arns) {
        return mapper.valueToTree(Map.of("RoleName", "app-role", "ManagedPolicyArns", List.of(arns)));
    }

    @Test
    void inlinePoliciesArePutOnTheRoleWithResolvedDocuments() {
        stubCreate("app-role");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "RoleName": "app-role",
                  "Policies": [
                    {"PolicyName": "bucket-read",
                     "PolicyDocument": {"Version": "2012-10-17", "Statement": []}},
                    {"PolicyName": "log-write",
                     "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                  ]
                }
                """), ctx());

        assertEquals("app-role", r.getPhysicalId());
        InOrder order = inOrder(iam);
        order.verify(iam).putRolePolicy("app-role", "bucket-read", EMPTY_TRUST);
        order.verify(iam).putRolePolicy("app-role", "log-write", EMPTY_TRUST);
    }

    @Test
    void inlinePolicyPassesThroughAlreadySerializedPolicyDocumentString() {
        // Same failure mode as #2317: CDK can emit an inline PolicyDocument as an
        // already-serialized JSON string (e.g. via Fn::Join). resolveNode collapses that to a
        // TextNode whose toString() re-quotes/escapes the JSON; the policy must be stored verbatim.
        stubCreate("app-role");
        StackResource r = resource();
        String serialized = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        JsonNode props = props(String.format("""
                {
                  "RoleName": "app-role",
                  "Policies": [
                    {"PolicyName": "serialized-doc",
                     "PolicyDocument": "%s"}
                  ]
                }
                """, serialized.replace("\"", "\\\"")));

        provisioner.provision(r, props, ctx());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<String> docCaptor = ArgumentCaptor.forClass(String.class);
        verify(iam).putRolePolicy(eq("app-role"), eq("serialized-doc"), docCaptor.capture());
        assertEquals(serialized, docCaptor.getValue());
    }

    @Test
    void inlinePolicyWithoutANameFailsTheResource() {
        // PolicyName is required on AWS::IAM::Role Policies. Generating one gave the same policy a
        // fresh name on every execution, so an update accumulated copies instead of replacing it.
        stubCreate("app-role");
        StackResource r = resource();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {
                  "RoleName": "app-role",
                  "Policies": [{"PolicyDocument": {"Version": "2012-10-17", "Statement": []}}]
                }
                """), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(iam, never()).putRolePolicy(anyString(), anyString(), anyString());
        verify(iam).deleteRole("app-role", "AROAapp-role");
        assertNull(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void inlinePolicyWithoutADocumentFailsTheResource() {
        // Skipping it reached CREATE_COMPLETE without the declared policy — the same class of
        // bug as the silent drop this PR is about.
        stubCreate("app-role");
        StackResource r = resource();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RoleName": "app-role", "Policies": [{"PolicyName": "no-document"}]}
                """), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(iam, never()).putRolePolicy(anyString(), anyString(), anyString());
        // The role this attempt created is cleaned up rather than left behind.
        verify(iam).deleteRole("app-role", "AROAapp-role");
        assertNull(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void inlinePolicyFailureRemovesTheRoleAndTheEarlierInlineWrites() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        StackResource r = resource();

        assertThrows(AwsException.class, () -> new IamRoleCfnProvisioner(realIam).provision(r, props("""
                {"RoleName": "app-role", "Policies": [
                  {"PolicyName": "first", "PolicyDocument": %s},
                  {"PolicyName": "second", "PolicyDocument": {"Statement": "invalid"}}]}
                """.formatted(MANAGED_POLICY)), ctx()));

        // "first" was written by this attempt and had no prior value, so it is removed, and the
        // role goes with it. Previously both survived a CREATE_FAILED.
        verify(realIam).deleteRolePolicy("app-role", "first");
        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
        assertNull(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void updateRemovesTheInlinePoliciesAndAttachmentsTheTemplateDropped() {
        // A policy the previous execution wrote and the new template no longer declares used to
        // stay on the role while the stack still reported UPDATE_COMPLETE.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getInlinePolicies().put("keep,policy", EMPTY_TRUST);
        existing.getInlinePolicies().put("drop,policy", EMPTY_TRUST);
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Keep");
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Drop");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        r.getAttributes().put("__FlociInlinePolicyNames", "keep,policy\ndrop,policy");
        r.getAttributes().put("__FlociManagedPolicyArns",
                "arn:aws:iam::aws:policy/Keep\narn:aws:iam::aws:policy/Drop");

        provisioner.provision(r, props("""
                {
                  "RoleName": "app-role",
                  "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Keep"],
                  "Policies": [
                    {"PolicyName": "keep,policy", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                  ]
                }
                """), ctx());

        verify(iam).deleteRolePolicy("app-role", "drop,policy");
        verify(iam).detachRolePolicy("app-role", "arn:aws:iam::aws:policy/Drop");
        verify(iam, never()).deleteRolePolicy("app-role", "keep,policy");
        verify(iam, never()).detachRolePolicy("app-role", "arn:aws:iam::aws:policy/Keep");
        assertEquals("keep,policy", r.getAttributes().get("__FlociInlinePolicyNames"));
    }

    @Test
    void updateToleratesATrackedPolicyThatIsAlreadyGone() {
        // Removed out of band between executions. deleteRolePolicy and detachRolePolicy both raise
        // NoSuchEntity on an absent target, which would fail an update whose desired end state,
        // the policy not being on the role, already holds.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        r.getAttributes().put("__FlociInlinePolicyNames", "gone");
        r.getAttributes().put("__FlociManagedPolicyArns", "arn:aws:iam::aws:policy/Gone");

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "Policies": []}
                """), ctx());

        verify(iam, never()).deleteRolePolicy(anyString(), anyString());
        verify(iam, never()).detachRolePolicy(anyString(), anyString());
        assertNull(r.getAttributes().get("__FlociInlinePolicyNames"));
    }

    @Test
    void updateLeavesInlinePoliciesTheStackNeverWroteAlone() {
        // Only names a previous execution recorded are removed, so a policy added out of band
        // survives an update that does not declare it.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getInlinePolicies().put("added-out-of-band", EMPTY_TRUST);
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "Policies": []}
                """), ctx());

        verify(iam, never()).deleteRolePolicy(anyString(), anyString());
    }

    @Test
    void failedPolicyRenameRestoresOriginalPoliciesWithinQuota() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner realProvisioner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        String policy = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"*\",\"Sid\":\"" + "x".repeat(6_000) + "\"}]}";
        JsonNode original = mapper.readTree("{\"RoleName\":\"app-role\",\"Policies\":["
                + "{\"PolicyName\":\"old\",\"PolicyDocument\":" + policy + "}]}");
        realProvisioner.provision(r, original, ctx());
        JsonNode replacement = mapper.readTree("{\"RoleName\":\"app-role\",\"Policies\":["
                + "{\"PolicyName\":\"new\",\"PolicyDocument\":" + policy + "},"
                + "{\"PolicyName\":\"overflow\",\"PolicyDocument\":" + policy + "}]}");

        AwsException failure = assertThrows(AwsException.class,
                () -> realProvisioner.provision(r, replacement, ctx()));

        assertEquals("LimitExceeded", failure.getErrorCode());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(Map.of("old", policy), realIam.getRole("app-role").getInlinePolicies());
    }

    @Test
    void failedUpdateRestoresTheInlinePolicyItAlreadyOverwrote() {
        // An update that adopts an existing role must not keep the permissions a half-applied
        // attempt granted, and must not delete a role it did not create.
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, inlinePolicies("first", MANAGED_POLICY), ctx());
        String prior = realIam.getRolePolicy("app-role", "first");

        assertThrows(AwsException.class, () -> owner.provision(r, props("""
                {"RoleName": "app-role", "Policies": [
                  {"PolicyName": "first", "PolicyDocument": %s},
                  {"PolicyName": "second", "PolicyDocument": {"Statement": "invalid"}}]}
                """.formatted(MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject"))), ctx()));

        // The restore goes through the seam that does not re-read the document: putting back
        // what the store already held is not a new write.
        verify(realIam).restoreRolePolicy("app-role", "first", prior);
        assertEquals(Map.of("first", prior), realIam.getRole("app-role").getInlinePolicies());
        verify(realIam, never()).deleteRole(anyString(), any());
    }

    private static final String BOUNDARY_OLD = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-old";
    private static final String BOUNDARY_NEW = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-new";

    /** A role this stack already owns, so provision() takes the adoption (update) path. */
    private StackResource adoptExistingRole(String currentBoundary) {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.setPermissionsBoundaryArn(currentBoundary);
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);
        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        return r;
    }

    @Test
    void createPassesThePermissionsBoundaryToTheRole() {
        StackResource r = resource();
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of()),
                eq(BOUNDARY_NEW))).thenReturn(new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST));

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), ctx());

        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", r.getAttributes().get("Arn"));
    }

    @Test
    void createPassesTheTemplateTagsToTheRole() {
        StackResource r = resource();
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600),
                eq(Map.of("team", "payments")), any())).thenReturn(new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST));

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "Tags": [{"Key": "team", "Value": "payments"}]}
                """), ctx());

        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", r.getAttributes().get("Arn"));
        assertEquals("[\"team\"]", r.getAttributes().get("__FlociRoleTagKeys"));
    }

    @Test
    void aTagTheTagRoleShapeRefusesFailsTheResourceBeforeTheRoleExists() {
        // CreateRole fails the whole request when one tag is invalid, so the check runs before
        // anything is created rather than after the role exists.
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("""
                {"RoleName": "app-role",
                 "Tags": [{"Key": "team", "Value": "payments"}, {"Key": "bad!key", "Value": "v"}]}
                """), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verifyNoInteractions(iam);
    }

    @Test
    void moreTagsThanTheTagRoleShapeAllowsFailTheResourceBeforeTheRoleExists() {
        StringBuilder tags = new StringBuilder("[");
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                tags.append(',');
            }
            tags.append("{\"Key\":\"key-").append(i).append("\",\"Value\":\"v\"}");
        }
        tags.append(']');

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\": \"app-role\", \"Tags\":" + tags + "}"), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verifyNoInteractions(iam);
    }

    @Test
    void updateDrivesTheTagsToWhatTheTemplateDeclares() {
        // Tags is a no-interruption update: the template's set is applied, a key the template
        // dropped is taken off the role, and a tag added out of band stays.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("team", "old-value");
        existing.getTags().put("drop", "goes");
        existing.getTags().put("extra", "mine");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600),
                eq(Map.of("team", "payments", "keep", "stays")), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        r.getAttributes().put("__FlociRoleTagKeys", "[\"team\",\"drop\"]");

        provisioner.provision(r, props("""
                {"RoleName": "app-role",
                 "Tags": [{"Key": "team", "Value": "payments"}, {"Key": "keep", "Value": "stays"}]}
                """), ctx());

        verify(iam).untagRole("app-role", List.of("drop"));
        verify(iam, never()).untagRole("app-role", List.of("extra"));
        verify(iam).tagRole("app-role", Map.of("team", "payments", "keep", "stays"));
        assertEquals("[\"team\",\"keep\"]", r.getAttributes().get("__FlociRoleTagKeys"));
    }

    @Test
    void updateLeavesTagsTheStackNeverWroteAlone() {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("extra", "mine");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        provisioner.provision(r, props("""
                {"RoleName": "app-role"}
                """), ctx());

        verify(iam, never()).untagRole(anyString(), anyList());
        verify(iam, never()).tagRole(anyString(), anyMap());
    }

    @Test
    void failedUpdateRestoresThePriorTags() {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("team", "prior");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of("team", "new")), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iam).attachRolePolicy("app-role", "arn:aws:iam::aws:policy/Missing");

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RoleName": "app-role", "Tags": [{"Key": "team", "Value": "new"}],
                 "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Missing"]}
                """), ctx()));

        InOrder order = inOrder(iam);
        order.verify(iam).tagRole("app-role", Map.of("team", "new"));
        order.verify(iam).tagRole("app-role", Map.of("team", "prior"));
        verify(iam, never()).untagRole(anyString(), anyList());
        verify(iam, never()).deleteRole(anyString(), any());
    }

    @Test
    void failedUpdateReconcilesOffTheKeysThisUpdateAdded() {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("team", "prior");
        existing.getTags().put("out-of-band", "theirs");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600),
                eq(Map.of("team", "new", "env", "prod")), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iam).attachRolePolicy("app-role", "arn:aws:iam::aws:policy/Missing");

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RoleName": "app-role", "Tags": [{"Key": "team", "Value": "new"},
                 {"Key": "env", "Value": "prod"}],
                 "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Missing"]}
                """), ctx()));

        verify(iam).untagRole("app-role", List.of("env"));
        verify(iam).tagRole("app-role", Map.of("team", "prior"));
        verify(iam, never()).untagRole("app-role", List.of("out-of-band"));
    }

    @Test
    void stackRollbackRestoresThePriorTags() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(
                "{\"RoleName\":\"app-role\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"prior\"}]}"), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"new\"},"
                + "{\"Key\":\"env\",\"Value\":\"prod\"}]}"), ctx());
        assertEquals(Map.of("team", "new", "env", "prod"), realIam.listRoleTags("app-role"));

        ObjectMapper storageMapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        StackResource restored = storageMapper.readValue(storageMapper.writeValueAsString(r), StackResource.class);
        assertTrue(owner.rollbackUpdate(restored));
        assertEquals(Map.of("team", "prior"), realIam.listRoleTags("app-role"));
        assertEquals(originalAttributes, restored.getAttributes());
        assertFalse(owner.rollbackUpdate(restored));
    }

    @Test
    void updateAppliesAChangedPermissionsBoundary() {
        StackResource r = adoptExistingRole(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), ctx());

        verify(iam).putRolePermissionsBoundary("app-role", BOUNDARY_NEW, "AROAapp-role");
        verify(iam, never()).deleteRolePermissionsBoundary(anyString(), any());
    }

    @Test
    void updateRemovesAPermissionsBoundaryTheTemplateDropped() {
        StackResource r = adoptExistingRole(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"RoleName": "app-role"}
                """), ctx());

        verify(iam).deleteRolePermissionsBoundary("app-role", "AROAapp-role");
    }

    @Test
    void updateLeavesAnUnchangedOrAbsentPermissionsBoundaryAlone() {
        // deleteRolePermissionsBoundary raises NoSuchEntity on a role without one.
        StackResource r = adoptExistingRole(null);

        provisioner.provision(r, props("""
                {"RoleName": "app-role"}
                """), ctx());

        verify(iam, never()).deleteRolePermissionsBoundary(anyString(), any());
        verify(iam, never()).putRolePermissionsBoundary(anyString(), anyString(), any());
    }

    // {"Fn::If": [cond, arn, {"Ref": "AWS::NoValue"}]} resolves to "" (CDK bootstrap's
    // CloudFormationExecutionRole), which must mean "no boundary", not a policy named "".
    @Test
    void createTreatsABlankPermissionsBoundaryAsAbsent() {
        stubCreate("app-role");

        provisioner.provision(resource(), props("""
                {"RoleName": "app-role", "PermissionsBoundary": ""}
                """), ctx());

        verify(iam).createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), eq(Map.of()), isNull());
    }

    @Test
    void updateTreatsABlankPermissionsBoundaryAsDropped() {
        StackResource r = adoptExistingRole(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "PermissionsBoundary": ""}
                """), ctx());

        verify(iam).deleteRolePermissionsBoundary("app-role", "AROAapp-role");
        verify(iam, never()).putRolePermissionsBoundary(anyString(), anyString(), any());
    }

    @Test
    void failedUpdateRestoresThePriorPermissionsBoundary() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String before = realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, boundedRole(before, ""), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();

        assertThrows(AwsException.class, () -> owner.provision(r, boundedRole(after, MISSING_ARN), ctx()));

        InOrder order = inOrder(realIam);
        order.verify(realIam).putRolePermissionsBoundary("app-role", after, roleId);
        order.verify(realIam).putRolePermissionsBoundary("app-role", before, roleId);
        assertEquals(before, realIam.getRole("app-role").getPermissionsBoundaryArn());
        verify(realIam, never()).deleteRole(anyString(), any());
    }

    @Test
    void failedUpdateRemovesTheBoundaryItAddedOnlyFromTheAdoptedRole() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();

        assertThrows(AwsException.class, () -> owner.provision(r, boundedRole(after, MISSING_ARN), ctx()));

        // The ID makes IamService refuse the delete if the name now belongs to a replacement role.
        verify(realIam).deleteRolePermissionsBoundary("app-role", roleId);
        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    @Test
    void inlinePolicyFailureFailsTheResourceInsteadOfDroppingThePolicy() {
        stubCreate("app-role");
        doThrow(new AwsException("MalformedPolicyDocument", "bad policy", 400))
                .when(iam).putRolePolicy(eq("app-role"), eq("broken"), anyString());

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {
                  "RoleName": "app-role",
                  "Policies": [{"PolicyName": "broken",
                                "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}]
                }
                """), ctx()));

        assertEquals("MalformedPolicyDocument", failure.getErrorCode());
    }

    @Test
    void deleteRemovesAttachedAndInlinePoliciesBeforeTheRole() {
        IamRole role = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        role.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/ReadOnlyAccess");
        role.getInlinePolicies().put("bucket-read", EMPTY_TRUST);
        when(iam.getRole("app-role")).thenReturn(role);

        provisioner.delete("AWS::IAM::Role", "app-role", "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("app-role", "arn:aws:iam::aws:policy/ReadOnlyAccess");
        order.verify(iam).deleteRolePolicy("app-role", "bucket-read");
        order.verify(iam).deleteRole("app-role", null);
    }

    /**
     * A role an instance profile still holds refuses the delete, and that refusal reaches the
     * stack rather than being swallowed: AWS answers the same way, and taking a role out of a
     * profile this stack may not own is not the provisioner's to do. It is asked before anything
     * is cleared, so the role that stays keeps the policies it had rather than being emptied by a
     * delete that could not finish.
     */
    @Test
    void deleteLetsAnInstanceProfileConflictReachTheStackWithNothingCleared() {
        IamRole role = new IamRole("AROAheld-role", "held-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/held-role", EMPTY_TRUST);
        role.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/ReadOnlyAccess");
        role.getInlinePolicies().put("bucket-read", EMPTY_TRUST);
        when(iam.getRole("held-role")).thenReturn(role);
        doThrow(new AwsException("DeleteConflict",
                "Cannot delete entity, must remove roles from instance profile first.", 409))
                .when(iam).requireNotHeldByAnInstanceProfile("held-role");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::IAM::Role", "held-role", "us-east-1"));

        assertEquals("DeleteConflict", refused.getErrorCode());
        verify(iam, never()).detachRolePolicy(anyString(), anyString());
        verify(iam, never()).deleteRolePolicy(anyString(), anyString());
        verify(iam, never()).deleteRole(anyString(), any());
    }

    @Test
    void deleteTreatsAnAlreadyMissingRoleAsDeleted() {
        when(iam.getRole("gone-role")).thenThrow(new AwsException("NoSuchEntity", "gone", 404));

        provisioner.delete("AWS::IAM::Role", "gone-role", "us-east-1");

        verify(iam, never()).deleteRole(eq("gone-role"), any());
    }

    @Test
    void deleteRemovesTheRoleWithTheRecordedIdAndItsPolicies() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(arn), ctx());
        realIam.putRolePolicy("app-role", "inline", MANAGED_POLICY);

        owner.delete(r, "us-east-1");

        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
        assertEquals(0, realIam.getPolicy(arn).getAttachmentCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deleteLeavesARoleRecreatedUnderTheSameNameAlone(boolean heldByAnInstanceProfile) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        recreateWithPolicies(realIam);
        if (heldByAnInstanceProfile) {
            realIam.createInstanceProfile("theirs", "/");
            realIam.addRoleToInstanceProfile("theirs", "app-role");
        }

        owner.delete(r, "us-east-1");

        assertRecreatedRoleIsUntouched(realIam);
    }

    /** Someone replaces the role between the look at whether it is there and the delete. */
    @Test
    void deleteLeavesARoleRecreatedWhileItRunsAlone() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        doAnswer(call -> {
            Object found = call.callRealMethod();
            doCallRealMethod().when(realIam).getRole("app-role");
            recreateWithPolicies(realIam);
            return found;
        }).when(realIam).getRole("app-role");

        owner.delete(r, "us-east-1");

        assertRecreatedRoleIsUntouched(realIam);
    }

    /** A stored resource without a role ID has nothing to compare, so its delete goes by name. */
    @ParameterizedTest
    @NullAndEmptySource
    void deleteWithoutARecordedRoleIdGoesByName(String recordedId) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        realIam.createRole("app-role", "/", EMPTY_TRUST, null, 3600, Map.of(), null);
        realIam.putRolePolicy("app-role", "inline", MANAGED_POLICY);
        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", recordedId);

        new IamRoleCfnProvisioner(realIam).delete(r, "us-east-1");

        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
    }

    /** Cloud Control deletes have no logical ID. DeleteResource must not succeed with the named role still there. */
    @Test
    void cloudControlDeletesTheRoleItsCallerNames() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        recreateWithPolicies(realIam);
        r.setLogicalId(null);

        owner.delete(r, "us-east-1");

        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
    }

    private static void recreateWithPolicies(IamService iam) {
        iam.deleteRole("app-role");
        iam.createRole("app-role", "/", EMPTY_TRUST, "another", 3600, Map.of(), null);
        String arn = iam.createPolicy("theirs", "/", null, MANAGED_POLICY, Map.of()).getArn();
        iam.attachRolePolicy("app-role", arn);
        iam.putRolePolicy("app-role", "theirs", MANAGED_POLICY);
    }

    private static void assertRecreatedRoleIsUntouched(IamService iam) {
        IamRole role = iam.getRole("app-role");
        assertEquals("another", role.getDescription());
        assertEquals(List.of(iam.listPolicies("Local", "/").getFirst().getArn()), role.getAttachedPolicyArns());
        assertEquals(Map.of("theirs", MANAGED_POLICY), role.getInlinePolicies());
    }

    @Test
    void deletePropagatesUnexpectedLookupFailures() {
        when(iam.getRole("denied-role")).thenThrow(new AwsException("AccessDenied", "denied", 403));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::IAM::Role", "denied-role", "us-east-1"));

        assertEquals("AccessDenied", failure.getErrorCode());
        verify(iam, never()).deleteRole(eq("denied-role"), any());
    }
@Test
void assumeRolePolicyIntrinsicsAreResolved() {
    stubCreate("app-role");
    StackResource r = resource();

    CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);

    when(engine.resolve(any())).thenAnswer(inv -> {
        JsonNode node = inv.getArgument(0);
        return node == null ? null : JsonNodes.asText(node);
    });

    JsonNode assumeRolePolicy = props("""
        {
          "Version": "2012-10-17",
          "Statement": [{
            "Effect": "Allow",
            "Principal": {
              "AWS": {
                "Fn::Sub": "arn:aws:iam::${AWS::AccountId}:root"
              }
            },
            "Action": "sts:AssumeRole"
          }]
        }
        """);

    when(engine.resolveJsonAttributeStrict(any())).thenReturn(
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT_ID + ":root\"},"
            + "\"Action\":\"sts:AssumeRole\"}]}"
    );

    ProvisionContext ctx = new ProvisionContext(
            engine,
            "us-east-1",
            ACCOUNT_ID,
            "test-stack"
    );

    JsonNode roleProps = props("""
        {
          "RoleName": "app-role",
          "AssumeRolePolicyDocument": {
            "Version": "2012-10-17",
            "Statement": [{
              "Effect": "Allow",
              "Principal": {
                "AWS": {
                  "Fn::Sub": "arn:aws:iam::${AWS::AccountId}:root"
                }
              },
              "Action": "sts:AssumeRole"
            }]
          }
        }
        """);

    provisioner.provision(r, roleProps, ctx);

    ArgumentCaptor<String> docCaptor = ArgumentCaptor.forClass(String.class);

    verify(iam).createRole(
            eq("app-role"),
            eq("/"),
            docCaptor.capture(),
            any(),
            eq(3600),
            eq(Map.of()),
            any()
    );

    String storedDoc = docCaptor.getValue();

    assertFalse(storedDoc.contains("Fn::Sub"));
    assertFalse(storedDoc.contains("\"Ref\""));
    assertTrue(storedDoc.contains(
            "arn:aws:iam::" + ACCOUNT_ID + ":root"
    ));
}

}
