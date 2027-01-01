package io.floci.aws.services.backup;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** A vault access policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class BackupVaultAccessPolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void aVaultAccessPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        BackupService service = new BackupService(new InMemoryStorageFactory(ACCOUNT),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), fixture.regionResolver(), JacksonConfig.jsonMapper(),
                mock(SnsService.class), fixture.iam());
        try {
            String arn = service.createBackupVault("kept", null, null, Map.of(), REGION).getBackupVaultArn();
            String policy = KeptPrincipalFixture.policy("backup:DescribeBackupVault", arn);
            service.putBackupVaultAccessPolicy("kept", REGION, policy);
            assertEquals(policy, service.getBackupVaultAccessPolicy("kept", REGION));

            String kept = fixture.recreateRole(policy);
            assertEquals(kept, service.getBackupVaultAccessPolicy("kept", REGION));
            assertEquals(Optional.of(kept), service.storedAccessPolicy(arn));
        } finally {
            service.shutdown();
        }
    }
}
