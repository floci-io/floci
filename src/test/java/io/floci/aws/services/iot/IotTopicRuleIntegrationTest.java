package io.floci.aws.services.iot;

import io.floci.aws.testutil.UrlEncodedTagSets;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
class IotTopicRuleIntegrationTest {

    @Inject
    IotPublishEventRecorder eventRecorder;

    @BeforeEach
    void clearEvents() {
        eventRecorder.clear();
    }

    @Test
    void topicRuleMetadataRoundTrips() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/phase8/crud'",
                    "description": "phase 8 metadata",
                    "awsIotSqlVersion": "2016-03-23",
                    "ruleDisabled": false,
                    "actions": [
                      {
                        "republish": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "topic": "devices/phase8/target"
                        }
                      }
                    ],
                    "errorAction": {
                      "republish": {
                        "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                        "topic": "devices/phase8/errors"
                      }
                    }
                  }
                }
                """)
        .when()
            .put("/rules/phase8CrudRule")
        .then()
            .statusCode(200)
            .body("ruleArn", equalTo("arn:aws:iot:us-east-1:000000000000:rule/phase8CrudRule"))
            .body("ruleName", equalTo("phase8CrudRule"));

        given()
        .when()
            .get("/rules/phase8CrudRule")
        .then()
            .statusCode(200)
            .body("ruleArn", equalTo("arn:aws:iot:us-east-1:000000000000:rule/phase8CrudRule"))
            .body("rule.ruleName", equalTo("phase8CrudRule"))
            .body("rule.sql", equalTo("SELECT * FROM 'devices/phase8/crud'"))
            .body("rule.description", equalTo("phase 8 metadata"))
            .body("rule.ruleDisabled", equalTo(false))
            .body("rule.actions[0].republish.topic", equalTo("devices/phase8/target"))
            .body("rule.awsIotSqlVersion", equalTo("2016-03-23"))
            .body("rule.errorAction.republish.topic", equalTo("devices/phase8/errors"))
            .body("rule.createdAt", notNullValue());

        given()
        .when()
            .post("/rules/phase8CrudRule/disable")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/rules")
        .then()
            .statusCode(200)
            .body("rules.ruleName", hasItem("phase8CrudRule"))
            .body("rules.find { it.ruleName == 'phase8CrudRule' }.ruleDisabled", equalTo(true));

        given()
        .when()
            .post("/rules/phase8CrudRule/enable")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/rules/phase8CrudRule")
        .then()
            .statusCode(200)
            .body("rule.ruleDisabled", equalTo(false));

        given()
        .when()
            .delete("/rules/phase8CrudRule")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/rules")
        .then()
            .statusCode(200)
            .body("rules.ruleName", not(hasItem("phase8CrudRule")));
    }

    @Test
    void matchingTopicRuleRepublishesOnlyMatchingPublishes() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/phase8/match/+'",
                    "actions": [
                      {
                        "republish": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "topic": "devices/phase8/republished"
                        }
                      }
                    ]
                  }
                }
                """)
        .when()
            .put("/rules/phase8RepublishRule")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .body("matched-payload")
        .when()
            .post("/topics/devices/phase8/match/one")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .body("ignored-payload")
        .when()
            .post("/topics/devices/phase8/no-match")
        .then()
            .statusCode(200);

        awaitPublishedEvent("devices/phase8/republished", "matched-payload".getBytes(StandardCharsets.UTF_8));
        assertFalse(eventRecorder.recentEvents().stream()
                .anyMatch(event -> "devices/phase8/republished".equals(event.topic())
                        && Arrays.equals("ignored-payload".getBytes(StandardCharsets.UTF_8), event.payload())));
    }

    @Test
    void matchingTopicRuleSendsPayloadToSqs() {
        String queueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "phase8-iot-rule-queue")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/phase8/sqs'",
                    "actions": [
                      {
                        "sqs": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "queueUrl": "%s"
                        }
                      }
                    ]
                  }
                }
                """.formatted(queueUrl))
        .when()
            .put("/rules/phase8SqsRule")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .body("sqs-rule-payload")
        .when()
            .post("/topics/devices/phase8/sqs")
        .then()
            .statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("sqs-rule-payload"));
    }

    @Test
    void aFailingActionDoesNotFailThePublishAndTheErrorActionReceivesTheFailure() {
        String queueUrl = createQueue("phase8-iot-rule-isolation-queue", "us-east-1");
        String errorQueueUrl = createQueue("phase8-iot-rule-error-queue", "us-east-1");
        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/phase8/isolation'",
                    "actions": [
                      {"sqs": {"roleArn": "arn:aws:iam::000000000000:role/iot-rule-role", "queueUrl": "http://localhost:4566/000000000000/phase8-missing-queue"}},
                      {"sqs": {"roleArn": "arn:aws:iam::000000000000:role/iot-rule-role", "queueUrl": "%s"}}
                    ],
                    "errorAction": {"sqs": {"roleArn": "arn:aws:iam::000000000000:role/iot-rule-role", "queueUrl": "%s"}}
                  }
                }
                """.formatted(queueUrl, errorQueueUrl))
        .when()
            .put("/rules/phase8IsolationRule")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .body("isolation-rule-payload")
        .when()
            .post("/topics/devices/phase8/isolation")
        .then()
            .statusCode(200);

        receiveMessage(queueUrl, "us-east-1").body(containsString("isolation-rule-payload"));
        receiveMessage(errorQueueUrl, "us-east-1")
            .body(containsString("phase8IsolationRule"))
            .body(containsString("SqsAction"))
            .body(containsString("phase8-missing-queue"));
    }

    @Test
    void matchingTopicRulePublishesPayloadToSns() {
        String queueUrl = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", "mvp1-iot-sns-rule-queue")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");

        String topicArn = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateTopic")
            .formParam("Name", "mvp1-iot-sns-rule-topic")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "Subscribe")
            .formParam("TopicArn", topicArn)
            .formParam("Protocol", "sqs")
            .formParam("Endpoint", queueUrl)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/mvp1/sns'",
                    "actions": [
                      {
                        "sns": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "targetArn": "%s"
                        }
                      }
                    ]
                  }
                }
                """.formatted(topicArn))
        .when()
            .put("/rules/mvp1SnsRule")
        .then()
            .statusCode(200);

        given()
            .contentType("text/plain")
            .body("sns-rule-payload")
        .when()
            .post("/topics/devices/mvp1/sns")
        .then()
            .statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("sns-rule-payload"));
    }

    @Test
    void topicRuleMatchesOnlyPublishesInItsOwnRegion() {
        createEuWest1RepublishRule("regionalMatchRule", "devices/regional/match", "devices/regional/match-republished");

        given()
            .header("Authorization", auth("eu-west-1", "iotdata"))
            .contentType("text/plain")
            .body("eu-west-1-payload")
        .when()
            .post("/topics/devices/regional/match")
        .then()
            .statusCode(200);

        awaitPublishedEvent("devices/regional/match-republished", "eu-west-1-payload".getBytes(StandardCharsets.UTF_8));

        given()
            .header("Authorization", auth("us-east-1", "iotdata"))
            .contentType("text/plain")
            .body("us-east-1-payload")
        .when()
            .post("/topics/devices/regional/match")
        .then()
            .statusCode(200);

        assertFalse(eventRecorder.recentEvents().stream()
                .anyMatch(event -> "devices/regional/match-republished".equals(event.topic())
                        && Arrays.equals("us-east-1-payload".getBytes(StandardCharsets.UTF_8), event.payload())));
    }

    @Test
    void unsignedPublishEvaluatesRulesInEveryRegion() {
        createEuWest1RepublishRule("regionalUnsignedRule", "devices/regional/unsigned", "devices/regional/unsigned-republished");

        given()
            .contentType("text/plain")
            .body("unsigned-payload")
        .when()
            .post("/topics/devices/regional/unsigned")
        .then()
            .statusCode(200);

        awaitPublishedEvent("devices/regional/unsigned-republished", "unsigned-payload".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void regionlessPublishFiresEveryMatchingRegionsRule() {
        createRepublishRule("eu-west-1", "fanoutRuleEu", "devices/regional/fanout", "devices/regional/fanout-eu");
        createRepublishRule("ap-south-1", "fanoutRuleAp", "devices/regional/fanout", "devices/regional/fanout-ap");

        given()
            .contentType("text/plain")
            .body("fanout-payload")
        .when()
            .post("/topics/devices/regional/fanout")
        .then()
            .statusCode(200);

        awaitPublishedEvent("devices/regional/fanout-eu", "fanout-payload".getBytes(StandardCharsets.UTF_8));
        awaitPublishedEvent("devices/regional/fanout-ap", "fanout-payload".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void nonSigV4AuthorizationPublishEvaluatesRulesInEveryRegion() {
        createRepublishRule("eu-west-1", "bearerRule", "devices/regional/bearer", "devices/regional/bearer-republished");

        given()
            .header("Authorization", "Bearer not-sigv4")
            .contentType("text/plain")
            .body("bearer-payload")
        .when()
            .post("/topics/devices/regional/bearer")
        .then()
            .statusCode(200);

        awaitPublishedEvent("devices/regional/bearer-republished", "bearer-payload".getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void topicRuleActionTargetsTheRuleRegion() {
        String queueUrl = createQueue("regional-iot-rule-queue", "eu-west-1");
        createQueue("regional-iot-rule-queue", "us-east-1");

        given()
            .header("Authorization", auth("eu-west-1", "iot"))
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/regional/sqs'",
                    "actions": [
                      {
                        "sqs": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "queueUrl": "%s"
                        }
                      }
                    ]
                  }
                }
                """.formatted(queueUrl))
        .when()
            .put("/rules/regionalSqsRule")
        .then()
            .statusCode(200);

        given()
            .header("Authorization", auth("eu-west-1", "iotdata"))
            .contentType("text/plain")
            .body("regional-sqs-payload")
        .when()
            .post("/topics/devices/regional/sqs")
        .then()
            .statusCode(200);

        receiveMessage(queueUrl, "eu-west-1").body(containsString("regional-sqs-payload"));
        receiveMessage(queueUrl, "us-east-1").body(not(containsString("regional-sqs-payload")));
    }

    @Test
    void topicRuleConflictReplaceDeleteAndTagsMatchMvpLifecycle() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/mvp1/original'",
                    "description": "original",
                    "actions": []
                  }
                }
                """)
        .when()
            .put("/rules/mvp1Rule")
        .then()
            .statusCode(200)
            .body("ruleArn", equalTo("arn:aws:iot:us-east-1:000000000000:rule/mvp1Rule"));

        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/mvp1/original'",
                    "actions": []
                  }
                }
                """)
        .when()
            .put("/rules/mvp1Rule")
        .then()
            .statusCode(409)
            .body("__type", equalTo("ResourceAlreadyExistsException"));

        given()
            .contentType("application/json")
            .body("""
                {
                  "resourceArn": "arn:aws:iot:us-east-1:000000000000:rule/mvp1Rule",
                  "tags": [{"Key": "env", "Value": "rule"}]
                }
                """)
        .when()
            .post("/tags")
        .then()
            .statusCode(200);

        given()
            .queryParam("resourceArn", "arn:aws:iot:us-east-1:000000000000:rule/mvp1Rule")
        .when()
            .get("/tags")
        .then()
            .statusCode(200)
            .body("tags.Key", hasItem("env"))
            .body("tags.Value", hasItem("rule"));

        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/mvp1/replaced'",
                    "description": "replaced",
                    "actions": []
                  }
                }
                """)
        .when()
            .patch("/rules/mvp1Rule")
        .then()
            .statusCode(200);

        given()
        .when()
            .get("/rules/mvp1Rule")
        .then()
            .statusCode(200)
            .body("rule.sql", equalTo("SELECT * FROM 'devices/mvp1/replaced'"))
            .body("rule.description", equalTo("replaced"));

        given()
        .when()
            .delete("/rules/mvp1Rule")
        .then()
            .statusCode(200);

        given()
        .when()
            .delete("/rules/mvp1Rule")
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    /**
     * CreateTopicRule's {@code tags} member is sent in the {@code x-amz-tagging} header, "For URI Request parameters
     * use format: ...key1=value1&key2=value2...": the rule is created with them, more than S3's 10 too, as IoT takes
     * up to 50 on a resource, and a replace keeps them.
     */
    @Test
    void createTopicRuleAppliesTheTagsOfItsTaggingHeader() {
        String arn = "arn:aws:iot:us-east-1:000000000000:rule/headerTaggedRule";
        String header = "team=web&cost%20center=a%26b&" + UrlEncodedTagSets.header(UrlEncodedTagSets.numbered(10));
        try {
            given()
                .contentType("application/json")
                .header("x-amz-tagging", header)
                .body("""
                    {"topicRulePayload": {"sql": "SELECT * FROM 'devices/tagged'", "actions": []}}
                    """)
            .when()
                .post("/rules/headerTaggedRule")
            .then()
                .statusCode(200);
            given()
                .contentType("application/json")
                .body("""
                    {"topicRulePayload": {"sql": "SELECT * FROM 'devices/tagged/replaced'", "actions": []}}
                    """)
            .when()
                .patch("/rules/headerTaggedRule")
            .then()
                .statusCode(200);

            given()
                .queryParam("resourceArn", arn)
            .when()
                .get("/tags")
            .then()
                .statusCode(200)
                .body("tags.size()", equalTo(12))
                .body("tags.find { it.Key == 'team' }.Value", equalTo("web"))
                .body("tags.find { it.Key == 'cost center' }.Value", equalTo("a&b"))
                .body("tags.find { it.Key == 'k9' }.Value", equalTo("v9"));
        } finally {
            given().delete("/rules/headerTaggedRule");
        }
    }

    /** A PUT, which is not AWS's route for CreateTopicRule and has no tags checked by IAM, creates the rule with none. */
    @Test
    void createTopicRuleByPutAppliesNoTags() {
        try {
            given()
                .contentType("application/json")
                .header("x-amz-tagging", "team=web")
                .body("""
                    {"topicRulePayload": {"sql": "SELECT * FROM 'devices/put'", "actions": []}}
                    """)
            .when()
                .put("/rules/putTaggedRule")
            .then()
                .statusCode(200);
            given()
                .queryParam("resourceArn", "arn:aws:iot:us-east-1:000000000000:rule/putTaggedRule")
            .when()
                .get("/tags")
            .then()
                .statusCode(200)
                .body("tags.size()", equalTo(0));
        } finally {
            given().delete("/rules/putTaggedRule");
        }
    }

    /** More tags than the 50 IoT keeps on a resource are refused, and no rule is created; 50 are taken. */
    @Test
    void createTopicRuleRefusesMoreTagsThanAResourceTakes() {
        String rule = """
            {"topicRulePayload": {"sql": "SELECT * FROM 'devices/many'", "actions": []}}
            """;
        try {
            given()
                .contentType("application/json")
                .header("x-amz-tagging", UrlEncodedTagSets.header(UrlEncodedTagSets.numbered(51)))
                .body(rule)
            .when()
                .post("/rules/tooManyTagsRule")
            .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidRequestException"));
            given()
            .when()
                .get("/rules/tooManyTagsRule")
            .then()
                .statusCode(404);
            given()
                .contentType("application/json")
                .header("x-amz-tagging", UrlEncodedTagSets.header(UrlEncodedTagSets.numbered(50)))
                .body(rule)
            .when()
                .post("/rules/fiftyTagsRule")
            .then()
                .statusCode(200);
            given()
                .queryParam("resourceArn", "arn:aws:iot:us-east-1:000000000000:rule/fiftyTagsRule")
            .when()
                .get("/tags")
            .then()
                .statusCode(200)
                .body("tags.size()", equalTo(50));
        } finally {
            given().delete("/rules/tooManyTagsRule");
            given().delete("/rules/fiftyTagsRule");
        }
    }

    /** A tagging header with a pair the handler cannot read is refused, and no rule is created. */
    @Test
    void createTopicRuleRefusesAMalformedTaggingHeader() {
        given()
            .contentType("application/json")
            .header("x-amz-tagging", "team")
            .body("""
                {"topicRulePayload": {"sql": "SELECT * FROM 'devices/badtag'", "actions": []}}
                """)
        .when()
            .post("/rules/badTagRule")
        .then()
            .statusCode(400);
        given()
        .when()
            .get("/rules/badTagRule")
        .then()
            .statusCode(404);
    }

    private static String auth(String region, String service) {
        return "AWS4-HMAC-SHA256 Credential=AKID/20260215/" + region + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }

    private void createEuWest1RepublishRule(String ruleName, String sourceTopic, String targetTopic) {
        createRepublishRule("eu-west-1", ruleName, sourceTopic, targetTopic);
    }

    private void createRepublishRule(String region, String ruleName, String sourceTopic, String targetTopic) {
        given()
            .header("Authorization", auth(region, "iot"))
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM '%s'",
                    "actions": [
                      {
                        "republish": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "topic": "%s"
                        }
                      }
                    ]
                  }
                }
                """.formatted(sourceTopic, targetTopic))
        .when()
            .put("/rules/" + ruleName)
        .then()
            .statusCode(200)
            .body("ruleArn", equalTo("arn:aws:iot:" + region + ":000000000000:rule/" + ruleName));
    }

    private String createQueue(String queueName, String region) {
        return given()
            .header("Authorization", auth(region, "sqs"))
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private ValidatableResponse receiveMessage(String queueUrl, String region) {
        return given()
            .header("Authorization", auth(region, "sqs"))
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "1")
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    private void awaitPublishedEvent(String topic, byte[] payload) {
        await("the recorded IoT publish event for topic " + topic).atMost(Duration.ofSeconds(2))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(25))
                .until(() -> eventRecorder.recentEvents().stream()
                        .anyMatch(event -> topic.equals(event.topic()) && Arrays.equals(payload, event.payload())));
    }
}
