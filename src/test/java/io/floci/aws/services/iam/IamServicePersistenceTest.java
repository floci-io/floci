package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.Totp;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.AccountPasswordPolicy;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.iam.model.VirtualMfaDevice;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.floci.aws.services.iam.InlinePolicyTestHelper.policyWithNonWhitespaceLength;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

/**
 * IAM state is persisted through StorageFactory, so it must survive a restart. This builds an
 * IamService over PersistentStorage in a temp dir, then builds a SECOND IamService over the SAME
 * files (simulating a process restart) and asserts the resources are still intact.
 */
class IamServicePersistenceTest {

    private static final String OIDC_URL =
            "https://oidc.eks.eu-central-1.amazonaws.com/id/PERSISTED0EXAMPLE";
    private static final String THUMBPRINT = "9e99a48a9960b14926bb7f3b02e22da2b0ab7280";

    @Test
    void roleInlinePolicyQuotaUsesPersistedAggregateAfterRestart(@TempDir Path directory) {
        IamService first = newService(directory);
        first.createRole("R", "/", EMPTY_POLICY_DOCUMENT, null, 0, null);
        String firstPolicy = policyWithNonWhitespaceLength(6_000);
        String secondPolicy = policyWithNonWhitespaceLength(4_000);
        first.putRolePolicy("R", "first", firstPolicy);
        first.putRolePolicy("R", "second", secondPolicy);

        IamService restarted = newService(directory);
        assertEquals(firstPolicy, restarted.getRolePolicy("R", "first"));
        assertEquals(secondPolicy, restarted.getRolePolicy("R", "second"));

        AwsException aggregateError = assertThrows(AwsException.class,
                () -> restarted.putRolePolicy("R", "third", policyWithNonWhitespaceLength(241)));
        assertEquals("LimitExceeded", aggregateError.getErrorCode());
        assertEquals(409, aggregateError.getHttpStatus());

        AwsException replacementError = assertThrows(AwsException.class,
                () -> restarted.putRolePolicy("R", "first", policyWithNonWhitespaceLength(6_241)));
        assertEquals("LimitExceeded", replacementError.getErrorCode());
        assertEquals(409, replacementError.getHttpStatus());
        assertEquals(firstPolicy, restarted.getRolePolicy("R", "first"));
        assertEquals(secondPolicy, restarted.getRolePolicy("R", "second"));
    }

    @Test
    void userInlinePolicyQuotaUsesPersistedAggregateAfterRestart(@TempDir Path directory) {
        IamService first = newService(directory);
        first.createUser("R", "/");
        String firstPolicy = policyWithNonWhitespaceLength(1_200);
        String secondPolicy = policyWithNonWhitespaceLength(800);
        first.putUserPolicy("R", "first", firstPolicy);
        first.putUserPolicy("R", "second", secondPolicy);

        IamService restarted = newService(directory);
        assertEquals(firstPolicy, restarted.getUserPolicy("R", "first"));
        assertEquals(secondPolicy, restarted.getUserPolicy("R", "second"));

        AwsException aggregateError = assertThrows(AwsException.class,
                () -> restarted.putUserPolicy("R", "third", policyWithNonWhitespaceLength(200)));
        assertEquals("LimitExceeded", aggregateError.getErrorCode());
        assertEquals(409, aggregateError.getHttpStatus());

        AwsException replacementError = assertThrows(AwsException.class,
                () -> restarted.putUserPolicy("R", "first", policyWithNonWhitespaceLength(1_249)));
        assertEquals("LimitExceeded", replacementError.getErrorCode());
        assertEquals(409, replacementError.getHttpStatus());
        assertEquals(firstPolicy, restarted.getUserPolicy("R", "first"));
        assertEquals(secondPolicy, restarted.getUserPolicy("R", "second"));
    }

