package io.floci.aws.services.sns;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SnsListPaginationIntegrationTest {

    private static final String JSON_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String FORM_CONTENT_TYPE = "application/x-www-form-urlencoded";
    private static final int TOPIC_COUNT = 101;
    private static final int MAX_PAGES = 1000;

    private final String prefix = "page-" + UUID.randomUUID().toString().substring(0, 8) + "-";
    private final List<String> topicArns = new ArrayList<>();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTopicsAndSubscriptions() {
        for (int i = 0; i < TOPIC_COUNT; i++) {
            topicArns.add(given().contentType(FORM_CONTENT_TYPE)
                    .formParam("Action", "CreateTopic")
                    .formParam("Name", prefix + String.format("%03d", i))
                    .post("/").then().statusCode(200)
                    .extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn"));
        }
        for (int i = 0; i < TOPIC_COUNT; i++) {
            given().contentType(FORM_CONTENT_TYPE)
                    .formParam("Action", "Subscribe")
                    .formParam("TopicArn", topicArns.get(0))
                    .formParam("Protocol", "email")
                    .formParam("Endpoint", "page-" + i + "@example.com")
                    .post("/").then().statusCode(200);
        }
    }

    @AfterEach
    void deleteTopics() {
        for (String arn : topicArns) {
            given().contentType(FORM_CONTENT_TYPE)
                    .formParam("Action", "DeleteTopic")
                    .formParam("TopicArn", arn)
                    .post("/");
        }
    }

    @Test
    void listTopicsQueryProtocolPagesAtOneHundred() {
        List<String> collected = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            XmlPath xml = given().contentType(FORM_CONTENT_TYPE)
                    .formParam("Action", "ListTopics")
                    .formParam("NextToken", token)
                    .post("/").then().statusCode(200).extract().xmlPath();
            List<String> page = xml.getList("ListTopicsResponse.ListTopicsResult.Topics.member.TopicArn");
            assertTrue(page.size() <= 100);
            collected.addAll(page);
            token = emptyToNull(xml.getString("ListTopicsResponse.ListTopicsResult.NextToken"));
            pages++;
            assertTrue(pages < MAX_PAGES, "NextToken never ended");
        } while (token != null);

        assertTrue(pages >= 2);
        assertTrue(collected.containsAll(topicArns));
        assertEquals(collected.size(), collected.stream().distinct().count());
    }

    @Test
    void listTopicsJsonProtocolPagesAtOneHundred() {
        List<String> collected = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            JsonPath json = given().contentType(JSON_CONTENT_TYPE)
                    .header("X-Amz-Target", "SNS_20100331.ListTopics")
                    .body(token == null ? "{}" : "{\"NextToken\":\"" + token + "\"}")
                    .post("/").then().statusCode(200).extract().jsonPath();
            List<String> page = json.getList("Topics.TopicArn");
            assertTrue(page.size() <= 100);
            collected.addAll(page);
            token = json.getString("NextToken");
            pages++;
            assertTrue(pages < MAX_PAGES, "NextToken never ended");
        } while (token != null);

        assertTrue(pages >= 2);
        assertTrue(collected.containsAll(topicArns));
    }

    @Test
    void listTopicsRejectsAMalformedNextToken() {
        given().contentType(FORM_CONTENT_TYPE)
                .formParam("Action", "ListTopics")
                .formParam("NextToken", "***")
                .post("/").then()
                .statusCode(400)
                .body(containsString("<Code>InvalidParameter</Code>"));
    }

    @Test
    void listTopicsJsonProtocolRejectsANonStringNextToken() {
        given().contentType(JSON_CONTENT_TYPE)
                .header("X-Amz-Target", "SNS_20100331.ListTopics")
                .body("{\"NextToken\":{}}")
                .post("/").then()
                .statusCode(400)
                .body(containsString("InvalidParameter"));
    }

    @Test
    void listSubscriptionsByTopicQueryProtocolPagesAtOneHundred() {
        XmlPath first = given().contentType(FORM_CONTENT_TYPE)
                .formParam("Action", "ListSubscriptionsByTopic")
                .formParam("TopicArn", topicArns.get(0))
                .post("/").then().statusCode(200).extract().xmlPath();
        assertEquals(100, first.getList(
                "ListSubscriptionsByTopicResponse.ListSubscriptionsByTopicResult.Subscriptions.member").size());
        String token = first.getString("ListSubscriptionsByTopicResponse.ListSubscriptionsByTopicResult.NextToken");
        assertNotNull(emptyToNull(token));

        XmlPath second = given().contentType(FORM_CONTENT_TYPE)
                .formParam("Action", "ListSubscriptionsByTopic")
                .formParam("TopicArn", topicArns.get(0))
                .formParam("NextToken", token)
                .post("/").then().statusCode(200).extract().xmlPath();
        assertEquals(1, second.getList(
                "ListSubscriptionsByTopicResponse.ListSubscriptionsByTopicResult.Subscriptions.member").size());
        assertNull(emptyToNull(second.getString(
                "ListSubscriptionsByTopicResponse.ListSubscriptionsByTopicResult.NextToken")));
    }

    @Test
    void listSubscriptionsByTopicJsonProtocolPagesAtOneHundred() {
        JsonPath first = given().contentType(JSON_CONTENT_TYPE)
                .header("X-Amz-Target", "SNS_20100331.ListSubscriptionsByTopic")
                .body("{\"TopicArn\":\"" + topicArns.get(0) + "\"}")
                .post("/").then().statusCode(200).extract().jsonPath();
        assertEquals(100, first.getList("Subscriptions").size());
        String token = first.getString("NextToken");
        assertNotNull(token);

        JsonPath second = given().contentType(JSON_CONTENT_TYPE)
                .header("X-Amz-Target", "SNS_20100331.ListSubscriptionsByTopic")
                .body("{\"TopicArn\":\"" + topicArns.get(0) + "\",\"NextToken\":\"" + token + "\"}")
                .post("/").then().statusCode(200).extract().jsonPath();
        assertEquals(1, second.getList("Subscriptions").size());
        assertNull(second.getString("NextToken"));
    }

    @Test
    void listSubscriptionsByTopicQueryProtocolRefusesAnUnknownTopic() {
        given().contentType(FORM_CONTENT_TYPE)
                .formParam("Action", "ListSubscriptionsByTopic")
                .formParam("TopicArn", "arn:aws:sns:us-east-1:000000000000:no-such-topic")
                .post("/").then().statusCode(404)
                .body(containsString("<Code>NotFound</Code>"))
                .body(containsString("Topic does not exist."));
    }

    @Test
    void listSubscriptionsByTopicJsonProtocolRefusesAnUnknownTopic() {
        given().contentType(JSON_CONTENT_TYPE)
                .header("X-Amz-Target", "SNS_20100331.ListSubscriptionsByTopic")
                .body("{\"TopicArn\":\"arn:aws:sns:us-east-1:000000000000:no-such-topic\"}")
                .post("/").then().statusCode(404)
                .body("__type", equalTo("NotFound"));
    }

    @Test
    void listSubscriptionsQueryProtocolPagesAtOneHundred() {
        List<String> collected = new ArrayList<>();
        String token = null;
        int pages = 0;
        do {
            XmlPath xml = given().contentType(FORM_CONTENT_TYPE)
                    .formParam("Action", "ListSubscriptions")
                    .formParam("NextToken", token)
                    .post("/").then().statusCode(200).extract().xmlPath();
            List<String> page = xml.getList(
                    "ListSubscriptionsResponse.ListSubscriptionsResult.Subscriptions.member.SubscriptionArn");
            assertTrue(page.size() <= 100);
            collected.addAll(page);
            token = emptyToNull(xml.getString("ListSubscriptionsResponse.ListSubscriptionsResult.NextToken"));
            assertTrue(++pages < MAX_PAGES, "NextToken never ended");
        } while (token != null);

        assertTrue(collected.size() >= TOPIC_COUNT);
        assertEquals(collected.size(), collected.stream().distinct().count());
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}
