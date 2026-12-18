package io.floci.aws.services.glue.schemaregistry;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class GlueSchemaRegistryMetadataAndTagsIntegrationTest {

    private static final String CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String REGISTRY = "tags-it-registry";
    private static final String SCHEMA = "tags-schema";
    private static final String AVRO_V1 =
            "{\\\"type\\\":\\\"record\\\",\\\"name\\\":\\\"User\\\",\\\"namespace\\\":\\\"x\\\","
                    + "\\\"fields\\\":[{\\\"name\\\":\\\"id\\\",\\\"type\\\":\\\"long\\\"}]}";

    private static String registryArn;
    private static String schemaVersionId;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void seed() {
        registryArn = given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.CreateRegistry")
            .body("{ \"RegistryName\": \"" + REGISTRY + "\" }")
        .when().post("/").then().statusCode(200)
            .extract().path("RegistryArn");

        schemaVersionId = given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.CreateSchema")
            .body("{"
                    + " \"RegistryId\": { \"RegistryName\": \"" + REGISTRY + "\" },"
                    + " \"SchemaName\": \"" + SCHEMA + "\","
                    + " \"DataFormat\": \"AVRO\","
                    + " \"Compatibility\": \"BACKWARD\","
                    + " \"SchemaDefinition\": \"" + AVRO_V1 + "\""
                    + " }")
        .when().post("/").then().statusCode(200)
            .extract().path("SchemaVersionId");
    }

    @Test
    @Order(2)
    void tagRegistry() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.TagResource")
            .body("{ \"ResourceArn\": \"" + registryArn + "\", \"TagsToAdd\": { \"env\": \"prod\", \"team\": \"platform\" } }")
        .when().post("/").then().statusCode(200);
    }

    @Test
    @Order(3)
    void getTagsReturnsAddedTags() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.GetTags")
            .body("{ \"ResourceArn\": \"" + registryArn + "\" }")
        .when().post("/").then()
            .statusCode(200)
            .body("Tags.env", equalTo("prod"))
            .body("Tags.team", equalTo("platform"));
    }

    @Test
    @Order(4)
    void untagResourceRemovesKey() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.UntagResource")
            .body("{ \"ResourceArn\": \"" + registryArn + "\", \"TagsToRemove\": [\"env\"] }")
        .when().post("/").then().statusCode(200);

        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.GetTags")
            .body("{ \"ResourceArn\": \"" + registryArn + "\" }")
        .when().post("/").then()
            .statusCode(200)
            .body("Tags.env", nullValue())
            .body("Tags.team", equalTo("platform"));
    }

    @Test
    @Order(5)
    void putSchemaVersionMetadata() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.PutSchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\","
                    + " \"MetadataKeyValue\": { \"MetadataKey\": \"owner\", \"MetadataValue\": \"alice\" } }")
        .when().post("/").then()
            .statusCode(200)
            .body("MetadataKey", equalTo("owner"))
            .body("MetadataValue", equalTo("alice"))
            .body("RegistryName", equalTo(REGISTRY))
            .body("SchemaName", equalTo(SCHEMA))
            .body("LatestVersion", equalTo(true))
            .body("SchemaVersionId", equalTo(schemaVersionId));
    }

    @Test
    @Order(6)
    void putDuplicateMetadataReturnsAlreadyExists() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.PutSchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\","
                    + " \"MetadataKeyValue\": { \"MetadataKey\": \"owner\", \"MetadataValue\": \"alice\" } }")
        .when().post("/").then()
            .statusCode(400)
            .body("__type", equalTo("AlreadyExistsException"));
    }

    @Test
    @Order(7)
    void querySchemaVersionMetadataReturnsKey() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\" }")
        .when().post("/").then()
            .statusCode(200)
            .body("SchemaVersionId", equalTo(schemaVersionId))
            .body("MetadataInfoMap.owner.MetadataValue", equalTo("alice"))
            .body("MetadataInfoMap.owner.CreatedTime", matchesPattern("^\\d{4}-\\d{2}-\\d{2}T.*Z$"));
    }

    @Test
    @Order(8)
    void removeSchemaVersionMetadata() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.RemoveSchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\","
                    + " \"MetadataKeyValue\": { \"MetadataKey\": \"owner\", \"MetadataValue\": \"alice\" } }")
        .when().post("/").then()
            .statusCode(200)
            .body("MetadataKey", equalTo("owner"))
            .body("RegistryName", equalTo(REGISTRY))
            .body("SchemaName", equalTo(SCHEMA))
            .body("LatestVersion", equalTo(true));

        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\" }")
        .when().post("/").then()
            .body("MetadataInfoMap.owner", nullValue());
    }

    @Test
    @Order(9)
    void removeUnknownMetadataReturnsNotFound() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.RemoveSchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\","
                    + " \"MetadataKeyValue\": { \"MetadataKey\": \"missing\", \"MetadataValue\": \"x\" } }")
        .when().post("/").then()
            .statusCode(400)
            .body("__type", equalTo("EntityNotFoundException"));
    }

    @Test
    @Order(10)
    void getTagsOnUnknownArnReturnsInvalidInput() {
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.GetTags")
            .body("{ \"ResourceArn\": \"not-an-arn\" }")
        .when().post("/").then()
            .statusCode(400)
            .body("__type", equalTo("InvalidInputException"));
    }

    @Test
    @Order(11)
    void querySchemaVersionMetadataPagesByMaxResultsAndNextToken() {
        for (String key : new String[] {"page-a", "page-b", "page-c"}) {
            given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.PutSchemaVersionMetadata")
                .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\","
                        + " \"MetadataKeyValue\": { \"MetadataKey\": \"" + key + "\", \"MetadataValue\": \"v\" } }")
            .when().post("/").then().statusCode(200);
        }
        String filters = "\"MetadataList\": [ { \"MetadataKey\": \"page-a\" }, { \"MetadataKey\": \"page-b\" },"
                + " { \"MetadataKey\": \"page-c\" } ]";

        String token = given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\", " + filters + ", \"MaxResults\": 2 }")
        .when().post("/").then()
            .statusCode(200)
            .body("MetadataInfoMap.size()", equalTo(2))
            .body("MetadataInfoMap.'page-a'.MetadataValue", equalTo("v"))
            .body("MetadataInfoMap.'page-b'.MetadataValue", equalTo("v"))
            .body("NextToken", notNullValue())
            .extract().path("NextToken");

        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\", " + filters + ", \"MaxResults\": 2,"
                    + " \"NextToken\": \"" + token + "\" }")
        .when().post("/").then()
            .statusCode(200)
            .body("MetadataInfoMap.size()", equalTo(1))
            .body("MetadataInfoMap.'page-c'.MetadataValue", equalTo("v"))
            .body("NextToken", nullValue());

        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\","
                    + " \"MetadataList\": [ { \"MetadataKey\": \"page-a\" } ], \"NextToken\": \"" + token + "\" }")
        .when().post("/").then()
            .statusCode(400)
            .body("__type", equalTo("InvalidInputException"));

        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\", \"MaxResults\": \"2\" }")
        .when().post("/").then()
            .statusCode(400)
            .body("__type", equalTo("InvalidInputException"));
    }

    @Test
    @Order(13)
    void querySchemaVersionMetadataDefaultsToPagesOf25() {
        int added = 30;
        for (int i = 0; i < added; i++) {
            given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.PutSchemaVersionMetadata")
                .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\","
                        + " \"MetadataKeyValue\": { \"MetadataKey\": \"dflt-" + String.format("%02d", i)
                        + "\", \"MetadataValue\": \"v\" } }")
            .when().post("/").then().statusCode(200);
        }

        List<String> seen = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            String body = "{ \"SchemaVersionId\": \"" + schemaVersionId + "\""
                    + (token == null ? "" : ", \"NextToken\": \"" + token + "\"") + " }";
            ExtractableResponse<Response> response = given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
                .body(body)
            .when().post("/").then().statusCode(200).extract();
            List<String> page = new ArrayList<>(response.<Map<String, Object>>path("MetadataInfoMap").keySet());
            if (pages == 0) {
                assertEquals(25, page.size());
            }
            seen.addAll(page);
            token = response.path("NextToken");
            pages++;
        } while (token != null);

        assertEquals(new HashSet<>(seen).size(), seen.size());
        for (int i = 0; i < added; i++) {
            assertTrue(seen.contains("dflt-" + String.format("%02d", i)));
        }
        assertTrue(pages >= 2);
    }

    @Test
    @Order(14)
    void querySchemaVersionMetadataTokenSizeDoesNotGrowWithTheFilterList() {
        StringBuilder filters = new StringBuilder("{ \"MetadataKey\": \"page-a\" }, { \"MetadataKey\": \"page-b\" }");
        for (int i = 0; i < 200; i++) {
            filters.append(", { \"MetadataKey\": \"filler-").append("x".repeat(100)).append(i).append("\" }");
        }
        String token = given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\", \"MetadataList\": [ " + filters
                    + " ], \"MaxResults\": 1 }")
        .when().post("/").then().statusCode(200).extract().path("NextToken");
        assertTrue(token != null && token.length() < 500);
    }

    @Test
    @Order(12)
    void querySchemaVersionMetadataRejectsOutOfRangeMaxResultsAndForeignToken() {
        for (int maxResults : new int[] {0, 51}) {
            given().contentType(CONTENT_TYPE)
                .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
                .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\", \"MaxResults\": " + maxResults + " }")
            .when().post("/").then()
                .statusCode(400)
                .body("__type", equalTo("InvalidInputException"));
        }
        given().contentType(CONTENT_TYPE)
            .header("X-Amz-Target", "AWSGlue.QuerySchemaVersionMetadata")
            .body("{ \"SchemaVersionId\": \"" + schemaVersionId + "\", \"NextToken\": \"not-a-token\" }")
        .when().post("/").then()
            .statusCode(400)
            .body("__type", equalTo("InvalidInputException"));
    }
}