    @Test
    void groupInlinePolicyQuotaUsesPersistedAggregateAfterRestart(@TempDir Path directory) {
        IamService first = newService(directory);
        first.createGroup("R", "/");
        String firstPolicy = policyWithNonWhitespaceLength(3_000);
        String secondPolicy = policyWithNonWhitespaceLength(2_000);
        first.putGroupPolicy("R", "first", firstPolicy);
        first.putGroupPolicy("R", "second", secondPolicy);

        IamService restarted = newService(directory);
        assertEquals(firstPolicy, restarted.getGroupPolicy("R", "first"));
        assertEquals(secondPolicy, restarted.getGroupPolicy("R", "second"));

        AwsException aggregateError = assertThrows(AwsException.class,
                () -> restarted.putGroupPolicy("R", "third", policyWithNonWhitespaceLength(200)));
        assertEquals("LimitExceeded", aggregateError.getErrorCode());
        assertEquals(409, aggregateError.getHttpStatus());

        AwsException replacementError = assertThrows(AwsException.class,
                () -> restarted.putGroupPolicy("R", "first", policyWithNonWhitespaceLength(3_121)));
        assertEquals("LimitExceeded", replacementError.getErrorCode());
        assertEquals(409, replacementError.getHttpStatus());
        assertEquals(firstPolicy, restarted.getGroupPolicy("R", "first"));
        assertEquals(secondPolicy, restarted.getGroupPolicy("R", "second"));
    }

    @Test
    void openIdConnectProviderSurvivesRestart(@TempDir Path dir) {
        IamService first = newService(dir);
        OpenIDConnectProvider created = first.createOpenIDConnectProvider(
                OIDC_URL, List.of("sts.amazonaws.com"), List.of(THUMBPRINT), Map.of("env", "prod"));

        // A fresh service over the same persistent files = a restart with the same data dir.
        IamService restarted = newService(dir);

        OpenIDConnectProvider reloaded = restarted.getOpenIDConnectProvider(created.getArn());
        assertEquals(created.getArn(), reloaded.getArn());
        assertEquals("oidc.eks.eu-central-1.amazonaws.com/id/PERSISTED0EXAMPLE", reloaded.getUrl());
        assertEquals(List.of("sts.amazonaws.com"), reloaded.getClientIdList());
        assertEquals(List.of(THUMBPRINT), reloaded.getThumbprintList());
        assertEquals("prod", reloaded.getTags().get("env"));
        // createDate is an Instant, so a broken time round trip would surface here.
        assertNotNull(reloaded.getCreateDate());
        assertEquals(created.getCreateDate(), reloaded.getCreateDate());

        assertEquals(1, restarted.listOpenIDConnectProviders().size());
    }

    @Test
    void openIdConnectProviderMutationsSurviveRestart(@TempDir Path dir) {
        IamService first = newService(dir);
        OpenIDConnectProvider created = first.createOpenIDConnectProvider(
                OIDC_URL, List.of("sts.amazonaws.com"), List.of(THUMBPRINT), Map.of());
        first.addClientIdToOpenIDConnectProvider(created.getArn(), "extra.audience");
        first.updateOpenIDConnectProviderThumbprint(created.getArn(), List.of("aaaa", "bbbb"));

        IamService restarted = newService(dir);

        OpenIDConnectProvider reloaded = restarted.getOpenIDConnectProvider(created.getArn());
        assertEquals(List.of("sts.amazonaws.com", "extra.audience"), reloaded.getClientIdList());
        assertEquals(List.of("aaaa", "bbbb"), reloaded.getThumbprintList());
    }

    @Test
    void userAndRoleSurviveRestart(@TempDir Path dir) {
        IamService first = newService(dir);
        first.createUser("alice", "/");
        first.createRole("LambdaExec", "/", "{\"Version\":\"2012-10-17\",\"Statement\":[]}",
                "Lambda role", 3600, null);

        IamService restarted = newService(dir);

        assertEquals("alice", restarted.getUser("alice").getUserName());
        assertEquals("LambdaExec", restarted.getRole("LambdaExec").getRoleName());
    }

    @Test
    void legacySessionWithoutStoredTokenCannotAuthenticate(@TempDir Path dir) throws IOException {
        String accessKeyId = "ASIALEGACYPERSISTED";
        String secretAccessKey = "legacy-persisted-secret";
        Files.writeString(dir.resolve("iam-sessions.json"), """
                {
                  "%s": {
                    "accessKeyId": "%s",
                    "secretAccessKey": "%s",
                    "expiration": "%s"
                  }
                }
                """.formatted(
                accessKeyId, accessKeyId, secretAccessKey, Instant.now().plusSeconds(60)));

        IamService restarted = newService(dir);

        assertTrue(restarted.findSecretKey(accessKeyId, "legacy-session-token").isEmpty());
    }

