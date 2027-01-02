package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.floci.aws.testing.DynamoDbRequests.CONTENT_TYPE;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.floci.aws.testing.DynamoDbRequests.ddbStreams;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;

/**
 * The operations the DynamoDB guide gives cross-account support act on the table another account's ARN names, in that
 * account: "If you only provide the table name parameter instead of a complete ARN, the API operation will be performed
 * on the table in the account to which the requestor belongs." Access is not enforced here, so each is allowed. Every
 * operation the generated request resources read in their account is called below by name.
 */
@QuarkusTest
class DynamoDbCrossAccountTableIntegrationTest {

    private static final String OWNER = "111111111111";
    private static final String OWNER_AUTH = "AWS4-HMAC-SHA256 Credential=" + OWNER
            + "/20260215/us-east-1/dynamodb/aws4_request, SignedHeaders=host, Signature=abc";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void itemCallsReadAndWriteTheTableOfTheAccountItsArnNames() {
        String name = tableName("items");
        String arn = createOwnersTable(name);
        String key = "{\"pk\": {\"S\": \"a\"}}";

        ddb("PutItem", "{\"TableName\": \"" + arn + "\", \"Item\": {\"pk\": {\"S\": \"a\"}, \"v\": {\"S\": \"1\"}}}")
            .statusCode(200);
        ddb("UpdateItem", "{\"TableName\": \"" + arn + "\", \"Key\": " + key + ", "
                + "\"UpdateExpression\": \"SET v = :v\", \"ExpressionAttributeValues\": {\":v\": {\"S\": \"2\"}}}")
            .statusCode(200);
        ddb("GetItem", "{\"TableName\": \"" + arn + "\", \"Key\": " + key + "}")
            .statusCode(200)
            .body("Item.v.S", equalTo("2"));
        ddb("Query", "{\"TableName\": \"" + arn + "\", \"KeyConditionExpression\": \"pk = :pk\", "
                + "\"ExpressionAttributeValues\": {\":pk\": {\"S\": \"a\"}}}")
            .statusCode(200)
            .body("Count", equalTo(1));
        ddb("Scan", "{\"TableName\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Count", equalTo(1));
        ddb("BatchWriteItem", "{\"RequestItems\": {\"" + arn
                + "\": [{\"PutRequest\": {\"Item\": {\"pk\": {\"S\": \"b\"}}}}]}}")
            .statusCode(200);
        ddb("BatchGetItem", "{\"RequestItems\": {\"" + arn + "\": {\"Keys\": [{\"pk\": {\"S\": \"b\"}}]}}}")
            .statusCode(200)
            .body("Responses.'" + arn + "'", hasSize(1));
        ddb("TransactWriteItems", "{\"TransactItems\": [{\"Put\": {\"TableName\": \"" + arn + "\", "
                + "\"Item\": {\"pk\": {\"S\": \"c\"}}}}]}")
            .statusCode(200);
        ddb("TransactGetItems", "{\"TransactItems\": [{\"Get\": {\"TableName\": \"" + arn + "\", "
                + "\"Key\": {\"pk\": {\"S\": \"c\"}}}}]}")
            .statusCode(200)
            .body("Responses[0].Item.pk.S", equalTo("c"));
        ddb("DeleteItem", "{\"TableName\": \"" + arn + "\", \"Key\": " + key + "}")
            .statusCode(200);

        // The owner sees the items written, and the caller has no table of that name of its own.
        asOwner("Scan", "{\"TableName\": \"" + name + "\"}")
            .statusCode(200)
            .body("Count", equalTo(2));
        ddb("DescribeTable", "{\"TableName\": \"" + name + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void tableCallsDescribeTagUpdateAndDeleteTheTableOfTheAccountItsArnNames() {
        String name = tableName("table");
        String arn = createOwnersTable(name);

        ddb("DescribeTable", "{\"TableName\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Table.TableArn", equalTo(arn));
        ddb("TagResource", "{\"ResourceArn\": \"" + arn + "\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"a\"}]}")
            .statusCode(200);
        ddb("ListTagsOfResource", "{\"ResourceArn\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Tags", hasSize(1));
        ddb("UntagResource", "{\"ResourceArn\": \"" + arn + "\", \"TagKeys\": [\"team\"]}")
            .statusCode(200);
        asOwner("ListTagsOfResource", "{\"ResourceArn\": \"" + arn + "\"}")
            .statusCode(200)
            .body("Tags", hasSize(0));
        ddb("UpdateTable", "{\"TableName\": \"" + arn + "\", \"StreamSpecification\": "
                + "{\"StreamEnabled\": true, \"StreamViewType\": \"NEW_IMAGE\"}}")
            .statusCode(200);
        ddb("PutItem", "{\"TableName\": \"" + arn + "\", \"Item\": {\"pk\": {\"S\": \"a\"}}}")
            .statusCode(200);

        String streamArn = asOwner("DescribeTable", "{\"TableName\": \"" + name + "\"}")
            .statusCode(200)
            .extract().path("Table.LatestStreamArn");
        String shardId = ddbStreams("DescribeStream", "{\"StreamArn\": \"" + streamArn + "\"}")
            .statusCode(200)
            .body("StreamDescription.StreamArn", equalTo(streamArn))
            .extract().path("StreamDescription.Shards[0].ShardId");
        String iterator = ddbStreams("GetShardIterator", "{\"StreamArn\": \"" + streamArn + "\", \"ShardId\": \""
                + shardId + "\", \"ShardIteratorType\": \"TRIM_HORIZON\"}")
            .statusCode(200)
            .body("ShardIterator", notNullValue())
            .extract().path("ShardIterator");
        ddbStreams("GetRecords", "{\"ShardIterator\": \"" + iterator + "\"}")
            .statusCode(200)
            .body("Records", hasSize(1));

        ddb("DeleteTable", "{\"TableName\": \"" + arn + "\"}")
            .statusCode(200);
        asOwner("DescribeTable", "{\"TableName\": \"" + name + "\"}")
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void searchVectorsSearchesTheIndexOfTheTableOfTheAccountItsArnNames() {
        String name = tableName("vectors");
        String arn = asOwner("CreateTable", """
                {"TableName": "%s", "BillingMode": "PAY_PER_REQUEST",
                 "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                 "VectorIndexes": [{"IndexName": "all", "VectorAttribute": {"AttributeName": "embedding"},
                   "Dimensions": 3, "DistanceFunction": "EUCLIDEAN", "Projection": {"ProjectionType": "ALL"}}]}
                """.formatted(name))
            .statusCode(200)
            .extract().path("TableDescription.TableArn");
        asOwner("PutItem", """
                {"TableName": "%s", "Item": {"pk": {"S": "a"},
                 "embedding": {"L": [{"N": "1"}, {"N": "0"}, {"N": "0"}]}}}
                """.formatted(name))
            .statusCode(200);

        ddb("SearchVectors", """
                {"TableName": "%s", "IndexName": "all", "SearchVector": [{"N": "1"}, {"N": "0"}, {"N": "0"}], "TopK": 1}
                """.formatted(arn))
            .statusCode(200)
            .body("SearchResults", hasSize(1));
    }

    @Test
    void anOperationTheGuideGivesNoCrossAccountSupportStillRefusesTheTable() {
        String arn = createOwnersTable(tableName("same-account"));

        ddb("DescribeTimeToLive", "{\"TableName\": \"" + arn + "\"}")
            .statusCode(400)
            .body("__type", equalTo("AccessDeniedException"))
            .body("message", equalTo("Access is denied"));
        ddb("UpdateTimeToLive", "{\"TableName\": \"" + arn + "\", \"TimeToLiveSpecification\": "
                + "{\"Enabled\": true, \"AttributeName\": \"ttl\"}}")
            .statusCode(400)
            .body("__type", equalTo("AccessDeniedException"));
    }

    private static String createOwnersTable(String name) {
        return asOwner("CreateTable", """
                {
                    "TableName": "%s",
                    "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                    "BillingMode": "PAY_PER_REQUEST"
                }
                """.formatted(name))
            .statusCode(200)
            .extract().path("TableDescription.TableArn");
    }

    private static ValidatableResponse asOwner(String action, String body) {
        return given()
            .header("X-Amz-Target", "DynamoDB_20120810." + action)
            .header("Authorization", OWNER_AUTH)
            .contentType(CONTENT_TYPE)
            .body(body)
        .when()
            .post("/")
        .then();
    }

    private static String tableName(String prefix) {
        return "xacct-" + prefix + "-" + UUID.randomUUID().toString().substring(0, 8);
    }
}
