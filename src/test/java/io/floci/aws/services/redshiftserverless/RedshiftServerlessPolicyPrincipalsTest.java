package io.floci.aws.services.redshiftserverless;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.redshiftserverless.model.RedshiftServerlessSnapshot;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** A snapshot's resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class RedshiftServerlessPolicyPrincipalsTest {

    private static final String SNAPSHOT_ARN = "arn:aws:redshift-serverless:" + REGION + ":" + ACCOUNT
            + ":snapshot/kept";

    @TempDir
    Path dir;

    @Test
    void aSnapshotPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        AccountAwareStorageBackend<RedshiftServerlessSnapshot> snapshots = AccountAwareStorageBackend.inMemory(ACCOUNT);
        InMemoryStorageFactory factory = new InMemoryStorageFactory(ACCOUNT)
                .withStore("redshiftserverless-snapshots.json", snapshots);
        RedshiftServerlessService serverless = new RedshiftServerlessService(factory, fixture.regionResolver(),
                mock(RedshiftServerlessEndpoints.class), mock(RedshiftServerlessRuntime.class),
                mock(EmulatorConfig.class));
        RedshiftServerlessResourcePolicyService service = new RedshiftServerlessResourcePolicyService(factory,
                serverless, JacksonConfig.jsonMapper(), fixture.iam());
        RedshiftServerlessSnapshot snapshot = new RedshiftServerlessSnapshot();
        snapshot.setSnapshotName("kept");
        snapshot.setSnapshotArn(SNAPSHOT_ARN);
        snapshot.setSnapshotCreateTime(Instant.EPOCH);
        snapshot.setStatus("AVAILABLE");
        snapshots.put(REGION + "::kept", snapshot);
        String policy = KeptPrincipalFixture.policy("redshift-serverless:RestoreFromSnapshot", SNAPSHOT_ARN);
        service.putResourcePolicy(SNAPSHOT_ARN, policy, REGION);

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.getResourcePolicy(SNAPSHOT_ARN, REGION).getPolicy());
        assertEquals(Optional.of(kept), service.policyOfSnapshot(ACCOUNT, snapshot, REGION));
    }
}
