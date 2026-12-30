package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.BadRequestException;
import software.amazon.awssdk.services.s3tables.model.ListNamespacesResponse;
import software.amazon.awssdk.services.s3tables.model.ListTableBucketsResponse;
import software.amazon.awssdk.services.s3tables.model.TableBucketSummary;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.S3TablesRequests.s3tables;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class S3TablesListingPaginationIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;

    @Test
    void tableBucketPagesResumeInNameOrderAndKeepTheirScope() {
        String prefix = "bucket-page-" + UUID.randomUUID();
        try (S3TablesClient client = client(ACCOUNT, REGION);
             S3TablesClient otherAccount = client("111111111111", REGION);
             S3TablesClient otherRegion = client(ACCOUNT, Region.US_WEST_2)) {
            List<String> arns = new ArrayList<>();
            try {
                for (String suffix : List.of("-c", "-a", "-b")) {
                    arns.add(client.createTableBucket(r -> r.name(prefix + suffix)).arn());
                }
                ListTableBucketsResponse whole = client.listTableBuckets(r -> r.prefix(prefix));
                assertEquals(List.of(prefix + "-a", prefix + "-b", prefix + "-c"), bucketNames(whole));
                assertNull(whole.continuationToken());
                assertEquals(bucketNames(whole), bucketNames(client.listTableBuckets(r -> r.prefix(prefix).maxBuckets(1000))));

                ListTableBucketsResponse first = client.listTableBuckets(r -> r.prefix(prefix).maxBuckets(1));
                assertEquals(List.of(prefix + "-a"), bucketNames(first));
                assertNotNull(first.continuationToken());
                ListTableBucketsResponse second = client.listTableBuckets(r -> r.prefix(prefix).maxBuckets(1)
                        .continuationToken(first.continuationToken()));
                assertEquals(List.of(prefix + "-b"), bucketNames(second));
                assertNotNull(second.continuationToken());
                ListTableBucketsResponse last = client.listTableBuckets(r -> r.prefix(prefix).maxBuckets(1)
                        .continuationToken(second.continuationToken()));
                assertEquals(List.of(prefix + "-c"), bucketNames(last));
                assertNull(last.continuationToken());
                ListTableBucketsResponse remainder = client.listTableBuckets(r -> r.prefix(prefix)
                        .continuationToken(first.continuationToken()));
                assertEquals(List.of(prefix + "-b", prefix + "-c"), bucketNames(remainder));
                assertNull(remainder.continuationToken());

                assertThrows(BadRequestException.class, () -> client.listTableBuckets(r -> r.prefix(prefix + "-b")
                        .continuationToken(first.continuationToken())));
                assertThrows(BadRequestException.class, () -> otherAccount.listTableBuckets(r -> r.prefix(prefix)
                        .continuationToken(first.continuationToken())));
                assertThrows(BadRequestException.class, () -> otherRegion.listTableBuckets(r -> r.prefix(prefix)
                        .continuationToken(first.continuationToken())));
                assertThrows(BadRequestException.class, () -> client.listNamespaces(r -> r.tableBucketARN(arns.getFirst())
                        .continuationToken(first.continuationToken())));
            } finally {
                arns.forEach(arn -> client.deleteTableBucket(r -> r.tableBucketARN(arn)));
            }
        }
    }

    @Test
    void namespacePagesResumeInNameOrderAndAreScopedToBucketAndPrefix() {
        try (S3TablesClient client = client(ACCOUNT, REGION)) {
            String arn = client.createTableBucket(r -> r.name("namespace-page-" + UUID.randomUUID())).arn();
            String otherArn = client.createTableBucket(r -> r.name("namespace-page-" + UUID.randomUUID())).arn();
            List<String> namespaces = new ArrayList<>();
            try {
                for (String name : List.of("page_c", "page_a", "page_b", "other")) {
                    client.createNamespace(r -> r.tableBucketARN(arn).namespace(name));
                    namespaces.add(name);
                }
                ListNamespacesResponse whole = client.listNamespaces(r -> r.tableBucketARN(arn).prefix("page_"));
                assertEquals(List.of("page_a", "page_b", "page_c"), namespaceNames(whole));
                assertNull(whole.continuationToken());
                assertEquals(namespaceNames(whole), namespaceNames(client.listNamespaces(r -> r.tableBucketARN(arn)
                        .prefix("page_").maxNamespaces(1000))));

                ListNamespacesResponse first = client.listNamespaces(r -> r.tableBucketARN(arn).prefix("page_")
                        .maxNamespaces(2));
                assertEquals(List.of("page_a", "page_b"), namespaceNames(first));
                assertNotNull(first.continuationToken());
                ListNamespacesResponse last = client.listNamespaces(r -> r.tableBucketARN(arn).prefix("page_")
                        .maxNamespaces(1).continuationToken(first.continuationToken()));
                assertEquals(List.of("page_c"), namespaceNames(last));
                assertNull(last.continuationToken());

                assertThrows(BadRequestException.class, () -> client.listNamespaces(r -> r.tableBucketARN(arn)
                        .prefix("page_c").continuationToken(first.continuationToken())));
                assertThrows(BadRequestException.class, () -> client.listNamespaces(r -> r.tableBucketARN(otherArn)
                        .prefix("page_").continuationToken(first.continuationToken())));
                assertThrows(BadRequestException.class, () -> client.listTableBuckets(r -> r.prefix("page_")
                        .continuationToken(first.continuationToken())));
            } finally {
                namespaces.forEach(name -> client.deleteNamespace(r -> r.tableBucketARN(arn).namespace(name)));
                client.deleteTableBucket(r -> r.tableBucketARN(otherArn));
                client.deleteTableBucket(r -> r.tableBucketARN(arn));
            }
        }
    }

    @Test
    void bucketListingRejectsInvalidPageSizesAndTokens() {
        try (S3TablesClient client = client(ACCOUNT, REGION)) {
            assertThrows(BadRequestException.class, () -> client.listTableBuckets(r -> r.maxBuckets(0)));
            assertThrows(BadRequestException.class, () -> client.listTableBuckets(r -> r.maxBuckets(1001)));
            assertThrows(BadRequestException.class, () -> client.listTableBuckets(r -> r.continuationToken("!")));
        }
        s3tables().queryParam("maxBuckets", "abc").get("/buckets").then().statusCode(400);
    }

    @Test
    void namespaceListingRejectsInvalidPageSizesAndTokens() {
        try (S3TablesClient client = client(ACCOUNT, REGION)) {
            String arn = client.createTableBucket(r -> r.name("namespace-invalid-" + UUID.randomUUID())).arn();
            try {
                assertThrows(BadRequestException.class, () -> client.listNamespaces(r -> r.tableBucketARN(arn)
                        .maxNamespaces(0)));
                assertThrows(BadRequestException.class, () -> client.listNamespaces(r -> r.tableBucketARN(arn)
                        .maxNamespaces(1001)));
                assertThrows(BadRequestException.class, () -> client.listNamespaces(r -> r.tableBucketARN(arn)
                        .continuationToken("!")));
                s3tables().urlEncodingEnabled(false).queryParam("maxNamespaces", "abc")
                        .get("/namespaces/" + URLEncoder.encode(arn, StandardCharsets.UTF_8)).then().statusCode(400);
            } finally {
                client.deleteTableBucket(r -> r.tableBucketARN(arn));
            }
        }
    }

    private static S3TablesClient client(String account, Region region) {
        return AwsTestClients.create(S3TablesClient.builder(), account, region);
    }

    private static List<String> bucketNames(ListTableBucketsResponse page) {
        return page.tableBuckets().stream().map(TableBucketSummary::name).toList();
    }

    private static List<String> namespaceNames(ListNamespacesResponse page) {
        return page.namespaces().stream().map(summary -> summary.namespace().getFirst()).toList();
    }
}
