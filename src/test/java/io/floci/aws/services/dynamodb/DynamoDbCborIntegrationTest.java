package io.floci.aws.services.dynamodb;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.cbor.CBORMapper;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * Tests the smithy-rpc-v2-cbor protocol for DynamoDB using the legacy
 * /service/DynamoDB/... alias. The AWS SDKs actually send the service shape
 * name (the target prefix without its trailing dot, i.e. DynamoDB_20120810) —
 * that wire format is covered by SmithyRpcV2RoutingIntegrationTest; this alias
 * remains supported via the explicit cborSdkServiceIds declaration.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbCborIntegrationTest {

    private static final ObjectMapper CBOR_MAPPER = new CBORMapper();
    private static final ObjectMapper JSON_MAPPER = new JsonMapper();

    @Test
    void legacyDynamoDbTargetDoesNotEnterModernCborHandling() throws Exception {
        byte[] body = CBOR_MAPPER.writeValueAsBytes(JSON_MAPPER.readTree("{\"TableName\":\"CborTable\"}"));
        for (String contentType : new String[]{"application/cbor", "application/x-amz-cbor-1.1"}) {
            byte[] result = given().contentType(contentType).accept(contentType)
                    .header("X-Amz-Target", "DynamoDB_20111205.DescribeTable").body(body)
                    .post("/").then().statusCode(404).extract().asByteArray();
            assertThat(CBOR_MAPPER.readTree(result).path("__type").asString(), containsString("UnknownOperation"));
        }
        given().contentType("application/cbor").body(body)
                .post("/service/DynamoDB_20111205/operation/DescribeTable").then().statusCode(404);
    }

    @Test
    @Order(1)
    void createTableViaCbor() throws Exception {
        JsonNode request = JSON_MAPPER.readTree("""
            {
                "TableName": "CborTable",
                "KeySchema": [
                    {"AttributeName": "pk", "KeyType": "HASH"}
                ],
                "AttributeDefinitions": [
                    {"AttributeName": "pk", "AttributeType": "S"}
                ],
                "ProvisionedThroughput": {
                    "ReadCapacityUnits": 5,
                    "WriteCapacityUnits": 5
                }
            }
            """);

        byte[] cborBody = CBOR_MAPPER.writeValueAsBytes(request);

        byte[] responseBytes = given()
            .contentType("application/cbor")
            .accept("application/cbor")
            .body(cborBody)
        .when()
            .post("/service/DynamoDB/operation/CreateTable")
        .then()
            .statusCode(200)
            .contentType("application/cbor")
            .extract().asByteArray();

        JsonNode response = CBOR_MAPPER.readTree(responseBytes);
        assertThat(response.path("TableDescription").path("TableName").asString(), equalTo("CborTable"));
        assertThat(response.path("TableDescription").path("TableStatus").asString(), equalTo("ACTIVE"));
    }

    @Test
    @Order(2)
    void describeTableViaCbor() throws Exception {
        JsonNode request = JSON_MAPPER.readTree("""
            {"TableName": "CborTable"}
            """);

        byte[] cborBody = CBOR_MAPPER.writeValueAsBytes(request);

        byte[] responseBytes = given()
            .contentType("application/cbor")
            .accept("application/cbor")
            .body(cborBody)
        .when()
            .post("/service/DynamoDB/operation/DescribeTable")
        .then()
            .statusCode(200)
            .contentType("application/cbor")
            .extract().asByteArray();

        JsonNode response = CBOR_MAPPER.readTree(responseBytes);
        assertThat(response.path("Table").path("TableName").asString(), equalTo("CborTable"));
        assertThat(response.path("Table").path("TableStatus").asString(), equalTo("ACTIVE"));
    }

    @Test
    @Order(3)
    void describeNonExistentTableViaCbor() throws Exception {
        JsonNode request = JSON_MAPPER.readTree("""
            {"TableName": "NoSuchTable"}
            """);

        byte[] cborBody = CBOR_MAPPER.writeValueAsBytes(request);

        byte[] responseBytes = given()
            .contentType("application/cbor")
            .accept("application/cbor")
            .body(cborBody)
        .when()
            .post("/service/DynamoDB/operation/DescribeTable")
        .then()
            .statusCode(400)
            .extract().asByteArray();

        JsonNode response = CBOR_MAPPER.readTree(responseBytes);
        assertThat(response.path("__type").asString(), equalTo("ResourceNotFoundException"));
    }

    @Test
    @Order(4)
    void putAndGetItemViaCbor() throws Exception {
        JsonNode putRequest = JSON_MAPPER.readTree("""
            {
                "TableName": "CborTable",
                "Item": {
                    "pk": {"S": "cbor-1"},
                    "data": {"S": "hello cbor"}
                }
            }
            """);

        given()
            .contentType("application/cbor")
            .accept("application/cbor")
            .body(CBOR_MAPPER.writeValueAsBytes(putRequest))
        .when()
            .post("/service/DynamoDB/operation/PutItem")
        .then()
            .statusCode(200);

        JsonNode getRequest = JSON_MAPPER.readTree("""
            {
                "TableName": "CborTable",
                "Key": {"pk": {"S": "cbor-1"}}
            }
            """);

        byte[] responseBytes = given()
            .contentType("application/cbor")
            .accept("application/cbor")
            .body(CBOR_MAPPER.writeValueAsBytes(getRequest))
        .when()
            .post("/service/DynamoDB/operation/GetItem")
        .then()
            .statusCode(200)
            .extract().asByteArray();

        JsonNode response = CBOR_MAPPER.readTree(responseBytes);
        assertThat(response.path("Item").path("data").path("S").asString(), equalTo("hello cbor"));
    }

    @Test
    @Order(5)
    void deleteTableViaCbor() throws Exception {
        JsonNode request = JSON_MAPPER.readTree("""
            {"TableName": "CborTable"}
            """);

        byte[] responseBytes = given()
            .contentType("application/cbor")
            .accept("application/cbor")
            .body(CBOR_MAPPER.writeValueAsBytes(request))
        .when()
            .post("/service/DynamoDB/operation/DeleteTable")
        .then()
            .statusCode(200)
            .extract().asByteArray();

        JsonNode response = CBOR_MAPPER.readTree(responseBytes);
        assertThat(response.path("TableDescription").path("TableStatus").asString(), equalTo("ACTIVE"));
    }
}