    @Test
    void expiredTemporarySessionsAreRemovedAfterRestart(@TempDir Path dir) {
        Instant now = Instant.now();
        IamService first = newService(dir);
        first.registerPresignedUrlSession("000000000000", "ASIAEXPIREDPRESIGN", "expired-secret",
                "expired-token", now.minusSeconds(1), null, "s3:GetObject", "arn:aws:s3:::bucket/key");
        first.registerPresignedUrlSession("000000000000", "ASIAVALIDPRESIGN", "valid-secret",
                "valid-token", now.plusSeconds(3600), null, "s3:GetObject", "arn:aws:s3:::bucket/key");

        IamService restarted = newService(dir);
        assertEquals(1, restarted.sweepExpiredSessions(now));
        assertEquals(0, restarted.sweepExpiredSessions(now));
        assertEquals("valid-secret", restarted.findSecretKey("ASIAVALIDPRESIGN", "valid-token").orElseThrow());

        IamService subsequentRestart = newService(dir);
        assertEquals(0, subsequentRestart.sweepExpiredSessions(now));
    }

    @Test
    void expiredSessionsWithoutOriginAreRemovedFromTheirStoredAccounts(@TempDir Path dir) {
        Instant now = Instant.now();
        String foreignKey = "ASIAFOREIGNEXPIRED";
        String legacyKey = "ASIALEGACYEXPIRED";
        String validKey = "ASIAFOREIGNVALID";
        StorageBackend<String, SessionCredential> raw = load(dir, "iam-sessions.json",
                new TypeReference<Map<String, SessionCredential>>() {});
        raw.put("111122223333/" + foreignKey,
                new SessionCredential(foreignKey, "secret", "token", null, now.minusSeconds(1), null));
        raw.put(legacyKey,
                new SessionCredential(legacyKey, "secret", "token", null, now.minusSeconds(1), null));
        raw.put("111122223333/" + validKey,
                new SessionCredential(validKey, "secret", "token", null, now.plusSeconds(3600), null));

        StorageBackend<String, SessionCredential> reloaded = load(dir, "iam-sessions.json",
                new TypeReference<Map<String, SessionCredential>>() {});
        IamService restarted = newService(dir,
                new AccountAwareStorageBackend<>(reloaded, null, "000000000000"));
        assertEquals(2, restarted.sweepExpiredSessions(now));
        assertTrue(reloaded.get("111122223333/" + foreignKey).isEmpty());
        assertTrue(reloaded.get(legacyKey).isEmpty());
        assertTrue(reloaded.get("111122223333/" + validKey).isPresent());

        StorageBackend<String, SessionCredential> subsequentReload = load(dir, "iam-sessions.json",
                new TypeReference<Map<String, SessionCredential>>() {});
        IamService subsequentRestart = newService(dir,
                new AccountAwareStorageBackend<>(subsequentReload, null, "000000000000"));
        assertEquals(0, subsequentRestart.sweepExpiredSessions(now));
    }

    @ParameterizedTest
    @CsvSource({"User,false", "Role,false", "User,true", "Role,true"})
    void interruptedAttachmentRestoreKeepsDurableCount(String kind, boolean retry, @TempDir Path dir) {
        verifyRestoredAttachment(kind, retry, true, dir);
    }

    @ParameterizedTest
    @CsvSource({"User", "Role"})
    void uninterruptedAttachmentRestoreKeepsDurableCount(String kind, @TempDir Path dir) {
        verifyRestoredAttachment(kind, true, false, dir);
    }

