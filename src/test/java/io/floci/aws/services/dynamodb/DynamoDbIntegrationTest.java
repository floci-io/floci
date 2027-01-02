package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeDefinition;
import software.amazon.awssdk.services.dynamodb.model.DynamoDbException;
import software.amazon.awssdk.services.dynamodb.model.KeySchemaElement;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ResourceNotFoundException;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.CRC32;

import static io.floci.aws.testing.DynamoDbRequests.assertEpochMillisBetween;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.floci.aws.testing.DynamoDbRequests.decimalAt;
import static io.floci.aws.testing.DynamoDbRequests.nestedMap;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class DynamoDbIntegrationTest {

    private static final String DYNAMODB_CONTENT_TYPE = "application/x-amz-json-1.0";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    @Order(1)
    void createTable() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"}
                    ],
                    "ProvisionedThroughput": {
                        "ReadCapacityUnits": 5,
                        "WriteCapacityUnits": 5
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableName", equalTo("TestTable"))
            .body("TableDescription.TableStatus", equalTo("ACTIVE"))
            .body("TableDescription.KeySchema.size()", equalTo(2))
            .body("TableDescription.SSEDescription", nullValue());
    }

    @Test
    @Order(2)
    void createDuplicateTableFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceInUseException"));
    }

    @Test
    void createTableWithEnabledSseReturnsStableDescription() throws Exception {
        Response createResponse = given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "SseTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "SSESpecification": {"Enabled": true}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.SSEDescription.Status", equalTo("ENABLED"))
            .body("TableDescription.SSEDescription.SSEType", equalTo("KMS"))
            .body("TableDescription.SSEDescription.KMSMasterKeyArn",
                    startsWith("arn:aws:kms:us-east-1:000000000000:key/"))
            .extract()
            .response();

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        JsonNode createSseDescription = mapper.readTree(createResponse.asString())
                .path("TableDescription").path("SSEDescription");

        Response firstDescribeResponse = given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "SseTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.SSEDescription.Status", equalTo("ENABLED"))
            .body("Table.SSEDescription.SSEType", equalTo("KMS"))
            .extract()
            .response();

        JsonNode firstDescribeSseDescription = mapper.readTree(firstDescribeResponse.asString())
                .path("Table").path("SSEDescription");
        assertEquals(createSseDescription, firstDescribeSseDescription);

        Response secondDescribeResponse = given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "SseTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract()
            .response();

        JsonNode secondDescribeSseDescription = mapper.readTree(secondDescribeResponse.asString())
                .path("Table").path("SSEDescription");
        assertEquals(firstDescribeSseDescription, secondDescribeSseDescription);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "SseTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createTableWithCustomKmsKeyRetainsItOnDescribe() {
        String customKeyArn = "arn:aws:kms:us-east-1:000000000000:key/custom-key-id";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "CustomKmsKeyTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "SSESpecification": {"Enabled": true, "SSEType": "KMS", "KMSMasterKeyId": "%s"}
                }
                """.formatted(customKeyArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.SSEDescription.Status", equalTo("ENABLED"))
            .body("TableDescription.SSEDescription.SSEType", equalTo("KMS"))
            .body("TableDescription.SSEDescription.KMSMasterKeyArn", equalTo(customKeyArn));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "CustomKmsKeyTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.SSEDescription.Status", equalTo("ENABLED"))
            .body("Table.SSEDescription.SSEType", equalTo("KMS"))
            .body("Table.SSEDescription.KMSMasterKeyArn", equalTo(customKeyArn));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "CustomKmsKeyTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void aReplicaMayNameTheAwsManagedKeyOfATableOnThatKey() {
        ddb("CreateTable", """
                {"TableName": "ManagedKeyReplica", "BillingMode": "PAY_PER_REQUEST",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                 "SSESpecification": {"Enabled": true, "KMSMasterKeyId": "alias/aws/dynamodb"}}
                """).statusCode(200);
        String create = """
                {"TableName": "ManagedKeyReplica",
                 "ReplicaUpdates": [{"Create": {"RegionName": "eu-west-1", "KMSMasterKeyId": "%s"}}]}
                """;

        ddb("UpdateTable", create.formatted("arn:aws:kms:eu-west-1:000000000000:key/custom-key-id"))
                .statusCode(400).body("message", containsString("the same type of KMS key"));
        ddb("UpdateTable", create.formatted("alias/aws/dynamodb")).statusCode(200)
                .body("TableDescription.Replicas.RegionName", hasItem("eu-west-1"));

        ddb("DeleteTable", "{\"TableName\": \"ManagedKeyReplica\"}").statusCode(200);
    }

    @Test
    void updateTableCanEnableRotateAndDisableSse() {
        String firstKeyArn = "arn:aws:kms:us-east-1:000000000000:key/first-key-id";
        String rotatedKeyArn = "arn:aws:kms:us-east-1:000000000000:key/rotated-key-id";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "UpdateSseTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.SSEDescription", nullValue());

        // Enable SSE with a customer-supplied KMS key via UpdateTable.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "UpdateSseTable",
                    "SSESpecification": {"Enabled": true, "SSEType": "KMS", "KMSMasterKeyId": "%s"}
                }
                """.formatted(firstKeyArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.SSEDescription.Status", equalTo("ENABLED"))
            .body("TableDescription.SSEDescription.SSEType", equalTo("KMS"))
            .body("TableDescription.SSEDescription.KMSMasterKeyArn", equalTo(firstKeyArn));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "UpdateSseTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.SSEDescription.Status", equalTo("ENABLED"))
            .body("Table.SSEDescription.SSEType", equalTo("KMS"))
            .body("Table.SSEDescription.KMSMasterKeyArn", equalTo(firstKeyArn));

        // Rotate to a different customer-supplied KMS key via UpdateTable.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "UpdateSseTable",
                    "SSESpecification": {"Enabled": true, "SSEType": "KMS", "KMSMasterKeyId": "%s"}
                }
                """.formatted(rotatedKeyArn))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.SSEDescription.KMSMasterKeyArn", equalTo(rotatedKeyArn));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "UpdateSseTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.SSEDescription.KMSMasterKeyArn", equalTo(rotatedKeyArn));

        // Disable SSE via UpdateTable.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "UpdateSseTable",
                    "SSESpecification": {"Enabled": false}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.SSEDescription", nullValue());

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "UpdateSseTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.SSEDescription", nullValue());

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "UpdateSseTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createTableWithKmsSseTypeReportsKmsMasterKeyArn() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "KmsSseTypeTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "SSESpecification": {"Enabled": true, "SSEType": "KMS"}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.SSEDescription.Status", equalTo("ENABLED"))
            .body("TableDescription.SSEDescription.SSEType", equalTo("KMS"))
            .body("TableDescription.SSEDescription.KMSMasterKeyArn", notNullValue());

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "KmsSseTypeTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.SSEDescription.Status", equalTo("ENABLED"))
            .body("Table.SSEDescription.SSEType", equalTo("KMS"))
            .body("Table.SSEDescription.KMSMasterKeyArn", notNullValue());

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "KmsSseTypeTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createTableWithInvalidSseTypeFailsValidation() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "InvalidSseTypeTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "SSESpecification": {"Enabled": true, "SSEType": "BOGUS"}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        // SSEType is validated before CreateTable runs, so the table must not exist at all --
        // a real DynamoDB rejects the whole request rather than leaving a table behind.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "InvalidSseTypeTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void updateTableWithInvalidSseTypeFailsValidation() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "UpdateInvalidSseTypeTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "UpdateInvalidSseTypeTable",
                    "SSESpecification": {"Enabled": true, "SSEType": "BOGUS"}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        // SSEType is validated before UpdateTable applies anything, so the table must still
        // show no SSEDescription at all -- the failed request must not have partially applied.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "UpdateInvalidSseTypeTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.SSEDescription", nullValue());

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "UpdateInvalidSseTypeTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createTableWithInvalidBillingModeFailsValidation() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "InvalidBillingModeTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "INVALID_MODE"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value 'INVALID_MODE' at 'billingMode' "
                    + "failed to satisfy constraint: Member must satisfy enum value set: "
                    + "[PROVISIONED, PAY_PER_REQUEST]"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "InvalidBillingModeTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void updateTableWithInvalidBillingModeFailsValidationBeforeTheTableLookup() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "NoSuchBillingModeTable", "BillingMode": "pay_per_request"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value 'pay_per_request' at 'billingMode' "
                    + "failed to satisfy constraint: Member must satisfy enum value set: "
                    + "[PROVISIONED, PAY_PER_REQUEST]"));
    }

    @Test
    void updateTableOnAMissingGsiReportsResourceNotFound() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "MissingGsiTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "MissingGsiTable",
                    "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": "does_not_exist"}}]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo("Requested resource not found: Index does_not_exist for table MissingGsiTable"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "MissingGsiTable",
                    "GlobalSecondaryIndexUpdates": [
                        {"Update": {"IndexName": "does_not_exist", "OnDemandThroughput": {"MaxReadRequestUnits": 10}}}
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"))
            .body("message", equalTo("Requested resource not found: Index does_not_exist for table MissingGsiTable"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "MissingGsiTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createTableRejectsAnInvalidGsiIndexName() {
        assertIndexNameRejected("CreateTable", """
                {
                    "TableName": "InvalidGsiNameTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "ab",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "ALL"}
                    }]
                }
                """, "1 validation error detected: Value 'ab' at 'globalSecondaryIndexes.1.member.indexName' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 3");
    }

    @Test
    void createTableRejectsAnLsiWithoutAnIndexName() {
        assertIndexNameRejected("CreateTable", """
                {
                    "TableName": "InvalidLsiNameTable",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"},
                        {"AttributeName": "l", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "LocalSecondaryIndexes": [{
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "l", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "ALL"}
                    }]
                }
                """, "1 validation error detected: Value null at 'localSecondaryIndexes.1.member.indexName' "
                + "failed to satisfy constraint: Member must not be null");
    }

    @Test
    void createTableListsTheGsiErrorsBeforeTheBillingModeAndLsiErrors() {
        assertIndexNameRejected("CreateTable", """
                {
                    "TableName": "IndexNameListTable",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"},
                        {"AttributeName": "l", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "LocalSecondaryIndexes": [{
                        "IndexName": "aa",
                        "KeySchema": [
                            {"AttributeName": "pk", "KeyType": "HASH"},
                            {"AttributeName": "l", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "ALL"}
                    }],
                    "BillingMode": "BOGUS",
                    "GlobalSecondaryIndexes": [
                        {
                            "IndexName": "zz",
                            "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                            "Projection": {"ProjectionType": "ALL"}
                        },
                        {
                            "IndexName": "g2",
                            "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                            "Projection": {"ProjectionType": "BOGUS"}
                        }
                    ]
                }
                """, "5 validation errors detected: "
                + "Value 'zz' at 'globalSecondaryIndexes.1.member.indexName' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 3; "
                + "Value 'g2' at 'globalSecondaryIndexes.2.member.indexName' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 3; "
                + "Value 'BOGUS' at 'globalSecondaryIndexes.2.member.projection.projectionType' failed to satisfy "
                + "constraint: Member must satisfy enum value set: [ALL, INCLUDE, KEYS_ONLY]; "
                + "Value 'BOGUS' at 'billingMode' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [PROVISIONED, PAY_PER_REQUEST]; "
                + "Value 'aa' at 'localSecondaryIndexes.1.member.indexName' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 3");
    }

    @Test
    void updateTableRejectsAnInvalidIndexNameBeforeTheTableLookup() {
        assertIndexNameRejected("UpdateTable", """
                {
                    "TableName": "NoSuchIndexNameTable",
                    "AttributeDefinitions": [{"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [{"Create": {
                        "IndexName": "",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "ALL"}
                    }}]
                }
                """, "2 validation errors detected: Value '' at 'globalSecondaryIndexUpdates.1.member.create.indexName' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 3; "
                + "Value '' at 'globalSecondaryIndexUpdates.1.member.create.indexName' "
                + "failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+");

        assertIndexNameRejected("UpdateTable", """
                {
                    "TableName": "NoSuchIndexNameTable",
                    "GlobalSecondaryIndexUpdates": [
                        {"Update": {"IndexName": "bad name!", "OnDemandThroughput": {"MaxReadRequestUnits": 10}}}
                    ]
                }
                """, "1 validation error detected: Value 'bad name!' at 'globalSecondaryIndexUpdates.1.member.update.indexName' "
                + "failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+");

        String longName = "x".repeat(256);
        assertIndexNameRejected("UpdateTable", """
                {
                    "TableName": "NoSuchIndexNameTable",
                    "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": "%s"}}]
                }
                """.formatted(longName), "1 validation error detected: Value '" + longName
                + "' at 'globalSecondaryIndexUpdates.1.member.delete.indexName' "
                + "failed to satisfy constraint: Member must have length less than or equal to 255");
    }

    private void assertIndexNameRejected(String action, String body, String message) {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810." + action)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(message));
    }

    @Test
    void aNonStringMemberFailsToDeserialize() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NonStringBillingModeTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": 5
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo("NUMBER_VALUE cannot be converted to String"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NoSuchNonStringTable",
                    "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": true}}]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo("TRUE_VALUE cannot be converted to String"));
    }

    @Test
    void createTableWithGsiAndLsi() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "IndexTable",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"},
                        {"AttributeName": "gsiPk", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexes": [
                        {
                            "IndexName": "gsi-1",
                            "KeySchema": [
                                {"AttributeName": "gsiPk", "KeyType": "HASH"},
                                {"AttributeName": "sk", "KeyType": "RANGE"}
                            ],
                            "Projection": {"ProjectionType": "ALL"}
                        }
                    ],
                    "LocalSecondaryIndexes": [
                        {
                            "IndexName": "lsi-1",
                            "KeySchema": [
                                {"AttributeName": "pk", "KeyType": "HASH"},
                                {"AttributeName": "gsiPk", "KeyType": "RANGE"}
                            ],
                            "Projection": {"ProjectionType": "KEYS_ONLY"}
                        }
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.GlobalSecondaryIndexes.size()", equalTo(1))
            .body("TableDescription.GlobalSecondaryIndexes[0].IndexName", equalTo("gsi-1"))
            .body("TableDescription.LocalSecondaryIndexes.size()", equalTo(1))
            .body("TableDescription.LocalSecondaryIndexes[0].IndexName", equalTo("lsi-1"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "IndexTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(3)
    void describeTable() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "TestTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.TableName", equalTo("TestTable"))
            .body("Table.TableArn", containsString("TestTable"));
    }

    @Test
    @Order(4)
    void listTables() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableNames", hasItem("TestTable"));
    }

    @Test
    void describeLimitsReportsTheDefaultQuotas() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeLimits")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AccountMaxReadCapacityUnits", equalTo(80000))
            .body("AccountMaxWriteCapacityUnits", equalTo(80000))
            .body("TableMaxReadCapacityUnits", equalTo(40000))
            .body("TableMaxWriteCapacityUnits", equalTo(40000));
    }

    @Test
    void updateTableRefusesIndexCapacityAboveThePerIndexMaximum() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "QuotaTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "g", "AttributeType": "S"}
                    ],
                    "ProvisionedThroughput": {"ReadCapacityUnits": 1, "WriteCapacityUnits": 1},
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "gsi1",
                        "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                        "Projection": {"ProjectionType": "KEYS_ONLY"},
                        "ProvisionedThroughput": {"ReadCapacityUnits": 1, "WriteCapacityUnits": 1}
                    }]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "QuotaTable",
                    "GlobalSecondaryIndexUpdates": [{"Update": {
                        "IndexName": "gsi1",
                        "ProvisionedThroughput": {"ReadCapacityUnits": 40001, "WriteCapacityUnits": 1}
                    }}]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("LimitExceededException"))
            .body("message", equalTo("The requested ReadCapacityUnits for index gsi1, 40001, is above the per index "
                    + "maximum for the account in us-east-1. Per table maximum: 40000. Refer to the Amazon DynamoDB "
                    + "Developer Guide for current limits and how to request higher limits."));
    }

    @Test
    void describeEndpointsNamesFloci() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeEndpoints")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Endpoints.Address", contains("localhost:4566"))
            .body("Endpoints.CachePeriodInMinutes", contains(1440));
    }

    @Test
    @Order(5)
    void putItem() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Item": {
                        "pk": {"S": "user-1"},
                        "sk": {"S": "profile"},
                        "name": {"S": "Alice"},
                        "age": {"N": "30"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(6)
    void putMoreItems() {
        String[] items = {
            """
                {"TableName":"TestTable","Item":{"pk":{"S":"user-1"},"sk":{"S":"order-001"},"total":{"N":"99.99"}}}
            """,
            """
                {"TableName":"TestTable","Item":{"pk":{"S":"user-1"},"sk":{"S":"order-002"},"total":{"N":"49.50"}}}
            """,
            """
                {"TableName":"TestTable","Item":{"pk":{"S":"user-2"},"sk":{"S":"profile"},"name":{"S":"Bob"}}}
            """
        };
        for (String item : items) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body(item)
            .when()
                .post("/")
            .then()
                .statusCode(200);
        }
    }

    @Test
    @Order(7)
    void getItem() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Key": {
                        "pk": {"S": "user-1"},
                        "sk": {"S": "profile"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.name.S", equalTo("Alice"))
            .body("Item.age.N", equalTo("30"));
    }

    @Test
    @Order(8)
    void getItemNotFound() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Key": {
                        "pk": {"S": "nonexistent"},
                        "sk": {"S": "x"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item", nullValue());
    }

    @Test
    @Order(9)
    void query() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(3))
            .body("Items.size()", equalTo(3));
    }

    @Test
    @Order(10)
    void queryWithSelectSpecificAttributesAndAttributesToGet() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditions": {
                        "pk": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "user-1"}]}
                    },
                    "Select": "SPECIFIC_ATTRIBUTES",
                    "AttributesToGet": ["pk", "sk"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(3))
            .body("Items[0].size()", equalTo(2))
            .body("Items[0].pk.S", equalTo("user-1"))
            .body("Items[0].sk.S", equalTo("order-001"))
            .body("Items[0].name", nullValue())
            .body("Items[0].age", nullValue())
            .body("Items[0].total", nullValue())
            .body("Items[1].size()", equalTo(2))
            .body("Items[1].pk.S", equalTo("user-1"))
            .body("Items[1].sk.S", equalTo("order-002"))
            .body("Items[1].total", nullValue())
            .body("Items[2].size()", equalTo(2))
            .body("Items[2].pk.S", equalTo("user-1"))
            .body("Items[2].sk.S", equalTo("profile"))
            .body("Items[2].name", nullValue())
            .body("Items[2].age", nullValue());
    }

    @Test
    @Order(10)
    void queryWithSelectSpecificAttributesAndProjectionExpression() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"}
                    },
                    "Select": "SPECIFIC_ATTRIBUTES",
                    "ProjectionExpression": "pk, sk"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(3))
            .body("Items[0].size()", equalTo(2))
            .body("Items[0].pk.S", equalTo("user-1"))
            .body("Items[0].sk.S", equalTo("order-001"))
            .body("Items[0].name", nullValue())
            .body("Items[0].age", nullValue())
            .body("Items[0].total", nullValue());
    }

    // Checked against real DynamoDB (us-east-1, 2026-09-07). A reversed BETWEEN in a
    // ConditionExpression is a 400 ValidationException, not a ConditionalCheckFailedException,
    // and AWS wraps the ConditionExpression form in its validation-error envelope.
    @Test
    @Order(10)
    void putItemWithReversedBetweenBoundsReturnsValidationException() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Item": {"pk": {"S": "between-1"}, "sk": {"S": "a"}},
                    "ConditionExpression": "#n BETWEEN :hi AND :lo",
                    "ExpressionAttributeNames": {"#n": "n"},
                    "ExpressionAttributeValues": {":hi": {"N": "10"}, ":lo": {"N": "1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: "
                    + "The BETWEEN operator requires upper bound to be greater than or equal to lower "
                    + "bound; lower bound operand: AttributeValue: {N:10}, upper bound operand: "
                    + "AttributeValue: {N:1}"));
    }

    @Test
    @Order(10)
    void queryWithSelectSpecificAttributesRequiresProjectionParameters() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"}
                    },
                    "Select": "SPECIFIC_ATTRIBUTES"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Must specify the AttributesToGet or "
                    + "ProjectionExpression when choosing to get SPECIFIC_ATTRIBUTES"));
    }

    @Test
    @Order(10)
    void scanWithSelectSpecificAttributesRequiresProjectionParameters() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Select": "SPECIFIC_ATTRIBUTES"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Must specify the AttributesToGet or "
                    + "ProjectionExpression when choosing to get SPECIFIC_ATTRIBUTES"));
    }

    @Test
    @Order(10)
    void queryWithProjectionExpressionAndAttributesToGetFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"}
                    },
                    "Select": "SPECIFIC_ATTRIBUTES",
                    "ProjectionExpression": "pk, sk",
                    "AttributesToGet": ["pk", "sk"]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Can not use both expression and non-expression parameters in the same request: "
                    + "Non-expression parameters: {AttributesToGet} "
                    + "Expression parameters: {ProjectionExpression, KeyConditionExpression}"));
    }

    @Test
    @Order(10)
    void batchGetItemWithEmptyRequestItemsFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.BatchGetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"RequestItems": {}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value at 'RequestItems' failed to satisfy "
                    + "constraint: Member must have length greater than or equal to 1"));
    }

    @Test
    @Order(10)
    void batchWriteItemWithEmptyRequestItemsFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.BatchWriteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"RequestItems": {}}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("The requestItems parameter is required for BatchWriteItem"));
    }

    @Test
    @Order(10)
    void deleteItemWithExpectedAndConditionExpressionFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Key": {"pk": {"S": "user-1"}, "sk": {"S": "profile"}},
                    "Expected": {"pk": {"Exists": false}},
                    "ConditionExpression": "attribute_not_exists(pk)"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Can not use both expression and non-expression parameters in the same request: "
                    + "Non-expression parameters: {Expected} Expression parameters: {ConditionExpression}"));
    }

    @Test
    @Order(10)
    void batchGetItemWithProjectionExpressionAndAttributesToGetFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.BatchGetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "RequestItems": {
                        "TestTable": {
                            "Keys": [{"pk": {"S": "user-1"}, "sk": {"S": "profile"}}],
                            "ProjectionExpression": "pk",
                            "AttributesToGet": ["pk"]
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Can not use both expression and non-expression parameters in the same request: "
                    + "Non-expression parameters: {AttributesToGet} Expression parameters: {ProjectionExpression}"));
    }

    @Test
    @Order(10)
    void batchGetItemMixingProjectionStylesAcrossTablesFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "BatchGetMixTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.BatchGetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "RequestItems": {
                        "TestTable": {
                            "Keys": [{"pk": {"S": "user-1"}, "sk": {"S": "profile"}}],
                            "ProjectionExpression": "pk"
                        },
                        "BatchGetMixTable": {
                            "Keys": [{"pk": {"S": "user-1"}}],
                            "AttributesToGet": ["pk"]
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Can not use both expression and non-expression parameters in the same request: "
                    + "Non-expression parameters: {AttributesToGet} Expression parameters: {ProjectionExpression}"));
    }

    @Test
    @Order(10)
    void queryWithQueryFilterAndKeyConditionExpressionFails() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"}
                    },
                    "QueryFilter": {
                        "name": {
                            "ComparisonOperator": "EQ",
                            "AttributeValueList": [{"S": "Alice"}]
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Can not use both expression and non-expression parameters in the same request: "
                    + "Non-expression parameters: {QueryFilter} Expression parameters: {KeyConditionExpression}"));
    }

    @Test
    @Order(10)
    void queryWithBeginsWith() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk AND begins_with(sk, :prefix)",
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"},
                        ":prefix": {"S": "order"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(2));
    }

    @Test
    @Order(11)
    void queryWithBetweenOnSortKey() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk AND sk BETWEEN :from AND :to",
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"},
                        ":from": {"S": "order-001"},
                        ":to": {"S": "order-002"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(2))
            .body("Items[0].sk.S", equalTo("order-001"))
            .body("Items[1].sk.S", equalTo("order-002"));
    }

    @Test
    @Order(12)
    void queryWithScanIndexForwardFalse() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk AND begins_with(sk, :prefix)",
                    "ScanIndexForward": false,
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"},
                        ":prefix": {"S": "order"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(2))
            .body("Items[0].sk.S", equalTo("order-002"))
            .body("Items[1].sk.S", equalTo("order-001"));
    }

    @Test
    @Order(13)
    void queryWithFilterExpression() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk",
                    "FilterExpression": "#total >= :min",
                    "ExpressionAttributeNames": {"#total": "total"},
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"},
                        ":min": {"N": "50"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("ScannedCount", equalTo(3))
            .body("Items[0].sk.S", equalTo("order-001"));
    }

    @Test
    @Order(14)
    void queryWithFilterExpressionAndLimitReturnsLastEvaluatedKey() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "KeyConditionExpression": "pk = :pk",
                    "FilterExpression": "#total >= :min",
                    "ExpressionAttributeNames": {"#total": "total"},
                    "Limit": 2,
                    "ExpressionAttributeValues": {
                        ":pk": {"S": "user-1"},
                        ":min": {"N": "50"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("ScannedCount", equalTo(2))
            .body("Items[0].sk.S", equalTo("order-001"))
            .body("LastEvaluatedKey.pk.S", equalTo("user-1"))
            .body("LastEvaluatedKey.sk.S", equalTo("order-002"));
    }

    @Test
    @Order(15)
    void scan() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "TestTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(4))
            .body("Items.size()", equalTo(4));
    }

    @Test
    @Order(16)
    void scanWithScanFilter() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "ScanFilter": {
                        "name": {
                            "AttributeValueList": [{"S": "Alice"}],
                            "ComparisonOperator": "EQ"
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("Items[0].name.S", equalTo("Alice"));
    }

    @Test
    @Order(17)
    void scanWithScanFilterGE() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "ScanFilter": {
                        "age": {
                            "AttributeValueList": [{"N": "30"}],
                            "ComparisonOperator": "GE"
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(1))
            .body("Items[0].name.S", equalTo("Alice"));
    }

    @Test
    @Order(18)
    void deleteItem() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Key": {
                        "pk": {"S": "user-2"},
                        "sk": {"S": "profile"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify it's gone
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Key": {
                        "pk": {"S": "user-2"},
                        "sk": {"S": "profile"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item", nullValue());
    }

    // --- UpdateTable GSI tests (separate table to avoid key schema conflicts) ---

    @Test
    @Order(19)
    void createTableForGsiTests() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "GsiTestTable",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableName", equalTo("GsiTestTable"))
            .body("TableDescription.GlobalSecondaryIndexes", nullValue());
    }

    @Test
    @Order(20)
    void updateTableAddGsi() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "GsiTestTable",
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "gsiPk", "AttributeType": "S"},
                        {"AttributeName": "gsiSk", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexUpdates": [
                        {
                            "Create": {
                                "IndexName": "TestGsi",
                                "KeySchema": [
                                    {"AttributeName": "gsiPk", "KeyType": "HASH"},
                                    {"AttributeName": "gsiSk", "KeyType": "RANGE"}
                                ],
                                "Projection": {"ProjectionType": "ALL"}
                            }
                        }
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.GlobalSecondaryIndexes.size()", equalTo(1))
            .body("TableDescription.GlobalSecondaryIndexes[0].IndexName", equalTo("TestGsi"))
            .body("TableDescription.GlobalSecondaryIndexes[0].IndexStatus", equalTo("ACTIVE"))
            .body("TableDescription.GlobalSecondaryIndexes[0].KeySchema.size()", equalTo(2))
            .body("TableDescription.GlobalSecondaryIndexes[0].Projection.ProjectionType", equalTo("ALL"));
    }

    @Test
    @Order(21)
    void describeTableReturnsGsi() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "GsiTestTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.GlobalSecondaryIndexes.size()", equalTo(1))
            .body("Table.GlobalSecondaryIndexes[0].IndexName", equalTo("TestGsi"))
            .body("Table.GlobalSecondaryIndexes[0].IndexStatus", equalTo("ACTIVE"))
            .body("Table.GlobalSecondaryIndexes[0].Projection.ProjectionType", equalTo("ALL"))
            .body("Table.GlobalSecondaryIndexes[0].IndexArn", containsString("/index/TestGsi"))
            .body("Table.GlobalSecondaryIndexes[0].ProvisionedThroughput", notNullValue())
            .body("Table.GlobalSecondaryIndexes[0].ProvisionedThroughput.ReadCapacityUnits", equalTo(0))
            .body("Table.GlobalSecondaryIndexes[0].ProvisionedThroughput.WriteCapacityUnits", equalTo(0))
            .body("Table.GlobalSecondaryIndexes[0].ProvisionedThroughput.NumberOfDecreasesToday", equalTo(0))
            .body("Table.GlobalSecondaryIndexes[0].IndexSizeBytes", equalTo(0))
            .body("Table.GlobalSecondaryIndexes[0].ItemCount", equalTo(0))
            .body("Table.AttributeDefinitions.size()", equalTo(3));
    }

    @Test
    @Order(22)
    void updateTableAddGsiWithKeysOnlyProjection() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "GsiTestTable",
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "gsiPk", "AttributeType": "S"},
                        {"AttributeName": "gsiSk", "AttributeType": "S"},
                        {"AttributeName": "owner", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexUpdates": [
                        {
                            "Create": {
                                "IndexName": "OwnerIndex",
                                "KeySchema": [
                                    {"AttributeName": "owner", "KeyType": "HASH"},
                                    {"AttributeName": "pk", "KeyType": "RANGE"}
                                ],
                                "Projection": {"ProjectionType": "KEYS_ONLY"}
                            }
                        }
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.GlobalSecondaryIndexes.size()", equalTo(2))
            .body("TableDescription.GlobalSecondaryIndexes.find { it.IndexName == 'OwnerIndex' }.IndexStatus", equalTo("ACTIVE"))
            .body("TableDescription.GlobalSecondaryIndexes.find { it.IndexName == 'OwnerIndex' }.Projection.ProjectionType", equalTo("KEYS_ONLY"));
    }
    

    @Test
    @Order(23)
    void updateTableAddGsiWithIncludeProjection() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "GsiTestTable",
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "gsiPk", "AttributeType": "S"},
                        {"AttributeName": "gsiSk", "AttributeType": "S"},
                        {"AttributeName": "owner", "AttributeType": "S"}
                    ],
                    "GlobalSecondaryIndexUpdates": [
                        {
                            "Create": {
                                "IndexName": "OwnerIndexProj",
                                "KeySchema": [
                                    {"AttributeName": "owner", "KeyType": "HASH"},
                                    {"AttributeName": "pk", "KeyType": "RANGE"}
                                ],
                                "Projection": {"ProjectionType": "INCLUDE", "NonKeyAttributes":["TestAttr"]}
                            }
                        }
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.GlobalSecondaryIndexes.size()", equalTo(3))
            .body("TableDescription.GlobalSecondaryIndexes.find { it.IndexName == 'OwnerIndexProj' }.IndexStatus", equalTo("ACTIVE"))
            .body("TableDescription.GlobalSecondaryIndexes.find { it.IndexName == 'OwnerIndexProj' }.Projection.ProjectionType", equalTo("INCLUDE"))
            .body("TableDescription.GlobalSecondaryIndexes.find { it.IndexName == 'OwnerIndexProj' }.Projection.NonKeyAttributes.size()", equalTo(1))
            .body("TableDescription.GlobalSecondaryIndexes.find { it.IndexName == 'OwnerIndexProj' }.Projection.NonKeyAttributes[0]", equalTo("TestAttr"));
    }


    @Test
    @Order(24)
    void updateTableDeleteGsi() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "GsiTestTable",
                    "GlobalSecondaryIndexUpdates": [
                        {
                            "Delete": {
                                "IndexName": "TestGsi"
                            }
                        }
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.GlobalSecondaryIndexes.size()", equalTo(2))
            .body("TableDescription.GlobalSecondaryIndexes[0].IndexName", equalTo("OwnerIndex"))
            .body("TableDescription.GlobalSecondaryIndexes[1].IndexName", equalTo("OwnerIndexProj"));
    }

    @Test
    @Order(25)
    void updateTableDeleteAllGsis() {
        // AWS deletes at most one GSI per UpdateTable request (#4572), so the two go one at a time.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "GsiTestTable",
                    "GlobalSecondaryIndexUpdates": [
                        {
                            "Delete": {
                                "IndexName": "OwnerIndex"
                            }
                        }
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.GlobalSecondaryIndexes.size()", equalTo(1));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "GsiTestTable",
                    "GlobalSecondaryIndexUpdates": [
                        {
                            "Delete": {
                                "IndexName": "OwnerIndexProj"
                            }
                        }
                    ]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.GlobalSecondaryIndexes", nullValue());
    }

    @Test
    @Order(26)
    void describeTableAfterAllGsisDeletion() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "GsiTestTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.GlobalSecondaryIndexes", nullValue());
    }

    @Test
    @Order(26)
    void deleteTableAnswersWithoutTheSchemaOrIndexes() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteStatusTestTable",
                    "BillingMode": "PAY_PER_REQUEST",
                    "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}, {"AttributeName": "sk", "KeyType": "RANGE"}],
                    "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"},
                                             {"AttributeName": "sk", "AttributeType": "S"},
                                             {"AttributeName": "g", "AttributeType": "S"}],
                    "GlobalSecondaryIndexes": [{"IndexName": "gsi1", "KeySchema": [{"AttributeName": "g", "KeyType": "HASH"}],
                                                "Projection": {"ProjectionType": "ALL"}}],
                    "LocalSecondaryIndexes": [{"IndexName": "lsi1",
                                               "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"},
                                                             {"AttributeName": "g", "KeyType": "RANGE"}],
                                               "Projection": {"ProjectionType": "ALL"}}],
                    "VectorIndexes": [{"IndexName": "vec1", "VectorAttribute": {"AttributeName": "emb"},
                                       "Projection": {"ProjectionType": "ALL"}, "Dimensions": 3,
                                       "DistanceFunction": "COSINE"}],
                    "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "KEYS_ONLY"}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableStatus", equalTo("ACTIVE"))
            .body("TableDescription.VectorIndexes.size()", equalTo(1));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "DeleteStatusTestTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableStatus", equalTo("DELETING"))
            .body("TableDescription.TableName", equalTo("DeleteStatusTestTable"))
            .body("TableDescription.TableId", notNullValue())
            .body("TableDescription.BillingModeSummary.BillingMode", equalTo("PAY_PER_REQUEST"))
            .body("TableDescription.StreamSpecification.StreamViewType", equalTo("KEYS_ONLY"))
            .body("TableDescription.LatestStreamArn", notNullValue())
            .body("TableDescription", not(hasKey("KeySchema")))
            .body("TableDescription", not(hasKey("AttributeDefinitions")))
            .body("TableDescription", not(hasKey("CreationDateTime")))
            .body("TableDescription", not(hasKey("WarmThroughput")))
            .body("TableDescription", not(hasKey("GlobalSecondaryIndexes")))
            .body("TableDescription", not(hasKey("LocalSecondaryIndexes")))
            .body("TableDescription", not(hasKey("VectorIndexes")));
    }

    @Test
    @Order(26)
    void transactWriteItemsRejectsRedundantConditionParentheses() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Put": {
                            "TableName": "TestTable",
                            "Item": {"pk": {"S": "transaction-parens"}, "sk": {"S": "row"}},
                            "ConditionExpression": "((attribute_not_exists(pk)))"
                        }
                    }]
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo(
                    "Invalid ConditionExpression: The expression has redundant parentheses;"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "TestTable",
                    "Key": {"pk": {"S": "transaction-parens"}, "sk": {"S": "row"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item", nullValue());
    }

    // --- Cleanup ---

    @Test
    @Order(27)
    void deleteTable() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "TestTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TableDescription.TableStatus", equalTo("DELETING"));

        // Verify it's gone
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "TestTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    // --- ConsumedCapacity tests ---
    // These use a dedicated table to avoid ordering dependencies.

    @Test
    void getItem_withReturnConsumedCapacityTotal_returnsCapacity() {
        // Create a dedicated table
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "CapacityTest",
                    "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}
                }
                """)
        .when().post("/").then().statusCode(200);

        // Put an item
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "CapacityTest", "Item": {"id": {"S": "a"}, "val": {"S": "hello"}}}
                """)
        .when().post("/").then().statusCode(200);

        // GetItem with TOTAL
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "CapacityTest",
                    "Key": {"id": {"S": "a"}},
                    "ReturnConsumedCapacity": "TOTAL"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.val.S", equalTo("hello"))
            .body("ConsumedCapacity.TableName", equalTo("CapacityTest"))
            .body("ConsumedCapacity.CapacityUnits", notNullValue());
    }

    @Test
    void getItem_withoutReturnConsumedCapacity_omitsCapacity() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "CapacityTest",
                    "Key": {"id": {"S": "a"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConsumedCapacity", nullValue());
    }

    @Test
    void putItem_withReturnConsumedCapacityTotal_returnsCapacity() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "CapacityTest",
                    "Item": {"id": {"S": "b"}, "val": {"S": "world"}},
                    "ReturnConsumedCapacity": "TOTAL"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConsumedCapacity.TableName", equalTo("CapacityTest"))
            .body("ConsumedCapacity.CapacityUnits", notNullValue());
    }

    @Test
    void query_withReturnConsumedCapacityIndexes_returnsTableBreakdown() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "CapacityTest",
                    "KeyConditionExpression": "id = :id",
                    "ExpressionAttributeValues": {":id": {"S": "a"}},
                    "ReturnConsumedCapacity": "INDEXES"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ConsumedCapacity.TableName", equalTo("CapacityTest"))
            .body("ConsumedCapacity.CapacityUnits", notNullValue())
            .body("ConsumedCapacity.Table.CapacityUnits", notNullValue());
    }

    @Test
    @Order(28)
    void updateItemListAppend() {
        // Create a table for this test
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ListAppendTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Put item with initial list
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ListAppendTable",
                    "Item": {"pk": {"S": "k1"}, "items": {"L": [{"S": "a"}]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Append to list
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ListAppendTable",
                    "Key": {"pk": {"S": "k1"}},
                    "UpdateExpression": "SET #i = list_append(#i, :val)",
                    "ExpressionAttributeNames": {"#i": "items"},
                    "ExpressionAttributeValues": {":val": {"L": [{"S": "b"}]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify both elements present
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ListAppendTable",
                    "Key": {"pk": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.items.L.size()", equalTo(2))
            .body("Item.items.L[0].S", equalTo("a"))
            .body("Item.items.L[1].S", equalTo("b"));

        // Cleanup
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ListAppendTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateItemListAppendAgainstNullAttributeReturnsValidationException() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NullListAppendTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NullListAppendTable",
                    "Item": {"pk": {"S": "row-1"}, "Tags": {"NULL": true}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NullListAppendTable",
                    "Key": {"pk": {"S": "row-1"}},
                    "UpdateExpression": "SET #t = list_append(#t, :new)",
                    "ExpressionAttributeNames": {"#t": "Tags"},
                    "ExpressionAttributeValues": {":new": {"L": [{"S": "tag-a"}]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "NullListAppendTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateItemListAppendAgainstMissingAttributeReturnsValidationException() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "MissingListAppendTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "MissingListAppendTable",
                    "Item": {"pk": {"S": "row-1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "MissingListAppendTable",
                    "Key": {"pk": {"S": "row-1"}},
                    "UpdateExpression": "SET #t = list_append(#t, :new)",
                    "ExpressionAttributeNames": {"#t": "Tags"},
                    "ExpressionAttributeValues": {":new": {"L": [{"S": "tag-a"}]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "MissingListAppendTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(29)
    void deleteElementsFromStringSet() {
        // Create table
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteSetTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Put item with a String Set
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteSetTable",
                    "Item": {"pk": {"S": "k1"}, "tags": {"SS": ["a", "b", "c"]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // DELETE "a" from the set
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteSetTable",
                    "Key": {"pk": {"S": "k1"}},
                    "UpdateExpression": "DELETE tags :val",
                    "ExpressionAttributeValues": {":val": {"SS": ["a"]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify "a" was removed, "b" and "c" remain
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteSetTable",
                    "Key": {"pk": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.tags.SS.size()", equalTo(2))
            .body("Item.tags.SS", hasItems("b", "c"))
            .body("Item.tags.SS", not(hasItem("a")));

        // DELETE remaining elements to verify attribute removal on empty set
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteSetTable",
                    "Key": {"pk": {"S": "k1"}},
                    "UpdateExpression": "DELETE tags :val",
                    "ExpressionAttributeValues": {":val": {"SS": ["b", "c"]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify attribute is removed entirely (DynamoDB doesn't allow empty sets)
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteSetTable",
                    "Key": {"pk": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.tags", nullValue());

        // Cleanup
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "DeleteSetTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(30)
    void deleteFromSetWithAddInSameExpressionIsRefused() {
        // Create table
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteAddComboTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Put item with a String Set
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteAddComboTable",
                    "Item": {"pk": {"S": "k1"}, "tags": {"SS": ["a", "b"]}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // ADD and DELETE on the same set overlap, so DynamoDB refuses the whole update
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteAddComboTable",
                    "Key": {"pk": {"S": "k1"}},
                    "UpdateExpression": "ADD tags :toAdd DELETE tags :toRemove",
                    "ExpressionAttributeValues": {
                        ":toAdd": {"SS": ["c"]},
                        ":toRemove": {"SS": ["a"]}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid UpdateExpression: "
                    + "Two document paths overlap with each other; "
                    + "must remove or rewrite one of these paths; path one: [tags], path two: [tags]"));

        // The set is unchanged
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "DeleteAddComboTable",
                    "Key": {"pk": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.tags.SS.size()", equalTo(2))
            .body("Item.tags.SS", hasItems("a", "b"));

        // Cleanup
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "DeleteAddComboTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateItemConditionalCheckFailedNoReturnValues() {
        // Create a table for this test
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ConditionCheckTable1",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    
    given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ConditionCheckTable1",
                    "Item": {"pk": {"S": "k1"}, "testAttr": {"S": "abc"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ConditionCheckTable1",
                    "Key": {"pk": {"S": "k1"}},
                    "UpdateExpression": "SET testAttr = :val",
                    "ExpressionAttributeValues": {":val": {"S": "123"}},
                    "ConditionExpression": "attribute_exists(nonExistent)"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"))
            .body("message", equalTo("The conditional request failed"))
            .body("Item", is(nullValue()));

        // Cleanup
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ConditionCheckTable1"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    

    @Test
    void updateItemConditionalCheckFailedAllOldReturnValues() {
                // Create a table for this test
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ConditionCheckTable2",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ConditionCheckTable2",
                    "Item": {"pk": {"S": "k1"}, "testAttr": {"S": "abc"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ConditionCheckTable2",
                    "Key": {"pk": {"S": "k1"}},
                    "UpdateExpression": "SET testAttr = :val",
                    "ExpressionAttributeValues": {":val": {"S": "123"}},
                    "ConditionExpression": "attribute_exists(nonExistent)",
                    "ReturnValuesOnConditionCheckFailure" : "ALL_OLD"
                }
                """)
        .when()
            .post("/")
        .then()
            .body("__type", equalTo("ConditionalCheckFailedException"))
            .body("message", equalTo("The conditional request failed"))
            .body("Item.testAttr.S", equalTo("abc"));

        // Cleanup
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ConditionCheckTable2"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateItemLegacyExpectedAttributeMissing() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable1",
                    "KeySchema": [
                        {"AttributeName": "PK", "KeyType": "HASH"},
                        {"AttributeName": "SK", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "PK", "AttributeType": "S"},
                        {"AttributeName": "SK", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // UpdateItem with Expected on a non-existent item → ConditionalCheckFailedException
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable1",
                    "Key": {"PK": {"S": "k1"}, "SK": {"S": "s1"}},
                    "Expected": {"MEM_NO": {"ComparisonOperator": "EQ", "Value": {"N": "1"}}},
                    "AttributeUpdates": {
                        "SESSION_DATA": {"Action": "PUT", "Value": {"S": "{}"}},
                        "VERSION":      {"Action": "ADD", "Value": {"N": "1"}}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"))
            .body("message", equalTo("The conditional request failed"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable1"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateItemLegacyExpectedValueMismatch() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable2",
                    "KeySchema": [
                        {"AttributeName": "PK", "KeyType": "HASH"},
                        {"AttributeName": "SK", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "PK", "AttributeType": "S"},
                        {"AttributeName": "SK", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Put an item with MEM_NO = 2
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable2",
                    "Item": {"PK": {"S": "k2"}, "SK": {"S": "s1"}, "MEM_NO": {"N": "2"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // UpdateItem expecting MEM_NO == 1, but actual is 2 → ConditionalCheckFailedException
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable2",
                    "Key": {"PK": {"S": "k2"}, "SK": {"S": "s1"}},
                    "Expected": {"MEM_NO": {"ComparisonOperator": "EQ", "Value": {"N": "1"}}},
                    "AttributeUpdates": {
                        "SESSION_DATA": {"Action": "PUT", "Value": {"S": "{}"}},
                        "VERSION":      {"Action": "ADD", "Value": {"N": "1"}}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"))
            .body("message", equalTo("The conditional request failed"));

        // Item must be unmodified
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable2",
                    "Key": {"PK": {"S": "k2"}, "SK": {"S": "s1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.MEM_NO.N", equalTo("2"))
            .body("Item.SESSION_DATA", is(nullValue()));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable2"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateItemLegacyExpectedMatchSucceeds() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable3",
                    "KeySchema": [
                        {"AttributeName": "PK", "KeyType": "HASH"},
                        {"AttributeName": "SK", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "PK", "AttributeType": "S"},
                        {"AttributeName": "SK", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable3",
                    "Item": {"PK": {"S": "k3"}, "SK": {"S": "s1"}, "MEM_NO": {"N": "1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // UpdateItem with Expected MEM_NO == 1 (matches) → success
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable3",
                    "Key": {"PK": {"S": "k3"}, "SK": {"S": "s1"}},
                    "Expected": {"MEM_NO": {"ComparisonOperator": "EQ", "Value": {"N": "1"}}},
                    "AttributeUpdates": {
                        "SESSION_DATA": {"Action": "PUT", "Value": {"S": "{}"}}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify the update was applied
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable3",
                    "Key": {"PK": {"S": "k3"}, "SK": {"S": "s1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.SESSION_DATA.S", equalTo("{}"))
            .body("Item.MEM_NO.N", equalTo("1"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable3"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateItemLegacyExpectedExistsTrueComparesValue() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable4",
                    "KeySchema": [{"AttributeName": "PK", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "PK", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable4",
                    "Item": {"PK": {"S": "k1"}, "VERSION": {"N": "5"}, "SESSION_DATA": {"S": "{}"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // A current expectation (stored VERSION == 5) is honoured → the write lands.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable4",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": true, "Value": {"N": "5"}}},
                    "AttributeUpdates": {"VERSION": {"Action": "PUT", "Value": {"N": "6"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // A stale expectation (still claiming VERSION == 5, stored is 6) must be rejected.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable4",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": true, "Value": {"N": "5"}}},
                    "AttributeUpdates": {"SESSION_DATA": {"Action": "DELETE"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // The stale write must not have taken effect.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable4",
                    "Key": {"PK": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.VERSION.N", equalTo("6"))
            .body("Item.SESSION_DATA.S", equalTo("{}"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable4"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void putAndDeleteItemLegacyExpectedExistsTrueComparesValue() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable5",
                    "KeySchema": [{"AttributeName": "PK", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "PK", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable5",
                    "Item": {"PK": {"S": "k1"}, "VERSION": {"N": "5"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // PutItem with a stale expectation → rejected.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable5",
                    "Item": {"PK": {"S": "k1"}, "VERSION": {"N": "6"}},
                    "Expected": {"VERSION": {"Exists": true, "Value": {"N": "4"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // DeleteItem with a stale expectation → rejected.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable5",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": true, "Value": {"N": "4"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // Neither write took effect.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable5",
                    "Key": {"PK": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.VERSION.N", equalTo("5"));

        // DeleteItem with a matching expectation → succeeds.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable5",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": true, "Value": {"N": "5"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable5"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void legacyExpectedExistsFalseAndConditionalOperator() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable6",
                    "KeySchema": [{"AttributeName": "PK", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "PK", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable6",
                    "Item": {"PK": {"S": "k1"}, "VERSION": {"N": "5"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Exists:false on a present attribute → rejected.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable6",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": false}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // Exists:false on an absent attribute → accepted.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable6",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"NOTE": {"Exists": false}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // AND (the default) requires every entry to hold — the second one does not.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable6",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {
                        "VERSION": {"Exists": true, "Value": {"N": "5"}},
                        "NOTE":    {"Exists": true, "Value": {"S": "other"}}
                    },
                    "AttributeUpdates": {"VERSION": {"Action": "PUT", "Value": {"N": "9"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // OR only requires one entry to hold.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable6",
                    "Key": {"PK": {"S": "k1"}},
                    "ConditionalOperator": "OR",
                    "Expected": {
                        "VERSION": {"Exists": true, "Value": {"N": "5"}},
                        "NOTE":    {"Exists": true, "Value": {"S": "other"}}
                    },
                    "AttributeUpdates": {"VERSION": {"Action": "PUT", "Value": {"N": "9"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable6"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void legacyExpectedComparesCollectionValues() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "KeySchema": [{"AttributeName": "PK", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "PK", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Item": {
                        "PK": {"S": "k1"},
                        "TAGS": {"SS": ["alpha", "beta"]},
                        "ITEMS": {"L": [{"N": "1"}, {"S": "two"}]},
                        "SCORES": {"NS": ["1", "2.5"]}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // A string set that differs from the stored one must not satisfy the condition.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"TAGS": {"Exists": true, "Value": {"SS": ["alpha", "gamma"]}}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // A list that differs from the stored one must not satisfy the condition.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"ITEMS": {"Exists": true, "Value": {"L": [{"N": "1"}, {"S": "three"}]}}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // A number set with different members must not satisfy the condition.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"SCORES": {"Exists": true, "Value": {"NS": ["1", "3.5"]}}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // Number set members compare numerically, so trailing zeros still match.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"SCORES": {"Exists": true, "Value": {"NS": ["1.0", "2.50"]}}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "numeric"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // NE is the inverse: a set that differs from the stored one satisfies the condition.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {
                        "TAGS": {
                            "ComparisonOperator": "NE",
                            "AttributeValueList": [{"SS": ["alpha", "gamma"]}]
                        }
                    },
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "differs"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // ...and a set equal to the stored one does not.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {
                        "TAGS": {
                            "ComparisonOperator": "NE",
                            "AttributeValueList": [{"SS": ["beta", "alpha"]}]
                        }
                    },
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // Set equality is order-independent, so the same members in another order matches.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"TAGS": {"Exists": true, "Value": {"SS": ["beta", "alpha"]}}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "matched"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable8",
                    "Key": {"PK": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.NOTE.S", equalTo("matched"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable8"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void legacyExpectedComparisonIsTypeStrict() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable9",
                    "KeySchema": [{"AttributeName": "PK", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "PK", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable9",
                    "Item": {"PK": {"S": "k1"}, "COUNT": {"N": "5"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // A string "5" is a different attribute value than the number 5, so EQ must not match.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable9",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"COUNT": {"Exists": true, "Value": {"S": "5"}}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ConditionalCheckFailedException"));

        // ...and NE, being the inverse, must be satisfied by the type mismatch.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable9",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {
                        "COUNT": {
                            "ComparisonOperator": "NE",
                            "AttributeValueList": [{"S": "5"}]
                        }
                    },
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "type-strict"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable9",
                    "Key": {"PK": {"S": "k1"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.NOTE.S", equalTo("type-strict"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable9"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void legacyExpectedRejectsInvalidExistsCombinations() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable7",
                    "KeySchema": [{"AttributeName": "PK", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "PK", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Exists:true without a Value — nothing to compare against.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable7",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": true}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: One or more parameter values were invalid: "
                    + "Value must be provided when Exists is true for Attribute: VERSION"));

        // Exists:false alongside a Value — contradictory.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable7",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": false, "Value": {"N": "5"}}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: One or more parameter values were invalid: "
                    + "Value cannot be used when Exists is false for Attribute: VERSION"));

        // Exists mixed with the ComparisonOperator form.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable7",
                    "Item": {"PK": {"S": "k1"}},
                    "Expected": {
                        "VERSION": {
                            "Exists": true,
                            "ComparisonOperator": "EQ",
                            "AttributeValueList": [{"N": "5"}]
                        }
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: One or more parameter values were invalid: "
                    + "Exists and ComparisonOperator cannot be used together for Attribute: VERSION"));

        // AttributeValueList is only meaningful with a ComparisonOperator, whether or not
        // Exists is present — and that check takes precedence over the Exists rules.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable7",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"Exists": true, "AttributeValueList": [{"N": "5"}]}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: One or more parameter values were invalid: "
                    + "AttributeValueList can only be used with a ComparisonOperator for Attribute: VERSION"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable7",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {"AttributeValueList": [{"N": "5"}]}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: One or more parameter values were invalid: "
                    + "AttributeValueList can only be used with a ComparisonOperator for Attribute: VERSION"));

        // An entry with neither Exists nor Value still needs a Value, reported as "Exists is null".
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "LegacyExpectedTable7",
                    "Key": {"PK": {"S": "k1"}},
                    "Expected": {"VERSION": {}},
                    "AttributeUpdates": {"NOTE": {"Action": "PUT", "Value": {"S": "x"}}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("1 validation error detected: One or more parameter values were invalid: "
                    + "Value must be provided when Exists is null for Attribute: VERSION"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "LegacyExpectedTable7"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateAndDescribeContinuousBackups() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ContinuousBackupsTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeContinuousBackups")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ContinuousBackupsTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ContinuousBackupsDescription.ContinuousBackupsStatus", equalTo("ENABLED"))
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("DISABLED"))
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.RecoveryPeriodInDays",
                    nullValue());

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateContinuousBackups")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ContinuousBackupsTable",
                    "PointInTimeRecoverySpecification": {
                        "PointInTimeRecoveryEnabled": true
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ContinuousBackupsDescription.ContinuousBackupsStatus", equalTo("ENABLED"))
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"))
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.RecoveryPeriodInDays",
                    equalTo(35));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeContinuousBackups")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ContinuousBackupsTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ContinuousBackupsDescription.PointInTimeRecoveryDescription.PointInTimeRecoveryStatus",
                    equalTo("ENABLED"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ContinuousBackupsTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void updateContinuousBackupsRejectsOutOfRangeRecoveryPeriod() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ContinuousBackupsValidationTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateContinuousBackups")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ContinuousBackupsValidationTable",
                    "PointInTimeRecoverySpecification": {
                        "PointInTimeRecoveryEnabled": true,
                        "RecoveryPeriodInDays": 36
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ContinuousBackupsValidationTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(31)
    void updateItemSetArithmeticIncrement() {
        // Create table
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ArithmeticTable",
                    "KeySchema": [{"AttributeName": "PK", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "PK", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // First call: if_not_exists(counter, :start) + :inc → 60000001
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ArithmeticTable",
                    "Key": {"PK": {"S": "LastId"}},
                    "UpdateExpression": "SET customerId = if_not_exists(customerId, :start) + :inc",
                    "ExpressionAttributeValues": {
                        ":start": {"N": "60000000"},
                        ":inc": {"N": "1"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify first increment
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ArithmeticTable",
                    "Key": {"PK": {"S": "LastId"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.customerId.N", equalTo("60000001"));

        // Second call: existing (60000001) + 1 → 60000002
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ArithmeticTable",
                    "Key": {"PK": {"S": "LastId"}},
                    "UpdateExpression": "SET customerId = if_not_exists(customerId, :start) + :inc",
                    "ExpressionAttributeValues": {
                        ":start": {"N": "60000000"},
                        ":inc": {"N": "1"}
                    }
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Verify second increment
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.GetItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "ArithmeticTable",
                    "Key": {"PK": {"S": "LastId"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Item.customerId.N", equalTo("60000002"));

        // Cleanup
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "ArithmeticTable"}
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void unsupportedOperation() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.NoSuchOperation")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{}")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("UnknownOperationException"));
    }

    @Test
    void responseIncludesCorrectXAmzCrc32Header() {
        // The AWS SDK for Go v2 DynamoDB client wraps the response body in a CRC32-verifying
        // reader and emits "failed to close HTTP response body" warnings when the header is
        // missing. Verify floci attaches the header on both success and error responses and
        // that the value matches the CRC32 of the response body bytes.
        Response listResponse = given()
                .header("X-Amz-Target", "DynamoDB_20120810.ListTables")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("{}")
                .when()
                .post("/");

        listResponse.then().statusCode(200);
        String crcHeader = listResponse.getHeader("X-Amz-Crc32");
        assertNotNull(crcHeader, "ListTables response must carry X-Amz-Crc32");
        assertEquals(Long.toString(crc32Of(listResponse.asByteArray())), crcHeader);

        Response errorResponse = given()
                .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("{\"TableName\":\"does-not-exist-crc32-check\"}")
                .when()
                .post("/");

        errorResponse.then().statusCode(400);
        String errorCrc = errorResponse.getHeader("X-Amz-Crc32");
        assertNotNull(errorCrc, "Error response must carry X-Amz-Crc32");
        assertEquals(Long.toString(crc32Of(errorResponse.asByteArray())), errorCrc);
    }

    @Test
    void updateItemWithSamePartitionKeyButDifferentSortKeyCreatesSeparateItems() {
        // Reproduces GitHub issue #498: UpdateItem on a table with a sort key
        // overwrites the existing row instead of creating a new one when the
        // partition key matches but the sort key differs.
        String tableName = "CoordinationTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "GroupKey", "KeyType": "HASH"},
                        {"AttributeName": "Id", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "GroupKey", "AttributeType": "S"},
                        {"AttributeName": "Id", "AttributeType": "S"}
                    ],
                    "ProvisionedThroughput": {"ReadCapacityUnits": 1, "WriteCapacityUnits": 1}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"GroupKey": {"S": "leader"}, "Id": {"S": "app1"}},
                    "UpdateExpression": "SET #o = :1",
                    "ExpressionAttributeNames": {"#o": "Owner"},
                    "ExpressionAttributeValues": {":1": {"S": "owner-app1"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"GroupKey": {"S": "leader"}, "Id": {"S": "app2"}},
                    "UpdateExpression": "SET #o = :1",
                    "ExpressionAttributeNames": {"#o": "Owner"},
                    "ExpressionAttributeValues": {":1": {"S": "owner-app2"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(200)
            .body("Count", equalTo(2))
            .body("ScannedCount", equalTo(2));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);
    }

    @Test
    @Order(32)
    void deletionProtectionEnabled() {
        String tableName = "deletion-protection-test";

        // Create table with DeletionProtectionEnabled = true
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST",
                    "DeletionProtectionEnabled": true
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // DescribeTable returns DeletionProtectionEnabled = true
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(200)
            .body("Table.DeletionProtectionEnabled", equalTo(true));

        // DeleteTable is blocked. AWS returns a ValidationException (not
        // ResourceInUseException) when deletion protection is enabled.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("Resource cannot be deleted as it is currently protected against deletion. "
                    + "Disable deletion protection first."));

        // UpdateTable to disable deletion protection
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "DeletionProtectionEnabled": false
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // DescribeTable returns DeletionProtectionEnabled = false
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(200)
            .body("Table.DeletionProtectionEnabled", equalTo(false));

        // DeleteTable now succeeds
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);
    }

    private static long crc32Of(byte[] bytes) {
        CRC32 crc = new CRC32();
        crc.update(bytes);
        return crc.getValue();
    }

    @Test
    @Order(33)
    void gsiQueryPaginationWithSharedSortKey() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String tableName = "gsi-pagination-test";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "PK", "KeyType": "HASH"},
                        {"AttributeName": "SK", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "PK",     "AttributeType": "S"},
                        {"AttributeName": "SK",     "AttributeType": "S"},
                        {"AttributeName": "GSI1PK", "AttributeType": "S"},
                        {"AttributeName": "GSI1SK", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [{
                        "IndexName": "GSI1",
                        "KeySchema": [
                            {"AttributeName": "GSI1PK", "KeyType": "HASH"},
                            {"AttributeName": "GSI1SK", "KeyType": "RANGE"}
                        ],
                        "Projection": {"ProjectionType": "ALL"}
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // 5 items all sharing (GSI1PK="ITEM", GSI1SK="SAME"), unique base-table PK/SK
        for (String id : new String[]{"ITEM_a", "ITEM_b", "ITEM_c", "ITEM_d", "ITEM_e"}) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                    {
                        "TableName": "%s",
                        "Item": {
                            "PK":     {"S": "%s"},
                            "SK":     {"S": "DETAIL"},
                            "GSI1PK": {"S": "ITEM"},
                            "GSI1SK": {"S": "SAME"}
                        }
                    }
                    """.formatted(tableName, id))
            .when().post("/")
            .then().statusCode(200);
        }

        List<String> allCollected = new ArrayList<>();
        Set<String> seenLeks = new HashSet<>();
        JsonNode exclusiveStartKey = null;
        int pages = 0;

        do {
            String body;
            if (exclusiveStartKey == null) {
                body = """
                    {
                        "TableName": "%s",
                        "IndexName": "GSI1",
                        "KeyConditionExpression": "GSI1PK = :pk",
                        "ExpressionAttributeValues": {":pk": {"S": "ITEM"}},
                        "Limit": 2
                    }
                    """.formatted(tableName);
            } else {
                body = """
                    {
                        "TableName": "%s",
                        "IndexName": "GSI1",
                        "KeyConditionExpression": "GSI1PK = :pk",
                        "ExpressionAttributeValues": {":pk": {"S": "ITEM"}},
                        "Limit": 2,
                        "ExclusiveStartKey": %s
                    }
                    """.formatted(tableName, mapper.writeValueAsString(exclusiveStartKey));
            }

            String responseBody = given()
                .header("X-Amz-Target", "DynamoDB_20120810.Query")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body(body)
            .when().post("/")
            .then().statusCode(200).extract().body().asString();

            JsonNode root = mapper.readTree(responseBody);
            pages++;

            for (JsonNode item : root.path("Items")) {
                allCollected.add(item.path("PK").path("S").asString());
            }

            JsonNode lek = root.path("LastEvaluatedKey");
            if (lek.isMissingNode() || lek.isNull()) {
                exclusiveStartKey = null;
            } else {
                // LEK must contain all four keys
                assertNotNull(lek.get("GSI1PK"), "LastEvaluatedKey missing GSI1PK");
                assertNotNull(lek.get("GSI1SK"), "LastEvaluatedKey missing GSI1SK");
                assertNotNull(lek.get("PK"),     "LastEvaluatedKey missing PK");
                assertNotNull(lek.get("SK"),     "LastEvaluatedKey missing SK");

                // LEK must be unique across pages — cursor must advance
                String lekStr = lek.toString();
                assertEquals(false, seenLeks.contains(lekStr),
                        "LastEvaluatedKey repeated — infinite pagination loop: " + lekStr);
                seenLeks.add(lekStr);
                exclusiveStartKey = lek;
            }
        } while (exclusiveStartKey != null && pages < 10);

        // All 5 distinct items returned exactly once
        assertEquals(5, allCollected.size(), "Expected 5 items total, got: " + allCollected);
        assertEquals(Set.of("ITEM_a", "ITEM_b", "ITEM_c", "ITEM_d", "ITEM_e"), new HashSet<>(allCollected));
        assertEquals(3, pages, "Expected ceil(5/2)=3 pages");
    }

    @Test
    void partiqlBindsParametersOfEveryAttributeValueType() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String tableName = "PartiqlOperandTypeTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {
                        "pk": {"S": "row"},
                        "tags": {"SS": ["b", "a"]},
                        "scores": {"NS": ["2", "1"]},
                        "blobs": {"BS": ["AQID"]},
                        "items": {"L": [{"S": "a"}, {"N": "1"}]},
                        "meta": {"M": {"k": {"S": "v"}}},
                        "raw": {"B": "AQID"}
                    }
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // A set is unordered, so a permuted parameter is the same value.
        assertEquals(1, partiqlMatchCount(mapper, tableName,
                "tags", """
                {"SS": ["a", "b"]}"""), "SS parameter should match regardless of member order");
        assertEquals(1, partiqlMatchCount(mapper, tableName,
                "scores", """
                {"NS": ["1", "2"]}"""), "NS parameter should match regardless of member order");
        assertEquals(1, partiqlMatchCount(mapper, tableName, "blobs", """
                {"BS": ["AQID"]}"""));
        assertEquals(1, partiqlMatchCount(mapper, tableName, "meta", """
                {"M": {"k": {"S": "v"}}}"""));
        assertEquals(1, partiqlMatchCount(mapper, tableName, "raw", """
                {"B": "AQID"}"""));

        // A list is ordered, so a permuted parameter is a different value.
        assertEquals(1, partiqlMatchCount(mapper, tableName, "items", """
                {"L": [{"S": "a"}, {"N": "1"}]}"""));
        assertEquals(0, partiqlMatchCount(mapper, tableName, "items", """
                {"L": [{"N": "1"}, {"S": "a"}]}"""), "A permuted list is a different value");

        deleteTable(tableName);
    }

    private int partiqlMatchCount(ObjectMapper mapper, String tableName, String attribute, String parameter)
            throws Exception {
        String body = given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "Statement": "SELECT pk FROM \\"%s\\" WHERE pk = ? AND \\"%s\\" = ?",
                    "Parameters": [{"S": "row"}, %s]
                }
                """.formatted(tableName, attribute, parameter))
        .when().post("/")
        .then()
            .statusCode(200)
            .extract().body().asString();

        return mapper.readTree(body).path("Items").size();
    }

    // Only S, N and B have an ordering, so every other operand type is a
    // ValidationException naming the operator as it was written.
    @Test
    void partiqlOrderingOperatorRejectsAnOperandTypeWithNoOrdering() {
        String tableName = "PartiqlOrderingTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "Statement": "SELECT pk FROM \\"%s\\" WHERE pk = ? AND val < ?",
                    "Parameters": [{"S": "row"}, {"BOOL": true}]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Incorrect operand type for operator or function; "
                    + "operator or function: <, operand type: BOOL"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "Statement": "SELECT pk FROM \\"%s\\" WHERE pk = ? AND val = ?",
                    "Parameters": [{"S": "row"}, {"BOOL": true}]
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        deleteTable(tableName);
    }

    // Checked against real DynamoDB (ap-northeast-1, 2026-09-10): a binary that is not
    // base64 fails the request as a SerializationException before anything runs, and an
    // AttributeValue with zero or several type keys is a ValidationException.
    @Test
    void partiqlRejectsAParameterThatIsNotAWellFormedAttributeValue() {
        String tableName = "PartiqlParameterShapeTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "row"}, "raw": {"B": "AQID"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        for (String op : List.of("=", "<")) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                    {
                        "Statement": "SELECT pk FROM \\"%s\\" WHERE pk = ? AND raw %s ?",
                        "Parameters": [{"S": "row"}, {"B": "not base64!!"}]
                    }
                    """.formatted(tableName, op))
            .when().post("/")
            .then()
                .statusCode(400)
                .body("__type", containsString("SerializationException"));
        }

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "Statement": "SELECT pk FROM \\"%s\\" WHERE pk = ? AND raw = ?",
                    "Parameters": [{"S": "row"}, {"B": "AQID", "SS": ["a"]}]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Supplied AttributeValue has more than one datatypes set, "
                    + "must contain exactly one of the supported datatypes"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "Statement": "SELECT pk FROM \\"%s\\" WHERE pk = ? AND raw = ?",
                    "Parameters": [{"S": "row"}, {}]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Supplied AttributeValue is empty, "
                    + "must contain exactly one of the supported datatypes"));

        // The same decode guards a FilterExpression, which reaches the comparison directly.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "FilterExpression": "#r < :v",
                    "ExpressionAttributeNames": {"#r": "raw"},
                    "ExpressionAttributeValues": {":v": {"B": "not base64!!"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("SerializationException"));

        deleteTable(tableName);
    }

    @Test
    void partiqlSelectWithoutWhereClausePerformsScan() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        String tableName = "PartiqlScanTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        for (String pk : new String[]{"a", "b", "c"}) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                    {
                        "TableName": "%s",
                        "Item": {"pk": {"S": "%s"}, "data": {"S": "val-%s"}}
                    }
                    """.formatted(tableName, pk, pk))
            .when().post("/")
            .then().statusCode(200);
        }

        // SELECT * without WHERE → full table scan, all 3 items
        String selectAll = given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"Statement": "SELECT * FROM \\"%s\\""}
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(200)
            .extract().body().asString();

        JsonNode selectAllResult = mapper.readTree(selectAll);
        assertEquals(3, selectAllResult.path("Items").size(),
                "SELECT * without WHERE should return all items");

        // SELECT * with Limit=2 → 2 items + NextToken
        String limitedSelect = given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"Statement": "SELECT * FROM \\"%s\\"", "Limit": 2}
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(200)
            .extract().body().asString();

        JsonNode limitedResult = mapper.readTree(limitedSelect);
        assertEquals(2, limitedResult.path("Items").size(),
                "SELECT * with Limit=2 should return 2 items");
        assertNotNull(limitedResult.get("NextToken"),
                "Paginated response must include NextToken");

        // Use NextToken to get the remaining item
        String nextToken = limitedResult.get("NextToken").asString();
        String nextPage = given()
            .header("X-Amz-Target", "DynamoDB_20120810.ExecuteStatement")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"Statement": "SELECT * FROM \\"%s\\"", "NextToken": "%s"}
                """.formatted(tableName, nextToken))
        .when().post("/")
        .then()
            .statusCode(200)
            .extract().body().asString();

        JsonNode nextPageResult = mapper.readTree(nextPage);
        assertEquals(1, nextPageResult.path("Items").size(),
                "Second page should return the remaining 1 item");

        // Cleanup
        deleteTable(tableName);
    }

    // Reproduces #1604
    @Test
    void transactWriteCancellationReasonMessageIsNullForNonFailedItems() {
        String tableName = "TxCancelMsgTest";

        given()
                .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                        {
                            "TableName": "%s",
                            "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                            "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                            "BillingMode": "PAY_PER_REQUEST"
                        }
                        """.formatted(tableName))
                .when()
                .post("/")
                .then()
                .statusCode(200);

        given()
                .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                        {
                            "TableName": "%s",
                            "Item": {"pk": {"S": "A"}}
                        }
                        """.formatted(tableName))
                .when()
                .post("/")
                .then()
                .statusCode(200);

        // item 0 passes (A exists), item 1 fails (B absent)
        given()
                .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("""
                        {
                            "TransactItems": [
                                {
                                    "ConditionCheck": {
                                        "TableName": "%s",
                                        "Key": {"pk": {"S": "A"}},
                                        "ConditionExpression": "attribute_exists(pk)"
                                    }
                                },
                                {
                                    "ConditionCheck": {
                                        "TableName": "%s",
                                        "Key": {"pk": {"S": "B"}},
                                        "ConditionExpression": "attribute_exists(pk)"
                                    }
                                }
                            ]
                        }
                        """.formatted(tableName, tableName))
                .when()
                .post("/")
                .then()
                .statusCode(400)
                .body("__type", equalTo("TransactionCanceledException"))
                .body("CancellationReasons[0].Code", equalTo("None"))
                .body("CancellationReasons[0].Message", nullValue())
                .body("CancellationReasons[1].Code", equalTo("ConditionalCheckFailed"));

        // Cleanup
        deleteTable(tableName);
    }

    @Test
    void transactWriteFailureIsAtomicThroughAwsProtocol() {
        String firstTable = "TxAtomicPublicOne";
        String secondTable = "TxAtomicPublicTwo";
        String createTable = """
                {
                  "TableName":"%s",
                  "KeySchema":[{"AttributeName":"pk","KeyType":"HASH"}],
                  "AttributeDefinitions":[{"AttributeName":"pk","AttributeType":"S"}],
                  "BillingMode":"PAY_PER_REQUEST"
                }
                """;

        for (String table : new String[]{firstTable, secondTable}) {
            given().header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
                    .contentType(DYNAMODB_CONTENT_TYPE)
                    .body(createTable.formatted(table))
                    .when().post("/")
                    .then().statusCode(200);
        }

        String transaction = """
                {
                  "TransactItems":[
                    {"Put":{"TableName":"%s","Item":{"pk":{"S":"new"}}}},
                    {"ConditionCheck":{"TableName":"%s","Key":{"pk":{"S":"bad"}},
                      "ConditionExpression":"attribute_exists(pk)"}}
                  ]
                }
                """.formatted(firstTable, secondTable);

        given().header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body(transaction)
                .when().post("/")
                .then().statusCode(400)
                .body("__type", equalTo("TransactionCanceledException"));

        for (String table : new String[]{firstTable, secondTable}) {
            given().header("X-Amz-Target", "DynamoDB_20120810.GetItem")
                    .contentType(DYNAMODB_CONTENT_TYPE)
                    .body("{\"TableName\":\"%s\",\"Key\":{\"pk\":{\"S\":\"new\"}}}".formatted(table))
                    .when().post("/")
                    .then().statusCode(200)
                    .body("Item", nullValue());
        }

        deleteTable(firstTable);
        deleteTable(secondTable);
    }

    @Test
    void nullTypedKeyAttributeIsRejected() {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NullKeyTable",
                    "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // PutItem: mismatch is reported against the item body.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NullKeyTable",
                    "Item": {"id": {"NULL": true}, "name": {"S": "created"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("One or more parameter values were invalid: "
                    + "Type mismatch for key id expected: S actual: NULL"));

        // UpdateItem: mismatch in the Key argument uses the key-schema wording.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NullKeyTable",
                    "Key": {"id": {"NULL": true}},
                    "UpdateExpression": "SET #n = :v",
                    "ExpressionAttributeNames": {"#n": "name"},
                    "ExpressionAttributeValues": {":v": {"S": "updated"}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("The provided key element does not match the schema"));

        // Control: NULL is a valid type for a non-key attribute.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "NullKeyTable",
                    "Item": {"id": {"S": "1"}, "name": {"NULL": true}}
                }
                """)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        deleteTable("NullKeyTable");
    }

    // Reproduces #2893: unused ExpressionAttributeNames/Values must be rejected on
    // PutItem, DeleteItem, Scan and Query, matching AWS ValidationException behavior.
    @Test
    void unusedExpressionAttributesAreRejected() {
        String tableName = "UnusedExprAttrTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // PutItem: unused ExpressionAttributeNames entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}},
                    "ConditionExpression": "attribute_not_exists(pk)",
                    "ExpressionAttributeNames": {"#st": "status"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value provided in ExpressionAttributeNames "
                    + "unused in expressions: keys: {#st}"));

        // PutItem: unused ExpressionAttributeValues entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}},
                    "ConditionExpression": "attribute_not_exists(pk)",
                    "ExpressionAttributeValues": {":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value provided in ExpressionAttributeValues "
                    + "unused in expressions: keys: {:unused}"));

        // DeleteItem: unused ExpressionAttributeNames entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}},
                    "ConditionExpression": "attribute_exists(pk)",
                    "ExpressionAttributeNames": {"#st": "status"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value provided in ExpressionAttributeNames "
                    + "unused in expressions: keys: {#st}"));

        // DeleteItem: unused ExpressionAttributeValues entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}},
                    "ConditionExpression": "attribute_exists(pk)",
                    "ExpressionAttributeValues": {":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value provided in ExpressionAttributeValues "
                    + "unused in expressions: keys: {:unused}"));

        // Scan: unused ExpressionAttributeNames entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "FilterExpression": "#d = :d",
                    "ExpressionAttributeNames": {"#d": "data", "#st": "status"},
                    "ExpressionAttributeValues": {":d": {"S": "v"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Value provided in ExpressionAttributeNames "
                    + "unused in expressions: keys: {#st}"));

        // Scan: unused ExpressionAttributeValues entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "FilterExpression": "#d = :d",
                    "ExpressionAttributeNames": {"#d": "data"},
                    "ExpressionAttributeValues": {":d": {"S": "v"}, ":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Value provided in ExpressionAttributeValues "
                    + "unused in expressions: keys: {:unused}"));

        // Query: unused ExpressionAttributeValues entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeValues": {":pk": {"S": "a"}, ":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Value provided in ExpressionAttributeValues "
                    + "unused in expressions: keys: {:unused}"));

        // Query: unused ExpressionAttributeNames entry
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "pk = :pk",
                    "ExpressionAttributeNames": {"#st": "status"},
                    "ExpressionAttributeValues": {":pk": {"S": "a"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Value provided in ExpressionAttributeNames "
                    + "unused in expressions: keys: {#st}"));

        // Query: legacy KeyConditions combined with FilterExpression, unused EAV entry.
        // keyConditionExpr is null here, so the check must not be gated on it.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditions": {
                        "pk": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "a"}]}
                    },
                    "FilterExpression": "#d = :d",
                    "ExpressionAttributeNames": {"#d": "data"},
                    "ExpressionAttributeValues": {":d": {"S": "v"}, ":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Value provided in ExpressionAttributeValues "
                    + "unused in expressions: keys: {:unused}"));

        // Query: legacy KeyConditions with no expression parameter at all, stray EAV.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditions": {
                        "pk": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "a"}]}
                    },
                    "ExpressionAttributeValues": {":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("ExpressionAttributeValues can only be specified when using expressions"));

        // Only the unused entries are reported: #used is referenced, #a and #b are not.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}},
                    "ConditionExpression": "attribute_not_exists(#used)",
                    "ExpressionAttributeNames": {"#used": "pk", "#a": "x", "#b": "y"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Value provided in ExpressionAttributeNames "
                    + "unused in expressions: keys: {#a, #b}"));

        // No expression parameter at all: AWS reports the alias map "can only be specified
        // when using expressions", distinct from the "unused in expressions" wording above.

        // PutItem: ExpressionAttributeNames without ConditionExpression
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}},
                    "ExpressionAttributeNames": {"#st": "status"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: ExpressionAttributeNames can only be specified "
                    + "when using expressions"));

        // PutItem: ExpressionAttributeValues without ConditionExpression
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}},
                    "ExpressionAttributeValues": {":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: ExpressionAttributeValues can only be specified "
                    + "when using expressions"));

        // DeleteItem: ExpressionAttributeNames without ConditionExpression
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}},
                    "ExpressionAttributeNames": {"#st": "status"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: ExpressionAttributeNames can only be specified "
                    + "when using expressions"));

        // DeleteItem: with both maps present the ExpressionAttributeNames message wins.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}},
                    "ExpressionAttributeNames": {"#st": "status"},
                    "ExpressionAttributeValues": {":unused": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: ExpressionAttributeNames can only be specified "
                    + "when using expressions"));

        // Control: fully-referenced expression attributes are still accepted.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "data": {"S": "v"}},
                    "ConditionExpression": "attribute_not_exists(#p)",
                    "ExpressionAttributeNames": {"#p": "pk"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        deleteTable(tableName);
    }

    // A filter's semantic error is reported before an undefined #name in the projection.
    @Test
    void filterSemanticErrorWinsOverUndefinedProjectionName() {
        String tableName = "FilterVsProjectionTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "pk = :pk",
                    "FilterExpression": "contains(a, a)",
                    "ProjectionExpression": "#p",
                    "ExpressionAttributeValues": {":pk": {"S": "a"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid FilterExpression: The first operand must be distinct "
                    + "from the remaining operands for this operator or function; operator: contains, "
                    + "first operand: [a]"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "FilterExpression": "contains(a, a)",
                    "ProjectionExpression": "#p"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid FilterExpression: The first operand must be distinct "
                    + "from the remaining operands for this operator or function; operator: contains, "
                    + "first operand: [a]"));

        deleteTable(tableName);
    }

    // An undefined #name/:value in ConditionExpression must reject, not false-fail the condition.
    @Test
    void undefinedTokensInConditionExpressionAreRejected() {
        String tableName = "ConditionExprTokenTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // PutItem: ConditionExpression references an undefined :value.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "sk = :v"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // PutItem: ConditionExpression references an undefined #name.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "#n = sk"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Both undefined; the textually-first token (:v) is reported, not names before values.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": ":v = #n"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // The undefined name must be reported ahead of contains()'s distinct-operand semantic error.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "contains(#missing, #missing)"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #missing"));

        // DeleteItem: ConditionExpression references an undefined :value.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "sk = :v"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // DeleteItem: ConditionExpression references an undefined #name.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "#n = sk"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // UpdateItem: valid UpdateExpression, but ConditionExpression is undefined.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET payload = :d",
                    "ExpressionAttributeValues": {":d": {"S": "x"}},
                    "ConditionExpression": "sk = :v"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // UpdateItem: ConditionExpression references an undefined #name.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET payload = :d",
                    "ExpressionAttributeValues": {":d": {"S": "x"}},
                    "ConditionExpression": "#n = sk"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Undefined :v must win over the unused-EAV check for the stray :z.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET payload = :d",
                    "ConditionExpression": "sk = :v",
                    "ExpressionAttributeValues": {":d": {"S": "x"}, ":z": {"S": "unused"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // contains()'s distinct-operand error must win over the unused-EAN check for the stray #z.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET payload = :d",
                    "ConditionExpression": "contains(#m, #m)",
                    "ExpressionAttributeNames": {"#m": "sk", "#z": "unused"},
                    "ExpressionAttributeValues": {":d": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: The first operand must be distinct "
                    + "from the remaining operands for this operator or function; operator: contains, "
                    + "first operand: [sk]"));

        // Edge case: nested path #a.#b, only #a defined.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "attribute_not_exists(#a.#b)",
                    "ExpressionAttributeNames": {"#a": "payload"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #b"));

        // Edge case: the same undefined token used twice must still report once, not crash.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "sk = :v OR pk = :v"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // Control: a different token than the one supplied is missing and must be named.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "#n = :v",
                    "ExpressionAttributeNames": {"#n": "sk"},
                    "ExpressionAttributeValues": {":other": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // Control: a fully-defined ConditionExpression is still accepted; seed the item first.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "ConditionExpression": "#n = :v",
                    "ExpressionAttributeNames": {"#n": "sk"},
                    "ExpressionAttributeValues": {":v": {"S": "b"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        deleteTable(tableName);
    }

    // Query/Scan must reject an undefined #name/:value, never silently treat it as "no match".
    @Test
    void undefinedTokensInKeyConditionAndFilterExpressionsAreRejected() {
        String tableName = "QueryScanTokenTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // Must be the real cause, not "Query condition missed key schema element".
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "#n = :pk",
                    "ExpressionAttributeValues": {":pk": {"S": "a"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid KeyConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Must not silently evaluate as "no match" and return an empty page.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Query")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeyConditionExpression": "pk = :pk",
                    "FilterExpression": "payload = :d",
                    "ExpressionAttributeValues": {":pk": {"S": "a"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid FilterExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :d"));

        // Scan: FilterExpression references an undefined :value.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "FilterExpression": "payload = :d"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid FilterExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :d"));

        // Scan: FilterExpression references an undefined #name.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "FilterExpression": "#n = :d",
                    "ExpressionAttributeValues": {":d": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid FilterExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Edge case: :p is a function argument, begins_with(#n, :p), not a bare operand.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.Scan")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "FilterExpression": "begins_with(#n, :p)",
                    "ExpressionAttributeNames": {"#n": "payload"}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid FilterExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :p"));

        deleteTable(tableName);
    }

    // UpdateExpression must reject an undefined #name the same way it already rejects :value.
    @Test
    void undefinedTokensInUpdateExpressionAreRejected() {
        String tableName = "UpdateExprTokenTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // The UpdateExpression itself references an undefined :value.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET notes = :d"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid UpdateExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :d"));

        // Previously this silently stored an attribute literally named "#n".
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET #n = :d",
                    "ExpressionAttributeValues": {":d": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid UpdateExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Both undefined; #n comes first in the text and is reported.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET #n = :d"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid UpdateExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // :d is inside list_append's args but still comes before #n in the text.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET notes = list_append(:d, #n)"
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: Invalid UpdateExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :d"));

        // Control: a fully-defined UpdateExpression #name is still accepted (no regression).
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                    "UpdateExpression": "SET #n = :d",
                    "ExpressionAttributeNames": {"#n": "notes"},
                    "ExpressionAttributeValues": {":d": {"S": "x"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        deleteTable(tableName);
    }

    // An undefined token must reject, never fall through to a false ConditionalCheckFailed.
    @Test
    void undefinedTokensInTransactWriteItemsAreRejected() {
        String tableName = "TransactTokenTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [
                        {"AttributeName": "pk", "KeyType": "HASH"},
                        {"AttributeName": "sk", "KeyType": "RANGE"}
                    ],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "sk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        // ConditionCheck's ConditionExpression references an undefined :value.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "ConditionCheck": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "ConditionExpression": "sk = :v"
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // ConditionCheck's ConditionExpression references an undefined #name.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "ConditionCheck": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "ConditionExpression": "#n = sk"
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid ConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Put's ConditionExpression references an undefined :value.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Put": {
                            "TableName": "%s",
                            "Item": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "ConditionExpression": "sk = :v"
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // Delete's ConditionExpression references an undefined #name.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Delete": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "ConditionExpression": "#n = sk"
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid ConditionExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Update's ConditionExpression is undefined despite an otherwise-valid UpdateExpression.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Update": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "UpdateExpression": "SET notes = :d",
                            "ExpressionAttributeValues": {":d": {"S": "x"}},
                            "ConditionExpression": "sk = :v"
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // Previously this silently no-op'd instead of erroring.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Update": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "UpdateExpression": "SET notes = :d"
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid UpdateExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :d"));

        // Previously this silently stored an attribute literally named "#n".
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Update": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "UpdateExpression": "SET #n = :d",
                            "ExpressionAttributeValues": {":d": {"S": "x"}}
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid UpdateExpression: An expression attribute name "
                    + "used in the document path is not defined; attribute name: #n"));

        // Both undefined; ConditionExpression's token is reported first.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Update": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "a"}, "sk": {"S": "b"}},
                            "UpdateExpression": "SET notes = :d",
                            "ConditionExpression": "sk = :v"
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Invalid ConditionExpression: An expression attribute value "
                    + "used in expression is not defined; attribute value: :v"));

        // Control: a fully-defined transaction is still accepted; seed the item first.
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "Item": {"pk": {"S": "txn-control"}, "sk": {"S": "b"}}
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TransactItems": [{
                        "Update": {
                            "TableName": "%s",
                            "Key": {"pk": {"S": "txn-control"}, "sk": {"S": "b"}},
                            "UpdateExpression": "SET #n = :d",
                            "ExpressionAttributeNames": {"#n": "notes"},
                            "ConditionExpression": "sk = :v",
                            "ExpressionAttributeValues": {":v": {"S": "b"}, ":d": {"S": "x"}}
                        }
                    }]
                }
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);

        deleteTable(tableName);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Query              | {"TableName": "SyntaxTable", "KeyConditionExpression": "   ", "ExpressionAttributeValues": {":v": {"S": "x"}}} | Invalid KeyConditionExpression: Syntax error; token: "<EOF>", near: "   "
            Scan               | {"TableName": "SyntaxTable", "FilterExpression": "a = = b", "ExpressionAttributeValues": {":v": {"S": "x"}}} | Invalid FilterExpression: Syntax error; token: "=", near: "= = b"
            TransactWriteItems | {"TransactItems": [{"ConditionCheck": {"TableName": "SyntaxTable", "Key": {"pk": {"S": "a"}}, "ConditionExpression": "attribute_not_exists(", "ExpressionAttributeValues": {":v": {"S": "x"}}}}]} | Invalid ConditionExpression: Syntax error; token: "<EOF>", near: "("
            """)
    void conditionSyntaxErrorsNameTheTokenAndTheTextAroundIt(String operation, String body, String message) {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "SyntaxTable",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """)
        .when().post("/")
        .then().statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810." + operation)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo(message));

        deleteTable("SyntaxTable");
    }

    @Test
    void functionNamesWithoutParenthesesAreAttributeNames() {
        createOnDemandTableForGsiUpdates("FunctionNameAttributesTable");
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "FunctionNameAttributesTable",
                 "Item": {"pk": {"S": "a"}, "size": {"N": "2"}, "attribute_exists": {"S": "a"}}}
                """)
        .when().post("/")
        .then().statusCode(200);

        List<String> filters = List.of(
            "\"FilterExpression\": \"size = :v\", \"ExpressionAttributeValues\": {\":v\": {\"N\": \"2\"}}",
            "\"FilterExpression\": \"attribute_exists = :s\", \"ExpressionAttributeValues\": {\":s\": {\"S\": \"a\"}}",
            "\"FilterExpression\": \"attribute_exists(size)\"");
        for (String filter : filters) {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810.Scan")
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body("{\"TableName\": \"FunctionNameAttributesTable\", " + filter + "}")
            .when().post("/")
            .then()
                .statusCode(200)
                .body("Count", equalTo(1));
        }

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.PutItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "FunctionNameAttributesTable", "Item": {"pk": {"S": "a"}},
                 "ConditionExpression": "size = :v", "ExpressionAttributeValues": {":v": {"N": "2"}}}
                """)
        .when().post("/")
        .then().statusCode(200);

        deleteTable("FunctionNameAttributesTable");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Query              | {"TableName": "ConditionOrderTable", "KeyConditionExpression": "begins_with(sk, :n) AND pk = :missing", "ExpressionAttributeValues": {":n": {"N": "1"}}} | Invalid KeyConditionExpression: Incorrect operand type for operator or function; operator or function: begins_with, operand type: N
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "(x < :v OR y = :missing) AND z = :w", "ExpressionAttributeValues": {":v": {"BOOL": true}, ":w": {"S": "w"}}} | Invalid FilterExpression: Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            PutItem            | {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "contains(x, x) AND y = :missing"} | 1 validation error detected: Invalid ConditionExpression: The first operand must be distinct from the remaining operands for this operator or function; operator: contains, first operand: [x]
            DeleteItem         | {"TableName": "ConditionOrderTable", "Key": {"pk": {"S": "a"}}, "ConditionExpression": "x BETWEEN :b AND :a AND y = :missing", "ExpressionAttributeValues": {":a": {"N": "1"}, ":b": {"N": "2"}}} | 1 validation error detected: Invalid ConditionExpression: The BETWEEN operator requires upper bound to be greater than or equal to lower bound; lower bound operand: AttributeValue: {N:2}, upper bound operand: AttributeValue: {N:1}
            TransactWriteItems | {"TransactItems": [{"ConditionCheck": {"TableName": "ConditionOrderTable", "Key": {"pk": {"S": "a"}}, "ConditionExpression": "contains(x, x) AND y = :missing"}}]} | Invalid ConditionExpression: The first operand must be distinct from the remaining operands for this operator or function; operator: contains, first operand: [x]
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "attribute_exists(x, :v)", "ExpressionAttributeValues": {":v": {"N": "3"}}} | Invalid FilterExpression: Incorrect number of operands for operator or function; operator or function: attribute_exists, number of operands: 2
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "attribute_exists(:v)", "ExpressionAttributeValues": {":v": {"N": "3"}}} | Invalid FilterExpression: Operator or function requires a document path; operator or function: attribute_exists
            PutItem            | {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "attribute_exists(x, :v)", "ExpressionAttributeValues": {":v": {"N": "3"}}} | 1 validation error detected: Invalid ConditionExpression: Incorrect number of operands for operator or function; operator or function: attribute_exists, number of operands: 2
            PutItem            | {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "attribute_exists(:v)", "ExpressionAttributeValues": {":v": {"N": "3"}}} | 1 validation error detected: Invalid ConditionExpression: Operator or function requires a document path; operator or function: attribute_exists
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "nope(x)"} | Invalid FilterExpression: Invalid function name; function: nope
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "ATTRIBUTE_EXISTS(x)"} | Invalid FilterExpression: Invalid function name; function: ATTRIBUTE_EXISTS
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "Begins_With(x, :v)", "ExpressionAttributeValues": {":v": {"S": "a"}}} | Invalid FilterExpression: Invalid function name; function: Begins_With
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "nope()"} | Invalid FilterExpression: Syntax error; token: ")", near: "()"
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "nope(x) AND y < :missing"} | Invalid FilterExpression: Invalid function name; function: nope
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "y < :missing AND nope(x)"} | Invalid FilterExpression: An expression attribute value used in expression is not defined; attribute value: :missing
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "x = nope(y)"} | Invalid FilterExpression: Invalid function name; function: nope
            PutItem            | {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "nope(x)"} | 1 validation error detected: Invalid ConditionExpression: Invalid function name; function: nope
            PutItem            | {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "ATTRIBUTE_EXISTS(x)"} | 1 validation error detected: Invalid ConditionExpression: Invalid function name; function: ATTRIBUTE_EXISTS
            Query              | {"TableName": "ConditionOrderTable", "KeyConditionExpression": "pk = :k AND BEGINS_WITH(sk, :c)", "ExpressionAttributeValues": {":k": {"S": "a"}, ":c": {"S": "b"}}} | Invalid KeyConditionExpression: Invalid function name; function: BEGINS_WITH
            Scan               | {"TableName": "ConditionOrderTable", "FilterExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"S": "3"}}} | Invalid FilterExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            Scan               | {"TableName": "NoSuchTable", "FilterExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"S": "3"}}} | Invalid FilterExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            Query              | {"TableName": "ConditionOrderTable", "KeyConditionExpression": "pk = :k AND sk BETWEEN :a AND :b", "ExpressionAttributeValues": {":k": {"S": "k"}, ":a": {"N": "3"}, ":b": {"S": "3"}}} | Invalid KeyConditionExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            PutItem            | {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"S": "3"}}} | 1 validation error detected: Invalid ConditionExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            UpdateItem         | {"TableName": "ConditionOrderTable", "Key": {"pk": {"S": "a"}}, "UpdateExpression": "SET q = :a", "ConditionExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"S": "3"}}} | 1 validation error detected: Invalid ConditionExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            DeleteItem         | {"TableName": "ConditionOrderTable", "Key": {"pk": {"S": "a"}}, "ConditionExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"S": "3"}}} | 1 validation error detected: Invalid ConditionExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            TransactWriteItems | {"TransactItems": [{"ConditionCheck": {"TableName": "ConditionOrderTable", "Key": {"pk": {"S": "a"}}, "ConditionExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"S": "3"}}}}]} | Invalid ConditionExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            TransactWriteItems | {"TransactItems": [{"ConditionCheck": {"TableName": "ConditionOrderTable", "Key": {"pk": {"S": "a"}}, "ConditionExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"N": "1"}}}}]} | Invalid ConditionExpression: The BETWEEN operator requires upper bound to be greater than or equal to lower bound; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {N:1}
            TransactWriteItems | {"TransactItems": [{"Put": {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"S": "3"}}}}]} | Invalid ConditionExpression: The BETWEEN operator requires same data type for lower and upper bounds; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {S:3}
            TransactWriteItems | {"TransactItems": [{"Put": {"TableName": "ConditionOrderTable", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "x BETWEEN :a AND :b", "ExpressionAttributeValues": {":a": {"N": "3"}, ":b": {"N": "1"}}}}]} | Invalid ConditionExpression: The BETWEEN operator requires upper bound to be greater than or equal to lower bound; lower bound operand: AttributeValue: {N:3}, upper bound operand: AttributeValue: {N:1}
            """)
    void expressionErrorsComeFromTheFirstFailingConditionInWrittenOrder(String operation, String body, String message) {
        createOnDemandTableForGsiUpdates("ConditionOrderTable");

        given()
            .header("X-Amz-Target", "DynamoDB_20120810." + operation)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo(message));

        deleteTable("ConditionOrderTable");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            "UpdateExpression": "SET q = :w", "ConditionExpression": "a = = b", "ExpressionAttributeValues": {":w": {"S": "w"}}                      | Invalid ConditionExpression: Syntax error; token: "=", near: "= = b"
            "UpdateExpression": "SET q = :w", "ConditionExpression": "((a = :w))", "ExpressionAttributeValues": {":w": {"S": "w"}}                   | Invalid ConditionExpression: The expression has redundant parentheses;
            "UpdateExpression": "SET q = :w", "ConditionExpression": "x < :v", "ExpressionAttributeValues": {":w": {"S": "w"}, ":v": {"BOOL": true}} | Invalid ConditionExpression: Incorrect operand type for operator or function; operator or function: <, operand type: BOOL
            "ConditionExpression": "contains(x, x)"                                                                                                  | Invalid ConditionExpression: The first operand must be distinct from the remaining operands for this operator or function; operator: contains, first operand: [x]
            "UpdateExpression": "FOO q = :w", "ExpressionAttributeValues": {":w": {"S": "w"}}                                                        | Invalid UpdateExpression: Syntax error; token: "FOO", near: "FOO q"
            "UpdateExpression": "SET q = :w", "ExpressionAttributeValues": {":w": {"S": "w"}, ":z": {"S": "z"}}                                      | Value provided in ExpressionAttributeValues unused in expressions: keys: {:z}
            "UpdateExpression": ""                                                                                                                   | Invalid UpdateExpression: The expression can not be empty;
            "UpdateExpression": "", "ConditionExpression": "a = :missing"                                                                            | Invalid ConditionExpression: An expression attribute value used in expression is not defined; attribute value: :missing
            "UpdateExpression": "SET name = :w", "ExpressionAttributeValues": {":w": {"S": "w"}}                                                     | Invalid UpdateExpression: Attribute name is a reserved keyword; reserved keyword: name
            "UpdateExpression": "SET q = :w", "AttributeUpdates": {"q": {"Action": "PUT", "Value": {"S": "w"}}}                                      | Can not use both expression and non-expression parameters in the same request: Non-expression parameters: {AttributeUpdates} Expression parameters: {UpdateExpression}
            """)
    void updateItemPutsExpressionErrorsInTheValidationEnvelope(String members, String message) {
        createOnDemandTableForGsiUpdates("UpdateEnvelopeTable");

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateItem")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TableName\": \"UpdateEnvelopeTable\", \"Key\": {\"pk\": {\"S\": \"a\"}}, " + members + "}")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("1 validation error detected: " + message));

        deleteTable("UpdateEnvelopeTable");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"Put": {"TableName": "EmptyNameTable", "Item": {"pk": {"S": "a"}, "": {"S": "x"}}}}
            {"Put": {"TableName": "EmptyNameTable", "Item": {"pk": {"S": "a"}, "l": {"L": [{"M": {"": {"S": "x"}}}]}}}}
            {"ConditionCheck": {"TableName": "EmptyNameTable", "Key": {"pk": {"S": "a"}}, "ConditionExpression": "m = :m", "ExpressionAttributeValues": {":m": {"M": {"": {"S": "x"}}}}}}
            """)
    void transactWriteItemsRefusesAnEmptyAttributeName(String action) {
        createOnDemandTableForGsiUpdates("EmptyNameTable");

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.TransactWriteItems")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("{\"TransactItems\": [" + action + "]}")
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo("Empty attribute name"));

        deleteTable("EmptyNameTable");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Scan         | {"TableName": "EmptyReadExpressionTable", "FilterExpression": ""} | Invalid FilterExpression: The expression can not be empty;
            Query        | {"TableName": "EmptyReadExpressionTable", "KeyConditionExpression": "pk = :pk", "ExpressionAttributeValues": {":pk": {"S": "a"}}, "FilterExpression": ""} | Invalid FilterExpression: The expression can not be empty;
            GetItem      | {"TableName": "EmptyReadExpressionTable", "Key": {"pk": {"S": "a"}}, "ProjectionExpression": ""} | Invalid ProjectionExpression: The expression can not be empty;
            BatchGetItem | {"RequestItems": {"EmptyReadExpressionTable": {"Keys": [{"pk": {"S": "a"}}], "ProjectionExpression": ""}}} | Invalid ProjectionExpression: The expression can not be empty;
            """)
    void readsRefuseAnEmptyFilterOrProjectionExpression(String operation, String body, String message) {
        createOnDemandTableForGsiUpdates("EmptyReadExpressionTable");
        try {
            given()
                .header("X-Amz-Target", "DynamoDB_20120810." + operation)
                .contentType(DYNAMODB_CONTENT_TYPE)
                .body(body)
            .when().post("/")
            .then()
                .statusCode(400)
                .body("__type", containsString("ValidationException"))
                .body("message", equalTo(message));
        } finally {
            deleteTable("EmptyReadExpressionTable");
        }
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            DeleteItem | {"TableName": "Missing", "Key": {"pk": {"S": "a"}}, "ReturnValues": "ALL_NEW"} | 1 validation error detected: ReturnValues can only be ALL_OLD or NONE
            PutItem    | {"TableName": "bad!name", "Item": {"pk": {"S": "a"}}, "ReturnValues": "BOGUS", "ReturnConsumedCapacity": "BOGUS"} | 3 validation errors detected: Value 'bad!name' at 'tableName' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Failed to satisfy constraint: Member must satisfy enum value set: [ALL_OLD, UPDATED_OLD, ALL_NEW, UPDATED_NEW, NONE]
            PutItem    | {"TableName": "Missing", "Item": {"pk": {"S": "a"}}, "ConditionExpression": "attribute_exists(pk)", "ExpressionAttributeNames": {}, "ExpressionAttributeValues": {}} | 1 validation error detected: ExpressionAttributeNames must not be empty
            DeleteItem | {"TableName": "Missing", "Key": {"pk": {"S": "a"}}, "ExpressionAttributeValues": {":v": {"S": "x"}}} | 1 validation error detected: ExpressionAttributeValues can only be specified when using expressions
            DeleteItem | {"TableName": "Missing", "Key": {"pk": {"S": "a"}}, "ConditionExpression": ""} | 1 validation error detected: Invalid ConditionExpression: The expression can not be empty;
            BatchGetItem   | {"RequestItems": {"bad!name": {"Keys": [{"pk": {"S": "a"}}]}}, "ReturnConsumedCapacity": "BOGUS"} | 2 validation errors detected: Value '{"bad!name":{"Keys":[{"pk":{"S":"a"}}]}}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 3, Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]
            BatchGetItem   | {"RequestItems": {"Missing": {"Keys": []}}} | 1 validation error detected: Value at 'RequestItems.Missing.member.Keys' failed to satisfy constraint: Member must have length greater than or equal to 1
            BatchWriteItem | {"RequestItems": {"Missing": [{"PutRequest": {"Item": {"pk": {"S": "x"}}}}]}, "ReturnConsumedCapacity": "BOGUS", "ReturnItemCollectionMetrics": "BOGUS2"} | 2 validation errors detected: Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value 'BOGUS2' at 'returnItemCollectionMetrics' failed to satisfy constraint: Member must satisfy enum value set: [SIZE, NONE]
            BatchWriteItem | {"RequestItems": {"bad!name": [{"PutRequest": {"Item": {"pk": {"S": "x"}}}}]}} | 1 validation error detected: Value '{bad!name=[WriteRequest(putRequest=PutRequest(item={pk=AttributeValue(s=x, n=null, b=null, iNT=null, dECIMAL=null, dOUBLE=null, sS=null, nS=null, bS=null, iNTSET=null, dECIMALSET=null, dOUBLESET=null, m=null, l=null, nULL=null, bOOL=null)}, workloadProfileName=null), deleteRequest=null)]}' at 'requestItems' failed to satisfy constraint: Map keys must satisfy constraint: [Member must have length less than or equal to 255, Member must have length greater than or equal to 3, Member must satisfy regular expression pattern: [a-zA-Z0-9_.-]+]
            """)
    void itemAndBatchCallsReportTheirNewerChecksInsideTheEnvelope(String operation, String body, String message) {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810." + operation)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body)
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo(message));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            DeleteItem | {"TableName": "Missing", "ReturnValues": "BOGUS", "ReturnConsumedCapacity": "BOGUS"} | 3 validation errors detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]; Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value null at 'key' failed to satisfy constraint: Member must not be null
            PutItem    | {"TableName": "Missing", "Item": {"pk": {"S": "a"}}, "Expected": {"a": {"Value": "DEEP"}, "b": {"Exists": false}}, "ConditionalOperator": "XOR"} | 1 validation error detected: Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]
            DeleteItem | {"TableName": "Missing", "Key": {"pk": "DEEP"}, "ReturnValues": "UPDATED_NEW"} | ReturnValues can only be ALL_OLD or NONE
            PutItem    | {"TableName": "Missing", "Item": {"pk": {"S": "a"}, "d": {"S": "x", "Foo": "y"}}, "ReturnValues": "BOGUS"} | 1 validation error detected: Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]
            UpdateItem | {"TableName": "", "UpdateExpression": "SET a = :a", "ExpressionAttributeValues": {":a": {"S": "x"}}, "ReturnConsumedCapacity": "BOGUS", "ReturnValues": "BOGUS"} | 4 validation errors detected: Value 'BOGUS' at 'returnConsumedCapacity' failed to satisfy constraint: Member must satisfy enum value set: [INDEXES, TOTAL, NONE]; Value '' at 'tableName' failed to satisfy constraint: Member must have length greater than or equal to 1; Value 'BOGUS' at 'returnValues' failed to satisfy constraint: Member must satisfy enum value set: [ALL_NEW, UPDATED_OLD, ALL_OLD, NONE, UPDATED_NEW]; Value null at 'key' failed to satisfy constraint: Member must not be null
            UpdateItem | {"TableName": "Missing", "AttributeUpdates": {"a": {"Action": "BOGUS", "Value": {"S": "x"}}}} | 2 validation errors detected: Value 'BOGUS' at 'attributeUpdates.a.member.action' failed to satisfy constraint: Member must satisfy enum value set: [ADD, DELETE, PUT]; Value null at 'key' failed to satisfy constraint: Member must not be null
            UpdateItem | {"TableName": "Missing", "Key": {"pk": {"S": "a"}}, "AttributeUpdates": {"x": {"Action": "PUT", "Value": {"S": "1"}}}, "Expected": {"a": {"Value": "DEEP"}, "b": {"Exists": false}}, "ConditionalOperator": "XOR"} | 1 validation error detected: Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [OR, AND]
            UpdateItem | {"TableName": "Missing", "Key": {"pk": {"S": "a"}}, "UpdateExpression": "SET t = :t", "ConditionExpression": "d = :deep", "ExpressionAttributeValues": {":t": {"S": "y"}, ":deep": "DEEP"}} | ExpressionAttributeValues contains invalid value: Nesting Levels have exceeded supported limits: Attributes in the item have nested levels beyond supported limit for key :deep
            """)
    void itemWritesGetTheOlderChecksWhenTheNewerValidatorGivesUp(String operation, String body,
            String message) {
        String deep = nestedMap(63, "n", "{\"S\": \"leaf\"}");
        given()
            .header("X-Amz-Target", "DynamoDB_20120810." + operation)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body.replace("\"DEEP\"", deep))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo(message));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            Query | {"TableName": "Missing", "KeyConditions": {"pk": {"ComparisonOperator": "EQ", "AttributeValueList": [{"S": "a"}]}}, "QueryFilter": {"b": {"ComparisonOperator": "NULL"}, "c": {"ComparisonOperator": "NULL"}}, "ConditionalOperator": "XOR", "Select": "BOGUS"} | Value 'XOR' at 'conditionalOperator' failed to satisfy constraint: Member must satisfy enum value set: [AND, OR]
            Scan  | {"TableName": "Missing", "ScanFilter": {"a": {"ComparisonOperator": "EQ", "AttributeValueList": ["DEEP"]}}, "ConditionalOperator": "AND"} | ConditionalOperator can only be used when Filter or Expected has two or more elements
            Scan  | {"TableName": "Missing", "ConditionalOperator": "AND"} | ConditionalOperator cannot be used without Filter or Expected
            """)
    void queryAndScanCheckTheConditionalOperatorBeforeTheTableLookup(String operation, String body,
            String message) {
        String deep = nestedMap(40, "n", "{\"S\": \"leaf\"}");
        given()
            .header("X-Amz-Target", "DynamoDB_20120810." + operation)
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body(body.replace("\"DEEP\"", deep))
        .when().post("/")
        .then()
            .statusCode(400)
            .body("__type", containsString("ValidationException"))
            .body("message", equalTo(message));
    }

    private void deleteTable(String tableName) {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when().post("/")
        .then().statusCode(200);
    }

    @Test
    void gsiDeletionTogetherWithABillingModeChangeFailsWithValidation() {
        // Catches: Floci deletes the index and switches the billing mode in one request instead of rejecting it
        String tableName = "GsiDeleteWithBillingTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "gsiPk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [
                        {
                            "IndexName": "GsiOne",
                            "KeySchema": [{"AttributeName": "gsiPk", "KeyType": "HASH"}],
                            "Projection": {"ProjectionType": "ALL"}
                        }
                    ]
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "BillingMode": "PROVISIONED",
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5},
                    "GlobalSecondaryIndexUpdates": [{"Delete": {"IndexName": "GsiOne"}}]
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("One or more parameter values were invalid: You cannot create or delete index "
                    + "while updating table IOPS"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.GlobalSecondaryIndexes.size()", equalTo(1))
            .body("Table.BillingModeSummary.BillingMode", equalTo("PAY_PER_REQUEST"));

        deleteTable(tableName);
    }

    @Test
    void tableTimesHaveMilliseconds() throws Exception {
        String tableName = "CreationMillisTable";
        long before = System.currentTimeMillis();
        BigDecimal created = decimalAt(given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200), "/TableDescription/CreationDateTime");
        long after = System.currentTimeMillis();
        assertEpochMillisBetween(before, created, after);

        ValidatableResponse described = given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200);
        assertEquals(0, created.compareTo(decimalAt(described, "/Table/CreationDateTime")));
        assertEquals(0, created.compareTo(
                decimalAt(described, "/Table/BillingModeSummary/LastUpdateToPayPerRequestDateTime")));

        deleteTable(tableName);
    }

    @Test
    void twoGsiDeletionsInSameRequestFailWithLimitExceeded() {
        // Catches: Floci deletes both indexes when one UpdateTable request carries two GSI deletes
        String tableName = "TwoGsiDeleteTable";

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [
                        {"AttributeName": "pk", "AttributeType": "S"},
                        {"AttributeName": "gsiPk", "AttributeType": "S"},
                        {"AttributeName": "gsiSk", "AttributeType": "S"}
                    ],
                    "BillingMode": "PAY_PER_REQUEST",
                    "GlobalSecondaryIndexes": [
                        {
                            "IndexName": "GsiOne",
                            "KeySchema": [{"AttributeName": "gsiPk", "KeyType": "HASH"}, {"AttributeName": "gsiSk", "KeyType": "RANGE"}],
                            "Projection": {"ProjectionType": "ALL"}
                        },
                        {
                            "IndexName": "GsiTwo",
                            "KeySchema": [{"AttributeName": "gsiPk", "KeyType": "HASH"}, {"AttributeName": "gsiSk", "KeyType": "RANGE"}],
                            "Projection": {"ProjectionType": "ALL"}
                        }
                    ]
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "GlobalSecondaryIndexUpdates": [
                        {"Delete": {"IndexName": "GsiOne"}},
                        {"Delete": {"IndexName": "GsiTwo"}}
                    ]
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("LimitExceededException"))
            .body("message", equalTo("Subscriber limit exceeded: Only 1 online index can be created "
                    + "or deleted simultaneously per table"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.GlobalSecondaryIndexes.size()", equalTo(2));

        deleteTable(tableName);
    }

    @Test
    void twoGsiCreationsInSameRequestFailWithLimitExceeded() {
        // Catches: Floci builds both indexes when one UpdateTable request carries two GSI creates
        String tableName = "TwoGsiCreateTable";
        createOnDemandTableForGsiUpdates(tableName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "AttributeDefinitions": [{"AttributeName": "gsiPk", "AttributeType": "S"}],
                    "GlobalSecondaryIndexUpdates": [
                        {"Create": {"IndexName": "GsiOne", "KeySchema": [{"AttributeName": "gsiPk", "KeyType": "HASH"}], "Projection": {"ProjectionType": "ALL"}}},
                        {"Create": {"IndexName": "GsiTwo", "KeySchema": [{"AttributeName": "gsiPk", "KeyType": "HASH"}], "Projection": {"ProjectionType": "ALL"}}}
                    ]
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("LimitExceededException"))
            .body("message", equalTo("Subscriber limit exceeded: Only 1 online index can be created "
                    + "or deleted simultaneously per table"));

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.GlobalSecondaryIndexes", nullValue());

        deleteTable(tableName);
    }

    @Test
    void gsiCreationWithTableOnDemandThroughputAppliesBoth() {
        String tableName = "GsiCreateOnDemandTable";
        createOnDemandTableForGsiUpdates(tableName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "AttributeDefinitions": [{"AttributeName": "gsiPk", "AttributeType": "S"}],
                    "OnDemandThroughput": {"MaxReadRequestUnits": 100, "MaxWriteRequestUnits": 100},
                    "GlobalSecondaryIndexUpdates": [
                        {"Create": {"IndexName": "GsiOne", "KeySchema": [{"AttributeName": "gsiPk", "KeyType": "HASH"}], "Projection": {"ProjectionType": "ALL"}}}
                    ]
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.DescribeTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {"TableName": "%s"}
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("Table.GlobalSecondaryIndexes.IndexName", equalTo(List.of("GsiOne")))
            .body("Table.OnDemandThroughput.MaxReadRequestUnits", equalTo(100))
            .body("Table.OnDemandThroughput.MaxWriteRequestUnits", equalTo(100));

        deleteTable(tableName);
    }

    @Test
    void gsiCreationWithTableProvisionedThroughputAloneFails() {
        // Catches: the IOPS conflict only fires when BillingMode is sent together with throughput
        String tableName = "GsiCreateProvisionedTable";
        createOnDemandTableForGsiUpdates(tableName);

        given()
            .header("X-Amz-Target", "DynamoDB_20120810.UpdateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "AttributeDefinitions": [{"AttributeName": "gsiPk", "AttributeType": "S"}],
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5},
                    "GlobalSecondaryIndexUpdates": [
                        {"Create": {"IndexName": "GsiOne", "KeySchema": [{"AttributeName": "gsiPk", "KeyType": "HASH"}], "Projection": {"ProjectionType": "ALL"}}}
                    ]
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("__type", equalTo("ValidationException"))
            .body("message", equalTo("One or more parameter values were invalid: You cannot create or delete index "
                    + "while updating table IOPS"));

        deleteTable(tableName);
    }

    private void createOnDemandTableForGsiUpdates(String tableName) {
        given()
            .header("X-Amz-Target", "DynamoDB_20120810.CreateTable")
            .contentType(DYNAMODB_CONTENT_TYPE)
            .body("""
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(tableName))
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    void createTableWithoutBillingModeOrThroughputLeavesNoTable() {
        try (DynamoDbClient client = AwsTestClients.create(DynamoDbClient.builder(), "test", Region.US_EAST_1)) {
            String tableName = "no-throughput-table";

            DynamoDbException refused = assertThrows(DynamoDbException.class, () -> client.createTable(r -> r
                    .tableName(tableName)
                    .keySchema(KeySchemaElement.builder().attributeName("pk").keyType(KeyType.HASH).build())
                    .attributeDefinitions(AttributeDefinition.builder()
                            .attributeName("pk").attributeType(ScalarAttributeType.S).build())));

            assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
            assertEquals("One or more parameter values were invalid: ReadCapacityUnits and WriteCapacityUnits "
                    + "must both be specified when BillingMode is PROVISIONED",
                    refused.awsErrorDetails().errorMessage());
            assertThrows(ResourceNotFoundException.class, () -> client.describeTable(r -> r.tableName(tableName)));
        }
    }
}
