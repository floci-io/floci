package io.floci.aws.services.redshiftserverless;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.rds.proxy.PasswordValidator;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.TempCredential;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RedshiftServerlessRuntimeTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String BACKEND_ID = "serverless_us-east-1_my-wg";
    private static final String RELAY_KEY = ACCOUNT + ":" + BACKEND_ID;
    private static final String WORKGROUP_ARN = "arn:aws:redshift-serverless:" + REGION + ":" + ACCOUNT
            + ":workgroup/11111111-2222-3333-4444-555555555555";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/load";
    private static final RedshiftServerlessRuntime.IamRoles ROLES = new RedshiftServerlessRuntime.IamRoles(
            List.of(ROLE, "arn:aws:iam::" + ACCOUNT + ":role/other"), ROLE);
    private static final Endpoint ENDPOINT = new Endpoint("localhost", 7100);

    private final RedshiftContainerManager containers = mock(RedshiftContainerManager.class);
    private final RedshiftProxyManager proxies = mock(RedshiftProxyManager.class);
    private final RedshiftCredentialBroker broker = new RedshiftCredentialBroker();
    private final RedshiftServerlessRuntime runtime = new RedshiftServerlessRuntime(containers, proxies, broker);

    private static RedshiftContainerHandle handle() {
        return new RedshiftContainerHandle("container-id", BACKEND_ID, "172.17.0.5", 5432);
    }

    private PasswordValidator startAndCaptureValidator(RedshiftServerlessRuntime.AdminCredentials admin) {
        when(containers.start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());
        runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123", "analytics", ENDPOINT, false,
                () -> Optional.ofNullable(admin), ROLES, WORKGROUP_ARN);
        ArgumentCaptor<PasswordValidator> validator = ArgumentCaptor.forClass(PasswordValidator.class);
        verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), eq("172.17.0.5"), eq(5432), eq("localhost"),
                eq("root"), eq("Secret123"), eq("analytics"), validator.capture(), eq(ROLES.arns()),
                eq(ROLE), eq(WORKGROUP_ARN));
        return validator.getValue();
    }

    @Test
    void startRunsTheContainerThenFrontsItWithTheProxyOnTheAllocatedEndpoint() {
        when(containers.start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());

        RedshiftServerlessRuntime.Backend backend = runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123",
                "analytics", ENDPOINT, false, Optional::empty, ROLES, WORKGROUP_ARN);

        assertEquals(new RedshiftServerlessRuntime.Backend("172.17.0.5", 5432), backend);
        InOrder order = inOrder(containers, proxies);
        order.verify(containers).start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless");
        order.verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), eq("172.17.0.5"), eq(5432), eq("localhost"),
                eq("root"), eq("Secret123"), eq("analytics"), any(PasswordValidator.class), eq(ROLES.arns()),
                eq(ROLE), eq(WORKGROUP_ARN));
        verify(containers, never()).adoptOrStart(any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRoleChangeReachesTheProxyOfTheWorkgroup() {
        runtime.updateIamRoles(ACCOUNT, REGION, "my-wg", ROLES);

        verify(proxies).updateIamRoles(RELAY_KEY, ROLES.arns(), ROLE);
    }

    @Test
    void takeSnapshotDumpsTheWorkgroupBackend() {
        Path dump = Path.of("/tmp/dump.sql");

        runtime.takeSnapshot(ACCOUNT, REGION, "my-wg", "root", "analytics", dump);

        verify(containers).takeSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", dump, true);
    }

    @Test
    void restoreSnapshotEmptiesTheSchemasBeforeReplayingTheDumpAndStopsOnError() {
        Path dump = Path.of("/tmp/dump.sql");

        runtime.restoreSnapshot(ACCOUNT, REGION, "my-wg", "root", "analytics", dump);

        InOrder order = inOrder(containers);
        order.verify(containers).takeSnapshot(eq(ACCOUNT), eq(BACKEND_ID), eq("root"), eq("analytics"), any(Path.class), eq(true));
        order.verify(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics");
        order.verify(containers).restoreSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", dump, true);
    }

    @Test
    void aFailedReplayPutsTheEarlierContentsBack() {
        Path dump = Path.of("/tmp/dump.sql");
        doThrow(new AwsException("InternalFailure", "bad dump", 500)).when(containers)
                .restoreSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", dump, true);

        assertThrows(AwsException.class,
                () -> runtime.restoreSnapshot(ACCOUNT, REGION, "my-wg", "root", "analytics", dump));

        verify(containers, times(2)).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics");
        verify(containers, times(2)).restoreSnapshot(eq(ACCOUNT), eq(BACKEND_ID), eq("root"), eq("analytics"),
                any(Path.class), eq(true));
    }

    @Test
    void credentialFailureKeepsSafetyDumpUntilDataIsRestored() {
        Path dump = Path.of("/tmp/dump.sql");
        AtomicReference<Path> safety = new AtomicReference<>();
        doAnswer(invocation -> {
            safety.set(invocation.getArgument(4, Path.class));
            return null;
        }).when(containers).takeSnapshot(any(), any(), any(), any(), any(), eq(true));
        AwsException failure = new AwsException("InvalidRequestException", "Secret has replicas", 400);

        assertSame(failure, assertThrows(AwsException.class, () -> runtime.restoreSnapshot(
                ACCOUNT, REGION, "my-wg", "root", "analytics", dump, () -> {
                    assertTrue(Files.exists(safety.get()));
                    throw failure;
                })));

        InOrder order = inOrder(containers);
        order.verify(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics");
        order.verify(containers).restoreSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", dump, true);
        order.verify(containers).resetUserSchemas(ACCOUNT, BACKEND_ID, "root", "analytics");
        order.verify(containers).restoreSnapshot(ACCOUNT, BACKEND_ID, "root", "analytics", safety.get(), true);
        assertFalse(Files.exists(safety.get()));
    }

    @Test
    void failedAdoptedProxyUsesRecoveryRollback() {
        when(containers.adoptOrStart(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());
        doThrow(new RuntimeException("port in use")).when(proxies).startProxy(any(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(PasswordValidator.class), any(), any(), any());

        assertThrows(RuntimeException.class, () -> runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123",
                "analytics", ENDPOINT, true, Optional::empty, ROLES, WORKGROUP_ARN));

        verify(proxies).stopProxy(RELAY_KEY);
        verify(containers).rollbackStartup(ACCOUNT, BACKEND_ID);
        verify(containers, never()).stop(ACCOUNT, BACKEND_ID);
    }

    @Test
    void adoptReattachesToASurvivingContainer() {
        when(containers.adoptOrStart(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());

        runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123", "analytics", ENDPOINT, true, Optional::empty,
                ROLES, WORKGROUP_ARN);

        verify(containers, never()).start(any(), any(), any(), any(), any(), any());
        verify(proxies).startProxy(eq(RELAY_KEY), eq(7100), any(), anyInt(), any(), any(), any(), any(),
                any(PasswordValidator.class), any(), any(), any());
    }

    @Test
    void aProxyThatFailsToStartRollsBackTheContainerAndCredentials() {
        when(containers.start(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics", "serverless")).thenReturn(handle());
        doThrow(new RuntimeException("port in use")).when(proxies).startProxy(any(), anyInt(), any(), anyInt(),
                any(), any(), any(), any(), any(PasswordValidator.class), any(), any(), any());
        broker.issue(ACCOUNT, BACKEND_ID, "IAM:alice", List.of(), 900);

        assertThrows(RuntimeException.class, () -> runtime.start(ACCOUNT, REGION, "my-wg", "root", "Secret123",
                "analytics", ENDPOINT, false, Optional::empty, ROLES, WORKGROUP_ARN));

        verify(proxies).stopProxy(RELAY_KEY);
        verify(containers).rollbackStartup(ACCOUNT, BACKEND_ID);
        assertTrue(broker.resolve(ACCOUNT, BACKEND_ID, "IAM:alice").isEmpty());
    }

    @Test
    void stopClosesTheProxyBeforeRemovingTheContainerAndRevokesCredentials() {
        broker.issue(ACCOUNT, BACKEND_ID, "IAM:alice", List.of(), 900);

        runtime.stop(ACCOUNT, REGION, "my-wg");

        InOrder order = inOrder(proxies, containers);
        order.verify(proxies).stopProxy(RELAY_KEY);
        order.verify(containers).stop(ACCOUNT, BACKEND_ID);
        assertTrue(broker.resolve(ACCOUNT, BACKEND_ID, "IAM:alice").isEmpty());
    }

    @Test
    void aProxyThatCannotBeClosedStopsTheStopBeforeTheContainerIsTouched() {
        doThrow(new RuntimeException("listener still bound")).when(proxies).stopProxy(RELAY_KEY);

        assertThrows(RuntimeException.class, () -> runtime.stop(ACCOUNT, REGION, "my-wg"));

        verify(containers, never()).stop(any(), any());
    }

    @Test
    void changeMasterPasswordUpdatesTheRoleAndTheProxyBackendLeg() {
        runtime.changeMasterPassword(ACCOUNT, REGION, "my-wg", "root", "analytics", "Secret123", "Changed123");

        verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Changed123", "analytics");
        verify(proxies).updateMasterPassword(RELAY_KEY, "Changed123");
    }

    @Test
    void aProxyUpdateThatFailsPutsTheRolePasswordBack() {
        doThrow(new RuntimeException("proxy gone")).when(proxies).updateMasterPassword(RELAY_KEY, "Changed123");

        assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", "Secret123", "Changed123"));

        verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics");
    }

    @Test
    void aFailedRollbackKeepsTheOriginalProxyFailureAsTheThrownError() {
        RuntimeException proxyFailure = new RuntimeException("proxy gone");
        doThrow(proxyFailure).when(proxies).updateMasterPassword(RELAY_KEY, "Changed123");
        doThrow(new RuntimeException("psql failed")).when(containers)
                .alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics");

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", "Secret123", "Changed123"));

        assertEquals(proxyFailure, thrown);
        assertEquals(1, thrown.getSuppressed().length);
    }

    @Test
    void aRoleChangeThatFailsLeavesTheProxyAlone() {
        doThrow(new RuntimeException("psql failed")).when(containers)
                .alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Secret123", "analytics");

        assertThrows(RuntimeException.class,
                () -> runtime.changeMasterPassword(ACCOUNT, REGION, "my-wg", "root", "analytics", null, "Secret123"));

        verify(proxies, never()).updateMasterPassword(any(), any());
    }

    @Test
    void withNoOldPasswordAFailedProxyUpdateLeavesTheRoleAsItIs() {
        RuntimeException proxyFailure = new RuntimeException("proxy gone");
        doThrow(proxyFailure).when(proxies).updateMasterPassword(RELAY_KEY, "Secret123");

        RuntimeException thrown = assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", null, "Secret123"));

        assertEquals(proxyFailure, thrown);
        verify(containers, times(1)).alterUserPassword(any(), any(), any(), any(), any());
    }

    @Test
    void theAdminPairIsMasterEquivalentAndAWrongAdminPasswordIsRejected() {
        PasswordValidator validator = startAndCaptureValidator(
                new RedshiftServerlessRuntime.AdminCredentials("root", "Secret123"));

        assertEquals(PasswordValidator.AuthResult.MASTER_EQUIVALENT, validator.validate("root", "Secret123"));
        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("root", "wrong"));
    }

    @Test
    void aLiveGetCredentialsPasswordIsMasterEquivalentAndAStaleOneForThatUserIsRejected() {
        PasswordValidator validator = startAndCaptureValidator(
                new RedshiftServerlessRuntime.AdminCredentials("root", "Secret123"));

        TempCredential credential = runtime.issueCredential(ACCOUNT, REGION, "my-wg", "IAM:alice", 900, "AKIAALICE");

        assertEquals("AKIAALICE", credential.callerAccessKeyId());
        assertEquals(PasswordValidator.AuthResult.MASTER_EQUIVALENT,
                validator.validate("IAM:alice", credential.password()));
        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("IAM:alice", "stale"));
        assertEquals(PasswordValidator.AuthResult.PASSTHROUGH, validator.validate("someone-else", "pw"));
    }

    @Test
    void aNamespaceThatIsGoneVouchesForNothing() {
        PasswordValidator validator = startAndCaptureValidator(null);
        TempCredential credential = runtime.issueCredential(ACCOUNT, REGION, "my-wg", "IAM:alice", 900, "AKIAALICE");

        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("root", "Secret123"));
        assertEquals(PasswordValidator.AuthResult.REJECT, validator.validate("IAM:alice", credential.password()));
    }

    @Test
    void theBackendIdCannotCollideWithAClusterIdentifier() {
        assertEquals(BACKEND_ID, RedshiftServerlessRuntime.backendId(REGION, "my-wg"));
        assertTrue(BACKEND_ID.contains("_"), "cluster identifiers cannot contain an underscore");
    }

    @Test
    void generatePasswordRetriesUntilAllRequiredCharacterClassesArePresent() {
        Iterator<String> candidates = List.of(
                "abcdefghijklmnopqrstuvwxyz123456",
                "ABCDEFGHIJKLMNOPQRSTUVWXYZ123456",
                "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdef",
                "AdminPassword123WithAllClassesOk"
        ).iterator();

        String password = runtime.generatePassword(candidates::next);

        assertEquals("AdminPassword123WithAllClassesOk", password);
    }

    @Test
    void generatedPasswordsAreLongAlphanumericAndDifferEachTime() {
        String first = runtime.generatePassword();
        String second = runtime.generatePassword();

        assertEquals(32, first.length());
        assertTrue(first.matches("[A-Za-z0-9]+"), first);
        assertTrue(first.matches(".*[A-Z].*") && first.matches(".*[a-z].*") && first.matches(".*[0-9].*"), first);
        assertNotEquals(first, second);
    }

    @Test
    void aRollbackThatTheProxyRejectsPutsTheRoleBackToTheRotatedPasswordInOrder() {
        doThrow(new RuntimeException("proxy failed")).when(proxies).updateMasterPassword(RELAY_KEY, "Old123");

        assertThrows(RuntimeException.class, () -> runtime.changeMasterPassword(
                ACCOUNT, REGION, "my-wg", "root", "analytics", "New456", "Old123"));

        InOrder order = inOrder(containers, proxies);
        order.verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "Old123", "analytics");
        order.verify(proxies).updateMasterPassword(RELAY_KEY, "Old123");
        order.verify(containers).alterUserPassword(ACCOUNT, BACKEND_ID, "root", "New456", "analytics");
    }
}