    @ParameterizedTest
    @CsvSource({"User,before", "Role,before", "User,after", "Role,after", "User,none", "Role,none"})
    void activationCompensationRetryPersistsInertState(String kind, String interruption, @TempDir Path dir) {
        StorageBackend<String, IamUser> userStore = spy(load(dir, "iam-users.json",
                new TypeReference<Map<String, IamUser>>() {}));
        StorageBackend<String, IamRole> roleStore = spy(load(dir, "iam-roles.json",
                new TypeReference<Map<String, IamRole>>() {}));
        AtomicBoolean interrupt = new AtomicBoolean();
        if ("before".equals(interruption)) {
            interruptBeforePut(userStore, interrupt);
            interruptBeforePut(roleStore, interrupt);
        } else {
            interruptAfterPut(userStore, interrupt);
            interruptAfterPut(roleStore, interrupt);
        }
        IamService first = newService(dir, load(dir, "iam-sessions.json",
                new TypeReference<Map<String, SessionCredential>>() {}), userStore, roleStore);
        String arn = "arn:aws:iam::000000000000:policy/customer";
        String id;
        if ("User".equals(kind)) {
            IamUser user = first.createUser("principal", "/");
            id = user.getUserId();
            user.getAttachedPolicyArns().add(arn);
        } else {
            IamRole role = first.createRole("principal", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
            id = role.getRoleId();
            role.getAttachedPolicyArns().add(arn);
        }
        first.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, Map.of());
        Runnable restore = "User".equals(kind) ? first.attachUserPolicyWithRollback("principal", arn, id)
                : first.attachRolePolicyWithRollback("principal", arn, id);
        assertEquals(1, newService(dir).getPolicy(arn).getAttachmentCount());
        if (!"none".equals(interruption)) {
            interrupt.set(true);
            assertThrows(IllegalStateException.class, restore::run);
            assertEquals("after".equals(interruption) ? 0 : 1,
                    newService(dir).getPolicy(arn).getAttachmentCount());
        }
        restore.run();
        restore.run();
        IamService restarted = newService(dir);
        assertEquals(List.of(arn), "User".equals(kind)
                ? restarted.getUser("principal").getAttachedPolicyArns()
                : restarted.getRole("principal").getAttachedPolicyArns());
        assertEquals(List.of(arn), "User".equals(kind)
                ? restarted.getUser("principal").getUnresolvedPolicyArns()
                : restarted.getRole("principal").getUnresolvedPolicyArns());
        assertEquals(0, restarted.getPolicy(arn).getAttachmentCount());
        assertEquals(List.of(), restarted.listPolicies("Local", null, true));
        assertEquals(List.of(), "User".equals(kind) ? restarted.listAttachedUserPolicies("principal", null)
                : restarted.listAttachedRolePolicies("principal", null));
    }

