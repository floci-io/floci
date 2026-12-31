package io.floci.aws.services.sqs;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class SqsListDeadLetterSourceQueuesPaginationIntegrationTest {

    private static final String JSON_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String FORM_CONTENT_TYPE = "application/x-www-form-urlencoded";
    private static final List<String> SOURCE_NAMES = List.of("dlq-page-a", "dlq-page-b", "dlq-page-c");

    private final List<String> sourceUrls = new ArrayList<>();
    private String dlqUrl;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createQueues() {
        dlqUrl = createQueue("dlq-page-target", null);
        String dlqArn = given().contentType(FORM_CONTENT_TYPE)
                .formParam("Action", "GetQueueAttributes")
                .formParam("QueueUrl", dlqUrl)
                .formParam("AttributeName.1", "QueueArn")
                .post("/").then().statusCode(200)
                .extract().xmlPath().getString("GetQueueAttributesResponse.GetQueueAttributesResult.Attribute.Value");
        String redrive = "{\"deadLetterTargetArn\":\"" + dlqArn + "\",\"maxReceiveCount\":\"3\"}";
        for (String name : SOURCE_NAMES) {
            sourceUrls.add(createQueue(name, redrive));
        }
    }

    @AfterEach
    void deleteQueues() {
        List<String> all = new ArrayList<>(sourceUrls);
        all.add(dlqUrl);
        for (String url : all) {
            given().contentType(FORM_CONTENT_TYPE)
                    .formParam("Action", "DeleteQueue")
                    .formParam("QueueUrl", url)
                    .post("/");
        }
    }

    @Test
    void queryProtocolPagesThroughEverySourceQueueOnce() {
        List<String> collected = new ArrayList<>();
        String token = null;
        do {
            XmlPath xml = queryList("1", token).then().statusCode(200).extract().xmlPath();
            List<String> page = xml.getList(
                    "ListDeadLetterSourceQueuesResponse.ListDeadLetterSourceQueuesResult.QueueUrl");
            assertEquals(1, page.size());
            collected.addAll(page);
            token = xml.getString("ListDeadLetterSourceQueuesResponse.ListDeadLetterSourceQueuesResult.NextToken");
            if (token != null && token.isEmpty()) {
                token = null;
            }
        } while (token != null);

        assertEquals(sourceUrls, collected);
    }

    @Test
    void queryProtocolOmitsNextTokenWithoutMaxResults() {
        queryList(null, null)
                .then()
                .statusCode(200)
                .body(not(containsString("<NextToken>")))
                .body(containsString("dlq-page-c"));
    }

    @Test
    void queryProtocolRejectsOutOfRangeMaxResults() {
        queryList("1001", null)
                .then()
                .statusCode(400)
                .body(containsString("<Code>InvalidParameterValue</Code>"));
    }

    @Test
    void queryProtocolRejectsInvalidNextToken() {
        queryList("1", "garbage-token!")
                .then()
                .statusCode(400)
                .body(containsString("<Code>InvalidParameterValue</Code>"));
    }

    @Test
    void jsonProtocolReturnsNextTokenOnlyWhileMoreSourceQueuesRemain() {
        String first = jsonList("{\"QueueUrl\":\"" + dlqUrl + "\",\"MaxResults\":2}")
                .then().statusCode(200).extract().jsonPath().getString("NextToken");
        assertNotNull(first);

        JsonPath last = jsonList("{\"QueueUrl\":\"" + dlqUrl + "\",\"MaxResults\":2,\"NextToken\":\"" + first + "\"}")
                .then().statusCode(200).extract().jsonPath();
        assertEquals(List.of(sourceUrls.get(2)), last.getList("queueUrls"));
        assertNull(last.getString("NextToken"));

        jsonList("{\"QueueUrl\":\"" + dlqUrl + "\"}")
                .then()
                .statusCode(200)
                .body("$", not(hasKey("NextToken")));
    }

    @Test
    void jsonProtocolRejectsOutOfRangeMaxResults() {
        jsonList("{\"QueueUrl\":\"" + dlqUrl + "\",\"MaxResults\":0}")
                .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterValue"));
    }

    private static String createQueue(String name, String redrivePolicy) {
        RequestSpecification spec = given().contentType(FORM_CONTENT_TYPE)
                .formParam("Action", "CreateQueue")
                .formParam("QueueName", name);
        if (redrivePolicy != null) {
            spec.formParam("Attribute.1.Name", "RedrivePolicy").formParam("Attribute.1.Value", redrivePolicy);
        }
        return spec.post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private Response queryList(String maxResults, String nextToken) {
        RequestSpecification spec = given()
                .contentType(FORM_CONTENT_TYPE)
                .formParam("Action", "ListDeadLetterSourceQueues")
                .formParam("QueueUrl", dlqUrl);
        if (maxResults != null) {
            spec.formParam("MaxResults", maxResults);
        }
        if (nextToken != null) {
            spec.formParam("NextToken", nextToken);
        }
        return spec.post("/");
    }

    private static Response jsonList(String body) {
        return given()
                .contentType(JSON_CONTENT_TYPE)
                .header("X-Amz-Target", "AmazonSQS.ListDeadLetterSourceQueues")
                .body(body)
                .post("/");
    }
}
