package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SchedulerUniversalSdkActionIntegrationTest {

    private static final String PUBLIC_KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIHJCszOHaI9X/yGLtjn22f0hO6VPMQDVtctkym6FJH1W";

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    SnsService snsService;

    @Inject
    EmulatorConfig config;

    private SchedulerTestHarness harness;
    private final List<String> tables = new ArrayList<>();
    private final List<String> apis = new ArrayList<>();

    @BeforeEach
    void createHarness() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() {
        harness.cleanUp();
        tables.forEach(table -> ddb("DeleteTable", "{\"TableName\":\"" + table + "\"}"));
        apis.forEach(api -> given().when().delete("/restapis/" + api));
    }

    @Test
    void anActionWithNoCodeOfItsOwnIsCalledThroughItsWireProtocol() {
        String table = uniqueName("usdk");
        tables.add(table);
        ddb("CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],
                 "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}]}""".formatted(table)).statusCode(200);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:dynamodb:putItem",
                "{\"TableName\":\"" + table + "\",\"Item\":{\"id\":{\"S\":\"a\"},\"n\":{\"N\":\"1\"}}}", null);

        ddb("GetItem", "{\"TableName\":\"" + table + "\",\"Key\":{\"id\":{\"S\":\"a\"}}}")
                .statusCode(200).body("Item.n.N", equalTo("1"));
    }

    @Test
    void aRestJsonActionIsCalledThroughItsPathQueryAndBody() {
        String name = uniqueName("usdk-api");
        harness.fireOnce("arn:aws:scheduler:::aws-sdk:apigateway:createRestApi",
                "{\"Name\":\"" + name + "\",\"Tags\":{\"team\":\"a b\",\"kept\":\"1\"}}", null);
        String id = given().when().get("/restapis").then().statusCode(200)
                .extract().path("item.find { it.name == '" + name + "' }.id");
        apis.add(id);
        Map<String, String> tagsBefore = apiTags(id);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:apigateway:untagResource",
                "{\"ResourceArn\":\"arn:aws:apigateway:us-east-1::/restapis/" + id
                        + "\",\"TagKeys\":[\"team\",\"other\"]}", null);

        assertEquals(Map.of("team", "a b", "kept", "1"), tagsBefore);
        assertEquals(Map.of("kept", "1"), apiTags(id));
    }

    @Test
    void theErrorOfARestJsonServiceGoesToTheDeadLetterQueue() {
        String dlqName = uniqueName("usdk-rest-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:apigateway:deleteRestApi",
                "{\"RestApiId\":\"" + uniqueName("missing") + "\"}", dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("NotFoundException", message.getMessageAttributes().get("ERROR_CODE").getStringValue());
    }

    @Test
    void anEmptyValueInThePathGoesToTheDeadLetterQueueAsAnInternalError() {
        String dlqName = uniqueName("usdk-path-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:apigateway:deleteRestApi", "{\"RestApiId\":\"\"}", dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("AWS.Scheduler.InternalServerError",
                message.getMessageAttributes().get("ERROR_CODE").getStringValue());
        assertEquals("Unexpected error occurred while processing the request.",
                message.getMessageAttributes().get("ERROR_MESSAGE").getStringValue());
    }

    @Test
    void aQueryActionIsCalledThroughItsForm() {
        String topic = uniqueName("usdk-topic");
        String topicArn = "arn:aws:sns:" + REGION + ":000000000000:" + topic;

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:sns:createTopic", """
                {"Name":"%s","Attributes":{"DisplayName":"a & b"},"Tags":[{"Key":"t","Value":"v"}]}""".formatted(topic),
                null);

        Map<String, String> attributes = snsService.getTopicAttributes(topicArn, REGION);
        Map<String, String> tags = snsService.listTagsForResource(topicArn, REGION);
        snsService.deleteTopic(topicArn, REGION);
        assertEquals("a & b", attributes.get("DisplayName"));
        assertEquals(Map.of("t", "v"), tags);
    }

    @Test
    void anEc2ActionIsCalledThroughItsForm() {
        String key = uniqueName("usdk-key");

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:ec2:importKeyPair", """
                {"KeyName":"%s",
                 "PublicKeyMaterial":"%s",
                 "TagSpecifications":[{"ResourceType":"key-pair","Tags":[{"Key":"n","Value":"v"}]}]}"""
                .formatted(key, PUBLIC_KEY), null);

        ec2("DescribeKeyPairs", Map.of("KeyName.1", key)).statusCode(200)
                .body("DescribeKeyPairsResponse.keySet.item.keyType", equalTo("ed25519"))
                .body("DescribeKeyPairsResponse.keySet.item.tagSet.item.value", equalTo("v"));
        ec2("DeleteKeyPair", Map.of("KeyName", key)).statusCode(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "iam:deleteUser | {\"UserName\":\"usdk-missing\"} | NoSuchEntity",
            "sns:setTopicAttributes | {\"TopicArn\":\"arn:aws:sns:us-east-1:000000000000:usdk-missing\","
                    + "\"AttributeName\":\"DisplayName\",\"AttributeValue\":\"x\"} | NotFound",
            "ec2:startInstances | {\"InstanceIds\":[\"i-0123456789abcdef0\"]} | InvalidInstanceID.NotFound",
            "rds:startDBInstance | {\"DbInstanceIdentifier\":\"usdk-missing\"} | DBInstanceNotFound"})
    void theCodeInAnXmlErrorGoesToTheDeadLetterQueue(String action, String input, String code) {
        String dlqName = uniqueName("usdk-xml-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:" + action, input, dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals(code, message.getMessageAttributes().get("ERROR_CODE").getStringValue());
    }

    private static ValidatableResponse ec2(String action, Map<String, String> parameters) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260101/us-east-1/ec2/aws4_request")
                .formParam("Action", action).formParam("Version", "2016-11-15").formParams(parameters)
                .when().post("/").then();
    }

    @Test
    void theErrorOfTheServiceGoesToTheDeadLetterQueue() {
        String dlqName = uniqueName("usdk-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:dynamodb:putItem",
                "{\"TableName\":\"" + uniqueName("usdk-missing") + "\",\"Item\":{\"id\":{\"S\":\"a\"}}}", dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("ResourceNotFoundException", message.getMessageAttributes().get("ERROR_CODE").getStringValue());
    }

    private static Map<String, String> apiTags(String id) {
        return given().when().get("/restapis/" + id).then().statusCode(200).extract().path("tags");
    }
}