    private void verifyRestoredAttachment(String kind, boolean retry, boolean interrupt, Path dir) {
        StorageBackend<String, IamUser> userStore = spy(load(dir, "iam-users.json",
                new TypeReference<Map<String, IamUser>>() {}));
        StorageBackend<String, IamRole> roleStore = spy(load(dir, "iam-roles.json",
                new TypeReference<Map<String, IamRole>>() {}));
        AtomicBoolean interruptAfterWrite = new AtomicBoolean();
        interruptAfterPut(userStore, interruptAfterWrite);
        interruptAfterPut(roleStore, interruptAfterWrite);
        IamService first = newService(dir, load(dir, "iam-sessions.json",
                new TypeReference<Map<String, SessionCredential>>() {}), userStore, roleStore);
        String id;
        String arn = first.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, Map.of()).getArn();
        Runnable restore;
        if ("User".equals(kind)) {
            id = first.createUser("principal", "/").getUserId();
            first.attachUserPolicy("principal", arn);
            restore = first.detachUserPolicyWithRollback("principal", arn, id);
        } else {
            id = first.createRole("principal", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null).getRoleId();
            first.attachRolePolicy("principal", arn);
            restore = first.detachRolePolicyWithRollback("principal", arn, id);
        }
        assertEquals(0, first.getPolicy(arn).getAttachmentCount());
        if (interrupt) {
            interruptAfterWrite.set(true);
            assertEquals("after durable principal write", assertThrows(IllegalStateException.class,
                    restore::run).getMessage());
        } else {
            restore.run();
        }
        if (retry) {
            restore.run();
            restore.run();
        }
        IamService restarted = newService(dir);
        List<String> attachments = "User".equals(kind)
                ? restarted.getUser("principal").getAttachedPolicyArns()
                : restarted.getRole("principal").getAttachedPolicyArns();
        assertEquals(List.of(arn), attachments);
        assertAll(
                () -> assertEquals(1, first.getPolicy(arn).getAttachmentCount(), "live count"),
                () -> assertEquals(1, restarted.getPolicy(arn).getAttachmentCount(), "restarted count"),
                () -> assertEquals(List.of(arn), restarted.listPolicies("Local", "/", true).stream()
                        .map(IamPolicy::getArn).toList(), "OnlyAttached"),
                () -> assertEquals("DeleteConflict", assertThrows(AwsException.class,
                        () -> restarted.clearNonDefaultPolicyVersions(arn)).getErrorCode()),
                () -> assertEquals("DeleteConflict", assertThrows(AwsException.class,
                        () -> restarted.deletePolicy(arn)).getErrorCode()));
    }

    @Test
    void recoveredCountIncludesGroupsButNotBoundariesAndPreservesPolicyWrites(@TempDir Path dir) {
        IamService first = newService(dir);
        String arn = first.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, Map.of()).getArn();
        first.createGroup("group", "/");
        first.attachGroupPolicy("group", arn);
        first.createRole("boundary", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
        first.putRolePermissionsBoundary("boundary", arn);
        overwriteStoredCount(dir, arn, 0);

        IamService restarted = newService(dir);
        assertEquals(1, restarted.getPolicy(arn).getAttachmentCount());
        assertEquals(1, restarted.listPolicies("Local", "/", true).getFirst().getAttachmentCount());
        restarted.createPolicyVersion(arn, EMPTY_POLICY_DOCUMENT, true);
        restarted.tagPolicy(arn, Map.of("keep", "yes", "remove", "yes"));
        restarted.untagPolicy(arn, List.of("remove"));

        IamService reloaded = newService(dir);
        IamPolicy policy = reloaded.getPolicy(arn);
        assertEquals(1, policy.getAttachmentCount());
        assertEquals("v2", policy.getDefaultVersionId());
        assertEquals(2, policy.getVersions().size());
        assertEquals(Map.of("keep", "yes"), policy.getTags());
        reloaded.detachGroupPolicy("group", arn);
        assertEquals(0, reloaded.getPolicy(arn).getAttachmentCount());
        assertTrue(reloaded.listPolicies("Local", "/", true).isEmpty());
        reloaded.clearNonDefaultPolicyVersions(arn);
        assertEquals(List.of("v2"), reloaded.listPolicyVersions(arn).stream()
                .map(version -> version.getVersionId()).toList());
    }

    @Test
    void stalePositiveCountDoesNotPreventUnattachedPolicyDeletion(@TempDir Path dir) {
        IamService first = newService(dir);
        String arn = first.createPolicy("customer", "/", null, EMPTY_POLICY_DOCUMENT, Map.of()).getArn();
        first.createPolicyVersion(arn, EMPTY_POLICY_DOCUMENT, false);
        overwriteStoredCount(dir, arn, 7);

        IamService restarted = newService(dir);
        assertEquals(0, restarted.getPolicy(arn).getAttachmentCount());
        assertEquals(0, restarted.listPolicies("Local", "/", false).getFirst().getAttachmentCount());
        assertTrue(restarted.listPolicies("Local", "/", true).isEmpty());
        restarted.clearNonDefaultPolicyVersions(arn);
        restarted.deletePolicy(arn);
        assertEquals("NoSuchEntity", assertThrows(AwsException.class,
                () -> newService(dir).getPolicy(arn)).getErrorCode());
    }

    private void overwriteStoredCount(Path dir, String arn, int count) {
        StorageBackend<String, IamPolicy> store = load(dir, "iam-policies.json",
                new TypeReference<Map<String, IamPolicy>>() {});
        IamPolicy policy = store.get(arn).orElseThrow();
        policy.setAttachmentCount(count);
        store.put(arn, policy);
    }

    private <T> void interruptAfterPut(StorageBackend<String, T> store, AtomicBoolean interrupt) {
        doAnswer(call -> {
            Object result = call.callRealMethod();
            if (interrupt.getAndSet(false)) {
                throw new IllegalStateException("after durable principal write");
            }
            return result;
        }).when(store).put(any(), any());
    }

    @ParameterizedTest
    @CsvSource({"User", "Role", "Group"})
    void unresolvedReferenceStaysInertAfterReloadUntilExplicitAttach(String kind, @TempDir Path dir) {
        IamService first = newService(dir);
        String arn = "arn:aws:iam::000000000000:policy/legacy";
        List<String> references = switch (kind) {
            case "User" -> first.createUser("principal", "/").getAttachedPolicyArns();
            case "Role" -> first.createRole("principal", "/", EMPTY_POLICY_DOCUMENT,
                    null, 3600, null).getAttachedPolicyArns();
            default -> first.createGroup("principal", "/").getAttachedPolicyArns();
        };
        references.add(arn);
        first.createPolicy("legacy", "/", null, EMPTY_POLICY_DOCUMENT, Map.of());
        IamService restarted = newService(dir);
        assertEquals(0, restarted.getPolicy(arn).getAttachmentCount());
        assertEquals(List.of(), restarted.listPolicies("Local", null, true));
        List<String> inert = switch (kind) {
            case "User" -> restarted.getUser("principal").getUnresolvedPolicyArns();
            case "Role" -> restarted.getRole("principal").getUnresolvedPolicyArns();
            default -> restarted.getGroup("principal").getUnresolvedPolicyArns();
        };
        assertEquals(List.of(arn), inert);
        if ("User".equals(kind)) {
            restarted.attachUserPolicy("principal", arn);
        } else if ("Role".equals(kind)) {
            restarted.attachRolePolicy("principal", arn);
        } else {
            restarted.attachGroupPolicy("principal", arn);
        }
        IamService activated = newService(dir);
        assertEquals(1, activated.getPolicy(arn).getAttachmentCount());
        assertEquals(List.of(arn), activated.listPolicies("Local", null, true).stream()
                .map(IamPolicy::getArn).toList());
    }

    @ParameterizedTest
    @CsvSource({"User, true", "Role, true", "Group, true",
            "User, false", "Role, false", "Group, false"})
    void policyCreationRetryPersistsInertReferences(String kind, boolean interrupt, @TempDir Path dir) {
        StorageBackend<String, IamUser> userStore = spy(load(dir, "iam-users.json", new TypeReference<>() {}));
        StorageBackend<String, IamRole> roleStore = spy(load(dir, "iam-roles.json", new TypeReference<>() {}));
        StorageBackend<String, IamGroup> groupStore = spy(load(dir, "iam-groups.json", new TypeReference<>() {}));
        AtomicBoolean rejectWrite = new AtomicBoolean();
        interruptBeforePut(userStore, rejectWrite);
        interruptBeforePut(roleStore, rejectWrite);
        interruptBeforePut(groupStore, rejectWrite);
        IamService first = newService(dir, load(dir, "iam-sessions.json", new TypeReference<>() {}),
                userStore, roleStore, groupStore);
        String arn = "arn:aws:iam::000000000000:policy/legacy";
        String accessKey;
        if ("Role".equals(kind)) {
            IamRole role = first.createRole("principal", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
            role.getAttachedPolicyArns().add(arn);
            roleStore.put("principal", role);
            accessKey = "ASIAINERTREFERENCE";
            first.registerSession(accessKey, role.getArn(), Instant.now().plusSeconds(3600));
        } else {
            IamUser user = first.createUser("principal", "/");
            accessKey = first.createAccessKey("principal").getAccessKeyId();
            if ("Group".equals(kind)) {
                IamGroup group = first.createGroup("group", "/");
                first.addUserToGroup("group", "principal");
                group.getAttachedPolicyArns().add(arn);
                groupStore.put("group", group);
            } else {
                user.getAttachedPolicyArns().add(arn);
                userStore.put("principal", user);
            }
        }
        String document = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        if (interrupt) {
            rejectWrite.set(true);
            assertEquals("before durable marker write", assertThrows(IllegalStateException.class,
                    () -> first.createPolicy("legacy", "/", null, document, Map.of())).getMessage());
            assertEquals("NoSuchEntity", assertThrows(AwsException.class, () -> first.getPolicy(arn)).getErrorCode());
            assertEquals("NoSuchEntity", assertThrows(AwsException.class,
                    () -> newService(dir).getPolicy(arn)).getErrorCode());
        }
        first.createPolicy("legacy", "/", null, document, Map.of());
        IamService restarted = newService(dir);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        assertAll(
                () -> assertEquals(0, restarted.getPolicy(arn).getAttachmentCount()),
                () -> assertTrue(restarted.listPolicies("Local", null, true).isEmpty()),
                () -> assertEquals(IamPolicyEvaluator.Decision.DENY,
                        evaluator.evaluate(restarted.resolveCallerContext(accessKey), null, "s3:GetObject", "*", null)));
        if ("User".equals(kind)) {
            restarted.attachUserPolicy("principal", arn);
        } else if ("Role".equals(kind)) {
            restarted.attachRolePolicy("principal", arn);
        } else {
            restarted.attachGroupPolicy("group", arn);
        }
        IamService activated = newService(dir);
        assertEquals(1, activated.getPolicy(arn).getAttachmentCount());
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(activated.resolveCallerContext(accessKey), null, "s3:GetObject", "*", null));
    }

    private <T> void interruptBeforePut(StorageBackend<String, T> store, AtomicBoolean interrupt) {
        doAnswer(call -> {
            if (interrupt.getAndSet(false)) {
                throw new IllegalStateException("before durable marker write");
            }
            return call.callRealMethod();
        }).when(store).put(any(), any());
    }

    @ParameterizedTest
    @CsvSource({"User,true", "User,false", "Role,true", "Role,false", "Group,true", "Group,false"})
    void legacyPrincipalWithoutMarkersPreservesActiveAndMissingReferences(String kind, boolean policyExists,
                                                                          @TempDir Path dir) throws IOException {
        IamService first = newService(dir);
        String arn = "arn:aws:iam::000000000000:policy/legacy-metadata";
        if (policyExists) {
            first.createPolicy("legacy-metadata", "/", null, EMPTY_POLICY_DOCUMENT, Map.of());
        }
        switch (kind) {
            case "User" -> first.createUser("principal", "/");
            case "Role" -> first.createRole("principal", "/", EMPTY_POLICY_DOCUMENT, null, 3600, null);
            default -> first.createGroup("principal", "/");
        }
        String file = switch (kind) {
            case "User" -> "iam-users.json";
            case "Role" -> "iam-roles.json";
            default -> "iam-groups.json";
        };
        Path path = dir.resolve(file);
        JsonNode stored = JacksonConfig.jsonMapper().readTree(Files.readString(path));
        assertEquals(1, stored.size());
        for (JsonNode node : stored) {
            ObjectNode principal = (ObjectNode) node;
            principal.remove("unresolvedPolicyArns");
            principal.putArray("attachedPolicyArns").add(arn);
        }
        Files.writeString(path, JacksonConfig.jsonMapper().writeValueAsString(stored));

        IamService restarted = newService(dir);
        List<String> unresolved = switch (kind) {
            case "User" -> restarted.getUser("principal").getUnresolvedPolicyArns();
            case "Role" -> restarted.getRole("principal").getUnresolvedPolicyArns();
            default -> restarted.getGroup("principal").getUnresolvedPolicyArns();
        };
        assertEquals(List.of(), unresolved);
        if (!policyExists) {
            restarted.createPolicy("legacy-metadata", "/", null, EMPTY_POLICY_DOCUMENT, Map.of());
        }
        assertEquals(policyExists ? 1 : 0, restarted.getPolicy(arn).getAttachmentCount());
        assertEquals(policyExists ? List.of() : List.of(arn), unresolved);
        IamService reloaded = newService(dir);
        assertEquals(policyExists ? 1 : 0, reloaded.getPolicy(arn).getAttachmentCount());
        assertEquals(policyExists ? List.of(arn) : List.of(),
                reloaded.listPolicies("Local", null, true).stream().map(IamPolicy::getArn).toList());
    }

    private IamService newService(Path dir) {
        return newService(dir, load(dir, "iam-sessions.json",
                new TypeReference<Map<String, SessionCredential>>() {}));
    }

    private IamService newService(Path dir, StorageBackend<String, SessionCredential> sessionStore) {
        return newService(dir, sessionStore,
                load(dir, "iam-users.json", new TypeReference<Map<String, IamUser>>() {}),
                load(dir, "iam-roles.json", new TypeReference<Map<String, IamRole>>() {}));
    }

    private IamService newService(Path dir, StorageBackend<String, SessionCredential> sessionStore,
                                  StorageBackend<String, IamUser> userStore,
                                  StorageBackend<String, IamRole> roleStore) {
        return newService(dir, sessionStore, userStore, roleStore,
                load(dir, "iam-groups.json", new TypeReference<Map<String, IamGroup>>() {}));
    }

    private IamService newService(Path dir, StorageBackend<String, SessionCredential> sessionStore,
                                  StorageBackend<String, IamUser> userStore,
                                  StorageBackend<String, IamRole> roleStore,
                                  StorageBackend<String, IamGroup> groupStore) {
        return new IamService(
                userStore,
                groupStore,
                roleStore,
                load(dir, "iam-policies.json", new TypeReference<Map<String, IamPolicy>>() {}),
                load(dir, "iam-access-keys.json", new TypeReference<Map<String, AccessKey>>() {}),
                load(dir, "iam-instance-profiles.json", new TypeReference<Map<String, InstanceProfile>>() {}),
                sessionStore,
                load(dir, "iam-account-aliases.json", new TypeReference<Map<String, String>>() {}),
                load(dir, "iam-password-policy.json", new TypeReference<Map<String, AccountPasswordPolicy>>() {}),
                load(dir, "iam-oidc-providers.json", new TypeReference<Map<String, OpenIDConnectProvider>>() {}),
                load(dir, "iam-slr-deletions.json", new TypeReference<Map<String, String>>() {}),
                new RegionResolver("us-east-1", "000000000000"),
                false,
                null);
    }

    /**
     * A virtual MFA device's seed is the shared secret an authenticator app was programmed with,
     * so losing it on restart would silently break every paired device: the codes would keep
     * being generated and would simply stop being accepted. The assignment has to survive too,
     * or a restart would quietly detach every user's MFA.
     */
    @Test
    void virtualMfaDeviceSurvivesRestartWithItsSeedAndAssignment(@TempDir Path dir) {
        StorageBackend<String, IamUser> users = load(dir, "iam-users.json", new TypeReference<>() {});
        StorageBackend<String, VirtualMfaDevice> devices =
                load(dir, "iam-virtual-mfa-devices.json", new TypeReference<>() {});
        IamService first = newServiceWithMfa(users, devices);
        first.createUser("mfa-persist-user", "/");
        VirtualMfaDevice created = first.createVirtualMfaDevice("mfa-persist", "/", Map.of("env", "prod"));
        long step = Totp.stepAt(Instant.now());
        first.enableMfaDevice("mfa-persist-user", created.getSerialNumber(),
                Totp.codeAt(created.getBase32Seed(), step - 1),
                Totp.codeAt(created.getBase32Seed(), step));

        // A fresh service over the same files is a restart with the same data dir.
        IamService restarted = newServiceWithMfa(
                load(dir, "iam-users.json", new TypeReference<>() {}),
                load(dir, "iam-virtual-mfa-devices.json", new TypeReference<>() {}));

        VirtualMfaDevice reloaded = restarted.getVirtualMfaDevice(created.getSerialNumber());
        assertEquals(created.getBase32Seed(), reloaded.getBase32Seed(), "the seed must survive");
        assertEquals("mfa-persist-user", reloaded.getUserName());
        assertEquals("prod", reloaded.getTags().get("env"));
        // enableDate and createDate are Instants, so a broken time round trip surfaces here.
        assertNotNull(reloaded.getEnableDate());
        assertEquals(created.getCreateDate(), reloaded.getCreateDate());

        // And the reloaded seed still verifies a code, which is what actually matters to a caller.
        long afterRestart = Totp.stepAt(Instant.now());
        restarted.resyncMfaDevice("mfa-persist-user", created.getSerialNumber(),
                Totp.codeAt(reloaded.getBase32Seed(), afterRestart - 1),
                Totp.codeAt(reloaded.getBase32Seed(), afterRestart));
    }

    private IamService newServiceWithMfa(StorageBackend<String, IamUser> users,
                                         StorageBackend<String, VirtualMfaDevice> devices) {
        return new IamService(
                users, new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), devices, new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), false, null);
    }

    private <V> StorageBackend<String, V> load(Path dir, String file, TypeReference<Map<String, V>> type) {
        PersistentStorage<String, V> backend = new PersistentStorage<>(dir.resolve(file), type);
        backend.load();
        return backend;
    }
}
