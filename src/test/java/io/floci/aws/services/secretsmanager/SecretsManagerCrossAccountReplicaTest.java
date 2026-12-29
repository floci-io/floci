package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.CrossAccountReplicator.Association;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.Secret.CrossAccountPrimary;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SecretsManagerCrossAccountReplicaTest {

    private static final String REGION = "us-east-1";
    private static final String PRIMARY_ACCOUNT = "000000000000";
    private static final String REPLICA_ACCOUNT = "111122223333";
    private static final String KEY = "arn:aws:kms:us-east-1:111122223333:key/replica";
    private static final String ROLE = "arn:aws:iam::000000000000:role/replication";

    private final AccountAwareStorageBackend<Secret> store = AccountAwareStorageBackend.inMemory(PRIMARY_ACCOUNT);
    private final ReplicationAccess access = mock(ReplicationAccess.class);
    private final KmsService kms = mock(KmsService.class);
    private SecretsManagerService service;
    private Secret primary;
    private Secret replica;

    @BeforeEach
    void setUp() {
        when(kms.findKeyArnOfAccount(anyString(), anyString(), anyString()))
                .thenAnswer(call -> Optional.of(call.<String>getArgument(0)));
        when(kms.isEnabledKey(anyString())).thenReturn(true);
        when(access.keyRefusal(any(), any(), any(), any())).thenReturn(Optional.empty());
        service = new SecretsManagerService(store, 30, new RegionResolver(REGION, PRIMARY_ACCOUNT), null,
                JacksonConfig.jsonMapper(), kms, List.of(), access);
        primary = service.createSecret("primary", "one", null, "described", "alias/primary", null, REGION);
        replica = replicaOf(primary, "replica");
    }

    /** A replica the other account created, as its own request stores it. */
    private Secret replicaOf(Secret of, String name) {
        Secret created = new Secret();
        created.setName(name);
        created.setArn("arn:aws:secretsmanager:" + REGION + ":" + REPLICA_ACCOUNT + ":secret:" + name + "-AbCdEf");
        created.setKmsKeyId(KEY);
        created.setVersions(Map.of());
        created.setCrossAccountPrimary(new CrossAccountPrimary(of.getArn(), CrossAccountReplicator.PENDING, null));
        store.putForAccount(REPLICA_ACCOUNT, REGION + "::" + name, created);
        return created;
    }

    private Secret replica() {
        return store.getForAccount(REPLICA_ACCOUNT, REGION + "::replica").orElseThrow();
    }

    private Secret primary() {
        return service.describeSecret(primary.getArn(), REGION);
    }

    private void associate(String roleArn) {
        service.associateCrossAccountReplica(
                new Association("primary", replica.getArn(), null, roleArn), REGION);
    }

    private static String current(Secret secret) {
        return secret.getVersions().values().stream()
                .filter(version -> version.getVersionStages().contains("AWSCURRENT"))
                .map(SecretVersion::getSecretString).findFirst().orElse(null);
    }

    private static void refused(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    @Test
    void anAssociatedReplicaHoldsThePrimarysValueAndEveryLaterOne() {
        associate(null);
        assertEquals("one", current(replica()));
        assertEquals("described", replica().getDescription());
        assertEquals("InSync", replica().getCrossAccountPrimary().replicationStatus());
        assertEquals("InSync", primary().getCrossAccountReplica().replicationStatus());

        service.putSecretValue("primary", "two", null, null, REGION, null);
        assertEquals("two", current(replica()));
        assertEquals(primary().getVersions().keySet(), replica().getVersions().keySet());
        assertEquals(KEY, replica().getKmsKeyId());
        replica().getVersions().values().forEach(version -> assertEquals(KEY, version.getEncryptionKeyArn()));
    }

    @Test
    void tagsAndResourcePoliciesStayEachAccountsOwn() {
        associate(null);
        clearInvocations(access);
        service.tagResource("primary", List.of(new Secret.Tag("team", "a")), REGION);
        service.putResourcePolicy("primary", "{}", REGION);
        assertNull(replica().getTags());
        assertNull(replica().getResourcePolicy());
        verify(access, never()).keyRefusal(any(), any(), any(), any());

        service.tagResource(replica.getArn(), List.of(new Secret.Tag("team", "b")), REGION);
        assertEquals("b", replica().getTags().getFirst().value());
    }

    @Test
    void aCopyThatFailsIsReportedOnBothSidesAndRetriedByTheNextChange() {
        associate(ROLE);
        when(access.keyRefusal(any(), eq(ROLE), any(), any())).thenReturn(Optional.of("no key"));
        service.putSecretValue("primary", "two", null, null, REGION, null);
        assertEquals("one", current(replica()));
        assertEquals("two", current(primary()));
        assertEquals("Failed", primary().getCrossAccountReplica().replicationStatus());
        assertEquals("Replication failed: no key", replica().getCrossAccountPrimary().statusMessage());

        when(access.keyRefusal(any(), eq(ROLE), any(), any())).thenReturn(Optional.empty());
        associate(ROLE);
        assertEquals("two", current(replica()));
        assertNull(primary().getCrossAccountReplica().statusMessage());
    }

    @Test
    void aReplicaWhoseKeyIsDisabledIsNotReplicatedTo() {
        when(kms.isEnabledKey(KEY)).thenReturn(false);
        associate(null);
        assertEquals("Failed", primary().getCrossAccountReplica().replicationStatus());
        assertTrue(replica().getVersions().isEmpty());
    }

    /** An old version stays under the key it was written with, so its copy needs that key and not only today's. */
    @Test
    void aCopyReadsEachVersionUnderTheKeyItWasWrittenWith() {
        String first = "arn:aws:kms:us-east-1:000000000000:key/first";
        String second = "arn:aws:kms:us-east-1:000000000000:key/second";
        Secret stored = primary();
        SecretVersion old = SecretsManagerService.copyVersion(stored.getVersions().values().iterator().next());
        old.setVersionId("old");
        old.setVersionStages(List.of());
        old.setEncryptionKeyArn(first);
        stored.getVersions().values().forEach(version -> version.setEncryptionKeyArn(second));
        stored.getVersions().put("old", old);
        service.putSecret(REGION, stored);
        assertEquals(Set.of(first, second), CrossAccountReplicator.keysOfValues(primary()));

        when(kms.isEnabledKey(first)).thenReturn(false);
        associate(null);
        assertEquals("Replication failed: the KMS key " + first + " isn't available and enabled.",
                primary().getCrossAccountReplica().statusMessage());

        when(kms.isEnabledKey(first)).thenReturn(true);
        associate(null);
        assertEquals("InSync", primary().getCrossAccountReplica().replicationStatus());
    }

    @Test
    void aRefusedAssociationChangesNeitherSecret() {
        doThrow(new AwsException("AccessDeniedException", "no", 400)).when(access)
                .authorizeAssociation(any(), any(), any(), any());
        refused("AccessDeniedException", () -> associate(null));
        assertNull(primary().getCrossAccountReplica());
        assertEquals("Pending", replica().getCrossAccountPrimary().replicationStatus());
    }

    @Test
    void theOrganizationIsCheckedOnTheFirstAssociationOnlyAndNotWithoutARestriction() {
        associate(null);
        verify(access).requireSameOrganization(any(), eq(primary.getArn()), eq(replica.getArn()));
        clearInvocations(access);
        associate(null);
        verify(access, never()).requireSameOrganization(any(), any(), any());

        service.disassociateCrossAccountReplica("primary", replica.getArn(), REGION);
        service.associateCrossAccountReplica(
                new Association("primary", replica.getArn(), "NoRestriction", null), REGION);
        verify(access, never()).requireSameOrganization(any(), any(), any());
    }

    @Test
    void aPrimaryHasOneReplicaAndOnlyOneCreatedForIt() {
        Secret another = service.createSecret("another", "x", null, null, null, null, REGION);
        Secret ofAnother = replicaOf(another, "of-another");
        refused("InvalidRequestException", () -> service.associateCrossAccountReplica(
                new Association("primary", ofAnother.getArn(), null, null), REGION));
        refused("ResourceNotFoundException", () -> service.associateCrossAccountReplica(new Association("primary",
                replica.getArn().replace("replica-", "missing-"), null, null), REGION));
        refused("InvalidParameterException", () -> service.associateCrossAccountReplica(
                new Association("primary", another.getArn(), null, null), REGION));
        refused("InvalidParameterException", () -> service.associateCrossAccountReplica(new Association("primary",
                replica.getArn().replace(REGION, "eu-west-1"), null, null), REGION));
        refused("InvalidParameterException", () -> service.associateCrossAccountReplica(new Association("primary",
                replica.getArn().replace("arn:aws:", "arn:aws-cn:"), null, null), REGION));

        associate(null);
        Secret second = replicaOf(primary, "second");
        refused("LimitExceededException", () -> service.associateCrossAccountReplica(
                new Association("primary", second.getArn(), null, null), REGION));
    }

    @Test
    void aReplicationRoleIsThePrimaryAccountsAndNeedsACustomerManagedKey() {
        refused("InvalidParameterException", () -> associate(ROLE.replace(PRIMARY_ACCOUNT, REPLICA_ACCOUNT)));
        refused("InvalidParameterException", () -> associate("not-an-arn-of-a-role"));
        refused("InvalidParameterException", () -> associate(ROLE.replace("iam::", "iam:us-east-1:")));
        refused("InvalidParameterException", () -> associate(ROLE.replace("arn:aws:", "arn:aws-cn:")));
        Secret plain = service.createSecret("plain", "x", null, null, "aws/secretsmanager", null, REGION);
        Secret ofPlain = replicaOf(plain, "of-plain");
        refused("InvalidRequestException", () -> service.associateCrossAccountReplica(
                new Association("plain", ofPlain.getArn(), null, ROLE), REGION));
    }

    @Test
    void aReplicaRefusesWhatItsPrimaryDecidesUntilReplicationIsStoppedFromItsSide() {
        associate(null);
        String arn = replica.getArn();
        for (Executable write : List.<Executable>of(
                () -> service.putSecretValue(arn, "x", null, null, REGION, null),
                () -> service.updateSecret(arn, "x", null, REGION),
                () -> service.deleteSecret(arn, null, true, REGION),
                () -> service.rotateSecret(arn, null, null, null, true, REGION),
                () -> service.cancelRotateSecret(arn, REGION),
                () -> service.updateSecretVersionStage(arn, null, null, "AWSCURRENT", REGION),
                () -> service.replicateSecretToRegions(arn,
                        List.of(new SecretsManagerService.ReplicaRegion("eu-west-1", null)), false, REGION),
                () -> service.removeRegionsFromReplication(arn, List.of("eu-west-1"), REGION))) {
            refused("InvalidRequestException", write);
        }

        service.disassociateCrossAccountReplica("primary", arn, REGION);
        assertNull(primary().getCrossAccountReplica());
        assertEquals("Detached", replica().getCrossAccountPrimary().replicationStatus());
        refused("InvalidRequestException", () -> service.putSecretValue(arn, "x", null, null, REGION, null));
        service.putSecretValue("primary", "two", null, null, REGION, null);
        assertEquals("one", current(replica()));

        service.stopReplicationToReplica(arn, REGION);
        assertNull(replica().getCrossAccountPrimary());
        service.putSecretValue(arn, "own", null, null, REGION, null);
        assertEquals("own", current(replica()));
    }

    @Test
    void aPrimaryIsDeletedOnlyOnceItsReplicaIsDisassociatedEvenAfterTheReplicaStopped() {
        associate(null);
        refused("InvalidRequestException", () -> service.deleteSecret("primary", null, true, REGION));
        service.stopReplicationToReplica(replica.getArn(), REGION);
        assertEquals("Detached", primary().getCrossAccountReplica().replicationStatus());
        service.putSecretValue("primary", "two", null, null, REGION, null);
        assertEquals("one", current(replica()));
        refused("InvalidRequestException", () -> service.deleteSecret("primary", null, true, REGION));
        service.disassociateCrossAccountReplica("primary", replica.getArn(), REGION);
        refused("InvalidRequestException",
                () -> service.disassociateCrossAccountReplica("primary", replica.getArn(), REGION));
        service.deleteSecret("primary", null, true, REGION);
    }

    @Test
    void aReplicaIsCreatedWithNoValueUnderACustomerManagedKeyForAnotherAccountsSecret() {
        String of = "arn:aws:secretsmanager:us-east-1:444455556666:secret:theirs-AbCdEf";
        Secret created = service.createCrossAccountReplica("mine", of, "alias/mine", null, null, REGION);
        assertTrue(created.getVersions().isEmpty());
        assertEquals(new CrossAccountPrimary(of, "Pending", null), created.getCrossAccountPrimary());
        assertEquals(Optional.of(of), service.recorded(created.getArn(), "CrossAccountPrimary"));
        refused("ResourceNotFoundException", () -> service.getSecretValue("mine", null, null, REGION));

        for (String unmanaged : new String[] {null, "alias/aws/secretsmanager"}) {
            refused("InvalidParameterException",
                    () -> service.createCrossAccountReplica("other", of, unmanaged, null, null, REGION));
        }
        refused("InvalidParameterException", () -> service.createCrossAccountReplica("other", primary.getArn(),
                "alias/mine", null, null, REGION));
        refused("InvalidParameterException", () -> service.createCrossAccountReplica("other", "theirs",
                "alias/mine", null, null, REGION));
    }

    @Test
    void theManagedPolicyLetsThePrimarysAccountReplicateBesideTheReplicasOwnPolicy() {
        SecretsManagerResourcePolicyProvider policies =
                new SecretsManagerResourcePolicyProvider(service, JacksonConfig.jsonMapper());
        List<ResourcePolicy> managed = policies.getResourcePolicies("secretsmanager", replica.getArn());
        assertEquals(1, managed.size());
        assertTrue(managed.getFirst().policyDocument().contains("arn:aws:iam::" + PRIMARY_ACCOUNT + ":root"));
        assertTrue(managed.getFirst().policyDocument().contains(primary.getArn()));
        assertFalse(managed.getFirst().policyDocument().contains("${"));

        service.putResourcePolicy(replica.getArn(), "{\"Version\":\"2012-10-17\",\"Statement\":[]}", REGION);
        assertEquals(2, policies.getResourcePolicies("secretsmanager", replica.getArn()).size());
        service.stopReplicationToReplica(replica.getArn(), REGION);
        assertEquals(1, policies.getResourcePolicies("secretsmanager", replica.getArn()).size());
    }
}
