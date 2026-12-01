package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.S3TablesException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class S3TablesMetricsIamIntegrationTest {
    @TestHTTPResource
    URI endpoint;

    @Test
    void aReaderCanGetTheConfigurationAndNeedsWritePermissionToChangeIt() throws Exception {
        try (S3TablesClient admin = AwsTestClients.create(S3TablesClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            String arn = admin.createTableBucket(r -> r.name("metrics-policy-" + UUID.randomUUID())).arn();
            try {
                admin.putTableBucketMetricsConfiguration(r -> r.tableBucketARN(arn));
                String policy = """
                        {
                          "Version": "2012-10-17",
                          "Statement": [{
                            "Effect": "Allow",
                            "Action": "s3tables:GetTableBucketMetricsConfiguration",
                            "Resource": "%s"
                          }]
                        }
                        """.formatted(arn);
                try (SignedIamUsers.User reader = SignedIamUsers.createUser(endpoint, "s3t-metrics-", "read", policy);
                        S3TablesClient client = AwsTestClients.create(S3TablesClient.builder(), reader.accessKeyId(),
                                reader.secretAccessKey(), Region.US_EAST_1, endpoint)) {
                    assertEquals("EntireBucket", client.getTableBucketMetricsConfiguration(r -> r.tableBucketARN(arn)).id());
                    S3TablesException write = assertThrows(S3TablesException.class,
                            () -> client.putTableBucketMetricsConfiguration(r -> r.tableBucketARN(arn)));
                    assertEquals(403, write.statusCode());
                    S3TablesException delete = assertThrows(S3TablesException.class,
                            () -> client.deleteTableBucketMetricsConfiguration(r -> r.tableBucketARN(arn)));
                    assertEquals(403, delete.statusCode());
                }
                assertEquals("EntireBucket", admin.getTableBucketMetricsConfiguration(r -> r.tableBucketARN(arn)).id());
            } finally {
                admin.deleteTableBucket(r -> r.tableBucketARN(arn));
            }
        }
    }
}
