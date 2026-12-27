package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.IamPolicyCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.IamUserCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.stubbing.Answer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class IamLegacyQuotaRollbackTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    @TempDir
    Path directory;
    private PersistentStorage<String, IamUser> users;
    private PersistentStorage<String, IamGroup> groups;
    private IamService iam;

    @BeforeEach
    void reload() {
        users = new PersistentStorage<>(directory.resolve("users.json"), new TypeReference<>() {});
        groups = new PersistentStorage<>(directory.resolve("groups.json"), new TypeReference<>() {});
        users.load();
        groups.load();
        iam = new IamService(users, groups, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false);
    }

    private void saveHistoricalDocument(String kind, String original) {
        // Saved shape accepted by the pre-quota service, loaded through real JSON storage.
        if ("User".equals(kind)) {
            IamUser user = iam.getUser("first");
            user.getInlinePolicies().put("shared", original);
            users.put("first", user);
        } else {
            IamGroup group = iam.getGroup("first");
            group.getInlinePolicies().put("shared", original);
            groups.put("first", group);
        }
        reload();
        assertEquals(original, get(kind, "first", "shared"));
    }

    @ParameterizedTest
    @CsvSource({"User, 2048", "Group, 5120"})
    void preservesHistoricalOversizedDocumentAfterLaterTargetFailure(String kind, int limit) throws Exception {
        create(kind, "first");
        create(kind, "second");
        String original = policy(limit + 1);
        saveHistoricalDocument(kind, original);
        put(kind, "second", "shared", policy(500));
        put(kind, "second", "other", policy(limit - 1000));
        assertEquals(original, get(kind, "first", "shared"));
        StackResource resource = resource("AWS::IAM::Policy", "shared");
        resource.getAttributes().put("Inline" + kind + "Targets", "first\nsecond");
        JsonNode props = mapper.readTree("{\"PolicyName\":\"shared\",\"PolicyDocument\":"
                + policy(1100) + ",\"" + kind + "s\":[\"first\",\"second\"]}");
        AwsException error = assertThrows(AwsException.class,
                () -> new IamPolicyCfnProvisioner(iam).provision(resource, props, context("shared")));
        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(original, get(kind, "first", "shared"));
        assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        reload();
        assertEquals(original, get(kind, "first", "shared"));
        assertEquals("LimitExceeded", assertThrows(AwsException.class,
                () -> put(kind, "first", "other", policy(200))).getErrorCode());
    }

    /** A later resource fails, so the update committed the smaller document before the rollback. */
    @ParameterizedTest
    @CsvSource({"User, 2048, false", "Group, 5120, false", "User, 2048, true", "Group, 5120, true"})
    void stackRollbackRestoresAHistoricalOversizedDocument(String kind, int limit, boolean roomTaken) throws Exception {
        create(kind, "first");
        String original = policy(limit + 1);
        saveHistoricalDocument(kind, original);
        StackResource resource = resource("AWS::IAM::Policy", "shared");
        resource.getAttributes().put("Inline" + kind + "Targets", "first");
        JsonNode props = mapper.readTree("{\"PolicyName\":\"shared\",\"PolicyDocument\":"
                + policy(500) + ",\"" + kind + "s\":[\"first\"]}");
        IamPolicyCfnProvisioner provisioner = new IamPolicyCfnProvisioner(iam);
        provisioner.provision(resource, props, context("shared"));
        if (roomTaken) {
            put(kind, "first", "other", policy(200));
            assertEquals("LimitExceeded", assertThrows(AwsException.class,
                    () -> provisioner.rollbackUpdate(resource)).getErrorCode());
            assertEquals(policy(500), get(kind, "first", "shared"));
            delete(kind, "first", "other");
        }
        assertTrue(provisioner.rollbackUpdate(resource));
        reload();
        assertEquals(original, get(kind, "first", "shared"));
    }

    /** The update's own undo lacks the room another policy took, which is no write to the policy itself. */
    @ParameterizedTest
    @CsvSource({"User, 2048", "Group, 5120"})
    void retriedRollbackRestoresAPolicyOnceThereIsRoomAgain(String kind, int limit) throws Exception {
        create(kind, "first");
        create(kind, "second");
        put(kind, "first", "shared", policy(limit));
        IamService failing = spy(iam);
        Answer<Object> failure = call -> {
            put(kind, "first", "other", policy(200));
            throw new AwsException("ServiceFailure", "put failed", 500);
        };
        if ("User".equals(kind)) {
            doAnswer(failure).when(failing).putUserPolicyWithRollback(eq("second"), eq("shared"), any());
        } else {
            doAnswer(failure).when(failing).putGroupPolicyWithRollback(eq("second"), eq("shared"), any());
        }
        StackResource previous = resource("AWS::IAM::Policy", "shared");
        previous.getAttributes().put("Inline" + kind + "Targets", "first");
        StackResource attempted = resource("AWS::IAM::Policy", "shared");
        attempted.getAttributes().putAll(previous.getAttributes());
        JsonNode props = mapper.readTree("{\"PolicyName\":\"shared\",\"PolicyDocument\":"
                + policy(500) + ",\"" + kind + "s\":[\"first\",\"second\"]}");
        IamPolicyCfnProvisioner provisioner = new IamPolicyCfnProvisioner(failing);
        assertThrows(AwsException.class, () -> provisioner.provision(attempted, props, context("shared")));
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertEquals("LimitExceeded", assertThrows(AwsException.class,
                () -> provisioner.rollbackUpdate(previous)).getErrorCode());
        assertEquals(policy(500), get(kind, "first", "shared"));

        delete(kind, "first", "other");

        assertTrue(provisioner.rollbackUpdate(previous));
        assertEquals(policy(limit), get(kind, "first", "shared"));
    }

    @ParameterizedTest
    @CsvSource({"User, 2048", "Group, 5120"})
    void failedRenameRestoresSavedOversizedDocumentAndAllowsRetry(String kind, int limit) throws Exception {
        create(kind, "first");
        create(kind, "second");
        String original = policy(limit + 1);
        saveHistoricalDocument(kind, original);
        put(kind, "second", "other", policy(200));
        StackResource resource = resource("AWS::IAM::Policy", "shared");
        resource.getAttributes().put("Inline" + kind + "Targets", "first");
        JsonNode props = mapper.readTree("{\"PolicyName\":\"new\",\"PolicyDocument\":"
                + policy(limit) + ",\"" + kind + "s\":[\"first\",\"second\"]}");
        AwsException error = assertThrows(AwsException.class,
                () -> new IamPolicyCfnProvisioner(iam).provision(resource, props, context("shared")));
        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(original, get(kind, "first", "shared"));
        assertEquals("NoSuchEntity", assertThrows(AwsException.class,
                () -> get(kind, "first", "new")).getErrorCode());
        assertEquals("true", resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        reload();
        assertEquals(original, get(kind, "first", "shared"));
        delete(kind, "second", "other");
        new IamPolicyCfnProvisioner(iam).provision(resource, props, context("shared"));
        reload();
        assertEquals(policy(limit), get(kind, "first", "new"));
        assertEquals(policy(limit), get(kind, "second", "new"));
        assertEquals("NoSuchEntity", assertThrows(AwsException.class,
                () -> get(kind, "first", "shared")).getErrorCode());
    }

    @Test
    void preservesHistoricalUserPolicyAfterRejectedReplacement() throws Exception {
        create("User", "first");
        String original = policy(2049);
        saveHistoricalDocument("User", original);
        assertEquals(original, get("User", "first", "shared"));
        StackResource resource = resource("AWS::IAM::User", "first");
        resource.getAttributes().put("__FlociInlinePolicyNames", "shared");
        resource.getAttributes().put("__FlociUserId", iam.getUser("first").getUserId());
        JsonNode props = mapper.readTree("{\"UserName\":\"first\",\"Policies\":[{\"PolicyName\":\"shared\",\"PolicyDocument\":"
                + policy(2050) + "}]}");
        AwsException error = assertThrows(AwsException.class,
                () -> new IamUserCfnProvisioner(iam)
                        .provision(resource, props, context("first")));
        assertEquals("LimitExceeded", error.getErrorCode());
        assertEquals(original, iam.getUser("first").getInlinePolicies().get("shared"));
        assertNull(resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        reload();
        assertEquals(Map.of("shared", original), iam.getUser("first").getInlinePolicies());
        assertEquals("LimitExceeded", assertThrows(AwsException.class,
                () -> iam.putUserPolicy("first", "shared", policy(2050))).getErrorCode());
    }

    private StackResource resource(String type, String id) {
        StackResource r = new StackResource();
        r.setLogicalId("Resource");
        r.setResourceType(type);
        r.setPhysicalId(id);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ProvisionContext context(String previous) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> ((JsonNode) inv.getArgument(0)).asString());
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> inv.getArgument(0).toString());
        return new ProvisionContext(engine, "us-east-1", "000000000000", "stack", previous);
    }

    private void create(String kind, String name) {
        switch (kind) {
            case "User" -> iam.createUser(name, "/");
            case "Group" -> iam.createGroup(name, "/");
            case "Role" -> iam.createRole(name, "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
            default -> throw new IllegalArgumentException(kind);
        }
    }

    private void put(String kind, String name, String policyName, String document) {
        switch (kind) {
            case "User" -> iam.putUserPolicy(name, policyName, document);
            case "Group" -> iam.putGroupPolicy(name, policyName, document);
            case "Role" -> iam.putRolePolicy(name, policyName, document);
            default -> throw new IllegalArgumentException(kind);
        }
    }

    private void delete(String kind, String name, String policyName) {
        switch (kind) {
            case "User" -> iam.deleteUserPolicy(name, policyName);
            case "Group" -> iam.deleteGroupPolicy(name, policyName);
            default -> throw new IllegalArgumentException(kind);
        }
    }

    private String get(String kind, String name, String policyName) {
        return switch (kind) {
            case "User" -> iam.getUserPolicy(name, policyName);
            case "Group" -> iam.getGroupPolicy(name, policyName);
            case "Role" -> iam.getRolePolicy(name, policyName);
            default -> throw new IllegalArgumentException(kind);
        };
    }

    private static String policy(int length) {
        String prefix = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"";
        String suffix = "\",\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        return prefix + "x".repeat(length - prefix.length() - suffix.length()) + suffix;
    }
}
