package io.floci.aws.services.s3tables;

import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.KeptPrincipalFixture.ACCOUNT;
import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** Table bucket and table policies keep each role or user they name by unique id ({@link KeptPrincipalFixture}). */
class S3TablesPolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void tableBucketAndTablePoliciesKeepTheirPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        S3TablesService service = new S3TablesService(new InMemoryStorageFactory(ACCOUNT), fixture.regionResolver(),
                mock(S3Service.class), mock(IcebergTableMetadataWriter.class), fixture.iam());
        String bucket = service.createTableBucket("lake", null, null, Map.of(), REGION).getArn();
        service.createNamespace(bucket, List.of("sales"), REGION);
        String table = service.createTable(bucket, "sales", "orders", "ICEBERG", null, null, null, Map.of(), REGION)
                .getArn();
        String bucketPolicy = KeptPrincipalFixture.policy("s3tables:GetTableBucket", bucket);
        String tablePolicy = KeptPrincipalFixture.policy("s3tables:GetTableData", table);
        service.putTableBucketPolicy(bucket, bucketPolicy, REGION);
        service.putTablePolicy(bucket, "sales", "orders", tablePolicy, REGION);
        assertEquals(bucketPolicy, service.getTableBucketPolicy(bucket, REGION));

        String keptBucket = fixture.recreateRole(bucketPolicy);
        String keptTable = tablePolicy.replace(KeptPrincipalFixture.ROLE_ARN, fixture.roleId());
        assertEquals(keptBucket, service.getTableBucketPolicy(bucket, REGION));
        assertEquals(keptTable, service.getTablePolicy(bucket, "sales", "orders", REGION));
        assertEquals(List.of(keptBucket, keptTable), service.storedPolicies(table));
    }
}
