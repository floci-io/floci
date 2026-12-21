package io.floci.aws.testing;

import io.floci.aws.core.common.JacksonConfig;
import io.restassured.response.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;

/**
 * An SQS queue that an EventBridge rule on a Region's default bus sends its matching events to, set
 * up over the AWS wire, so a test can read back the events a service published. Give the rule a
 * pattern, or a Region, of the test's own, so no other test's events reach the queue, and close it,
 * which removes the rule and the queue. The calls send AWS JSON, so the test class runs
 * {@link RestAssuredJsonUtils#configureAwsContentTypes()} first.
 */
public final class EventRuleQueue implements AutoCloseable {

    private static final String SQS_CONTENT_TYPE = "application/x-amz-json-1.0";
    private static final String EVENTS_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String TARGET_ID = "1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final String account;
    private final String region;
    private final String name;
    private final String url;

    private EventRuleQueue(String account, String region, String name, String url) {
        this.account = account;
        this.region = region;
        this.name = name;
        this.url = url;
    }

    /** A queue named {@code name}, and a rule of the same name sending it the events {@code pattern} matches. */
    public static EventRuleQueue route(String region, String name, String pattern) {
        return route("AKID", region, name, pattern);
    }

    /**
     * The same route to a queue created with {@code queueAttributes}, whose target carries
     * {@code messageGroupId} when it is not null, as a FIFO queue needs.
     */
    public static EventRuleQueue route(String region, String name, String pattern,
                                       Map<String, String> queueAttributes, String messageGroupId) {
        return route("AKID", region, name, pattern, queueAttributes, messageGroupId);
    }

    /** The same route in the selected {@code account}, including reads and cleanup. */
    public static EventRuleQueue route(String account, String region, String name, String pattern) {
        return route(account, region, name, pattern, Map.of(), null);
    }

    private static EventRuleQueue route(String account, String region, String name, String pattern,
                                        Map<String, String> queueAttributes, String messageGroupId) {
        ObjectNode create = MAPPER.createObjectNode().put("QueueName", name);
        if (!queueAttributes.isEmpty()) {
            ObjectNode attributes = create.putObject("Attributes");
            for (Map.Entry<String, String> attribute : queueAttributes.entrySet()) {
                attributes.put(attribute.getKey(), attribute.getValue());
            }
        }
        String url = call(account, region, "sqs", "AmazonSQS.CreateQueue", SQS_CONTENT_TYPE, create)
                .jsonPath().getString("QueueUrl");
        EventRuleQueue queue = new EventRuleQueue(account, region, name, url);
        try {
            ObjectNode attributes = MAPPER.createObjectNode().put("QueueUrl", url);
            attributes.putArray("AttributeNames").add("QueueArn");
            String arn = call(account, region, "sqs", "AmazonSQS.GetQueueAttributes", SQS_CONTENT_TYPE, attributes)
                    .jsonPath().getString("Attributes.QueueArn");
            call(account, region, "events", "AWSEvents.PutRule", EVENTS_CONTENT_TYPE,
                    MAPPER.createObjectNode().put("Name", name).put("EventPattern", pattern));
            ObjectNode targets = MAPPER.createObjectNode().put("Rule", name);
            ObjectNode target = targets.putArray("Targets").addObject().put("Id", TARGET_ID).put("Arn", arn);
            if (messageGroupId != null) {
                target.putObject("SqsParameters").put("MessageGroupId", messageGroupId);
            }
            call(account, region, "events", "AWSEvents.PutTargets", EVENTS_CONTENT_TYPE, targets);
            return queue;
        } catch (RuntimeException | AssertionError failure) {
            try {
                queue.close();
            } catch (RuntimeException | AssertionError cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    /**
     * The events on the queue, as they arrived (a standard queue does not promise their order), each
     * deleted once read. EventBridge delivers to an SQS target before the call that published the event
     * returns, so they are all there once the calls under test have returned.
     */
    public List<JsonNode> drain() throws Exception {
        List<JsonNode> events = new ArrayList<>();
        ObjectNode receive = MAPPER.createObjectNode().put("QueueUrl", url).put("MaxNumberOfMessages", 10)
                .put("WaitTimeSeconds", 0);
        while (true) {
            Response response = call(account, region, "sqs", "AmazonSQS.ReceiveMessage", SQS_CONTENT_TYPE, receive);
            JsonNode messages = MAPPER.readTree(response.asString()).path("Messages");
            if (messages.isEmpty()) {
                return events;
            }
            for (JsonNode message : messages) {
                events.add(MAPPER.readTree(message.path("Body").asString()));
                call(account, region, "sqs", "AmazonSQS.DeleteMessage", SQS_CONTENT_TYPE, MAPPER.createObjectNode()
                        .put("QueueUrl", url).put("ReceiptHandle", message.path("ReceiptHandle").asString()));
            }
        }
    }

    /** The value SQS reports for the queue attribute {@code attributeName}. */
    public String queueAttribute(String attributeName) {
        ObjectNode request = MAPPER.createObjectNode().put("QueueUrl", url);
        request.putArray("AttributeNames").add(attributeName);
        return call(account, region, "sqs", "AmazonSQS.GetQueueAttributes", SQS_CONTENT_TYPE, request)
                .jsonPath().getString("Attributes." + attributeName);
    }

    /** Removes the rule's target, the rule and the queue. */
    @Override
    public void close() {
        ObjectNode targets = MAPPER.createObjectNode().put("Rule", name);
        targets.putArray("Ids").add(TARGET_ID);
        try {
            call(account, region, "events", "AWSEvents.RemoveTargets", EVENTS_CONTENT_TYPE, targets);
        } finally {
            try {
                call(account, region, "events", "AWSEvents.DeleteRule", EVENTS_CONTENT_TYPE,
                        MAPPER.createObjectNode().put("Name", name));
            } finally {
                call(account, region, "sqs", "AmazonSQS.DeleteQueue", SQS_CONTENT_TYPE,
                        MAPPER.createObjectNode().put("QueueUrl", url));
            }
        }
    }

    private static Response call(String account, String region, String service, String target,
                                  String contentType, JsonNode body) {
        Response response = given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account + "/20260215/" + region + "/" + service
                        + "/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", target)
                .contentType(contentType)
                .body(body.toString())
                .when().post("/");
        response.then().statusCode(200);
        return response;
    }
}
