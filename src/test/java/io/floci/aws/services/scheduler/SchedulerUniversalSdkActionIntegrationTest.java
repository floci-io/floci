package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    private SchedulerTestHarness harness;
    private final List<String> tables = new ArrayList<>();
    private final List<String> groups = new ArrayList<>();

    @BeforeEach
    void createHarness() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() {
        harness.cleanUp();
        tables.forEach(table -> ddb("DeleteTable", "{\"TableName\":\"" + table + "\"}"));
        groups.forEach(group -> given().when().delete("/schedule-groups/" + group));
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
        String group = uniqueName("usdk-group");
        groups.add(group);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:scheduler:createScheduleGroup",
                "{\"Name\":\"" + group + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"a b\"}]}", null);
        String arn = given().when().get("/schedule-groups/" + group).then().statusCode(200).extract().path("Arn");
        Map<String, String> tagsBefore = schedulerService.getScheduleGroupTags(group, REGION);
        harness.fireOnce("arn:aws:scheduler:::aws-sdk:scheduler:untagResource",
                "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"team\",\"other\"]}", null);

        assertEquals(Map.of("team", "a b"), tagsBefore);
        assertEquals(Map.of(), schedulerService.getScheduleGroupTags(group, REGION));
    }

    @Test
    void theErrorOfARestJsonServiceGoesToTheDeadLetterQueue() {
        String dlqName = uniqueName("usdk-rest-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce("arn:aws:scheduler:::aws-sdk:scheduler:deleteScheduleGroup",
                "{\"Name\":\"" + uniqueName("usdk-missing") + "\"}", dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("ResourceNotFoundException", message.getMessageAttributes().get("ERROR_CODE").getStringValue());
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
}
