package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.testutil.IamInlinePolicyMock;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@code AWS::IAM::Policy} (an inline policy) in isolation: it embeds the document into each
 * declared role, user and group, Ref is the policy name with no ARN, an update reuses the name and
 * detaches principals no longer listed, and delete removes the policy from every recorded target.
 */
class IamPolicyCfnProvisionerTest {

    private static final String TYPE = "AWS::IAM::Policy";

    private final IamService iam = mock(IamService.class);
    private final IamPolicyCfnProvisioner provisioner = new IamPolicyCfnProvisioner(iam);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void configureInlinePolicyChanges() {
        IamInlinePolicyMock.configure(iam);
    }

    @Test
    void embedsThePolicyIntoEachPrincipalAndRefIsTheName() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"], "Users": ["ci-user"]}
                """), ctx(null));

        assertEquals("app-policy", r.getPhysicalId());
        verify(iam).putRolePolicy(eq("web-role"), eq("app-policy"), any());
        verify(iam).putUserPolicy(eq("ci-user"), eq("app-policy"), any());
        assertEquals("web-role", r.getAttributes().get("InlineRoleTargets"));
        assertEquals("ci-user", r.getAttributes().get("InlineUserTargets"));
        // Inline policies have no ARN.
        assertEquals(null, r.getAttributes().get("Arn"));
    }

    @Test
    void missingPolicyNameOnCreateIsRejected() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx(null)));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void aPolicyThatNamesNoPrincipalIsRejected() throws Exception {
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"PolicyName": "app-policy",
                 "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                """), ctx(null)));
        assertEquals("ValidationError", e.getErrorCode());
    }

    @Test
    void updateReusesTheNameAndDetachesAPrincipalNoLongerListed() throws Exception {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role\nold-role");

        provisioner.provision(r, props("""
                {"PolicyDocument": {"Version": "2012-10-17", "Statement": []},
                 "Roles": ["web-role"]}
                """), ctx("app-policy"));

        assertEquals("app-policy", r.getPhysicalId());
        verify(iam).putRolePolicy(eq("web-role"), eq("app-policy"), any());
        // old-role dropped from the template, so its inline copy is deleted.
        verify(iam).deleteRolePolicy("old-role", "app-policy");
        verify(iam, never()).deleteRolePolicy("web-role", "app-policy");
    }

    @Test
    void deleteRemovesThePolicyFromEveryRecordedTarget() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        r.getAttributes().put("InlineUserTargets", "ci-user");
        r.getAttributes().put("InlineGroupTargets", "");

        provisioner.delete(r, "us-east-1");

        verify(iam).deleteRolePolicy("web-role", "app-policy");
        verify(iam).deleteUserPolicy("ci-user", "app-policy");
    }

    @Test
    void deleteToleratesAPrincipalAlreadyGone() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        doThrow(new AwsException("NoSuchEntity", "gone", 404))
                .when(iam).deleteRolePolicy("web-role", "app-policy");

        assertDoesNotThrow(() -> provisioner.delete(r, "us-east-1"));
    }

    @Test
    void deletePropagatesANonNotFoundFailure() {
        StackResource r = resource();
        r.setPhysicalId("app-policy");
        r.getAttributes().put("InlineRoleTargets", "web-role");
        doThrow(new AwsException("AccessDenied", "nope", 403))
                .when(iam).deleteRolePolicy("web-role", "app-policy");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete(r, "us-east-1"));
        assertEquals("AccessDenied", failure.getErrorCode());
    }

    /** One put of the rollback fails, and ContinueUpdateRollback runs the rollback again. */
    @Test
    void retriedRollbackFinishesRestoringThePolicies() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx(null));
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        String original = realIam.getRolePolicy("first", "app");
        owner.provision(r, props(policy("renamed", "s3:*", "first", "third")), ctx("app"));
        doThrow(new AwsException("ServiceFailure", "put failed", 500))
                .doCallRealMethod().when(realIam).undoInlinePolicyChange(eq("Role"), eq("second"), eq("app"), any());

        assertEquals("put failed", assertThrows(AwsException.class, () -> owner.rollbackUpdate(r)).getMessage());
        assertEquals(Map.of(), realIam.getRole("third").getInlinePolicies());
        assertEquals("app", r.getPhysicalId());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Map.of("app", original), realIam.getRole("first").getInlinePolicies());
        assertEquals(Map.of("app", original), realIam.getRole("second").getInlinePolicies());
        assertEquals(originalAttributes, r.getAttributes());
    }

    /** The update of the policy itself fails and so does its undo, which the retry then makes. */
    @Test
    void retriedRollbackUndoesAnUpdateThatFailedPartway() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource previous = resource();
        owner.provision(previous, props(policy("app", "s3:GetObject", "first")), ctx(null));
        String original = realIam.getRolePolicy("first", "app");
        Map<String, String> originalAttributes = new HashMap<>(previous.getAttributes());
        StackResource attempted = resource();
        attempted.setPhysicalId("app");
        attempted.getAttributes().putAll(originalAttributes);
        doAnswer(call -> {
            InlinePolicyChange change = (InlinePolicyChange) call.callRealMethod();
            return new InlinePolicyChange(change.previousDocument(), change.previousSize(), () -> {
                throw new AwsException("ServiceFailure", "undo failed", 500);
            });
        }).when(realIam).putRolePolicyWithRollback(eq("first"), eq("app"), any());

        assertThrows(AwsException.class, () -> owner.provision(attempted,
                props(policy("app", "s3:*", "first", "missing")), ctx("app")));
        owner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertTrue(owner.rollbackUpdate(previous));
        assertEquals(original, realIam.getRolePolicy("first", "app"));
        assertEquals(originalAttributes, previous.getAttributes());
    }

    /** The same document written by someone else is theirs: the undo refuses it, and so does every retry. */
    @Test
    void retriedRollbackKeepsAPolicyItsFirstUndoRefused() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource previous = resource();
        owner.provision(previous, props(policy("app", "s3:GetObject", "first")), ctx(null));
        StackResource attempted = resource();
        attempted.setPhysicalId("app");
        attempted.getAttributes().putAll(previous.getAttributes());
        doAnswer(call -> {
            realIam.putRolePolicy("first", "app", realIam.getRolePolicy("first", "app"));
            throw new AwsException("ServiceFailure", "put failed", 500);
        }).when(realIam).putRolePolicyWithRollback(eq("second"), eq("app"), any());

        assertThrows(AwsException.class, () -> owner.provision(attempted,
                props(policy("app", "s3:*", "first", "second")), ctx("app")));
        String written = realIam.getRolePolicy("first", "app");
        owner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertEquals("ConcurrentModification",
                assertThrows(AwsException.class, () -> owner.rollbackUpdate(previous)).getErrorCode());
        assertEquals(written, realIam.getRolePolicy("first", "app"));
    }

    @Test
    void rollbackToleratesARoleDeletedAfterTheUpdateAddedThePolicy() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx("app"));
        realIam.deleteRolePolicy("second", "app");
        realIam.deleteRole("second");

        assertTrue(owner.rollbackUpdate(r));

        assertEquals("first", r.getAttributes().get("InlineRoleTargets"));
    }

    /** The rollback goes to the role the name names, as AWS's handlers name a policy's roles by RoleName. */
    @Test
    void rollbackGivesThePolicyBackToTheRoleTheNameNamesNow() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "second")), ctx("app"));
        realIam.deleteRole("first");
        createRole(realIam, "first");

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Set.of("app"), realIam.getRole("first").getInlinePolicies().keySet());
        assertEquals(Map.of(), realIam.getRole("second").getInlinePolicies());
    }

    /** A policy written since the update on the role recreated under the name is kept, as on any role. */
    @Test
    void rollbackKeepsAPolicyWrittenOnTheRoleRecreatedUnderTheName() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx("app"));
        realIam.deleteRolePolicy("second", "app");
        realIam.deleteRole("second");
        createRole(realIam, "second");
        realIam.putRolePolicy("second", "app", EMPTY_POLICY_DOCUMENT);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("second", "app"));
    }

    /** Policies written since the update are kept, and refusing them does not keep the other roles from theirs. */
    @Test
    void refusedPoliciesDoNotStopTheRollbackOfTheOthers() throws Exception {
        IamService realIam = realIam();
        createRole(realIam, "fourth");
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx(null));
        String original = realIam.getRolePolicy("second", "app");
        owner.provision(r, props(policy("app", "s3:*", "first", "second", "third", "fourth")), ctx("app"));
        realIam.putRolePolicy("first", "app", EMPTY_POLICY_DOCUMENT);
        realIam.putRolePolicy("third", "app", EMPTY_POLICY_DOCUMENT);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("first", "app"));
        assertEquals(original, realIam.getRolePolicy("second", "app"));
        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("third", "app"));
        assertEquals(Map.of(), realIam.getRole("fourth").getInlinePolicies());

        realIam.putRolePolicy("first", "app", original);
        realIam.deleteRolePolicy("third", "app");
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("first\nsecond", r.getAttributes().get("InlineRoleTargets"));
    }

    @Test
    void rollbackKeepsALaterWriteToAPolicyTheUpdateDidNotChange() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:GetObject", "first", "second")), ctx("app"));
        realIam.putRolePolicy("first", "app", EMPTY_POLICY_DOCUMENT);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(EMPTY_POLICY_DOCUMENT, realIam.getRolePolicy("first", "app"));
        assertEquals(Map.of(), realIam.getRole("second").getInlinePolicies());
    }

    /** A rename over a policy from outside the stack: both documents fit only once the new one is undone. */
    @Test
    void rollbackRestoresARenamedPolicyWithinTheQuota() throws Exception {
        IamService realIam = realIam();
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam);
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:" + "a".repeat(9_000), "first")), ctx(null));
        realIam.putRolePolicy("first", "taken", EMPTY_POLICY_DOCUMENT);
        Map<String, String> original = Map.copyOf(realIam.getRole("first").getInlinePolicies());
        owner.provision(r, props(policy("taken", "s3:" + "b".repeat(9_000), "first")), ctx("app"));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(original, realIam.getRole("first").getInlinePolicies());
    }

    /** The document an update replaced must not stay on the resource once the update commits. */
    @Test
    void committedUpdateDropsTheSnapshot() throws Exception {
        IamPolicyCfnProvisioner owner = new IamPolicyCfnProvisioner(realIam());
        StackResource r = resource();
        owner.provision(r, props(policy("app", "s3:GetObject", "first")), ctx(null));
        owner.provision(r, props(policy("app", "s3:*", "first")), ctx("app"));

        owner.completeUpdate(r);

        assertFalse(r.getAttributes().containsKey(CfnRollback.INLINE_POLICY_UPDATE_SNAPSHOT_ATTR));
        assertFalse(owner.rollbackUpdate(r));
    }

    private static IamService realIam() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user",
                EMPTY_POLICY_DOCUMENT));
        List.of("first", "second", "third").forEach(name -> createRole(realIam, name));
        return realIam;
    }

    private static void createRole(IamService service, String name) {
        service.createRole(name, "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
    }

    private static String policy(String name, String action, String... roles) {
        return """
                {"PolicyName": "%s", "Roles": ["%s"], "PolicyDocument": {"Version": "2012-10-17",
                 "Statement": [{"Effect": "Allow", "Action": "%s", "Resource": "*"}]}}"""
                .formatted(name, String.join("\", \"", roles), action);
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
