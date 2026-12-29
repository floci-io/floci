package io.floci.aws.services.s3vectors;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class S3VectorsIntegrationTest {

    private static final String JSON_CONTENT_TYPE = "application/json";
    private static final String BUCKET_NAME = "my-vector-bucket";
    private static final String INDEX_NAME = "my-vector-index";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createVectorBucket() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s"
                }
                """.formatted(BUCKET_NAME))
        .when()
            .post("/CreateVectorBucket")
        .then()
            .statusCode(200)
            .body("vectorBucketArn", containsString("arn:aws:s3vectors:"));

        // A second create under the taken name, with S3 Vectors' message (measured on AWS)
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s"
                }
                """.formatted(BUCKET_NAME))
        .when()
            .post("/CreateVectorBucket")
        .then()
            .statusCode(409)
            .body("__type", equalTo("ConflictException"))
            .body("message", equalTo("A vector bucket with the specified name already exists"));
    }

    @Test
    @Order(2)
    void getVectorBucket() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s"
                }
                """.formatted(BUCKET_NAME))
        .when()
            .post("/GetVectorBucket")
        .then()
            .statusCode(200)
            .body("vectorBucket.vectorBucketName", equalTo(BUCKET_NAME))
            .body("vectorBucket.vectorBucketArn", containsString("arn:aws:s3vectors:"));
    }

    @Test
    @Order(3)
    void listVectorBuckets() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/ListVectorBuckets")
        .then()
            .statusCode(200)
            .body("vectorBuckets", notNullValue())
            .body("vectorBuckets.size()", greaterThanOrEqualTo(1));
    }

    @Test
    @Order(4)
    void createIndex() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "dimension": 3,
                    "distanceMetric": "cosine",
                    "dataType": "float32"
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/CreateIndex")
        .then()
            .statusCode(200)
            .body("indexArn", containsString("arn:aws:s3vectors:"));

        // A second create under the taken name, with S3 Vectors' message (measured on AWS)
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "dimension": 3,
                    "distanceMetric": "cosine",
                    "dataType": "float32"
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/CreateIndex")
        .then()
            .statusCode(409)
            .body("__type", equalTo("ConflictException"))
            .body("message", equalTo("An index with the specified name already exists"));
    }

    @Test
    @Order(5)
    void getIndex() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s"
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/GetIndex")
        .then()
            .statusCode(200)
            .body("index.indexName", equalTo(INDEX_NAME))
            .body("index.dimension", equalTo(3))
            .body("index.distanceMetric", equalTo("cosine"));
    }

    @Test
    @Order(6)
    void listIndexes() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s"
                }
                """.formatted(BUCKET_NAME))
        .when()
            .post("/ListIndexes")
        .then()
            .statusCode(200)
            .body("indexes", notNullValue())
            .body("indexes.size()", greaterThanOrEqualTo(1));
    }

    @Test
    @Order(7)
    void putVectors() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "vectors": [
                        {
                            "key": "v1",
                            "data": {
                                "float32": [1.0, 0.0, 0.0]
                            },
                            "metadata": {
                                "label": "first",
                                "tenant": "tenant-a"
                            }
                        },
                        {
                            "key": "v2",
                            "data": {
                                "float32": [0.0, 1.0, 0.0]
                            },
                            "metadata": {
                                "label": "second",
                                "tenant": "tenant-b"
                            }
                        }
                    ]
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/PutVectors")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(8)
    void getVectors() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "keys": ["v1", "v2"],
                    "returnData": true,
                    "returnMetadata": true
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/GetVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(2))
            .body("vectors.find { it.key == 'v1' }.data.float32", contains(1.0f, 0.0f, 0.0f))
            .body("vectors.find { it.key == 'v2' }.metadata.label", equalTo("second"));
    }

    @Test
    @Order(9)
    void queryVectorsCosine() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "queryVector": {
                        "float32": [1.0, 0.0, 0.0]
                    },
                    "topK": 2,
                    "returnMetadata": true,
                    "returnDistance": true
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/QueryVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(2))
            .body("vectors[0].key", equalTo("v1"))
            .body("vectors[0].distance", equalTo(0.0f))
            .body("vectors[0].metadata.label", equalTo("first"))
            .body("vectors[1].key", equalTo("v2"))
            .body("vectors[1].distance", equalTo(1.0f));
    }

    @Test
    @Order(10)
    void queryVectorsFiltersByMetadataEquality() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "queryVector": {
                        "float32": [1.0, 0.0, 0.0]
                    },
                    "topK": 2,
                    "filter": {
                        "tenant": {
                            "$eq": "tenant-a"
                        }
                    },
                    "returnMetadata": true
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/QueryVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(1))
            .body("vectors[0].key", equalTo("v1"))
            .body("vectors[0].metadata.tenant", equalTo("tenant-a"));
    }

    @Test
    @Order(11)
    void queryVectorsReturnsEmptyWhenFilterDoesNotMatch() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "queryVector": {
                        "float32": [1.0, 0.0, 0.0]
                    },
                    "topK": 2,
                    "filter": {
                        "tenant": "tenant-c"
                    }
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/QueryVectors")
        .then()
            .statusCode(200)
            .body("vectors", empty());
    }

    @Test
    @Order(12)
    void queryVectorsFiltersBeforeApplyingTopK() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "queryVector": {
                        "float32": [1.0, 0.0, 0.0]
                    },
                    "topK": 1,
                    "filter": {
                        "tenant": "tenant-b"
                    }
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/QueryVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(1))
            .body("vectors[0].key", equalTo("v2"));
    }

    @Test
    @Order(13)
    void queryVectors_withoutReturnDistance_omitsDistance() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "queryVector": {
                        "float32": [1.0, 0.0, 0.0]
                    },
                    "topK": 1
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/QueryVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(1))
            .body("vectors[0]", not(hasKey("distance")))
            .body("vectors[0]", not(hasKey("metadata")));
    }

    @Test
    @Order(14)
    void listVectors() {
        // Reproduces #2161: ListVectors previously had no route and fell through to the S3
        // REST-XML controller, returning an S3 <Error>InvalidArgument</Error> instead of a
        // ListVectors response.
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "returnData": true,
                    "returnMetadata": true
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/ListVectors")
        .then()
            .contentType(JSON_CONTENT_TYPE)
            .statusCode(200)
            .body("vectors", hasSize(2))
            .body("vectors.find { it.key == 'v1' }.data.float32", contains(1.0f, 0.0f, 0.0f))
            .body("vectors.find { it.key == 'v1' }.metadata.label", equalTo("first"))
            .body("vectors.find { it.key == 'v2' }.metadata.label", equalTo("second"))
            .body("nextToken", nullValue());
    }

    @Test
    @Order(15)
    void listVectorsPaginatesWithMaxResultsAndNextToken() {
        String firstPageNextToken =
            given()
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                    {
                        "vectorBucketName": "%s",
                        "indexName": "%s",
                        "maxResults": 1
                    }
                    """.formatted(BUCKET_NAME, INDEX_NAME))
            .when()
                .post("/ListVectors")
            .then()
                .statusCode(200)
                .body("vectors", hasSize(1))
                .body("vectors[0].key", equalTo("v1"))
                .body("nextToken", notNullValue())
            .extract().path("nextToken");

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "maxResults": 1,
                    "nextToken": "%s"
                }
                """.formatted(BUCKET_NAME, INDEX_NAME, firstPageNextToken))
        .when()
            .post("/ListVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(1))
            .body("vectors[0].key", equalTo("v2"))
            .body("nextToken", nullValue());

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {"vectorBucketName":"%s","indexName":"%s","maxResults":null}
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/ListVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(2))
            .body("nextToken", nullValue());
    }

    @Test
    @Order(16)
    void listVectorsRejectsOutOfRangeMaxResults() {
        for (int maxResults : new int[] {0, -1, 1001}) {
            given()
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                    {"vectorBucketName":"%s","indexName":"%s","maxResults":%d}
                    """.formatted(BUCKET_NAME, INDEX_NAME, maxResults))
            .when()
                .post("/ListVectors")
            .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
        }

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {"vectorBucketName":"%s","indexName":"missing-index","maxResults":0}
                """.formatted(BUCKET_NAME))
        .when()
            .post("/ListVectors")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));
    }

    @Test
    @Order(17)
    void deleteVectors() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "keys": ["v1"]
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/DeleteVectors")
        .then()
            .statusCode(200);

        // Verify key is gone
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "keys": ["v1"],
                    "returnData": true
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/GetVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(0));
    }

    @Test
    @Order(18)
    void deleteIndex() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s"
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/DeleteIndex")
        .then()
            .statusCode(200);

        // Verify index is gone, with S3 Vectors' message (measured on AWS)
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s"
                }
                """.formatted(BUCKET_NAME, INDEX_NAME))
        .when()
            .post("/GetIndex")
        .then()
            .statusCode(404)
            .body("__type", equalTo("NotFoundException"))
            .body("message", equalTo("The specified index could not be found"));
    }

    @Test
    @Order(19)
    void deleteVectorBucket() {
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s"
                }
                """.formatted(BUCKET_NAME))
        .when()
            .post("/DeleteVectorBucket")
        .then()
            .statusCode(200);

        // Verify bucket is gone, with S3 Vectors' message (measured on AWS)
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s"
                }
                """.formatted(BUCKET_NAME))
        .when()
            .post("/GetVectorBucket")
        .then()
            .statusCode(404)
            .body("__type", equalTo("NotFoundException"))
            .body("message", equalTo("The specified vector bucket could not be found"));
    }

    @Test
    @Order(25)
    void indexModesAreServed() {
        String bucket = "mode-" + UUID.randomUUID();
        given().contentType(JSON_CONTENT_TYPE).body("{\"vectorBucketName\":\"" + bucket + "\"}")
            .post("/CreateVectorBucket").then().statusCode(200);
        try {
            given().contentType(JSON_CONTENT_TYPE).body("""
                    {"vectorBucketName":"%s","indexName":"mode-index","dimension":1,"dataType":"float32",
                    "distanceMetric":"cosine"}
                    """.formatted(bucket))
                .post("/CreateIndex").then().statusCode(200);

            given().contentType(JSON_CONTENT_TYPE)
                .body("{\"vectorBucketName\":\"" + bucket + "\",\"defaultIndexMode\":\"ENHANCED\"}")
                .post("/PutVectorBucketDefaultIndexMode").then().statusCode(200);
            given().contentType(JSON_CONTENT_TYPE).body("{\"vectorBucketName\":\"" + bucket + "\"}")
                .post("/GetVectorBucket").then().statusCode(200)
                .body("vectorBucket.defaultIndexMode", equalTo("ENHANCED"));
            String index = "{\"vectorBucketName\":\"" + bucket + "\",\"indexName\":\"mode-index\"";
            given().contentType(JSON_CONTENT_TYPE).body(index + ",\"indexMode\":\"ENHANCED\"}")
                .post("/UpdateIndexMode").then().statusCode(200);
            given().contentType(JSON_CONTENT_TYPE).body(index + "}")
                .post("/GetIndex").then().statusCode(200).body("index.indexMode", equalTo("ENHANCED"));
            for (String mode : List.of("", ",\"indexMode\":\"FAST\"")) {
                given().contentType(JSON_CONTENT_TYPE).body(index + mode + "}")
                    .post("/UpdateIndexMode").then().statusCode(400).body("__type", equalTo("ValidationException"));
            }
        } finally {
            given().contentType(JSON_CONTENT_TYPE)
                .body("{\"vectorBucketName\":\"" + bucket + "\",\"indexName\":\"mode-index\"}").post("/DeleteIndex");
            given().contentType(JSON_CONTENT_TYPE).body("{\"vectorBucketName\":\"" + bucket + "\"}")
                .post("/DeleteVectorBucket");
        }
    }

    // Self-contained: each test below creates its own bucket/index so it doesn't depend on the
    // ordered setup/teardown sequence above.

    @Test
    @Order(20)
    void listVectorsByIndexArnOnly() {
        String bucketName = "arn-list-vectors-bucket";
        String indexName = "arn-idx";

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                { "vectorBucketName": "%s" }
                """.formatted(bucketName))
        .when()
            .post("/CreateVectorBucket")
        .then()
            .statusCode(200);

        String indexArn =
            given()
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                    {
                        "vectorBucketName": "%s",
                        "indexName": "%s",
                        "dimension": 2,
                        "distanceMetric": "cosine",
                        "dataType": "float32"
                    }
                    """.formatted(bucketName, indexName))
            .when()
                .post("/CreateIndex")
            .then()
                .statusCode(200)
            .extract().path("indexArn");

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "vectors": [{"key": "only", "data": {"float32": [1.0, 0.0]}}]
                }
                """.formatted(bucketName, indexName))
        .when()
            .post("/PutVectors")
        .then()
            .statusCode(200);

        // ListVectors identified by indexArn alone (no vectorBucketName/indexName) must resolve
        // to the same index rather than looking up a null bucket name.
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                { "indexArn": "%s" }
                """.formatted(indexArn))
        .when()
            .post("/ListVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(1))
            .body("vectors[0].key", equalTo("only"));
    }

    @Test
    @Order(21)
    void listVectorsPaginationRoundTripsKeysWithQuotes() {
        String bucketName = "quote-key-vector-bucket";
        String indexName = "quote-idx";

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                { "vectorBucketName": "%s" }
                """.formatted(bucketName))
        .when()
            .post("/CreateVectorBucket")
        .then()
            .statusCode(200);

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "dimension": 2,
                    "distanceMetric": "cosine",
                    "dataType": "float32"
                }
                """.formatted(bucketName, indexName))
        .when()
            .post("/CreateIndex")
        .then()
            .statusCode(200);

        // One key contains a double quote — the pagination cursor must round-trip it intact
        // rather than truncating at the quote.
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "vectors": [
                        {"key": "a\\"b", "data": {"float32": [1.0, 0.0]}},
                        {"key": "c", "data": {"float32": [0.0, 1.0]}}
                    ]
                }
                """.formatted(bucketName, indexName))
        .when()
            .post("/PutVectors")
        .then()
            .statusCode(200);

        String firstPageNextToken =
            given()
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                    {
                        "vectorBucketName": "%s",
                        "indexName": "%s",
                        "maxResults": 1
                    }
                    """.formatted(bucketName, indexName))
            .when()
                .post("/ListVectors")
            .then()
                .statusCode(200)
                .body("vectors", hasSize(1))
                .body("vectors[0].key", equalTo("a\"b"))
                .body("nextToken", notNullValue())
            .extract().path("nextToken");

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "maxResults": 1,
                    "nextToken": "%s"
                }
                """.formatted(bucketName, indexName, firstPageNextToken))
        .when()
            .post("/ListVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(1))
            .body("vectors[0].key", equalTo("c"))
            .body("nextToken", nullValue());
    }

    @Test
    @Order(22)
    void listVectorsByIndexArnIsRefusedOutsideTheRequestsRegion() {
        String bucketName = "cross-region-vector-bucket";
        String indexName = "cross-region-idx";
        String otherRegionAuth = "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-west-2/s3vectors/aws4_request";

        // Create the bucket/index in us-west-2 (via the SigV4 credential scope region).
        given()
            .contentType(JSON_CONTENT_TYPE)
            .header("Authorization", otherRegionAuth)
            .body("""
                { "vectorBucketName": "%s" }
                """.formatted(bucketName))
        .when()
            .post("/CreateVectorBucket")
        .then()
            .statusCode(200);

        String indexArn =
            given()
                .contentType(JSON_CONTENT_TYPE)
                .header("Authorization", otherRegionAuth)
                .body("""
                    {
                        "vectorBucketName": "%s",
                        "indexName": "%s",
                        "dimension": 2,
                        "distanceMetric": "cosine",
                        "dataType": "float32"
                    }
                    """.formatted(bucketName, indexName))
            .when()
                .post("/CreateIndex")
            .then()
                .statusCode(200)
                .body("indexArn", containsString(":us-west-2:"))
            .extract().path("indexArn");

        given()
            .contentType(JSON_CONTENT_TYPE)
            .header("Authorization", otherRegionAuth)
            .body("""
                {
                    "vectorBucketName": "%s",
                    "indexName": "%s",
                    "vectors": [{"key": "only", "data": {"float32": [1.0, 0.0]}}]
                }
                """.formatted(bucketName, indexName))
        .when()
            .post("/PutVectors")
        .then()
            .statusCode(200);

        // No Authorization header here, so this request resolves to the default region, not us-west-2. S3 Vectors
        // refuses an ARN of another Region than the request's (measured on AWS).
        given()
            .contentType(JSON_CONTENT_TYPE)
            .body("""
                { "indexArn": "%s" }
                """.formatted(indexArn))
        .when()
            .post("/ListVectors")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Unexpected value for ARN region component"));

        // Signed for the ARN's Region, it lists the index's vectors.
        given()
            .contentType(JSON_CONTENT_TYPE)
            .header("Authorization", otherRegionAuth)
            .body("""
                { "indexArn": "%s" }
                """.formatted(indexArn))
        .when()
            .post("/ListVectors")
        .then()
            .statusCode(200)
            .body("vectors", hasSize(1))
            .body("vectors[0].key", equalTo("only"));
    }

    @Test
    @Order(23)
    void vectorBucketPolicyLifecycleByNameAndArn() {
        String bucketName = "policy-vector-bucket";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":\"*\",\"Action\":\"s3vectors:*\",\"Resource\":\"*\"}]}";

        String bucketArn =
            given()
                .contentType(JSON_CONTENT_TYPE)
                .body("""
                    { "vectorBucketName": "%s" }
                    """.formatted(bucketName))
            .when()
                .post("/CreateVectorBucket")
            .then()
                .statusCode(200)
            .extract().path("vectorBucketArn");

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body(Map.of("vectorBucketName", bucketName))
        .when()
            .post("/GetVectorBucketPolicy")
        .then()
            .statusCode(404);

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body(Map.of("vectorBucketName", bucketName, "policy", policy))
        .when()
            .post("/PutVectorBucketPolicy")
        .then()
            .statusCode(200);

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body(Map.of("vectorBucketArn", bucketArn))
        .when()
            .post("/GetVectorBucketPolicy")
        .then()
            .statusCode(200)
            .body("policy", equalTo(policy));

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body(Map.of("vectorBucketArn", bucketArn))
        .when()
            .post("/DeleteVectorBucketPolicy")
        .then()
            .statusCode(200);

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body(Map.of("vectorBucketName", bucketName))
        .when()
            .post("/GetVectorBucketPolicy")
        .then()
            .statusCode(404);

        given()
            .contentType(JSON_CONTENT_TYPE)
            .body(Map.of("vectorBucketName", bucketName))
        .when()
            .post("/DeleteVectorBucket")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(24)
    void listVectorsUsesFiveHundredForOmittedAndExplicitNullMaxResults() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String bucketName = "page-size-vector-bucket-" + suffix;
        String indexName = "page-size-index-" + suffix;
        boolean bucketCreated = false;
        boolean indexCreated = false;
        Throwable primaryFailure = null;
        try {
            given().contentType(JSON_CONTENT_TYPE)
                .body(Map.of("vectorBucketName", bucketName))
            .when().post("/CreateVectorBucket")
            .then().statusCode(200);
            bucketCreated = true;
            given().contentType(JSON_CONTENT_TYPE)
                .body(Map.of("vectorBucketName", bucketName, "indexName", indexName,
                        "dimension", 2, "distanceMetric", "cosine", "dataType", "float32"))
            .when().post("/CreateIndex")
            .then().statusCode(200);
            indexCreated = true;

            List<Map<String, Object>> vectors = new ArrayList<>();
            for (int i = 0; i < 501; i++) {
                vectors.add(Map.of("key", "key-%03d".formatted(i),
                        "data", Map.of("float32", List.of(1.0f, 0.0f))));
            }
            for (int start : new int[] {0, 500}) {
                given().contentType(JSON_CONTENT_TYPE)
                    .body(Map.of("vectorBucketName", bucketName, "indexName", indexName,
                            "vectors", vectors.subList(start, Math.min(start + 500, vectors.size()))))
                .when().post("/PutVectors")
                .then().statusCode(200);
            }

            for (String maxResultsField : List.of("", ",\"maxResults\":null")) {
                given().contentType(JSON_CONTENT_TYPE)
                    .body("{\"vectorBucketName\":\"%s\",\"indexName\":\"%s\"%s}"
                            .formatted(bucketName, indexName, maxResultsField))
                .when().post("/ListVectors")
                .then()
                    .statusCode(200)
                    .body("vectors", hasSize(500))
                    .body("nextToken", notNullValue());
            }
        } catch (RuntimeException | Error e) {
            primaryFailure = e;
            throw e;
        } finally {
            Throwable cleanupFailure = null;
            if (indexCreated) {
                try {
                    given().contentType(JSON_CONTENT_TYPE)
                        .body(Map.of("vectorBucketName", bucketName, "indexName", indexName))
                    .when().post("/DeleteIndex")
                    .then().statusCode(200);
                } catch (RuntimeException | Error e) {
                    cleanupFailure = e;
                }
            }
            if (bucketCreated) {
                try {
                    given().contentType(JSON_CONTENT_TYPE)
                        .body(Map.of("vectorBucketName", bucketName))
                    .when().post("/DeleteVectorBucket")
                    .then().statusCode(200);
                } catch (RuntimeException | Error e) {
                    if (cleanupFailure == null) {
                        cleanupFailure = e;
                    } else {
                        cleanupFailure.addSuppressed(e);
                    }
                }
            }
            if (cleanupFailure != null) {
                if (primaryFailure != null) {
                    primaryFailure.addSuppressed(cleanupFailure);
                } else {
                    throw new AssertionError("S3 Vectors cleanup failed", cleanupFailure);
                }
            }
        }
    }
}
