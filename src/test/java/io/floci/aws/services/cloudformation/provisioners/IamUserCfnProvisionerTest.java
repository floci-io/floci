package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.testutil.IamInlinePolicyMock;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.RecreatedIamUser;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.stubbing.Stubber;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IamUserCfnProvisionerTest {

    private static final String ACCOUNT_ID = "000000000000";

    private final IamService iam = mock(IamService.class);
    private final IamUserCfnProvisioner provisioner = new IamUserCfnProvisioner(iam);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void configureInlinePolicyChanges() {
        IamInlinePolicyMock.configure(iam);
        when(iam.canonicalPolicyArn(anyString())).thenAnswer(returnsFirstArg());
        when(iam.getGroup(anyString())).thenAnswer(call -> new IamGroup("AGPA" + call.getArgument(0),
                call.getArgument(0), "/", "arn"));
        when(iam.withVerifiedUser(any(), any(), any())).thenAnswer(call ->
                call.<Function<IamUser, Object>>getArgument(2).apply(iam.getUser(call.getArgument(0))));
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

        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node != null && node.isString() ? node.asString() : node.toString();
        });

        return new ProvisionContext(engine, "us-east-1", ACCOUNT_ID, "test-stack");
    }

    private ProvisionContext updateCtx(String priorPhysicalId) {
        ProvisionContext base = ctx();
        return new ProvisionContext(base.engine(), base.region(), base.accountId(), base.stackName(), priorPhysicalId);
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("AppUser");
        r.setResourceType("AWS::IAM::User");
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

    private IamUser stubCreate(String userName, String path) {
        IamUser user = new IamUser("AIDA" + userName, userName, path,
                "arn:aws:iam::" + ACCOUNT_ID + ":user" + path + userName);
        when(iam.createUser(eq(userName), eq(path), any())).thenReturn(user);
        when(iam.getUser(userName)).thenReturn(user);
        return user;
    }

    @Test
    void declaresIamUserResourceType() {
        assertEquals(Set.of("AWS::IAM::User"), provisioner.resourceTypes());
    }

    @Test
    void provisionCreatesUserWithExplicitUserNameAndDefaultPath() {
        stubCreate("custom-user", "/");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "UserName": "custom-user"
                }
                """), ctx());

        assertEquals("custom-user", r.getPhysicalId());
        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":user/custom-user", r.getAttributes().get("Arn"));
        verify(iam).createUser("custom-user", "/", null);
    }

    @Test
    void provisionCreatesUserWithCustomPath() {
        stubCreate("custom-user", "/engineering/");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "UserName": "custom-user",
                  "Path": "/engineering/"
                }
                """), ctx());

        assertEquals("custom-user", r.getPhysicalId());
        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":user/engineering/custom-user", r.getAttributes().get("Arn"));
        verify(iam).createUser("custom-user", "/engineering/", null);
    }

    @Test
    void provisionGeneratesPhysicalNameWhenUserNameIsOmitted() {
        when(iam.createUser(any(), eq("/"), any())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            return new IamUser("AIDA" + name, name, "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/" + name);
        });
        StackResource r = resource();

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertNotNull(r.getPhysicalId());
        assertTrue(r.getPhysicalId().contains("test-stack"));
        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":user/" + r.getPhysicalId(), r.getAttributes().get("Arn"));
    }

    @Test
    void provisionAttachesManagedPoliciesAndInlinePoliciesAndGroups() {
        IamUser user = stubCreate("app-user", "/");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "UserName": "app-user",
                  "Groups": ["developers", "qa"],
                  "Tags": [
                    {"Key": "Environment", "Value": "test"},
                    {"Key": "Owner", "Value": "platform"}
                  ],
                  "ManagedPolicyArns": [
                    "arn:aws:iam::aws:policy/ReadOnlyAccess",
                    "arn:aws:iam::aws:policy/PowerUserAccess"
                  ],
                  "Policies": [
                    {
                      "PolicyName": "s3-access",
                      "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                    }
                  ]
                }
                """), ctx());

        verify(iam).addUserToGroup("developers", "app-user");
        verify(iam).addUserToGroup("qa", "app-user");
        verify(iam).attachUserPolicy("app-user", "arn:aws:iam::aws:policy/ReadOnlyAccess");
        verify(iam).attachUserPolicy("app-user", "arn:aws:iam::aws:policy/PowerUserAccess");
        verify(iam).putUserPolicy(eq("app-user"), eq("s3-access"), any());
        verify(iam).tagUser("app-user", Map.of("Environment", "test", "Owner", "platform"));
    }

    @Test
    void updatingUserNameRequiresReplacement() {
        StackResource r = resource();
        r.setPhysicalId("old-user");

        AwsException failure = assertThrows(AwsException.class, () ->
                provisioner.provision(r, props("""
                        {
                          "UserName": "new-user"
                        }
                        """), updateCtx("old-user")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("resource replacement"));
        verify(iam, never()).createUser(any(), any(), any());
    }

    @Test
    void deleteDetachesPoliciesRemovesGroupsAndDeletesUser() {
        IamUser user = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        user.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/ReadOnlyAccess");
        user.getInlinePolicies().put("inline-1", "{}");
        user.getGroupNames().add("dev-group");
        when(iam.getUser("my-user")).thenReturn(user);

        AccessKey key = new AccessKey("AKIA123", "secret", "my-user");
        when(iam.listAccessKeys("my-user")).thenReturn(List.of(key));

        provisioner.delete("AWS::IAM::User", "my-user", "us-east-1");

        verify(iam).detachUserPolicy("my-user", "arn:aws:iam::aws:policy/ReadOnlyAccess");
        verify(iam).deleteUserPolicy("my-user", "inline-1");
        verify(iam).removeUserFromGroup("dev-group", "my-user");
        verify(iam).deleteAccessKey("my-user", "AKIA123");
        verify(iam).deleteUser("my-user", null);
    }

    @Test
    void deleteRemovesLoginProfileBeforeDeletingUser() {
        IamUser user = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.getUser("my-user")).thenReturn(user);

        provisioner.delete("AWS::IAM::User", "my-user", "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).deleteLoginProfile("my-user");
        order.verify(iam).deleteUser("my-user", null);
    }

    @Test
    void deleteToleratesUserWithoutLoginProfile() {
        IamUser user = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.getUser("my-user")).thenReturn(user);
        doThrow(new AwsException("NoSuchEntity", "Login Profile for User my-user cannot be found.", 404))
                .when(iam).deleteLoginProfile("my-user");

        provisioner.delete("AWS::IAM::User", "my-user", "us-east-1");

        verify(iam).deleteUser("my-user", null);
    }

    @Test
    void deleteToleratesAlreadyDeletedUser() {
        when(iam.getUser("already-gone"))
                .thenThrow(new AwsException("NoSuchEntity", "User does not exist", 404));

        provisioner.delete("AWS::IAM::User", "already-gone", "us-east-1");

        verify(iam, never()).deleteUser(any(), any());
    }

    @Test
    void deleteRemovesTheUserWithTheRecordedIdAndWhatItHas() {
        String arn = createPolicy("shared");
        realIam.createGroup("developers", "/");
        StackResource r = resource();
        owner.provision(r, appUser(managed(arn) + ", \"Groups\": [\"developers\"], " + inline("app", DOCUMENT)), ctx());
        AccessKey key = realIam.createAccessKey("app-user");
        realIam.createLoginProfile("app-user", "a-Password-1", false);

        owner.delete(r, "us-east-1");

        assertThrows(AwsException.class, () -> realIam.getUser("app-user"));
        assertEquals(0, realIam.getPolicy(arn).getAttachmentCount());
        assertEquals(List.of(), realIam.getGroup("developers").getUserNames());
        assertTrue(realIam.findUserNameByAccessKeyId(key.getAccessKeyId()).isEmpty());
    }

    @Test
    void deleteLeavesAUserRecreatedUnderTheSameNameAlone() {
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());
        RecreatedIamUser recreated = RecreatedIamUser.replace(realIam, "app-user");

        owner.delete(r, "us-east-1");

        recreated.assertUntouched();
    }

    @Test
    void updateReconcilesRemovedGroupsManagedPoliciesAndInlinePolicies() {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        existing.getGroupNames().add("keep-group");
        existing.getGroupNames().add("drop-group");
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Keep");
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Drop");
        existing.getInlinePolicies().put("keep-inline", "{}");
        existing.getInlinePolicies().put("drop-inline", "{}");
        existing.getTags().put("keep-tag", "same");
        existing.getTags().put("update-tag", "old");
        existing.getTags().put("drop-tag", "remove-me");

        when(iam.createUser(eq("my-user"), eq("/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");
        r.getAttributes().put("__FlociGroups", "keep-group\ndrop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", "arn:aws:iam::aws:policy/Keep\narn:aws:iam::aws:policy/Drop");
        r.getAttributes().put("__FlociInlinePolicyNames", "keep-inline\ndrop-inline");

        provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "Groups": ["keep-group"],
                  "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Keep"],
                  "Tags": [
                    {"Key": "keep-tag", "Value": "same"},
                    {"Key": "update-tag", "Value": "new"},
                    {"Key": "add-tag", "Value": "added"}
                  ],
                  "Policies": [
                    {
                      "PolicyName": "keep-inline",
                      "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                    }
                  ]
                }
                """), updateCtx("my-user"));

        verify(iam).removeUserFromGroup("drop-group", "my-user");
        verify(iam).detachUserPolicy("my-user", "arn:aws:iam::aws:policy/Drop");
        verify(iam).deleteUserPolicy("my-user", "drop-inline");
        verify(iam, never()).removeUserFromGroup("keep-group", "my-user");
        verify(iam, never()).detachUserPolicy("my-user", "arn:aws:iam::aws:policy/Keep");
        InOrder policyOrder = inOrder(iam);
        policyOrder.verify(iam).deleteUserPolicy("my-user", "keep-inline");
        policyOrder.verify(iam).putUserPolicy(eq("my-user"), eq("keep-inline"), any());
        verify(iam).tagUser("my-user", Map.of("update-tag", "new", "add-tag", "added"));
        verify(iam).untagUser("my-user", List.of("drop-tag"));
    }

    @Test
    void failedTagReconciliationRestoresPriorTags() {
        StackResource r = resource();
        owner.provision(r, appUser("""
                "Tags": [{"Key": "keep-tag", "Value": "old"}, {"Key": "drop-tag", "Value": "restore-me"}]"""), ctx());
        doThrow(new AwsException("ServiceFailure", "tag removal failed", 500))
                .when(realIam).untagUser("app-user", List.of("drop-tag"));

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r, appUser("""
                "Tags": [{"Key": "keep-tag", "Value": "new"}, {"Key": "add-tag", "Value": "added"}]"""),
                updateCtx("app-user")));

        assertEquals("tag removal failed", failure.getMessage());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(r.getAttributes().containsKey(CfnRollback.USER_UPDATE_SNAPSHOT_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        verify(realIam).tagUser("app-user", Map.of("keep-tag", "new", "add-tag", "added"));
        verify(realIam).untagUser("app-user", List.of("drop-tag"));
        verify(realIam).untagUser("app-user", List.of("add-tag"));
        verify(realIam).tagUser("app-user", Map.of("keep-tag", "old"));
        assertEquals(Map.of("keep-tag", "old", "drop-tag", "restore-me"), realIam.getUser("app-user").getTags());
    }

    /** The update writes the tag under its old key, and fails before it removes that key. */
    @Test
    void failedUpdateRestoresATagWhoseKeyChangedCase() {
        StackResource r = resource();
        owner.provision(r, appUser(TEAM.formatted("before")), ctx());
        failOnce().when(realIam).untagUser("app-user", List.of("team"));

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                appUser("\"Tags\": [{\"Key\": \"TEAM\", \"Value\": \"after\"}]"), updateCtx("app-user")));

        assertEquals(0, failure.getSuppressed().length);
        assertEquals(Map.of("team", "before"), realIam.getUser("app-user").getTags());
    }

    /** Someone changes the boundary while the update runs, so the undo leaves it and reports that. */
    @Test
    void failedUpdateKeepsABoundaryChangedMeanwhile() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String other = createPolicy("other");
        StackResource r = resource();
        owner.provision(r, appUser(boundary(before) + "\"Path\": \"/before/\""), ctx());
        doAnswer(call -> {
            realIam.putUserPermissionsBoundary("app-user", other);
            throw new AwsException("ServiceFailure", "tag failed", 500);
        }).when(realIam).tagUser(any(), any());

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + "\"Path\": \"/after/\", " + TEAM.formatted("after")),
                updateCtx("app-user")));

        assertEquals("tag failed", failure.getMessage());
        assertEquals(List.of("Cannot restore the permissions boundary of user app-user because it was changed after "
                + "the update."), Stream.of(failure.getSuppressed()).map(Throwable::getMessage).toList());
        assertEquals("Could not restore user after failed update: tag failed",
                r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertEquals(other, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals("/before/", realIam.getUser("app-user").getPath());
    }

    @Test
    void failedCreateDeletesTheUserAndItsGrants() {
        String arn = createPolicy("added");
        realIam.createGroup("developers", "/");
        doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
        StackResource r = resource();

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(arn) + managed(arn) + ", \"Groups\": [\"developers\"], "
                        + inline("app", DOCUMENT) + ", " + TEAM.formatted("after")), ctx()));

        assertEquals("tag failed", failure.getMessage());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals("NoSuchEntity",
                assertThrows(AwsException.class, () -> realIam.getUser("app-user")).getErrorCode());
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.USER_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void updateReconcilesPathChange() {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.createUser(eq("my-user"), eq("/new-path/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");

        provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "Path": "/new-path/"
                }
                """), updateCtx("my-user"));

        verify(iam).updateUser("my-user", null, "/new-path/", "AIDAuser");
    }

    @Test
    void updateRefusesToAdoptReplacementUserWithDifferentUserId() {
        IamUser replacement = new IamUser("AIDAnew-user", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.createUser(eq("my-user"), eq("/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(replacement);

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAold-user");

        AwsException failure = assertThrows(AwsException.class, () ->
                provisioner.provision(r, props("""
                        {
                          "UserName": "my-user"
                        }
                        """), updateCtx("my-user")));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        verify(iam, never()).addUserToGroup(any(), any());
        verify(iam, never()).attachUserPolicy(any(), any());
    }

    @Test
    void policyRenameAndFailedReplacementPreserveQuotaAndUntrackedPolicies() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "seed", "{}");
        IamUserCfnProvisioner realProvisioner = new IamUserCfnProvisioner(realIam);
        StackResource r = resource();
        String policy = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"*\",\"Sid\":\"" + "x".repeat(1_200) + "\"}]}";
        JsonNode original = mapper.readTree("{\"UserName\":\"app-user\",\"Policies\":["
                + "{\"PolicyName\":\"old\",\"PolicyDocument\":" + policy + "}]}");
        realProvisioner.provision(r, original, ctx());
        realIam.putUserPolicy("app-user", "untracked", EMPTY_POLICY_DOCUMENT);
        JsonNode renamed = mapper.readTree("{\"UserName\":\"app-user\",\"Policies\":["
                + "{\"PolicyName\":\"new\",\"PolicyDocument\":" + policy + "}]}");
        realProvisioner.provision(r, renamed, updateCtx("app-user"));
        assertEquals(Map.of("new", policy, "untracked", EMPTY_POLICY_DOCUMENT),
                realIam.getUser("app-user").getInlinePolicies());

        JsonNode overflow = mapper.readTree("{\"UserName\":\"app-user\",\"Policies\":["
                + "{\"PolicyName\":\"replacement\",\"PolicyDocument\":" + policy + "},"
                + "{\"PolicyName\":\"overflow\",\"PolicyDocument\":" + policy + "}]}");
        AwsException failure = assertThrows(AwsException.class,
                () -> realProvisioner.provision(r, overflow, updateCtx("app-user")));
        assertEquals("LimitExceeded", failure.getErrorCode());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(Map.of("new", policy, "untracked", EMPTY_POLICY_DOCUMENT),
                realIam.getUser("app-user").getInlinePolicies());
    }

    @Test
    void failedUpdateRestoresPriorInlinePolicyAndDetachesNewManagedPolicy() {
        String added = createPolicy("added");
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());
        realIam.putUserPolicy("app-user", "first", document(200));
        doThrow(new AwsException("MalformedPolicyDocument", "bad policy", 400))
                .when(realIam).putUserPolicyWithRollback(eq("app-user"), eq("second"), any());

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(managed(added) + ", " + inline("first", DOCUMENT, "second", DOCUMENT)),
                updateCtx("app-user")));

        verify(realIam).putUserPolicyWithRollback("app-user", "first", DOCUMENT);
        verify(realIam).attachUserPolicy("app-user", added);
        verify(realIam).detachUserPolicy("app-user", added);
        verify(realIam).undoInlinePolicyChange(eq("User"), eq("app-user"), eq("first"), any());
        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());
        assertEquals(Map.of("first", document(200)), realIam.getUser("app-user").getInlinePolicies());
        verify(realIam, never()).deleteUser(eq("app-user"), any());
    }
    private static final String BOUNDARY_OLD = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-old";
    private static final String BOUNDARY_NEW = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-new";

    /** A user this stack already owns, so provision() takes the adoption (update) path. */
    private StackResource adoptExistingUser(String currentBoundary) {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        existing.setPermissionsBoundaryArn(currentBoundary);
        when(iam.createUser(eq("my-user"), eq("/"), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);
        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");
        return r;
    }

    @Test
    void createPassesThePermissionsBoundaryToTheUser() {
        stubCreate("custom-user", "/");

        provisioner.provision(resource(), props("""
                {"UserName": "custom-user", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), ctx());

        verify(iam).createUser("custom-user", "/", BOUNDARY_NEW);
    }

    @Test
    void updateAppliesAChangedPermissionsBoundary() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), updateCtx("my-user"));

        verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_NEW, "AIDAuser");
        verify(iam, never()).deleteUserPermissionsBoundary(any(), any());
    }

    @Test
    void updateRemovesAPermissionsBoundaryTheTemplateDropped() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));

        verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
    }

    @Test
    void updateLeavesAnUnchangedOrAbsentPermissionsBoundaryAlone() {
        // deleteUserPermissionsBoundary raises NoSuchEntity on a user without one.
        StackResource r = adoptExistingUser(null);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));

        verify(iam, never()).deleteUserPermissionsBoundary(any(), any());
        verify(iam, never()).putUserPermissionsBoundary(any(), any(), any());
    }

    // {"Fn::If": [cond, arn, {"Ref": "AWS::NoValue"}]} resolves to "", which must mean
    // "no boundary", not a policy named "".
    @Test
    void createTreatsABlankPermissionsBoundaryAsAbsent() {
        stubCreate("custom-user", "/");

        provisioner.provision(resource(), props("""
                {"UserName": "custom-user", "PermissionsBoundary": ""}
                """), ctx());

        verify(iam).createUser(eq("custom-user"), eq("/"), isNull());
    }

    @Test
    void updateTreatsABlankPermissionsBoundaryAsDropped() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": ""}
                """), updateCtx("my-user"));

        verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
        verify(iam, never()).putUserPermissionsBoundary(any(), any(), any());
    }

    @Test
    void failedUpdateRestoresThePriorPermissionsBoundary() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        StackResource r = resource();
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + before + "\""), ctx());
        String userId = realIam.getUser("app-user").getUserId();

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + managed("arn:aws:iam::aws:policy/Missing")), updateCtx("app-user")));

        InOrder order = inOrder(realIam);
        order.verify(realIam).putUserPermissionsBoundary("app-user", after, userId);
        order.verify(realIam).putUserPermissionsBoundary("app-user", before, userId);
        assertEquals(before, realIam.getUser("app-user").getPermissionsBoundaryArn());
        verify(realIam, never()).deleteUser(any(), any());
    }

    @Test
    void failedUpdateRemovesTheBoundaryItAddedOnlyFromTheAdoptedUser() {
        String after = createPolicy("after");
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());
        String userId = realIam.getUser("app-user").getUserId();

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + managed("arn:aws:iam::aws:policy/Missing")), updateCtx("app-user")));

        // The ID makes IamService refuse the delete if the name now belongs to a replacement user.
        verify(realIam).deleteUserPermissionsBoundary("app-user", userId);
        assertNull(realIam.getUser("app-user").getPermissionsBoundaryArn());
    }

    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private final IamService realIam =
            spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "seed", DOCUMENT));
    private final IamUserCfnProvisioner owner = new IamUserCfnProvisioner(realIam);

    /** A stack's app-user, created from {@code before} and then updated to {@code after}. */
    private StackResource updated(String before, String after) {
        StackResource r = resource();
        owner.provision(r, appUser(before), ctx());
        owner.provision(r, appUser(after), updateCtx("app-user"));
        return r;
    }

    private JsonNode appUser(String properties) {
        return props("{\"UserName\": \"app-user\"" + (properties.isEmpty() ? "" : ", " + properties) + "}");
    }

    private String createPolicy(String name) {
        return realIam.createPolicy(name, "/", null, DOCUMENT, Map.of()).getArn();
    }

    private static final String TEAM = "\"Tags\": [{\"Key\": \"team\", \"Value\": \"%s\"}]";

    private static Stubber failOnce() {
        return doThrow(new AwsException("ServiceFailure", "failed once", 500)).doCallRealMethod();
    }

    private static String boundary(String arn) {
        return "\"PermissionsBoundary\": \"" + arn + "\", ";
    }

    private static String managed(String arn) {
        return "\"ManagedPolicyArns\": [\"" + arn + "\"]";
    }

    private static String inline(String... namesAndDocuments) {
        List<String> policies = new ArrayList<>();
        for (int i = 0; i < namesAndDocuments.length; i += 2) {
            policies.add("{\"PolicyName\": \"" + namesAndDocuments[i] + "\", \"PolicyDocument\": "
                    + namesAndDocuments[i + 1] + "}");
        }
        return "\"Policies\": [" + String.join(", ", policies) + "]";
    }

    private static String document(int size) {
        return DOCUMENT.replace("\"Effect\"", "\"Sid\":\"" + "x".repeat(size - DOCUMENT.length() - 9) + "\",\"Effect\"");
    }

    private AwsException refusedRollback(StackResource r) {
        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertTrue(r.getAttributes().containsKey(CfnRollback.USER_UPDATE_SNAPSHOT_ATTR));
        return failure;
    }

    /** One step of the rollback fails, and ContinueUpdateRollback runs it again. */
    @Test
    void retriedRollbackFinishesRestoringTheUser() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        StackResource r = resource();
        owner.provision(r, appUser(managed(before)), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, appUser(managed(after)), updateCtx("app-user"));
        doThrow(new AwsException("ServiceFailure", "attach failed", 500))
                .doCallRealMethod().when(realIam).attachUserPolicy("app-user", before);

        assertEquals("attach failed", refusedRollback(r).getMessage());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(List.of(before), realIam.getUser("app-user").getAttachedPolicyArns());
        assertEquals(originalAttributes, r.getAttributes());
    }

    @Test
    void rollbackKeepsChangesMadeAfterTheUpdateAndUndoesTheRest() {
        String added = createPolicy("added");
        String other = createPolicy("other");
        StackResource r = updated("""
                "Path": "/before/", "Tags": [{"Key": "team", "Value": "before"}, {"Key": "cost", "Value": "before"}],
                """ + inline("app", DOCUMENT), """
                "Path": "/after/", "Tags": [{"Key": "team", "Value": "after"}, {"Key": "cost", "Value": "after"}],
                "PermissionsBoundary": "%s", %s, %s""".formatted(added, managed(added), inline("app", document(200))));
        realIam.putUserPolicy("app-user", "app", document(300));
        realIam.tagUser("app-user", Map.of("team", "later"));
        realIam.updateUser("app-user", null, "/later/");
        realIam.putUserPermissionsBoundary("app-user", other);

        AwsException failure = refusedRollback(r);

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore inline policy app on app-user because its rollback ownership or state "
                + "changed after the update.", failure.getMessage());
        assertEquals(List.of("Cannot restore the permissions boundary of user app-user because it was changed after "
                        + "the update.",
                "Cannot restore the path of user app-user because it was changed after the update.",
                "Cannot restore the tag team of user app-user because it was changed after the update."),
                Stream.of(failure.getSuppressed()).map(Throwable::getMessage).toList());
        IamUser user = realIam.getUser("app-user");
        assertEquals(Map.of("app", document(300)), user.getInlinePolicies());
        assertEquals("/later/", user.getPath());
        assertEquals(other, user.getPermissionsBoundaryArn());
        assertEquals(Map.of("team", "later", "cost", "before"), user.getTags());
        assertEquals(List.of(), user.getAttachedPolicyArns());
    }

    /** IAM ignores the case of a tag key, so putting {@code team} back would write over {@code TEAM}. */
    @Test
    void rollbackKeepsATagAddedUnderAnotherCaseAfterTheUpdate() {
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}]", "");
        realIam.tagUser("app-user", Map.of("TEAM", "later"));

        AwsException failure = refusedRollback(r);

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore the tag team of user app-user because it was changed after the update.",
                failure.getMessage());
        assertEquals(Map.of("TEAM", "later"), realIam.getUser("app-user").getTags());
    }

    /** The second rollback finds the tag as it was before the update, and does not take it for a later change. */
    @Test
    void retriedRollbackRestoresATagWhoseKeyChangedCase() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}], " + managed(before),
                "\"Tags\": [{\"Key\": \"TEAM\", \"Value\": \"after\"}], " + managed(after));
        doThrow(new AwsException("ServiceFailure", "attach failed", 500))
                .doCallRealMethod().when(realIam).attachUserPolicy("app-user", before);

        assertEquals("attach failed", refusedRollback(r).getMessage());
        assertEquals(Map.of("team", "before"), realIam.getUser("app-user").getTags());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Map.of("team", "before"), realIam.getUser("app-user").getTags());
    }

    /** The update changed only a tag, so what someone edits meanwhile is not its to restore. */
    @Test
    void rollbackLeavesWhatTheUpdateDidNotChangeAlone() {
        String arn = createPolicy("app-policy");
        realIam.createGroup("developers", "/");
        String same = ", \"Groups\": [\"developers\"], " + managed(arn) + ", " + inline("app", DOCUMENT);
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}]" + same,
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"after\"}]" + same);
        realIam.putUserPolicy("app-user", "app", document(200));
        realIam.detachUserPolicy("app-user", arn);
        realIam.removeUserFromGroup("developers", "app-user");
        realIam.updateUser("app-user", null, "/later/");
        realIam.tagUser("app-user", Map.of("other", "later"));

        assertTrue(owner.rollbackUpdate(r));

        IamUser user = realIam.getUser("app-user");
        assertEquals(Map.of("team", "before", "other", "later"), user.getTags());
        assertEquals(Map.of("app", document(200)), user.getInlinePolicies());
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(List.of(), user.getGroupNames());
        assertEquals("/later/", user.getPath());
    }

    @Test
    void rollbackGivesARecreatedUserNothing() {
        String before = createPolicy("before");
        StackResource r = updated(managed(before) + ", " + inline("app", DOCUMENT), "");
        realIam.deleteUser("app-user");
        realIam.createUser("app-user", "/");

        assertEquals("EntityAlreadyExists", refusedRollback(r).getErrorCode());

        IamUser recreated = realIam.getUser("app-user");
        assertEquals(List.of(), recreated.getAttachedPolicyArns());
        assertEquals(Map.of(), recreated.getInlinePolicies());
    }

    /** A policy that cannot be put back must not leave the user without its boundary or its groups. */
    @Test
    void rollbackDoesNotAttachAPolicyRecreatedUnderTheSameArn() {
        String arn = createPolicy("app-policy");
        String boundary = createPolicy("boundary");
        realIam.createGroup("developers", "/");
        StackResource r = updated("\"Groups\": [\"developers\"], \"PermissionsBoundary\": \"" + boundary + "\", "
                + managed(arn), "");
        realIam.deletePolicy(arn);
        createPolicy("app-policy");
        InOrder order = inOrder(realIam);

        AwsException failure = refusedRollback(r);

        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on user app-user.", failure.getMessage());
        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());
        order.verify(realIam).putUserPermissionsBoundary(eq("app-user"), eq(boundary), any());
        order.verify(realIam).addUserToGroup("developers", "app-user");
    }

    @Test
    void rollbackDoesNotAddTheUserToAGroupRecreatedUnderTheSameName() {
        realIam.createGroup("developers", "/");
        StackResource r = updated("\"Groups\": [\"developers\"]", "");
        realIam.deleteGroup("developers");
        realIam.createGroup("developers", "/");

        assertEquals("The group with name developers cannot be found.", refusedRollback(r).getMessage());

        assertEquals(List.of(), realIam.getUser("app-user").getGroupNames());
    }

    @Test
    void rollbackFollowsGroupsRenamedAfterTheUpdate() {
        realIam.createGroup("removed", "/");
        realIam.createGroup("added", "/");
        StackResource r = updated("\"Groups\": [\"removed\"]", "\"Groups\": [\"added\"]");
        realIam.updateGroup("removed", "removed-renamed", null);
        realIam.updateGroup("added", "added-renamed", null);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of("removed-renamed"), realIam.getUser("app-user").getGroupNames());
    }

    /** Someone attached another policy of the same ARN after the update, which is not the update's to detach. */
    @Test
    void rollbackKeepsAPolicyRecreatedAndAttachedAfterTheUpdate() {
        String arn = createPolicy("added");
        StackResource r = updated("", managed(arn));
        realIam.detachUserPolicy("app-user", arn);
        realIam.deletePolicy(arn);
        createPolicy("added");
        realIam.attachUserPolicy("app-user", arn);

        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to detach it from user app-user.", refusedRollback(r).getMessage());

        assertEquals(List.of(arn), realIam.getUser("app-user").getAttachedPolicyArns());
    }

    /** The update removes the boundary, and attaches the same policy once another caller recreated it. */
    @Test
    void rollbackDoesNotUseABoundaryRecreatedBeforeTheUpdateAttachedIt() {
        String arn = createPolicy("shared");
        StackResource r = resource();
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + arn + "\""), ctx());
        doAnswer(call -> {
            call.callRealMethod();
            realIam.deletePolicy(arn);
            return createPolicy("shared");
        }).when(realIam).deleteUserPermissionsBoundary(eq("app-user"), any());
        owner.provision(r, appUser(managed(arn)), updateCtx("app-user"));

        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on user app-user.", refusedRollback(r).getMessage());

        IamUser user = realIam.getUser("app-user");
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertNull(user.getPermissionsBoundaryArn());
    }

    /** Another caller creates the group and changes the path while the update runs. */
    @Test
    void rollbackTellsTheUpdateFromChangesMadeWhileItRan() {
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());
        String boundary = createPolicy("boundary");
        doAnswer(call -> {
            realIam.createGroup("developers", "/");
            realIam.updateUser("app-user", null, "/outside/");
            return call.callRealMethod();
        }).when(realIam).putUserPermissionsBoundary(eq("app-user"), eq(boundary), any());
        owner.provision(r, appUser("\"Groups\": [\"developers\"], \"PermissionsBoundary\": \"" + boundary + "\""),
                updateCtx("app-user"));
        assertEquals(List.of("developers"), realIam.getUser("app-user").getGroupNames());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of(), realIam.getUser("app-user").getGroupNames());
        assertEquals("/outside/", realIam.getUser("app-user").getPath());
    }

    /** Someone changes the user after the update read it and before it writes the same values. */
    @Test
    void rollbackRestoresWhatTheUpdateReplacedNotWhatItReadFirst() {
        String first = createPolicy("first");
        String between = createPolicy("between");
        String after = createPolicy("after");
        String tag = ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"%s\"}]";
        StackResource r = resource();
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + first + "\"" + tag.formatted("first")), ctx());
        doAnswer(call -> {
            Object read = call.callRealMethod();
            realIam.putUserPermissionsBoundary("app-user", between);
            realIam.tagUser("app-user", Map.of("team", "between"));
            return read;
        }).doCallRealMethod().when(realIam).withVerifiedUser(any(), any(), any());
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + after + "\"" + tag.formatted("after")),
                updateCtx("app-user"));
        assertEquals(after, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals(Map.of("team", "after"), realIam.getUser("app-user").getTags());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(between, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals(Map.of("team", "between"), realIam.getUser("app-user").getTags());
    }

    /** An update removes the old document before it writes the new one, and someone writes another in between. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inlinePolicyWrittenBetweenTheUpdatesOwnStepsReturns(boolean updateFails) {
        StackResource r = resource();
        owner.provision(r, appUser(inline("app", DOCUMENT)), ctx());
        doAnswer(call -> {
            Object removed = call.callRealMethod();
            realIam.putUserPolicy("app-user", "app", document(300));
            return removed;
        }).when(realIam).deleteUserPolicyWithRollback("app-user", "app");
        JsonNode after = appUser(inline("app", document(200)) + ", " + TEAM.formatted("after"));

        if (updateFails) {
            doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
            assertThrows(AwsException.class, () -> owner.provision(r, after, updateCtx("app-user")));
        } else {
            owner.provision(r, after, updateCtx("app-user"));
            assertEquals(Map.of("app", document(200)), realIam.getUser("app-user").getInlinePolicies());
            assertTrue(owner.rollbackUpdate(r));
        }

        assertEquals(Map.of("app", document(300)), realIam.getUser("app-user").getInlinePolicies());
    }

    /** The old document has no room, so the new one stays, and with it the boundary the update set for it. */
    @Test
    void addedBoundaryStaysWhileAPolicyTheUpdateReplacedIsLeft() {
        String boundary = createPolicy("boundary");
        StackResource r = updated(inline("app", document(2_000)),
                "\"PermissionsBoundary\": \"" + boundary + "\", " + inline("app", DOCUMENT));
        realIam.putUserPolicy("app-user", "other", document(200));

        assertEquals("LimitExceeded", refusedRollback(r).getErrorCode());
        assertEquals(DOCUMENT, realIam.getUser("app-user").getInlinePolicies().get("app"));
        assertEquals(boundary, realIam.getUser("app-user").getPermissionsBoundaryArn());

        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Map.of("app", document(2_000)), realIam.getUser("app-user").getInlinePolicies());
        assertNull(realIam.getUser("app-user").getPermissionsBoundaryArn());
    }

    /** Without its old boundary the user would have more rights than before. The path and tags do not wait. */
    @Test
    void oldGrantsWaitForTheBoundaryThatLimitedThem() {
        String boundary = createPolicy("boundary");
        String policy = createPolicy("policy");
        realIam.createGroup("developers", "/");
        StackResource r = updated(boundary(boundary) + managed(policy) + ", \"Groups\": [\"developers\"], "
                        + "\"Path\": \"/before/\", " + TEAM.formatted("before") + ", "
                        + inline("removed", DOCUMENT, "replaced", document(200)),
                TEAM.formatted("after") + ", " + inline("replaced", document(300)));
        failOnce().when(realIam).putUserPermissionsBoundary(eq("app-user"), eq(boundary), any());

        assertEquals("failed once", refusedRollback(r).getMessage());

        IamUser user = realIam.getUser("app-user");
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(List.of(), user.getGroupNames());
        assertEquals(Map.of("replaced", document(300)), user.getInlinePolicies());
        assertEquals("/before/", user.getPath());
        assertEquals(Map.of("team", "before"), user.getTags());

        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(boundary, user.getPermissionsBoundaryArn());
        assertEquals(List.of(policy), user.getAttachedPolicyArns());
        assertEquals(List.of("developers"), user.getGroupNames());
        assertEquals(Map.of("removed", DOCUMENT, "replaced", document(200)), user.getInlinePolicies());
    }

    /** The old boundary can allow more than the one the update set for its own grants. */
    @ParameterizedTest
    @ValueSource(strings = {"policy", "group", "inline"})
    void newBoundaryStaysWhileAGrantOfTheUpdateIsLeft(String kind) {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String old = createPolicy("old");
        String added = createPolicy("added");
        realIam.createGroup("developers", "/");
        StackResource r = updated(boundary(before) + managed(old), boundary(after) + switch (kind) {
            case "policy" -> managed(added);
            case "group" -> "\"Groups\": [\"developers\"]";
            default -> inline("app", DOCUMENT);
        });
        switch (kind) {
            case "policy" -> failOnce().when(realIam).detachUserPolicy("app-user", added);
            case "group" -> failOnce().when(realIam).removeUserFromGroup("developers", "app-user");
            default -> failOnce().when(realIam).undoInlinePolicyChange(eq("User"), eq("app-user"), eq("app"), any());
        }

        assertEquals("failed once", refusedRollback(r).getMessage());

        IamUser user = realIam.getUser("app-user");
        assertEquals(after, user.getPermissionsBoundaryArn());
        assertFalse(user.getAttachedPolicyArns().contains(old));

        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(before, user.getPermissionsBoundaryArn());
        assertEquals(List.of(old), user.getAttachedPolicyArns());
        assertEquals(List.of(), user.getGroupNames());
        assertEquals(Map.of(), user.getInlinePolicies());
    }

    /** One old document has no room, and the old and new documents cannot share either boundary. */
    @Test
    void changedBoundaryAndReplacedPoliciesReturnTogether() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String old = createPolicy("old");
        StackResource r = updated(
                boundary(before) + managed(old) + ", " + inline("small", document(300), "large", document(1_500)),
                boundary(after) + inline("small", document(200), "large", DOCUMENT));
        realIam.putUserPolicy("app-user", "other", document(300));

        assertEquals("LimitExceeded", refusedRollback(r).getErrorCode());

        IamUser user = realIam.getUser("app-user");
        assertEquals(after, user.getPermissionsBoundaryArn());
        assertEquals(Map.of("small", document(200), "large", DOCUMENT, "other", document(300)),
                user.getInlinePolicies());
        assertEquals(List.of(), user.getAttachedPolicyArns());

        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(before, user.getPermissionsBoundaryArn());
        assertEquals(Map.of("small", document(300), "large", document(1_500)), user.getInlinePolicies());
        assertEquals(List.of(old), user.getAttachedPolicyArns());
    }

    /** The update fails on the user itself, and its own undo cannot put the old boundary back. */
    @Test
    void failedUpdateKeepsOldGrantsBackWithoutTheirBoundary() {
        String boundary = createPolicy("boundary");
        String old = createPolicy("old");
        StackResource r = resource();
        owner.provision(r, appUser(boundary(boundary) + managed(old) + ", " + inline("app", DOCUMENT)), ctx());
        realIam.putUserPolicy("app-user", "outside", document(200));
        doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
        failOnce().when(realIam).putUserPermissionsBoundary(eq("app-user"), eq(boundary), any());

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(TEAM.formatted("after") + ", " + inline("outside", DOCUMENT)), updateCtx("app-user")));

        IamUser user = realIam.getUser("app-user");
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(Map.of("outside", DOCUMENT), user.getInlinePolicies());

        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(boundary, user.getPermissionsBoundaryArn());
        assertEquals(List.of(old), user.getAttachedPolicyArns());
        assertEquals(Map.of("app", DOCUMENT, "outside", document(200)), user.getInlinePolicies());
    }

    @Test
    void failedUpdateKeepsItsBoundaryWhileItsPolicyIsLeft() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String added = createPolicy("added");
        StackResource r = resource();
        owner.provision(r, appUser(boundary(before) + inline("app", DOCUMENT)), ctx());
        doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
        failOnce().when(realIam).detachUserPolicy("app-user", added);

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + managed(added) + ", " + TEAM.formatted("after")), updateCtx("app-user")));

        assertEquals(after, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals(Map.of(), realIam.getUser("app-user").getInlinePolicies());

        assertTrue(owner.rollbackUpdate(r));
        IamUser user = realIam.getUser("app-user");
        assertEquals(before, user.getPermissionsBoundaryArn());
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(Map.of("app", DOCUMENT), user.getInlinePolicies());
    }

    /** The boundary the update set goes only after what the update granted under it. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void boundaryIsRemovedAfterTheGrantsOfTheUpdate(boolean updateFails) {
        String arn = createPolicy("added");
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());
        JsonNode after = appUser("\"PermissionsBoundary\": \"" + arn + "\", " + managed(arn) + ", "
                + inline("app", DOCUMENT) + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"after\"}]");
        List<List<Integer>> grants = new ArrayList<>();
        doAnswer(call -> {
            IamUser user = realIam.getUser("app-user");
            grants.add(List.of(user.getAttachedPolicyArns().size(), user.getInlinePolicies().size()));
            return call.callRealMethod();
        }).when(realIam).deleteUserPermissionsBoundary(eq("app-user"), any());

        if (updateFails) {
            doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
            assertThrows(AwsException.class, () -> owner.provision(r, after, updateCtx("app-user")));
        } else {
            owner.provision(r, after, updateCtx("app-user"));
            assertTrue(owner.rollbackUpdate(r));
        }

        assertEquals(List.of(List.of(0, 0)), grants);
    }

    /** The stack held more than the quota before it was enforced, and each document grows while the other shrinks. */
    @Test
    void rollbackRestoresInlinePoliciesFromBeforeTheQuota() {
        StackResource r = resource();
        owner.provision(r, appUser(inline("a", DOCUMENT, "b", DOCUMENT)), ctx());
        realIam.getUser("app-user").getInlinePolicies().put("a", document(2_100));
        owner.provision(r, appUser(inline("a", document(200), "b", document(1_800))), updateCtx("app-user"));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Map.of("a", document(2_100), "b", DOCUMENT), realIam.getUser("app-user").getInlinePolicies());
    }

    /** Other tags and policies took the room of what the update removed, until someone frees it again. */
    @Test
    void retriedRollbackRestoresWhatHadNoRoom() {
        String added = createPolicy("added");
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}], "
                + inline("app", document(2_000)), managed(added));
        Map<String, String> others = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            others.put("other-" + i, "value");
        }
        realIam.tagUser("app-user", others);
        realIam.putUserPolicy("app-user", "other", document(200));

        assertEquals("LimitExceeded", refusedRollback(r).getErrorCode());
        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());

        realIam.untagUser("app-user", List.of("other-0"));
        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("before", realIam.listUserTags("app-user").get("team"));
        assertEquals(Map.of("app", document(2_000)), realIam.getUser("app-user").getInlinePolicies());
    }

    /** The user's own update fails, and its undo leaves work for ContinueUpdateRollback. */
    @Test
    void rollbackFinishesTheUndoOfAFailedUpdate() {
        String added = createPolicy("added");
        StackResource previous = resource();
        owner.provision(previous, appUser(inline("app", document(2_000))), ctx());
        Map<String, String> originalAttributes = new HashMap<>(previous.getAttributes());
        StackResource attempted = resource();
        attempted.setPhysicalId(previous.getPhysicalId());
        attempted.getAttributes().putAll(previous.getAttributes());
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doCallRealMethod().when(realIam).detachUserPolicy("app-user", added);
        // Another caller takes the room of the document the update removed before the update fails.
        doAnswer(call -> {
            realIam.putUserPolicy("app-user", "other", document(200));
            throw new AwsException("ServiceFailure", "tag failed", 500);
        }).when(realIam).tagUser("app-user", Map.of("team", "after"));

        assertThrows(AwsException.class, () -> owner.provision(attempted, appUser(
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"after\"}], " + managed(added) + ", "
                        + inline("app", DOCUMENT)), updateCtx("app-user")));
        owner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertEquals("LimitExceeded", refusedRollback(previous).getErrorCode());
        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());

        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(previous));
        assertEquals(Map.of("app", document(2_000)), realIam.getUser("app-user").getInlinePolicies());
        assertEquals(originalAttributes, previous.getAttributes());
    }

    @Test
    void committedUpdateLeavesNothingToRollBack() {
        StackResource r = updated("", managed(createPolicy("added")));

        owner.completeUpdate(r);

        assertFalse(owner.rollbackUpdate(r));
        assertEquals(1, realIam.getUser("app-user").getAttachedPolicyArns().size());
    }
}
