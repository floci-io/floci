package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Service;
import io.floci.aws.services.eventbridgev2.model.EventBusV2;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.floci.aws.testing.Ec2Requests.ec2;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SchedulerUniversalSdkActionIntegrationTest {

    private static final String ACCOUNT = "000000000000";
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
    EventBridgeV2Service eventBridgeV2Service;

    @Inject
    EmulatorConfig config;

    private SchedulerTestHarness harness;
    private final List<String> tables = new ArrayList<>();
    private final List<String> apis = new ArrayList<>();
    private final List<String> topics = new ArrayList<>();
    private final List<String> keyPairs = new ArrayList<>();
    private final List<String> buses = new ArrayList<>();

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
        topics.forEach(topic -> snsService.deleteTopic(topic, REGION));
        keyPairs.forEach(key -> ec2("DeleteKeyPair", ACCOUNT, REGION).formParam("KeyName", key).when().post("/"));
        buses.forEach(name -> bus(name).ifPresent(bus -> eventBridgeV2Service.deleteEventBus(bus.getArn(), REGION)));
    }

    private Optional<EventBusV2> bus(String name) {
        return eventBridgeV2Service.listEventBuses(JsonNodeFactory.instance.objectNode(), REGION).items().stream()
                .filter(bus -> name.equals(bus.getName())).findFirst();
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
        String topicArn = "arn:aws:sns:" + REGION + ":" + ACCOUNT + ":" + topic;
        topics.add(topicArn);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:sns:createTopic", """
                {"Name":"%s","Attributes":{"DisplayName":"a & b"},"Tags":[{"Key":"t","Value":"v"}]}""".formatted(topic),
                null);

        assertEquals("a & b", snsService.getTopicAttributes(topicArn, REGION).get("DisplayName"));
        assertEquals(Map.of("t", "v"), snsService.listTagsForResource(topicArn, REGION));
    }

    @Test
    void anEc2ActionIsCalledThroughItsForm() {
        String key = uniqueName("usdk-key");
        keyPairs.add(key);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:ec2:importKeyPair", """
                {"KeyName":"%s",
                 "PublicKeyMaterial":"%s",
                 "TagSpecifications":[{"ResourceType":"key-pair","Tags":[{"Key":"n","Value":"v"}]}]}"""
                .formatted(key, PUBLIC_KEY), null);

        ec2("DescribeKeyPairs", ACCOUNT, REGION).formParam("KeyName.1", key).when().post("/").then().statusCode(200)
                .body("DescribeKeyPairsResponse.keySet.item.keyType", equalTo("ed25519"))
                .body("DescribeKeyPairsResponse.keySet.item.tagSet.item.value", equalTo("v"));
    }

    @Test
    void aRestXmlActionIsCalledThroughItsPathAndXmlBody() {
        String bucket = uniqueName("usdk-bucket").toLowerCase(Locale.ROOT);
        given().when().put("/" + bucket).then().statusCode(200);
        given().body("x").when().put("/" + bucket + "/a b").then().statusCode(200);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:s3:putBucketTagging", """
                {"Bucket":"%s","Tagging":{"TagSet":[{"Key":"a","Value":"1 + 2"},{"Key":"b","Value":""}]}}"""
                .formatted(bucket), null);
        harness.fireOnce("arn:aws:scheduler:::aws-sdk:s3:deleteObject",
                "{\"Bucket\":\"" + bucket + "\",\"Key\":\"a b\"}", null);

        given().when().get("/" + bucket + "?tagging").then().statusCode(200)
                .body("Tagging.TagSet.Tag.collect { it.Key.text() }", equalTo(List.of("a", "b")))
                .body("Tagging.TagSet.Tag[0].Value", equalTo("1 + 2"));
        given().when().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void aCborActionIsCalledThroughItsPathAndBody() {
        String name = uniqueName("usdk-bus");
        buses.add(name);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:eventbridgev2:createEventBus",
                "{\"Name\":\"" + name + "\",\"Description\":\"a \u00e9\",\"Tags\":{\"k\":\"v\"}}", null);

        EventBusV2 bus = bus(name).orElseThrow();
        Map<String, String> tags = eventBridgeV2Service.listTagsForResource(
                JsonNodeFactory.instance.objectNode().put("ResourceArn", bus.getArn()), REGION);
        harness.fireOnce("arn:aws:scheduler:::aws-sdk:eventbridgev2:deleteEventBus",
                "{\"EventBusArn\":\"" + bus.getArn() + "\"}", null);

        assertEquals("a \u00e9", bus.getDescription());
        assertEquals(Map.of("k", "v"), tags);
        assertEquals(Optional.empty(), bus(name));
    }

    @Test
    void theErrorOfACborServiceGoesToTheDeadLetterQueue() {
        String dlqName = uniqueName("usdk-cbor-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:eventbridgev2:putRawEvents", """
                {"EventBusArn":"arn:aws:events:us-east-1:000000000000:event-busv2/none/a1b2c3d4e5f6g7h8i9j0k1l2m",
                 "Entries":[{"Data":"{}","SystemMetadata":{"ContentType":"application/json"}}]}""", dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("ResourceNotFoundException", message.getMessageAttributes().get("ERROR_CODE").getStringValue());
    }

    @Test
    void anEntryPutEventsRefusesIsNoFailureOfTheCall() {
        String name = uniqueName("usdk-bus");
        buses.add(name);
        eventBridgeV2Service.createEventBus(JsonNodeFactory.instance.objectNode().put("Name", name), REGION);
        String dlqName = uniqueName("usdk-entry-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:eventbridgev2:putEvents", "{\"EventBusArn\":\""
                + bus(name).orElseThrow().getArn()
                + "\",\"Entries\":[{\"Source\":\"s\",\"DetailType\":\"t\",\"Detail\":\"nope\"}]}", dlqName);

        assertEquals(List.of(), sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "route53:changeTagsForResource | {\"ResourceType\":\"hostedzone\",\"ResourceId\":\"Z0123456789ABCDEFGHIJ\","
                    + "\"AddTags\":[{\"Key\":\"a\",\"Value\":\"b\"}]} | NoSuchHostedZone",
            "s3:deleteBucket | {\"Bucket\":\"usdk-missing\"} | NoSuchBucket",
            "s3control:deleteAccessPoint | {\"AccountId\":\"000000000000\",\"Name\":\"usdk-missing\"} | NoSuchAccessPoint",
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
