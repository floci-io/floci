package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A REST API {@code AWS} integration whose URI is {@code arn:aws:apigateway:{region}:sns:path//} sends the
 * query-protocol form its request template renders to SNS, as one with an {@code sqs:path} URI does to SQS.
 */
@QuarkusTest
class ApiGatewaySnsPathIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String STAGE = "test";

    private String name;
    private String queueUrl;
    private String topicArn;
    private String apiId;

    @BeforeEach
    void setUp() throws Exception {
        name = "apigw-sns-path-" + UUID.randomUUID().toString().substring(0, 8);
        queueUrl = query("sqs", "Action=CreateQueue&QueueName=" + name, "QueueUrl");
        topicArn = query("sns", "Action=CreateTopic&Name=" + name, "TopicArn");
        query("sns", "Action=Subscribe&TopicArn=" + topicArn + "&Protocol=sqs&Endpoint=arn:aws:sqs:us-east-1:"
                + "000000000000:" + name + "&Attributes.entry.1.key=RawMessageDelivery"
                + "&Attributes.entry.1.value=true", "SubscriptionArn");

        apiId = given().contentType(ContentType.JSON).body("{\"name\":\"" + name + "\"}")
                .when().post("/restapis").then().statusCode(201).extract().path("id");
        String rootId = given().when().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String resourceId = given().contentType(ContentType.JSON).body("{\"pathPart\":\"publish\"}")
                .when().post("/restapis/" + apiId + "/resources/" + rootId)
                .then().statusCode(201).extract().path("id");
        String method = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/POST";
        given().contentType(ContentType.JSON).body("{\"authorizationType\":\"NONE\"}")
                .when().put(method).then().statusCode(201);

        ObjectNode integration = MAPPER.createObjectNode();
        integration.put("type", "AWS");
        integration.put("httpMethod", "POST");
        integration.put("uri", "arn:aws:apigateway:us-east-1:sns:path//");
        integration.putObject("requestParameters")
                .put("integration.request.header.Content-Type", "'application/x-www-form-urlencoded'");
        integration.putObject("requestTemplates").put("application/json", "Action=Publish"
                + "&TopicArn=$util.urlEncode('" + topicArn + "')&Message=$util.urlEncode($input.body)");
        given().contentType(ContentType.JSON).body(MAPPER.writeValueAsString(integration))
                .when().put(method + "/integration").then().statusCode(201);
        given().contentType(ContentType.JSON).body("{\"selectionPattern\":\"\"}")
                .when().put(method + "/integration/responses/200").then().statusCode(201);
        given().contentType(ContentType.JSON).body("{\"stageName\":\"" + STAGE + "\"}")
                .when().post("/restapis/" + apiId + "/deployments").then().statusCode(201);
    }

    @AfterEach
    void tearDown() {
        given().when().delete("/restapis/" + apiId);
        given().contentType("application/x-www-form-urlencoded").body("Action=DeleteTopic&TopicArn=" + topicArn)
                .when().post("/");
        given().contentType("application/x-www-form-urlencoded").body("Action=DeleteQueue&QueueUrl=" + queueUrl)
                .when().post("/");
    }

    @Test
    void publishReachesTheTopic() {
        given().contentType(ContentType.JSON).body("{\"hello\":\"world\"}")
                .when().post("/execute-api/" + apiId + "/" + STAGE + "/publish")
                .then().statusCode(200)
                .body(containsString("<PublishResponse"));

        String received = given().contentType("application/x-www-form-urlencoded")
                .body("Action=ReceiveMessage&WaitTimeSeconds=2&QueueUrl=" + queueUrl)
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath().getString("**.find { it.name() == 'Body' }");
        assertEquals("{\"hello\":\"world\"}", received);
    }

    private static String query(String service, String form, String element) {
        return given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/" + service
                        + "/aws4_request, SignedHeaders=host, Signature=test")
                .contentType("application/x-www-form-urlencoded")
                .body(form)
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath().getString("**.find { it.name() == '" + element + "' }");
    }
}
