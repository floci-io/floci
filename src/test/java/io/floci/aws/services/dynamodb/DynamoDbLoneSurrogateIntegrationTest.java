package io.floci.aws.services.dynamodb;

import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class DynamoDbLoneSurrogateIntegrationTest {

    @Inject
    DynamoDbFacade dynamoDb;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static Response call(String action, String body) {
        return given().contentType("application/x-amz-json-1.0").header("X-Amz-Target", "DynamoDB_20120810." + action)
                .body(body).when().post("/");
    }

    @Test
    void loneSurrogatesShareTheKeyTheyAreStoredAs() {
        call("CreateTable", "{\"TableName\":\"lone-surrogates\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],"
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}]}")
                .then().statusCode(200);

        try {
            call("PutItem", "{\"TableName\":\"lone-surrogates\",\"Item\":{\"pk\":{\"S\":\"\\ud800\"}}}")
                    .then().statusCode(200);
            call("PutItem", "{\"TableName\":\"lone-surrogates\",\"Item\":{\"pk\":{\"S\":\"\\ud801\"}}}")
                    .then().statusCode(200);

            call("Scan", "{\"TableName\":\"lone-surrogates\"}")
                    .then().statusCode(200)
                    .body("Count", equalTo(1))
                    .body("Items[0].pk.S", equalTo("?"));
        } finally {
            call("DeleteTable", "{\"TableName\":\"lone-surrogates\"}").then().statusCode(200);
        }
    }

    @Test
    void anItemWrittenThroughTheFacadeIsReadBackByTheApi() {
        call("CreateTable", "{\"TableName\":\"lone-surrogates-facade\",\"BillingMode\":\"PAY_PER_REQUEST\","
                + "\"KeySchema\":[{\"AttributeName\":\"pk\",\"KeyType\":\"HASH\"}],"
                + "\"AttributeDefinitions\":[{\"AttributeName\":\"pk\",\"AttributeType\":\"S\"}]}")
                .then().statusCode(200);

        try {
            ObjectNode item = JsonNodeFactory.instance.objectNode();
            item.putObject("pk").put("S", String.valueOf((char) 0xD800));
            dynamoDb.items().putItem(new Scope("000000000000", "us-east-1"), "lone-surrogates-facade", item,
                    null, null, null);

            call("GetItem", "{\"TableName\":\"lone-surrogates-facade\",\"Key\":{\"pk\":{\"S\":\"\\ud800\"}}}")
                    .then().statusCode(200)
                    .body("Item.pk.S", equalTo("?"));
        } finally {
            call("DeleteTable", "{\"TableName\":\"lone-surrogates-facade\"}").then().statusCode(200);
        }
    }
}
