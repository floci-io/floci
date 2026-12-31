package io.floci.aws.services.sqs;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.SendMessageBatchRequestEntry;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.core.common.AwsJsonController.CONTENT_TYPE_AWS_JSON_1_0;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.INVALID_PARAMETER_TYPE;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.MISSING_DEDUPLICATION_ID;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.MISSING_GROUP_ID;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.invalid;
import static io.floci.aws.services.sqs.SqsFifoSendRefusals.invalidInBatch;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SqsSendMessageChecksIntegrationTest {

    private static final String FORM = "application/x-www-form-urlencoded; charset=utf-8";
    private static final String ROOT = "Root=1-5759e988-bd862e3fe1be46a994272793";
    private static final String TOO_LONG_ID = "d".repeat(129);
    private static final String MISSING_PARAMETER_TYPE = "com.amazon.coral.service#MissingRequiredParameterException";
    private static final String MISSING_BODY = "The request must contain the parameter MessageBody.";
    private static final String LIST_SEND = "Message attribute list values in SendMessage operation are not supported.";
    private static final String LIST_BATCH =
            "Message attribute list values in SendMessageBatch operation are not supported.";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String header(int valueLength) {
        return ROOT + ";Foo=" + "a".repeat(valueLength - ROOT.length() - 5);
    }

    private static String jsonQueue(String name) {
        return json("CreateQueue", "{\"QueueName\":\"" + name + "\"}").statusCode(200)
                .extract().jsonPath().getString("QueueUrl");
    }

    private static ValidatableResponse json(String action, String body) {
        return awsAction("AmazonSQS", action, body, CONTENT_TYPE_AWS_JSON_1_0).then();
    }

    private static String fifoQueue(String name) {
        return json("CreateQueue", "{\"QueueName\":\"" + name + "\",\"Attributes\":{\"FifoQueue\":\"true\"}}").statusCode(200)
                .extract().jsonPath().getString("QueueUrl");
    }

    private static String queryQueue(String name) {
        return given().contentType(FORM).formParam("Action", "CreateQueue").formParam("QueueName", name)
                .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private static ValidatableResponse query(String action, String queueUrl, Map<String, String> params) {
        Map<String, String> all = new LinkedHashMap<>();
        all.put("Action", action);
        all.put("QueueUrl", queueUrl);
        all.putAll(params);
        return given().contentType(FORM).formParams(all).when().post("/").then();
    }

    private static Map<String, String> params(String... keyValues) {
        Map<String, String> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put(keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    private static String sys(String name, String dataType, String value) {
        return "\"MessageSystemAttributes\":{\"" + name + "\":{\"DataType\":\"" + dataType
                + "\",\"StringValue\":\"" + value + "\"}}";
    }

    private static void jsonError(ValidatableResponse response, String type, String queryCode, String message) {
        response.statusCode(400)
                .header("x-amzn-query-error", queryCode + ";Sender")
                .body("__type", equalTo(type))
                .body("message", equalTo(message));
    }

    private static void queryError(ValidatableResponse response, String code, String message) {
        response.statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo(code))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    @Test
    void jsonSendMessageRefusesMissingNullAndEmptyBody() {
        String url = jsonQueue("checks-json-body");
        for (String body : new String[] {"{\"QueueUrl\":\"" + url + "\"}",
                "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":null}",
                "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"\"}"}) {
            jsonError(json("SendMessage", body), "MissingParameter", "MissingParameter", MISSING_BODY);
        }
        json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\" \"}").statusCode(200);
    }

    @Test
    void querySendMessageRefusesMissingAndEmptyBody() {
        String url = queryQueue("checks-query-body");
        queryError(query("SendMessage", url, params()), "MissingParameter", MISSING_BODY);
        queryError(query("SendMessage", url, params("MessageBody", "")), "MissingParameter", MISSING_BODY);
        query("SendMessage", url, params("MessageBody", " ")).statusCode(200);
    }

    @Test
    void jsonSendMessageRefusesBodyCharactersOutsideTheAllowedSet() {
        String url = jsonQueue("checks-json-characters");
        jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"a\\u0001b\"}"),
                "InvalidMessageContents", "InvalidMessageContents", SqsServiceTest.invalidBodyCharacter("1"));
        jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"a\\ufffeb\"}"),
                "InvalidMessageContents", "InvalidMessageContents", SqsServiceTest.invalidBodyCharacter("FFFE"));
    }

    @Test
    void querySendMessageRefusesBodyCharactersOutsideTheAllowedSet() {
        String url = queryQueue("checks-query-characters");
        queryError(query("SendMessage", url, params("MessageBody", "a\u0001b")),
                "InvalidMessageContents", SqsServiceTest.invalidBodyCharacter("1"));
        queryError(query("SendMessage", url, params("MessageBody", "a\ufffeb")),
                "InvalidMessageContents", SqsServiceTest.invalidBodyCharacter("FFFE"));
    }

    @Test
    void jsonBatchFailsOnlyTheEntryWithABodyCharacterOutsideTheAllowedSet() {
        String url = jsonQueue("checks-json-batch-characters");
        jsonBatchFailure(json("SendMessageBatch", "{\"QueueUrl\":\"" + url + "\",\"Entries\":["
                + "{\"Id\":\"a\",\"MessageBody\":\"ok\"},{\"Id\":\"b\",\"MessageBody\":\"a\\u0001b\"}]}"),
                "InvalidMessageContents", SqsServiceTest.invalidBodyCharacter("1"));
    }

    @Test
    void standardQueueRefusesADeduplicationIdInJsonAndQuery() {
        String url = jsonQueue("checks-standard-id-" + UUID.randomUUID());
        try {
            String bad = "\"MessageBody\":\"bad\",\"MessageDeduplicationId\":\"order-42\"";
            jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\"," + bad + "}"),
                    INVALID_PARAMETER_TYPE, "InvalidParameterValue",
                    SqsFifoSendRefusals.standardQueue("order-42"));
            jsonBatchFailure(json("SendMessageBatch", "{\"QueueUrl\":\"" + url + "\",\"Entries\":["
                    + "{\"Id\":\"a\",\"MessageBody\":\"ok\"},{\"Id\":\"b\"," + bad + "}]}"),
                    "InvalidParameterValue", SqsFifoSendRefusals.WRONG_QUEUE_TYPE);

            queryError(query("SendMessage", url, params("MessageBody", "bad", "MessageDeduplicationId", "order-42")),
                    "InvalidParameterValue", SqsFifoSendRefusals.standardQueue("order-42"));
            String p = "SendMessageBatchRequestEntry.";
            queryBatchFailure(query("SendMessageBatch", url, params(p + "1.Id", "a", p + "1.MessageBody", "ok",
                    p + "2.Id", "b", p + "2.MessageBody", "bad", p + "2.MessageDeduplicationId", "order-42")),
                    "InvalidParameterValue", SqsFifoSendRefusals.WRONG_QUEUE_TYPE);
        } finally {
            query("DeleteQueue", url, Map.of()).statusCode(200);
        }
    }

    private static void jsonBatchFailure(ValidatableResponse response, String code, String message) {
        response
                .statusCode(200)
                .body("Successful", hasSize(1))
                .body("Successful[0].Id", equalTo("a"))
                .body("Failed", hasSize(1))
                .body("Failed[0].Id", equalTo("b"))
                .body("Failed[0].Code", equalTo(code))
                .body("Failed[0].Message", equalTo(message))
                .body("Failed[0].SenderFault", equalTo(true));
    }

    @Test
    void queryBatchFailsOnlyTheEntryWithABodyCharacterOutsideTheAllowedSet() {
        String url = queryQueue("checks-query-batch-characters");
        String p = "SendMessageBatchRequestEntry.";
        queryBatchFailure(query("SendMessageBatch", url, params(p + "1.Id", "a", p + "1.MessageBody", "ok",
                p + "2.Id", "b", p + "2.MessageBody", "a\u0001b")),
                "InvalidMessageContents", SqsServiceTest.invalidBodyCharacter("1"));
    }

    private static void queryBatchFailure(ValidatableResponse response, String code, String message) {
        String result = "SendMessageBatchResponse.SendMessageBatchResult.";
        response
                .statusCode(200)
                .body(result + "SendMessageBatchResultEntry.Id", equalTo("a"))
                .body(result + "BatchResultErrorEntry.Id", equalTo("b"))
                .body(result + "BatchResultErrorEntry.Code", equalTo(code))
                .body(result + "BatchResultErrorEntry.Message", equalTo(message))
                .body(result + "BatchResultErrorEntry.SenderFault", equalTo("true"));
    }

    @Test
    void jsonSendMessageRefusesListValues() {
        String url = jsonQueue("checks-json-list");
        String[] attributes = {
                "\"MessageAttributes\":{\"a\":{\"DataType\":\"String\",\"StringListValues\":[]}}",
                "\"MessageAttributes\":{\"a\":{\"DataType\":\"Binary\",\"BinaryListValues\":[\"eA==\"]}}",
                "\"MessageSystemAttributes\":{\"AWSTraceHeader\":{\"DataType\":\"String\",\"StringListValues\":[\"x\"]}}"};
        for (String attribute : attributes) {
            jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"x\"," + attribute + "}"),
                    "UnsupportedOperation", "AWS.SimpleQueueService.UnsupportedOperation", LIST_SEND);
        }
        jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"\"," + attributes[0] + "}"),
                "UnsupportedOperation", "AWS.SimpleQueueService.UnsupportedOperation", LIST_SEND);
        json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"x\","
                + "\"MessageAttributes\":{\"a\":{\"DataType\":\"String\",\"StringValue\":\"v\","
                + "\"StringListValues\":null}}}").statusCode(200);
    }

    @Test
    void querySendMessageRefusesListValues() {
        String url = queryQueue("checks-query-list");
        Map<String, String> user = params("MessageBody", "x", "MessageAttribute.1.Name", "a",
                "MessageAttribute.1.Value.DataType", "String", "MessageAttribute.1.Value.StringListValue.1", "v");
        queryError(query("SendMessage", url, user), "AWS.SimpleQueueService.UnsupportedOperation", LIST_SEND);
        Map<String, String> binary = params("MessageBody", "x", "MessageAttribute.1.Name", "a",
                "MessageAttribute.1.Value.BinaryListValue", "");
        queryError(query("SendMessage", url, binary), "AWS.SimpleQueueService.UnsupportedOperation", LIST_SEND);
        Map<String, String> system = params("MessageBody", "",
                "MessageSystemAttribute.1.Name", "AWSTraceHeader",
                "MessageSystemAttribute.1.Value.StringListValue.1", "v");
        queryError(query("SendMessage", url, system), "AWS.SimpleQueueService.UnsupportedOperation", LIST_SEND);
    }

    @Test
    void missingQueueBeatsListValuesAndEmptyBody() {
        String url = jsonQueue("checks-gone") + "-gone";
        jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"\","
                        + "\"MessageAttributes\":{\"a\":{\"StringListValues\":[]}}}"),
                "QueueDoesNotExist", "AWS.SimpleQueueService.NonExistentQueue", "The specified queue does not exist.");
        queryError(query("SendMessage", url, params("MessageAttribute.1.Name", "a",
                        "MessageAttribute.1.Value.StringListValue.1", "v")),
                "AWS.SimpleQueueService.NonExistentQueue", "The specified queue does not exist.");
    }

    @Test
    void jsonSendMessageRefusesUnknownSystemAttribute() {
        String url = jsonQueue("checks-json-foo");
        jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"x\"," + sys("Foo", "String", "x")
                        + "}"), "InvalidParameterValue", "InvalidParameterValue",
                "Message system attribute name 'Foo' is invalid.");
    }

    @Test
    void querySendMessageRefusesUnknownSystemAttribute() {
        String url = queryQueue("checks-query-foo");
        queryError(query("SendMessage", url, params("MessageBody", "x", "MessageSystemAttribute.1.Name", "Foo",
                        "MessageSystemAttribute.1.Value.DataType", "String",
                        "MessageSystemAttribute.1.Value.StringValue", "x")),
                "InvalidParameterValue", "Message system attribute name 'Foo' is invalid.");
        queryError(query("SendMessage", url, params("MessageBody", "x", "MessageSystemAttribute.2.Name", "Foo",
                        "MessageSystemAttribute.2.Value.DataType", "String",
                        "MessageSystemAttribute.2.Value.StringValue", "x")),
                "InvalidParameterValue", "Message system attribute name 'Foo' is invalid.");
    }

    @Test
    void jsonTraceHeaderIsKeptOnlyWhenValid() {
        String url = jsonQueue("checks-json-trace");
        json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"bad\","
                + sys("AWSTraceHeader", "String", "abc") + "}").statusCode(200);
        json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"number\","
                + sys("AWSTraceHeader", "Number", "1") + "}").statusCode(200);
        json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"good\","
                + sys("AWSTraceHeader", "String", ROOT) + "}").statusCode(200);
        json("ReceiveMessage", "{\"QueueUrl\":\"" + url + "\",\"MaxNumberOfMessages\":10,"
                + "\"VisibilityTimeout\":0,\"MessageSystemAttributeNames\":[\"All\"]}")
                .statusCode(200)
                .body("Messages", hasSize(3))
                .body("Messages.find { it.Body == 'good' }.Attributes.AWSTraceHeader", equalTo(ROOT))
                .body("Messages.find { it.Body == 'bad' }.Attributes?.AWSTraceHeader", nullValue())
                .body("Messages.find { it.Body == 'number' }.Attributes?.AWSTraceHeader", nullValue());
    }

    @Test
    void queryTraceHeaderIsKeptOnlyWhenValid() {
        String url = queryQueue("checks-query-trace");
        String[][] cases = {{"bad", "String", "abc"}, {"number", "Number", "1"}, {"good", "String", ROOT}};
        for (String[] c : cases) {
            query("SendMessage", url, params("MessageBody", c[0], "MessageSystemAttribute.1.Name", "AWSTraceHeader",
                    "MessageSystemAttribute.1.Value.DataType", c[1],
                    "MessageSystemAttribute.1.Value.StringValue", c[2])).statusCode(200);
        }
        String xml = query("ReceiveMessage", url, params("MaxNumberOfMessages", "10", "VisibilityTimeout", "0",
                "MessageSystemAttributeName.1", "All"))
                .statusCode(200)
                .body("ReceiveMessageResponse.ReceiveMessageResult.Message.size()", equalTo(3))
                .body("ReceiveMessageResponse.ReceiveMessageResult.Message.find { it.Body == 'good' }"
                        + ".Attribute.find { it.Name == 'AWSTraceHeader' }.Value", equalTo(ROOT))
                .extract().asString();
        assertEquals(1, xml.split("<Name>AWSTraceHeader</Name>", -1).length - 1);
    }

    @Test
    void jsonSystemAttributesLimitIs65536Bytes() {
        String url = jsonQueue("checks-json-size");
        json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"x\","
                + sys("AWSTraceHeader", "String", header(65516)) + "}").statusCode(200);
        jsonError(json("SendMessage", "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"x\","
                        + sys("AWSTraceHeader", "String", header(65517)) + "}"),
                "InvalidParameterValue", "InvalidParameterValue",
                "One or more parameters are invalid. Reason: Message System Attributes must be shorter than 65536 bytes.");
    }

    @Test
    void querySystemAttributesLimitIs65536Bytes() {
        String url = queryQueue("checks-query-size");
        query("SendMessage", url, params("MessageBody", "x", "MessageSystemAttribute.1.Name", "AWSTraceHeader",
                "MessageSystemAttribute.1.Value.DataType", "String",
                "MessageSystemAttribute.1.Value.StringValue", header(65516))).statusCode(200);
        queryError(query("SendMessage", url, params("MessageBody", "x", "MessageSystemAttribute.1.Name",
                        "AWSTraceHeader", "MessageSystemAttribute.1.Value.DataType", "String",
                        "MessageSystemAttribute.1.Value.StringValue", header(65517))),
                "InvalidParameterValue",
                "One or more parameters are invalid. Reason: Message System Attributes must be shorter than 65536 bytes.");
    }

    @Test
    void jsonBatchReportsEntryFailures() {
        String url = jsonQueue("checks-json-batch");
        String body = "{\"QueueUrl\":\"" + url + "\",\"Entries\":["
                + "{\"Id\":\"ok\",\"MessageBody\":\"x\"},"
                + "{\"Id\":\"missing\"},"
                + "{\"Id\":\"empty\",\"MessageBody\":\"\"},"
                + "{\"Id\":\"foo\",\"MessageBody\":\"x\"," + sys("Foo", "String", "x") + "}]}";
        json("SendMessageBatch", body)
                .statusCode(200)
                .body("Successful", hasSize(1))
                .body("Successful[0].Id", equalTo("ok"))
                .body("Failed", hasSize(3))
                .body("Failed.find { it.Id == 'missing' }.Code", equalTo("MissingParameter"))
                .body("Failed.find { it.Id == 'missing' }.Message", equalTo(
                        "The request must contain the parameter SendMessageBatchRequestEntry.2.MessageBody."))
                .body("Failed.find { it.Id == 'empty' }.Code", equalTo("EmptyValue"))
                .body("Failed.find { it.Id == 'empty' }.Message", equalTo(
                        "No Value Found for SendMessageBatchRequestEntry.3.MessageBody."))
                .body("Failed.find { it.Id == 'foo' }.Code", equalTo("InvalidParameterValue"))
                .body("Failed.find { it.Id == 'foo' }.Message", equalTo(
                        "Message system attribute name 'Foo' is invalid."));
    }

    @Test
    void queryBatchReportsEntryFailures() {
        String url = queryQueue("checks-query-batch");
        String p = "SendMessageBatchRequestEntry.";
        query("SendMessageBatch", url, params(p + "1.Id", "ok", p + "1.MessageBody", "x",
                p + "2.Id", "missing",
                p + "3.Id", "empty", p + "3.MessageBody", "",
                p + "4.Id", "foo", p + "4.MessageBody", "x", p + "4.MessageSystemAttribute.1.Name", "Foo",
                p + "4.MessageSystemAttribute.1.Value.DataType", "String",
                p + "4.MessageSystemAttribute.1.Value.StringValue", "x"))
                .statusCode(200)
                .body("SendMessageBatchResponse.SendMessageBatchResult.SendMessageBatchResultEntry.Id", equalTo("ok"))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.size()", equalTo(3))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.find { it.Id == 'missing' }"
                        + ".Code", equalTo("MissingParameter"))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.find { it.Id == 'missing' }"
                        + ".Message", equalTo(
                        "The request must contain the parameter SendMessageBatchRequestEntry.2.MessageBody."))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.find { it.Id == 'empty' }"
                        + ".Code", equalTo("EmptyValue"))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.find { it.Id == 'empty' }"
                        + ".Message", equalTo("No Value Found for SendMessageBatchRequestEntry.3.MessageBody."))
                .body("SendMessageBatchResponse.SendMessageBatchResult.BatchResultErrorEntry.find { it.Id == 'foo' }"
                        + ".Message", equalTo("Message system attribute name 'Foo' is invalid."));
    }

    @Test
    void batchRefusesListValuesAsAWhole() {
        String jsonUrl = jsonQueue("checks-json-batch-list");
        jsonError(json("SendMessageBatch", "{\"QueueUrl\":\"" + jsonUrl + "\",\"Entries\":["
                        + "{\"Id\":\"a\",\"MessageBody\":\"x\"},"
                        + "{\"Id\":\"b\",\"MessageBody\":\"x\",\"MessageAttributes\":{\"a\":{\"DataType\":\"String\","
                        + "\"StringListValues\":[]}}}]}"),
                "UnsupportedOperation", "AWS.SimpleQueueService.UnsupportedOperation", LIST_BATCH);
        String queryUrl = queryQueue("checks-query-batch-list");
        String p = "SendMessageBatchRequestEntry.";
        queryError(query("SendMessageBatch", queryUrl, params(p + "1.Id", "a", p + "1.MessageBody", "x",
                        p + "2.Id", "b", p + "2.MessageBody", "x", p + "2.MessageAttribute.1.Name", "a",
                        p + "2.MessageAttribute.1.Value.StringListValue.1", "v")),
                "AWS.SimpleQueueService.UnsupportedOperation", LIST_BATCH);
    }

    @Test
    void jsonFifoSendsWithAMissingOrInvalidIdAreRefused() {
        String url = fifoQueue("checks-json-ids.fifo");
        String send = "{\"QueueUrl\":\"" + url + "\",\"MessageBody\":\"x\"";
        String group = ",\"MessageGroupId\":\"g\"";
        jsonError(json("SendMessage", send + "}"), MISSING_PARAMETER_TYPE, "MissingParameter", MISSING_GROUP_ID);
        jsonError(json("SendMessage", send + ",\"MessageGroupId\":\"\"}"),
                "MissingParameter", "MissingParameter", MISSING_GROUP_ID);
        jsonError(json("SendMessage", send + group + "}"),
                INVALID_PARAMETER_TYPE, "InvalidParameterValue", MISSING_DEDUPLICATION_ID);
        jsonError(json("SendMessage", send + group + ",\"MessageDeduplicationId\":\"" + TOO_LONG_ID + "\"}"),
                INVALID_PARAMETER_TYPE, "InvalidParameterValue", invalid("MessageDeduplicationId", TOO_LONG_ID));
        jsonError(json("SendMessage", send + group + ",\"MessageDeduplicationId\":\"\"}"),
                "InvalidParameterValue", "InvalidParameterValue", invalid("MessageDeduplicationId", ""));
        jsonError(json("SendMessage", send + ",\"MessageGroupId\":\"" + TOO_LONG_ID + "\"}"),
                "InvalidParameterValue", "InvalidParameterValue", invalid("MessageGroupId", TOO_LONG_ID));
        String batch = "{\"QueueUrl\":\"" + url + "\",\"Entries\":["
                + "{\"Id\":\"a\",\"MessageBody\":\"x\"" + group + ",\"MessageDeduplicationId\":\"d\"},"
                + "{\"Id\":\"b\",\"MessageBody\":\"x\"" + group;
        jsonError(json("SendMessageBatch", batch + "}]}"),
                INVALID_PARAMETER_TYPE, "InvalidParameterValue", MISSING_DEDUPLICATION_ID);
        jsonError(json("SendMessageBatch", batch + ",\"MessageDeduplicationId\":\"" + TOO_LONG_ID + "\"}]}"),
                "InvalidParameterValue", "InvalidParameterValue", invalidInBatch("MessageDeduplicationId"));
        assertEmpty(url);
    }

    @Test
    void sdkKeepsTheQueryCodesForFifoSendRefusals() {
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            String url = fifoQueue("checks-sdk-" + UUID.randomUUID() + ".fifo");
            try {
                assertAwsError("MissingParameter", 400, MISSING_GROUP_ID,
                        () -> sqs.sendMessage(b -> b.queueUrl(url).messageBody("x")));
                assertAwsError("InvalidParameterValue", 400, MISSING_DEDUPLICATION_ID,
                        () -> sqs.sendMessageBatch(b -> b.queueUrl(url).entries(SendMessageBatchRequestEntry.builder()
                                .id("a").messageBody("x").messageGroupId("g").build())));
                AwsServiceException error = assertAwsError("InvalidParameterValue", 400,
                        invalid("MessageDeduplicationId", TOO_LONG_ID),
                        () -> sqs.sendMessage(b -> b.queueUrl(url).messageBody("x").messageGroupId("g")
                                .messageDeduplicationId(TOO_LONG_ID)));
                assertEquals(INVALID_PARAMETER_TYPE, JacksonConfig.jsonMapper()
                        .readTree(error.awsErrorDetails().rawResponse().asByteArray()).path("__type").asString());
            } finally {
                sqs.deleteQueue(b -> b.queueUrl(url));
            }
        }
    }

    @Test
    void queryFifoSendsWithAMissingOrInvalidIdAreRefused() {
        String url = fifoQueue("checks-query-ids.fifo");
        queryError(query("SendMessage", url, params("MessageBody", "x")), "MissingParameter", MISSING_GROUP_ID);
        queryError(query("SendMessage", url, params("MessageBody", "x", "MessageGroupId", "g")),
                "InvalidParameterValue", MISSING_DEDUPLICATION_ID);
        queryError(query("SendMessage", url, params("MessageBody", "x", "MessageGroupId", "g",
                        "MessageDeduplicationId", TOO_LONG_ID)),
                "InvalidParameterValue", invalid("MessageDeduplicationId", TOO_LONG_ID));
        String p = "SendMessageBatchRequestEntry.";
        queryError(query("SendMessageBatch", url, params(
                        p + "1.Id", "a", p + "1.MessageBody", "x", p + "1.MessageGroupId", "g",
                        p + "1.MessageDeduplicationId", "d",
                        p + "2.Id", "b", p + "2.MessageBody", "x", p + "2.MessageGroupId", "g")),
                "InvalidParameterValue", MISSING_DEDUPLICATION_ID);
        assertEmpty(url);
    }

    private static void assertEmpty(String url) {
        json("GetQueueAttributes", "{\"QueueUrl\":\"" + url
                + "\",\"AttributeNames\":[\"ApproximateNumberOfMessages\"]}")
                .statusCode(200)
                .body("Attributes.ApproximateNumberOfMessages", equalTo("0"));
    }

    private static String jsonBatch(String url, int valueLength) {
        return "{\"QueueUrl\":\"" + url + "\",\"Entries\":["
                + "{\"Id\":\"a\",\"MessageBody\":\"x\"," + sys("AWSTraceHeader", "String", header(valueLength)) + "},"
                + "{\"Id\":\"b\",\"MessageBody\":\"x\"," + sys("AWSTraceHeader", "String", header(valueLength)) + "}]}";
    }

    @Test
    void jsonBatchSystemAttributesLimitIs65536Bytes() {
        String url = jsonQueue("checks-json-batch-size");
        json("SendMessageBatch", jsonBatch(url, 32748)).statusCode(200).body("Successful", hasSize(2));
        jsonError(json("SendMessageBatch", jsonBatch(url, 32749)), "BatchRequestTooLong",
                "AWS.SimpleQueueService.BatchRequestTooLong",
                "65538 bytes sent. Message system attributes of batch requests must not be longer than 65536 bytes.");
    }

    @Test
    void queryBatchSystemAttributesLimitIs65536Bytes() {
        String url = queryQueue("checks-query-batch-size");
        String p = "SendMessageBatchRequestEntry.";
        for (int length : new int[] {32748, 32749}) {
            Map<String, String> params = params();
            for (int i = 1; i <= 2; i++) {
                params.put(p + i + ".Id", "id" + i);
                params.put(p + i + ".MessageBody", "x");
                params.put(p + i + ".MessageSystemAttribute.1.Name", "AWSTraceHeader");
                params.put(p + i + ".MessageSystemAttribute.1.Value.DataType", "String");
                params.put(p + i + ".MessageSystemAttribute.1.Value.StringValue", header(length));
            }
            ValidatableResponse response = query("SendMessageBatch", url, params);
            if (length == 32748) {
                response.statusCode(200).body(containsString("SendMessageBatchResultEntry"));
            } else {
                queryError(response, "AWS.SimpleQueueService.BatchRequestTooLong",
                        "65538 bytes sent. Message system attributes of batch requests must not be longer than "
                                + "65536 bytes.");
            }
        }
    }
}
