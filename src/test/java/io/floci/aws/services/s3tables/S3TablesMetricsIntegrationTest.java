package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.GetTableBucketMetricsConfigurationResponse;
import software.amazon.awssdk.services.s3tables.model.NotFoundException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class S3TablesMetricsIntegrationTest {
    @TestHTTPResource
    URI endpoint;

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1", "cn-north-1"})
    void sdkCanToggleTheWholeBucketMetricsConfiguration(String region) {
        try (S3TablesClient client = AwsTestClients.create(S3TablesClient.builder(), "111111111111",
                Region.of(region), endpoint)) {
            String arn = client.createTableBucket(request -> request.name("metrics-" + UUID.randomUUID())).arn();
            try {
                assertEquals(204, client.putTableBucketMetricsConfiguration(request -> request.tableBucketARN(arn))
                        .sdkHttpResponse().statusCode());
                assertConfiguration(client, arn);
                client.putTableBucketMetricsConfiguration(request -> request.tableBucketARN(arn));
                assertConfiguration(client, arn);
                assertEquals(204, client.deleteTableBucketMetricsConfiguration(request -> request.tableBucketARN(arn))
                        .sdkHttpResponse().statusCode());
                client.deleteTableBucketMetricsConfiguration(request -> request.tableBucketARN(arn));
                NotFoundException missing = assertThrows(NotFoundException.class,
                        () -> client.getTableBucketMetricsConfiguration(request -> request.tableBucketARN(arn)));
                assertEquals(404, missing.statusCode());
                client.putTableBucketMetricsConfiguration(request -> request.tableBucketARN(arn));
                assertConfiguration(client, arn);
            } finally {
                client.deleteTableBucket(request -> request.tableBucketARN(arn));
            }
        }
    }

    private static void assertConfiguration(S3TablesClient client, String arn) {
        GetTableBucketMetricsConfigurationResponse response =
                client.getTableBucketMetricsConfiguration(request -> request.tableBucketARN(arn));
        assertEquals(200, response.sdkHttpResponse().statusCode());
        assertEquals(arn, response.tableBucketARN());
        assertEquals("EntireBucket", response.id());
    }
}
