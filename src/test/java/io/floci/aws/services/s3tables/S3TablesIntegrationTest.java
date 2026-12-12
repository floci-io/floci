package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.GetNamespaceResponse;
import software.amazon.awssdk.services.s3tables.model.GetTableBucketResponse;
import software.amazon.awssdk.services.s3tables.model.GetTableResponse;
import software.amazon.awssdk.services.s3tables.model.ListTablesResponse;
import software.amazon.awssdk.services.s3tables.model.NamespaceSummary;
import software.amazon.awssdk.services.s3tables.model.TableBucketSummary;
import software.amazon.awssdk.services.s3tables.model.TableSummary;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static io.floci.aws.testing.S3TablesRequests.s3tables;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3TablesIntegrationTest {

    private static final String JSON_CONTENT_TYPE = "application/json";
    private static final String BUCKET_NAME = "s3tables-integration-bucket";
    private static final String NAMESPACE = "analytics";
    private static final String TABLE_NAME = "events";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String BUCKET_ARN = "arn:aws:s3tables:%s:%s:bucket/%s"
            .formatted(REGION, ACCOUNT_ID, BUCKET_NAME);
    private static final Pattern UUID_FORM =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    private static final String ENCODED_BUCKET_ARN = URLEncoder.encode(BUCKET_ARN, StandardCharsets.UTF_8);

    private String versionToken;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createsTableBucketThroughTheS3TablesRoute() {
        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                        { "name": "%s" }
                        """.formatted(BUCKET_NAME))
        .when()
                .put("/buckets")
        .then()
                .statusCode(200)
                .contentType(containsString(JSON_CONTENT_TYPE))
                .body("arn", equalTo(BUCKET_ARN));
    }

    @Test
    @Order(2)
    void managesNamespaceAndTableThroughEncodedBucketArnRoutes() {
        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                        { "namespace": ["%s"] }
                        """.formatted(NAMESPACE))
        .when()
                .put("/namespaces/" + ENCODED_BUCKET_ARN)
        .then()
                .statusCode(200)
                .contentType(containsString(JSON_CONTENT_TYPE))
                .body("namespace", contains(NAMESPACE))
                .body("tableBucketARN", equalTo(BUCKET_ARN))
                .body("$", not(hasKey("namespaceId")));

        versionToken = s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                        {
                          "name": "%s",
                          "format": "ICEBERG",
                          "metadata": { "iceberg": { "metadataLocation": "s3://warehouse/events/metadata/v1.json" } }
                        }
                        """.formatted(TABLE_NAME))
        .when()
                .put("/tables/" + ENCODED_BUCKET_ARN + "/" + NAMESPACE)
        .then()
                .statusCode(200)
                .contentType(containsString(JSON_CONTENT_TYPE))
                .body("tableARN", matchesPattern(Pattern.quote(BUCKET_ARN) + "/table/[0-9a-f-]{36}"))
                .body("versionToken", not(""))
                .extract()
                .path("versionToken");
    }

    @Test
    @Order(3)
    void updatesMetadataLocationUsingOptimisticVersionTokens() {
        String replacementToken = s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                        {
                          "metadataLocation": "s3://warehouse/events/metadata/v2.json",
                          "versionToken": "%s"
                        }
                        """.formatted(versionToken))
        .when()
                .put("/tables/" + ENCODED_BUCKET_ARN + "/" + NAMESPACE + "/" + TABLE_NAME + "/metadata-location")
        .then()
                .statusCode(200)
                .body("metadataLocation", equalTo("s3://warehouse/events/metadata/v2.json"))
                .body("versionToken", not(equalTo(versionToken)))
                .extract()
                .path("versionToken");

        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                        {
                          "metadataLocation": "s3://warehouse/events/metadata/v3.json",
                          "versionToken": "%s"
                        }
                        """.formatted(versionToken))
        .when()
                .put("/tables/" + ENCODED_BUCKET_ARN + "/" + NAMESPACE + "/" + TABLE_NAME + "/metadata-location")
        .then()
                .statusCode(409)
                .body("__type", equalTo("ConflictException"));

        versionToken = replacementToken;
    }

    @Test
    @Order(4)
    void roundTripsTableBucketPolicy() {
        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                        { "resourcePolicy": "{\\\"Version\\\":\\\"2012-10-17\\\"}" }
                        """)
        .when()
                .put("/buckets/" + ENCODED_BUCKET_ARN + "/policy")
        .then()
                .statusCode(200);

        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/buckets/" + ENCODED_BUCKET_ARN + "/policy")
        .then()
                .statusCode(200)
                .contentType(containsString(JSON_CONTENT_TYPE))
                .body("resourcePolicy", equalTo("{\"Version\":\"2012-10-17\"}"));
    }

    @Test
    @Order(5)
    void roundTripsTypedMaintenanceConfigurationMaps() {
        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("{ \"value\": { \"status\": \"enabled\" } }")
        .when()
                .put("/buckets/" + ENCODED_BUCKET_ARN + "/maintenance/icebergUnreferencedFileRemoval")
        .then()
                .statusCode(200);

        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/buckets/" + ENCODED_BUCKET_ARN + "/maintenance")
        .then()
                .statusCode(200)
                .body("configuration.icebergUnreferencedFileRemoval.status", equalTo("enabled"));

        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("{ \"value\": { \"status\": \"enabled\" } }")
        .when()
                .put("/tables/" + ENCODED_BUCKET_ARN + "/" + NAMESPACE + "/" + TABLE_NAME
                        + "/maintenance/icebergCompaction")
        .then()
                .statusCode(200);

        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/tables/" + ENCODED_BUCKET_ARN + "/" + NAMESPACE + "/" + TABLE_NAME + "/maintenance")
        .then()
                .statusCode(200)
                .body("configuration.icebergCompaction.status", equalTo("enabled"));
    }

    @Test
    @Order(6)
    void tagsTheTableBucketAndTheTableOnTheTagRoute() {
        String tableArn = s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/get-table?tableBucketARN=" + ENCODED_BUCKET_ARN + "&namespace=" + NAMESPACE + "&name=" + TABLE_NAME)
        .then()
                .statusCode(200)
                .extract().path("tableARN");
        String encodedTableArn = URLEncoder.encode(tableArn, StandardCharsets.UTF_8);

        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("{ \"tags\": { \"team\": \"data\", \"env\": \"dev\" } }")
        .when()
                .post("/tag/" + ENCODED_BUCKET_ARN)
        .then()
                .statusCode(200)
                .body(equalTo("{}"));
        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("{ \"tags\": { \"owner\": \"alice\" } }")
        .when()
                .post("/tag/" + encodedTableArn)
        .then()
                .statusCode(200);

        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/tag/" + ENCODED_BUCKET_ARN)
        .then()
                .statusCode(200)
                .contentType(containsString(JSON_CONTENT_TYPE))
                .body("tags.team", equalTo("data"))
                .body("tags.env", equalTo("dev"));
        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/tag/" + encodedTableArn)
        .then()
                .statusCode(200)
                .body("tags.owner", equalTo("alice"))
                .body("tags", not(hasKey("team")));

        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .delete("/tag/" + ENCODED_BUCKET_ARN + "?tagKeys=env&tagKeys=absent")
        .then()
                .statusCode(204);
        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/tag/" + ENCODED_BUCKET_ARN)
        .then()
                .statusCode(200)
                .body("tags.team", equalTo("data"))
                .body("tags", not(hasKey("env")));
    }

    @Test
    @Order(7)
    void sdkReadsTheIdsOfTheBucketAndNamespaceAndTheNamespaceOwnerOnEveryOperationThatReturnsThem() {
        try (S3TablesClient client = AwsTestClients.create(S3TablesClient.builder(), ACCOUNT_ID, Region.of(REGION))) {
            GetTableBucketResponse bucket = client.getTableBucket(request -> request.tableBucketARN(BUCKET_ARN));
            GetNamespaceResponse namespace = client.getNamespace(request -> request.tableBucketARN(BUCKET_ARN)
                    .namespace(NAMESPACE));
            GetTableResponse table = client.getTable(request -> request.tableBucketARN(BUCKET_ARN)
                    .namespace(NAMESPACE).name(TABLE_NAME));
            TableBucketSummary listedBucket = client.listTableBuckets(request -> request.prefix(BUCKET_NAME))
                    .tableBuckets().stream().filter(summary -> BUCKET_NAME.equals(summary.name())).findFirst()
                    .orElseThrow();
            NamespaceSummary listedNamespace = client.listNamespaces(request -> request.tableBucketARN(BUCKET_ARN))
                    .namespaces().stream().filter(summary -> summary.namespace().equals(List.of(NAMESPACE)))
                    .findFirst().orElseThrow();
            TableSummary listedTable = client.listTables(request -> request.tableBucketARN(BUCKET_ARN)).tables()
                    .stream().filter(summary -> TABLE_NAME.equals(summary.name())
                            && summary.namespace().equals(List.of(NAMESPACE)))
                    .findFirst().orElseThrow();

            assertThat(bucket.tableBucketId(), matchesPattern(UUID_FORM));
            assertThat(namespace.namespaceId(), matchesPattern(UUID_FORM));
            assertThat(namespace.namespaceId(), not(equalTo(bucket.tableBucketId())));
            assertThat(List.of(listedBucket.tableBucketId(), namespace.tableBucketId(), table.tableBucketId(),
                    listedNamespace.tableBucketId(), listedTable.tableBucketId()), everyItem(equalTo(bucket.tableBucketId())));
            assertThat(List.of(table.namespaceId(), listedNamespace.namespaceId(), listedTable.namespaceId()),
                    everyItem(equalTo(namespace.namespaceId())));
            assertThat(List.of(namespace.createdBy(), namespace.ownerAccountId(), listedNamespace.createdBy(),
                    listedNamespace.ownerAccountId()), everyItem(equalTo(ACCOUNT_ID)));
        }
    }

    @Test
    @Order(8)
    void refusesTagsOnAnUnknownResourceReservedKeysAndMalformedBodies() {
        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/tag/" + URLEncoder.encode(BUCKET_ARN + "/table/unknown", StandardCharsets.UTF_8))
        .then()
                .statusCode(404)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("The specified table does not exist."));
        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/tag/" + URLEncoder.encode(BUCKET_ARN + "-missing", StandardCharsets.UTF_8))
        .then()
                .statusCode(404)
                .body("__type", equalTo("NotFoundException"))
                .body("message", equalTo("The specified bucket does not exist."));

        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("{ \"tags\": { \"aws:team\": \"data\" } }")
        .when()
                .post("/tag/" + ENCODED_BUCKET_ARN)
        .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"))
                .body("message", equalTo("Tags beginning with 'aws:' are reserved for system use."));

        for (String body : new String[] {"{ \"tags\": { \"rejected\": null } }", "{ \"tags\": { \"rejected\": 1 } }",
                "{ \"tags\": [\"rejected\"] }", "{ \"tags\": \"rejected\" }", "{}"}) {
            s3tables()
                    .urlEncodingEnabled(false)
                    .contentType(JSON_CONTENT_TYPE)
                    .body(body)
            .when()
                    .post("/tag/" + ENCODED_BUCKET_ARN)
            .then()
                    .statusCode(400)
                    .body("__type", equalTo("BadRequestException"));
        }
        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .get("/tag/" + ENCODED_BUCKET_ARN)
        .then()
                .statusCode(200)
                .body("tags", not(hasKey("rejected")));

        s3tables()
                .urlEncodingEnabled(false)
        .when()
                .delete("/tag/" + ENCODED_BUCKET_ARN)
        .then()
                .statusCode(400)
                .body("__type", equalTo("BadRequestException"));
    }

    @Test
    @Order(9)
    void pagesListTablesByMaxTablesAndResumesWithTheTokenItReturns() {
        String bucketArn = s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("{ \"name\": \"s3tables-paging-bucket\" }")
        .when()
                .put("/buckets")
        .then()
                .statusCode(200)
                .extract()
                .path("arn");
        String encodedBucket = URLEncoder.encode(bucketArn, StandardCharsets.UTF_8);
        s3tables()
                .urlEncodingEnabled(false)
                .contentType(JSON_CONTENT_TYPE)
                .body("{ \"namespace\": [\"paging\"] }")
        .when()
                .put("/namespaces/" + encodedBucket)
        .then()
                .statusCode(200);
        for (String name : List.of("tab1", "tab2", "tab3", "tab4")) {
            s3tables()
                    .urlEncodingEnabled(false)
                    .contentType(JSON_CONTENT_TYPE)
                    .body("""
                            {
                              "name": "%s",
                              "format": "ICEBERG",
                              "metadata": { "iceberg": { "metadataLocation": "s3://warehouse/%s/metadata/v1.json" } }
                            }
                            """.formatted(name, name))
            .when()
                    .put("/tables/" + encodedBucket + "/paging")
            .then()
                    .statusCode(200);
        }

        try (S3TablesClient client = AwsTestClients.create(S3TablesClient.builder(), ACCOUNT_ID, Region.of(REGION))) {
            ListTablesResponse first = client.listTables(request -> request
                    .tableBucketARN(bucketArn).namespace("paging").maxTables(2));
            assertThat(first.tables().size(), equalTo(2));
            assertThat(first.continuationToken(), notNullValue());

            ListTablesResponse second = client.listTables(request -> request
                    .tableBucketARN(bucketArn).namespace("paging").maxTables(2)
                    .continuationToken(first.continuationToken()));
            assertThat(second.tables().size(), equalTo(2));

            List<String> listed = new ArrayList<>(first.tables().stream().map(TableSummary::name).toList());
            listed.addAll(second.tables().stream().map(TableSummary::name).toList());
            assertThat(listed, containsInAnyOrder("tab1", "tab2", "tab3", "tab4"));
        }
    }
}
