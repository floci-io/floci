package io.floci.aws.services.efs;

import io.floci.aws.services.efs.model.CreateFileSystemRequest;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A file system policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class EfsFileSystemPolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void aFileSystemPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        EfsService service = new EfsService(new InMemoryStorageFactory(ACCOUNT), fixture.regionResolver(),
                EfsTestSubnets.ec2WithEverySubnet(REGION), fixture.iam());
        String fileSystemId = service.createFileSystem(new CreateFileSystemRequest(), REGION).getFileSystemId();
        String policy = KeptPrincipalFixture.policy("elasticfilesystem:ClientMount", "*");
        assertEquals(policy, service.putFileSystemPolicy(REGION, fileSystemId, policy));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.getFileSystemPolicy(REGION, fileSystemId));

        assertEquals(policy, service.putFileSystemPolicy(REGION, fileSystemId, policy));
    }
}
