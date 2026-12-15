package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.BadRequestException;
import software.amazon.awssdk.services.s3tables.model.EncryptionConfiguration;
import software.amazon.awssdk.services.s3tables.model.NamespaceSummary;
import software.amazon.awssdk.services.s3tables.model.NotFoundException;
import software.amazon.awssdk.services.s3tables.model.OpenTableFormat;
import software.amazon.awssdk.services.s3tables.model.TableSummary;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class S3TablesEncryptionIntegrationTest {
    @TestHTTPResource
    URI endpoint;

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "us-gov-west-1,aws-us-gov", "cn-north-1,aws-cn"})
    void sdkReadsDefaultAndConfiguredBucketEncryption(String region, String partition) {
        try (S3TablesClient client = client(region, "111111111111")) {
            assertReadback(client, null, EncryptionConfiguration.builder().sseAlgorithm("AES256").build());
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            assertReadback(client, aes, aes);
            EncryptionConfiguration kms = EncryptionConfiguration.builder().sseAlgorithm("aws:kms")
                    .kmsKeyArn("arn:" + partition + ":kms:" + region + ":111111111111:key/"
                            + UUID.randomUUID()).build();
            assertReadback(client, kms, kms);
        }
    }

    @Test
    void readsUseTheRequestedAccountRegionAndExactBucketArn() {
        String name = name();
        try (S3TablesClient first = client("us-east-1", "111111111111");
                S3TablesClient second = client("us-east-1", "222222222222");
                S3TablesClient otherRegion = client("us-west-2", "111111111111")) {
            String firstArn = first.createTableBucket(request -> request.name(name)).arn();
            try {
                String secondArn = second.createTableBucket(request -> request.name(name)
                        .encryptionConfiguration(config -> config.sseAlgorithm("aws:kms")
                                .kmsKeyArn("arn:aws:kms:us-east-1:222222222222:key/" + UUID.randomUUID()))).arn();
                try {
                    assertEquals("AES256", read(first, firstArn).sseAlgorithmAsString());
                    assertEquals("aws:kms", read(second, secondArn).sseAlgorithmAsString());
                    assertThrows(NotFoundException.class, () -> read(first, secondArn));
                    assertThrows(NotFoundException.class, () -> read(second, firstArn));
                    assertThrows(NotFoundException.class, () -> read(otherRegion, firstArn));
                    assertEquals("aws:kms", read(second, secondArn).sseAlgorithmAsString());
                } finally {
                    second.deleteTableBucket(request -> request.tableBucketARN(secondArn));
                }
            } finally {
                first.deleteTableBucket(request -> request.tableBucketARN(firstArn));
            }
        }
    }

    @Test
    void missingAndDeletedBucketsUseModeledErrors() {
        try (S3TablesClient client = client("us-east-1", "test")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                assertThrows(NotFoundException.class, () -> read(client, arn + "-missing"));
            } finally {
                client.deleteTableBucket(request -> request.tableBucketARN(arn));
            }
            assertThrows(NotFoundException.class, () -> read(client, arn));
        }
    }

    @Test
    void sdkReadsATablesOwnEncryptionOrItsBucketDefault() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            EncryptionConfiguration bucketKms = EncryptionConfiguration.builder().sseAlgorithm("aws:kms")
                    .kmsKeyArn("arn:aws:kms:us-east-1:111111111111:key/" + UUID.randomUUID()).build();
            EncryptionConfiguration tableKms = EncryptionConfiguration.builder().sseAlgorithm("aws:kms")
                    .kmsKeyArn("arn:aws:kms:us-east-1:111111111111:key/" + UUID.randomUUID()).build();
            String defaultBucket = client.createTableBucket(request -> request.name(name())).arn();
            String kmsBucket = client.createTableBucket(request -> request.name(name())
                    .encryptionConfiguration(bucketKms)).arn();
            try {
                assertEquals(aes, readTable(client, defaultBucket, null));
                assertEquals(bucketKms, readTable(client, kmsBucket, null));
                assertEquals(tableKms, readTable(client, defaultBucket, tableKms));
                assertEquals(aes, readTable(client, kmsBucket, aes));
            } finally {
                deleteBucket(client, defaultBucket);
                deleteBucket(client, kmsBucket);
            }
        }
    }

    @Test
    void tableEncryptionOfAMissingTableOrNamespaceIsNotFound() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                client.createNamespace(request -> request.tableBucketARN(arn).namespace("ns"));
                assertThrows(NotFoundException.class, () -> client.getTableEncryption(request ->
                        request.tableBucketARN(arn).namespace("ns").name("missing")));
                assertThrows(NotFoundException.class, () -> client.getTableEncryption(request ->
                        request.tableBucketARN(arn).namespace("missing").name("missing")));
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    @Test
    void putReplacesBucketEncryptionAndDeleteRestoresTheDefault() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            EncryptionConfiguration kms = EncryptionConfiguration.builder().sseAlgorithm("aws:kms")
                    .kmsKeyArn("arn:aws:kms:us-east-1:111111111111:key/" + UUID.randomUUID()).build();
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(kms));
                assertEquals(kms, read(client, arn));
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(aes));
                assertEquals(aes, read(client, arn));
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(kms));
                client.deleteTableBucketEncryption(request -> request.tableBucketARN(arn));
                assertEquals(aes, read(client, arn));
                client.deleteTableBucketEncryption(request -> request.tableBucketARN(arn));
                assertEquals(aes, read(client, arn));
            } finally {
                client.deleteTableBucket(request -> request.tableBucketARN(arn));
            }
        }
    }

    @Test
    void bucketEncryptionChangesApplyToNewTablesOnly() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            EncryptionConfiguration aes = EncryptionConfiguration.builder().sseAlgorithm("AES256").build();
            EncryptionConfiguration kms = EncryptionConfiguration.builder().sseAlgorithm("aws:kms")
                    .kmsKeyArn("arn:aws:kms:us-east-1:111111111111:key/" + UUID.randomUUID()).build();
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                String before = createTable(client, arn, null);
                client.putTableBucketEncryption(request -> request.tableBucketARN(arn).encryptionConfiguration(kms));
                String during = createTable(client, arn, null);
                assertEquals(aes, tableEncryption(client, arn, before));
                assertEquals(kms, tableEncryption(client, arn, during));
                client.deleteTableBucketEncryption(request -> request.tableBucketARN(arn));
                String after = createTable(client, arn, null);
                assertEquals(aes, tableEncryption(client, arn, before));
                assertEquals(kms, tableEncryption(client, arn, during));
                assertEquals(aes, tableEncryption(client, arn, after));
            } finally {
                deleteBucket(client, arn);
            }
        }
    }

    @Test
    void writingTheEncryptionOfAMissingBucketIsNotFound() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            client.deleteTableBucket(request -> request.tableBucketARN(arn));
            assertThrows(NotFoundException.class, () -> client.putTableBucketEncryption(request -> request
                    .tableBucketARN(arn).encryptionConfiguration(config -> config.sseAlgorithm("AES256"))));
            assertThrows(NotFoundException.class, () -> client.deleteTableBucketEncryption(request -> request
                    .tableBucketARN(arn)));
        }
    }

    @Test
    void putWithoutAnEncryptionConfigurationIsABadRequest() {
        try (S3TablesClient client = client("us-east-1", "111111111111")) {
            String arn = client.createTableBucket(request -> request.name(name())).arn();
            try {
                assertThrows(BadRequestException.class, () -> client.putTableBucketEncryption(request -> request
                        .tableBucketARN(arn)));
                assertEquals("AES256", read(client, arn).sseAlgorithmAsString());
            } finally {
                client.deleteTableBucket(request -> request.tableBucketARN(arn));
            }
        }
    }

    private EncryptionConfiguration readTable(S3TablesClient client, String bucketArn,
                                              EncryptionConfiguration configured) {
        return tableEncryption(client, bucketArn, createTable(client, bucketArn, configured));
    }

    private String createTable(S3TablesClient client, String bucketArn, EncryptionConfiguration configured) {
        String namespace = "ns" + UUID.randomUUID().toString().substring(0, 8).replace('-', '_');
        client.createNamespace(request -> request.tableBucketARN(bucketArn).namespace(namespace));
        client.createTable(request -> {
            request.tableBucketARN(bucketArn).namespace(namespace).name("orders").format(OpenTableFormat.ICEBERG);
            if (configured != null) {
                request.encryptionConfiguration(configured);
            }
        });
        return namespace;
    }

    private EncryptionConfiguration tableEncryption(S3TablesClient client, String bucketArn, String namespace) {
        return client.getTableEncryption(request -> request.tableBucketARN(bucketArn).namespace(namespace)
                .name("orders")).encryptionConfiguration();
    }

    private void deleteBucket(S3TablesClient client, String arn) {
        for (NamespaceSummary namespace : client.listNamespaces(request -> request.tableBucketARN(arn)).namespaces()) {
            String name = namespace.namespace().get(0);
            for (TableSummary table : client.listTables(request -> request.tableBucketARN(arn).namespace(name))
                    .tables()) {
                client.deleteTable(request -> request.tableBucketARN(arn).namespace(name).name(table.name()));
            }
            client.deleteNamespace(request -> request.tableBucketARN(arn).namespace(name));
        }
        client.deleteTableBucket(request -> request.tableBucketARN(arn));
    }

    private void assertReadback(S3TablesClient client, EncryptionConfiguration configured,
                               EncryptionConfiguration expected) {
        String arn = client.createTableBucket(request -> {
            request.name(name());
            if (configured != null) {
                request.encryptionConfiguration(configured);
            }
        }).arn();
        try {
            assertEquals(expected, read(client, arn));
        } finally {
            client.deleteTableBucket(request -> request.tableBucketARN(arn));
        }
    }

    private EncryptionConfiguration read(S3TablesClient client, String arn) {
        return client.getTableBucketEncryption(request -> request.tableBucketARN(arn)).encryptionConfiguration();
    }

    private String name() {
        return "encryption-read-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private S3TablesClient client(String region, String account) {
        return AwsTestClients.create(S3TablesClient.builder(), account, Region.of(region), endpoint);
    }
}
