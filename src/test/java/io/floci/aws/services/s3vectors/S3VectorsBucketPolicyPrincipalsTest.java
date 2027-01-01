package io.floci.aws.services.s3vectors;

import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A vector bucket policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class S3VectorsBucketPolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void aVectorBucketPolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        S3VectorsService service = new S3VectorsService(new InMemoryStorageFactory(ACCOUNT), fixture.regionResolver(),
                fixture.iam());
        String arn = service.createVectorBucket("kept-vectors", null, REGION).getVectorBucketArn();
        String policy = KeptPrincipalFixture.policy("s3vectors:GetVectors", arn);
        service.putVectorBucketPolicy("kept-vectors", null, policy, REGION);
        assertEquals(policy, service.getVectorBucketPolicy("kept-vectors", null, REGION));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.getVectorBucketPolicy(null, arn, REGION));
        assertEquals(Optional.of(kept), service.storedBucketPolicy(arn));
    }
}
