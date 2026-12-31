package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.pipes.FilterPatternCheck;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.DescribeSubscriberResponse;
import software.amazon.awssdk.services.eventbridgev2.model.FilterScope;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidInputException;
import software.amazon.awssdk.services.eventbridgev2.model.InvocationType;
import software.amazon.awssdk.services.eventbridgev2.model.InvokeConfiguration;
import software.amazon.awssdk.services.eventbridgev2.model.PutEventsResponse;
import software.amazon.awssdk.services.eventbridgev2.model.PutRawEventsResponse;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceAlreadyExistsException;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceInUseException;
import software.amazon.awssdk.services.eventbridgev2.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eventbridgev2.model.SnsMessageAttributeValue;
import software.amazon.awssdk.services.eventbridgev2.model.SqsMessageAttributeValue;
import software.amazon.awssdk.services.eventbridgev2.model.SubscriberState;
import software.amazon.awssdk.services.eventbridgev2.model.SubscriberSummary;
import software.amazon.awssdk.services.eventbridgev2.model.TransformerType;
import software.amazon.awssdk.services.eventbridgev2.model.UpdateSubscriberResponse;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An EventBridge V2 subscriber delivers the events its filters match to a queue or a topic, through the SDKs. */
@QuarkusTest
class EventBridgeV2SubscriberIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";

    @Test
    void aSubscriberDeliversTheEventsItsFiltersMatchToItsQueue() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-large-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-orders-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("large-orders").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                    .filterConfiguration(filters -> filters.filters(
                            filter -> filter.scope(FilterScope.DATA)
                                    .pattern("{\"detail\":{\"total\":[{\"numeric\":[\">\",500]}]}}"),
                            filter -> filter.scope(FilterScope.SYSTEM_METADATA)
                                    .pattern("{\"aws:Source\":[\"com.shop\"]}")))).subscriberArn();
            assertTrue(subscriber.contains(":subscriber/large-orders/"), subscriber);

            PutEventsResponse published = events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"total\":750,\"id\":\"o-1\"}"),
                    entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"total\":20,\"id\":\"o-2\"}"),
                    entry -> entry.source("com.other").detailType("Order Placed").detail("{\"total\":900,\"id\":\"o-3\"}")));
            assertEquals(0, published.failedEntryCount());
            assertEquals(3, published.entries().size());

            List<Message> messages = receive(sqs, queueUrl);
            assertEquals(1, messages.size(), messages.toString());
            JsonNode body = MAPPER.readTree(messages.getFirst().body());
            assertEquals("o-1", body.path("detail").path("id").asString());
            assertEquals("com.shop", body.path("source").asString());
            assertEquals("Order Placed", body.path("detail-type").asString());
            assertEquals(published.entries().getFirst().eventId(), body.path("id").asString());

            ResourceInUseException inUse = assertThrows(ResourceInUseException.class,
                    () -> events.deleteEventBus(request -> request.eventBusArn(bus)));
            assertEquals(409, inUse.statusCode());
            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            assertThrows(ResourceNotFoundException.class, () -> events.putEvents(request -> request.eventBusArn(bus)
                    .entries(entry -> entry.source("com.shop").detailType("Order Placed").detail("{}"))));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aSubscriberPublishesOneMessagePerEventToATopicWithItsParameters() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs(); SnsClient sns = sns()) {
            String rawUrl = sqs.createQueue(request -> request.queueName("v2-topic-raw-" + suffix)).queueUrl();
            String envelopeUrl = sqs.createQueue(request -> request.queueName("v2-topic-envelope-" + suffix)).queueUrl();
            String topicArn = sns.createTopic(request -> request.name("v2-topic-" + suffix)).topicArn();
            sns.subscribe(request -> request.topicArn(topicArn).protocol("sqs").endpoint(queueArn(sqs, rawUrl))
                    .attributes(Map.of("RawMessageDelivery", "true")));
            sns.subscribe(request -> request.topicArn(topicArn).protocol("sqs").endpoint(queueArn(sqs, envelopeUrl)));
            String bus = events.createEventBus(request -> request.name("v2-topic-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("topic").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(topicArn).roleArn(ROLE)
                            .snsParameters(parameters -> parameters.subject("{% 'order ' & $events.Data.detail.id %}")
                                    .messageAttributes(Map.of("id", SnsMessageAttributeValue.builder()
                                            .dataType("String").stringValue("{% $events.Data.detail.id %}")
                                            .build()))))).subscriberArn();
            try {
                events.putEvents(request -> request.eventBusArn(bus).entries(
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}"),
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-2\"}"),
                        entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-3\"}")));

                List<Message> raw = await().atMost(Duration.ofSeconds(10)).until(() -> receiveAll(sqs, rawUrl),
                        found -> found.size() == 3);
                assertEquals(Set.of("o-1", "o-2", "o-3"), raw.stream()
                        .map(message -> message.messageAttributes().get("id").stringValue()).collect(Collectors.toSet()));
                for (Message message : raw) {
                    assertEquals(message.messageAttributes().get("id").stringValue(),
                            MAPPER.readTree(message.body()).path("detail").path("id").asString());
                }
                List<Message> envelopes = await().atMost(Duration.ofSeconds(10)).until(() -> receiveAll(sqs, envelopeUrl),
                        found -> found.size() == 3);
                Set<String> subjects = new HashSet<>();
                for (Message message : envelopes) {
                    JsonNode envelope = MAPPER.readTree(message.body());
                    subjects.add(envelope.path("Subject").asString());
                    String id = MAPPER.readTree(envelope.path("Message").asString()).path("detail").path("id").asString();
                    assertEquals(id, envelope.path("MessageAttributes").path("id").path("Value").asString());
                }
                assertEquals(Set.of("order o-1", "order o-2", "order o-3"), subjects);
            } finally {
                events.deleteSubscriber(request -> request.subscriberArn(subscriber));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sns.deleteTopic(request -> request.topicArn(topicArn));
                sqs.deleteQueue(request -> request.queueUrl(rawUrl));
                sqs.deleteQueue(request -> request.queueUrl(envelopeUrl));
            }
        }
    }

    @Test
    void putRawEventsDeliversJsonAndBytesToAQueueAndRefusesAnEntryAlone() {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-raw-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-raw-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("tenant-a").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                    .filterConfiguration(filters -> filters.filters(
                            filter -> filter.scope(FilterScope.METADATA).pattern("{\"tenant\":[\"a\"]}")))).subscriberArn();

            PutRawEventsResponse published = events.putRawEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.data(SdkBytes.fromUtf8String("{\"n\":1.50}")).metadata(Map.of("tenant", "a"))
                            .systemMetadata(system -> system.contentType("application/json")),
                    entry -> entry.data(SdkBytes.fromByteArray(new byte[] {1, 2, 3})).metadata(Map.of("tenant", "a"))
                            .systemMetadata(system -> system.contentType("application/octet-stream")),
                    entry -> entry.data(SdkBytes.fromUtf8String("<x/>")).metadata(Map.of("tenant", "a"))
                            .systemMetadata(system -> system.contentType("application/xml")),
                    entry -> entry.data(SdkBytes.fromUtf8String("{\"n\":2}")).metadata(Map.of("tenant", "b"))
                            .systemMetadata(system -> system.contentType("application/json"))));

            assertEquals(1, published.failedEntryCount());
            assertEquals(List.of("PUBLISHED", "PUBLISHED", "null", "PUBLISHED"), published.entries().stream()
                    .map(entry -> String.valueOf(entry.successCodeAsString())).toList());
            assertEquals("ValidationError", published.entries().get(2).errorCode());
            assertEquals("Unsupported contentType: application/xml. Supported types: application/json, "
                    + "application/avro, application/protobuf, application/octet-stream.",
                    published.entries().get(2).errorMessage());
            assertEquals(Set.of("{\"n\":1.50}", "AQID"),
                    receive(sqs, queueUrl).stream().map(Message::body).collect(Collectors.toSet()));

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aMissingFunctionIsDeadLetteredToTheOnFailureQueue() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-dead-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-missing-" + suffix)).eventBusArn();
            String function = "arn:aws:lambda:us-east-1:000000000000:function:missing-" + suffix;
            String subscriber = events.createSubscriber(request -> request.name("missing").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(function).roleArn(ROLE))
                    .retryPolicy(policy -> policy.maxRetryAttempts(0))
                    .onFailureConfiguration(failure -> failure.arn(queueArn))).subscriberArn();

            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}")));

            List<Message> messages = await().atMost(Duration.ofSeconds(10))
                    .until(() -> sqs.receiveMessage(request -> request.queueUrl(queueUrl).waitTimeSeconds(0)
                            .messageAttributeNames("All")).messages(), found -> !found.isEmpty());
            assertEquals(1, messages.size(), messages.toString());
            JsonNode body = MAPPER.readTree(messages.getFirst().body());
            assertEquals("RESOURCE_NOT_FOUND", body.path("errorCode").asString(), body.toString());
            assertEquals("MaximumRetryAttempts", body.path("exhaustedRetryCondition").asString(), body.toString());
            assertTrue(body.path("retryAttempts").isNumber(), body.toString());
            assertEquals(0, body.path("retryAttempts").asInt(), body.toString());
            assertEquals(subscriber, body.path("subscriberArn").asString(), body.toString());
            assertEquals(function, body.path("targetArn").asString(), body.toString());
            assertFalse(body.at("/failedMessages/0/targetRequestId").asString().isEmpty(), body.toString());
            assertEquals("RESOURCE_NOT_FOUND",
                    messages.getFirst().messageAttributes().get("ERROR_CODE").stringValue());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aMissingQueueIsDeadLetteredToTheOnFailureQueue() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String deadUrl = sqs.createQueue(request -> request.queueName("v2-gone-dead-" + suffix)).queueUrl();
            String bus = events.createEventBus(request -> request.name("v2-gone-" + suffix)).eventBusArn();
            String missing = "arn:aws:sqs:us-east-1:000000000000:v2-gone-" + suffix;
            String subscriber = events.createSubscriber(request -> request.name("gone").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(missing).roleArn(ROLE))
                    .retryPolicy(policy -> policy.maxRetryAttempts(0))
                    .onFailureConfiguration(failure -> failure.arn(queueArn(sqs, deadUrl)))).subscriberArn();

            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}")));

            List<Message> messages = await().atMost(Duration.ofSeconds(10))
                    .until(() -> receive(sqs, deadUrl), found -> !found.isEmpty());
            assertEquals(1, messages.size(), messages.toString());
            JsonNode body = MAPPER.readTree(messages.getFirst().body());
            assertEquals("RESOURCE_NOT_FOUND", body.path("errorCode").asString(), body.toString());
            String requestId = body.at("/failedMessages/0/targetRequestId").asString();
            assertEquals("The specified queue does not exist. (Service: Sqs, Status Code: 400, Request ID: "
                    + requestId + ") (SDK Attempt Count: 1)", body.path("errorMessage").asString(), body.toString());
            assertEquals(missing, body.path("targetArn").asString(), body.toString());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(deadUrl));
        }
    }

    @Test
    void aDelayTheQueueRefusesDeliversTheOtherEventsAndDeadLettersAPartialBatchFailure() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-delay-" + suffix)).queueUrl();
            String deadUrl = sqs.createQueue(request -> request.queueName("v2-delay-dead-" + suffix)).queueUrl();
            String bus = events.createEventBus(request -> request.name("v2-delay-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("delay").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn(sqs, queueUrl)).roleArn(ROLE)
                            .sqsParameters(parameters -> parameters.delaySeconds("{% $events.Data.detail.delay %}")))
                    .retryPolicy(policy -> policy.maxRetryAttempts(0))
                    .onFailureConfiguration(failure -> failure.arn(queueArn(sqs, deadUrl)))).subscriberArn();

            PutEventsResponse published = events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-1\"}"),
                    entry -> entry.source("com.shop").detailType("Order Placed")
                            .detail("{\"id\":\"o-2\",\"delay\":\"9999\"}"),
                    entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"id\":\"o-3\"}")));

            List<String> ids = new ArrayList<>();
            for (Message message : receive(sqs, queueUrl)) {
                ids.add(MAPPER.readTree(message.body()).path("detail").path("id").asString());
            }
            assertEquals(List.of("o-1", "o-3"), ids);
            List<Message> messages = await().atMost(Duration.ofSeconds(10))
                    .until(() -> receive(sqs, deadUrl), found -> !found.isEmpty());
            assertEquals(1, messages.size(), messages.toString());
            JsonNode body = MAPPER.readTree(messages.getFirst().body());
            assertEquals("PARTIAL_BATCH_FAILURE", body.path("errorCode").asString(), body.toString());
            assertEquals("The target rejected one or more batch entries. Target error codes: InvalidParameterValue.",
                    body.path("errorMessage").asString(), body.toString());
            assertEquals(3, body.path("failedMessages").size(), body.toString());
            assertEquals(published.entries().get(1).eventId(), body.at("/failedMessages/1/eventId").asString());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            sqs.deleteQueue(request -> request.queueUrl(deadUrl));
        }
    }

    @Test
    void aJsonataSubscriberDeliversWhatItsExpressionsGiveAndDeadLettersAFailedTransformation() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-jsonata-" + suffix)).queueUrl();
            String failingUrl = sqs.createQueue(request -> request.queueName("v2-jsonata-failing-" + suffix)).queueUrl();
            String deadUrl = sqs.createQueue(request -> request.queueName("v2-jsonata-dead-" + suffix)).queueUrl();
            String bus = events.createEventBus(request -> request.name("v2-jsonata-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("jsonata").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn(sqs, queueUrl)).roleArn(ROLE)
                            .sqsParameters(parameters -> parameters.messageAttributes(Map.of(
                                    "{% 'k_' & $events.Data.detail.tag %}", SqsMessageAttributeValue.builder()
                                            .dataType("String").stringValue("{% $events.Data.detail.tag %}").build(),
                                    "literal", SqsMessageAttributeValue.builder().dataType("String")
                                            .stringValue("plain").build(),
                                    "bytes", SqsMessageAttributeValue.builder().dataType("Binary")
                                            .binaryValue("AQID").build()))))
                    .transformer(transformer -> transformer.type(TransformerType.JSONATA).jsonataConfiguration(
                            jsonata -> jsonata.expression("{% 'hello ' & $events.Data.detail.tag %}")))).subscriberArn();
            String failing = events.createSubscriber(request -> request.name("failing").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn(sqs, failingUrl)).roleArn(ROLE))
                    .transformer(transformer -> transformer.type(TransformerType.JSONATA).jsonataConfiguration(
                            jsonata -> jsonata.expression("{% $error('boom') %}")))
                    .retryPolicy(policy -> policy.maxRetryAttempts(0))
                    .onFailureConfiguration(failure -> failure.arn(queueArn(sqs, deadUrl)))).subscriberArn();

            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("com.shop").detailType("Order Placed").detail("{\"tag\":\"x\"}")));

            List<Message> messages = sqs.receiveMessage(request -> request.queueUrl(queueUrl).waitTimeSeconds(0)
                    .messageAttributeNames("All")).messages();
            assertEquals(1, messages.size(), messages.toString());
            assertEquals("hello x", messages.getFirst().body());
            Map<String, MessageAttributeValue> attributes = messages.getFirst().messageAttributes();
            assertEquals(Set.of("k_x", "literal", "bytes"), attributes.keySet());
            assertEquals("x", attributes.get("k_x").stringValue());
            assertEquals("plain", attributes.get("literal").stringValue());
            assertEquals(SdkBytes.fromByteArray(new byte[] {1, 2, 3}), attributes.get("bytes").binaryValue());
            assertEquals(List.of(), receive(sqs, failingUrl));

            List<Message> dead = await().atMost(Duration.ofSeconds(10))
                    .until(() -> receive(sqs, deadUrl), found -> !found.isEmpty());
            JsonNode body = MAPPER.readTree(dead.getFirst().body());
            assertEquals("INPUT_TRANSFORMATION_FAILURE", body.path("errorCode").asString(), body.toString());
            assertEquals("JSONata expression evaluation failed. D3137: boom", body.path("errorMessage").asString(),
                    body.toString());
            assertEquals(1, body.path("failedMessages").size(), body.toString());
            assertFalse(body.at("/failedMessages/0").has("targetRequestId"), body.toString());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteSubscriber(request -> request.subscriberArn(failing));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            sqs.deleteQueue(request -> request.queueUrl(failingUrl));
            sqs.deleteQueue(request -> request.queueUrl(deadUrl));
        }
    }

    @Test
    void aWithMetadataSubscriberReceivesTheDataAndItsMetadata() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-meta-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-meta-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("all").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                    .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))).subscriberArn();

            events.putEvents(request -> request.eventBusArn(bus).entries(entry -> entry.source("com.shop")
                    .detailType("Order Placed").detail("{\"id\":\"o-9\"}")
                    .systemMetadata(system -> system.eventGroupId("customer-1"))));

            List<Message> messages = receive(sqs, queueUrl);
            assertEquals(1, messages.size());
            JsonNode body = MAPPER.readTree(messages.getFirst().body());
            assertEquals("o-9", body.path("Data").path("detail").path("id").asString());
            assertTrue(body.path("Metadata").isObject() && body.path("Metadata").isEmpty(), body.toString());
            assertEquals("application/eventbridge+json", body.path("SystemMetadata").path("ContentType").asString());
            assertEquals("customer-1", body.path("SystemMetadata").path("EventGroupId").asString());
            assertEquals("LIVE", body.path("SystemMetadata").path("aws:DeliveryType").asString());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aSubscriberForwardsToAnotherBusWhoseSubscriberReceivesTheEventWithItsMetadata() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-fwd-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String source = events.createEventBus(request -> request.name("v2-fwd-from-" + suffix)).eventBusArn();
            String target = events.createEventBus(request -> request.name("v2-fwd-to-" + suffix)).eventBusArn();
            String forwarder = events.createSubscriber(request -> request.name("forward").eventBusArn(source)
                    .invokeConfiguration(invoke -> invoke.targetArn(target).roleArn(ROLE)
                            .eventBusV2Parameters(parameters -> parameters.metadata(
                                    Map.of("origin", "{% $events.Data.source %}"))))).subscriberArn();
            String receiver = events.createSubscriber(request -> request.name("receive").eventBusArn(target)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                    .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))).subscriberArn();

            events.putEvents(request -> request.eventBusArn(source).entries(entry -> entry.source("com.shop")
                    .detailType("Order Placed").detail("{\"id\":\"o-9\"}")));

            List<Message> received = await().atMost(Duration.ofSeconds(10))
                    .until(() -> receive(sqs, queueUrl), messages -> !messages.isEmpty());
            JsonNode body = MAPPER.readTree(received.getFirst().body());
            assertEquals("o-9", body.path("Data").path("detail").path("id").asString());
            assertEquals("com.shop", body.path("Metadata").path("origin").asString());
            assertNotEquals(body.path("Data").path("id").asString(), body.path("SystemMetadata").path("aws:EventId")
                    .asString());
            assertEquals("LIVE", body.path("SystemMetadata").path("aws:DeliveryType").asString());

            events.deleteSubscriber(request -> request.subscriberArn(forwarder));
            events.deleteSubscriber(request -> request.subscriberArn(receiver));
            events.deleteEventBus(request -> request.eventBusArn(source));
            events.deleteEventBus(request -> request.eventBusArn(target));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void putEventsFillsTheGroupAndDeduplicationIdsOfTheSystemMetadata() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-ids-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-ids-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("all").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                    .transformer(transformer -> transformer.type(TransformerType.WITH_METADATA))).subscriberArn();

            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("a").detailType("t").detail("{}")));
            JsonNode none = MAPPER.readTree(receive(sqs, queueUrl).getFirst().body()).path("SystemMetadata");
            String generated = none.path("DeduplicationId").asString();
            assertEquals(generated, UUID.fromString(generated).toString());
            assertEquals(generated, none.path("EventGroupId").asString());
            assertNotEquals(none.path("aws:EventId").asString(), generated);

            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("a").detailType("t").detail("{}")
                            .systemMetadata(system -> system.eventGroupId("g1"))));
            JsonNode groupOnly = MAPPER.readTree(receive(sqs, queueUrl).getFirst().body()).path("SystemMetadata");
            String deduplicationId = groupOnly.path("DeduplicationId").asString();
            assertEquals("g1", groupOnly.path("EventGroupId").asString());
            assertEquals(deduplicationId, UUID.fromString(deduplicationId).toString());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aStoppedSubscriberDeliversNothing() {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-stopped-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-stopped-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("paused").eventBusArn(bus)
                    .state(SubscriberState.STOPPED)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))).subscriberArn();

            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("a").detailType("t").detail("{}")));
            assertEquals(List.of(), receive(sqs, queueUrl));

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aSubscriberIsDescribedListedAndUpdatedInPlace() throws Exception {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-update-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-update-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("orders").eventBusArn(bus)
                    .description("all orders")
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))
                    .filterConfiguration(filters -> filters.filters(filter -> filter.scope(FilterScope.DATA)
                            .pattern("{\"source\":[\"com.shop\"]}")))).subscriberArn();

            DescribeSubscriberResponse described = events.describeSubscriber(request -> request
                    .subscriberArn(subscriber));
            assertEquals("orders", described.name());
            assertEquals(bus, described.eventBusArn());
            assertEquals(queueArn, described.invokeConfiguration().targetArn());
            assertEquals("all orders", described.description());
            assertEquals("{\"source\":[\"com.shop\"]}", described.filterConfiguration().filters().getFirst().pattern());
            assertEquals(SubscriberState.RUNNING, described.state());
            assertNull(described.revoked());
            // The SDK decodes these only from CBOR timestamps.
            assertNotNull(described.creationTime());
            assertNotNull(described.lastModifiedTime());

            SubscriberSummary listed = events.listSubscribers(request -> request.eventBusArn(bus)).subscribers()
                    .getFirst();
            assertEquals(subscriber, listed.subscriberArn());
            assertEquals(queueArn, listed.targetArn());
            assertEquals("000000000000", listed.subscriberAccountId());
            assertNotNull(listed.creationTime());

            UpdateSubscriberResponse updated = events.updateSubscriber(request -> request.subscriberArn(subscriber)
                    .filterConfiguration(filters -> filters.filters(filter -> filter.scope(FilterScope.DATA)
                            .pattern("{\"source\":[\"com.other\"]}"))));
            assertEquals(subscriber, updated.subscriberArn());
            assertNotNull(updated.lastModifiedTime());
            assertEquals("all orders", events.describeSubscriber(request -> request.subscriberArn(subscriber))
                    .description(), "what the update leaves out is kept");

            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("com.shop").detailType("t").detail("{\"id\":\"old\"}"),
                    entry -> entry.source("com.other").detailType("t").detail("{\"id\":\"new\"}")));
            List<Message> messages = receive(sqs, queueUrl);
            assertEquals(1, messages.size(), messages.toString());
            assertEquals("new", MAPPER.readTree(messages.getFirst().body()).path("detail").path("id").asString());

            events.updateSubscriber(request -> request.subscriberArn(subscriber).state(SubscriberState.STOPPED));
            sqs.deleteMessage(request -> request.queueUrl(queueUrl).receiptHandle(messages.getFirst().receiptHandle()));
            events.putEvents(request -> request.eventBusArn(bus).entries(
                    entry -> entry.source("com.other").detailType("t").detail("{}")));
            assertEquals(List.of(), receive(sqs, queueUrl));

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aSubscriberNameThatExistsOnTheBusIsRefused() {
        String suffix = suffix();
        try (EventBridgeV2Client events = events(); SqsClient sqs = sqs()) {
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-dup-" + suffix)).queueUrl();
            String queueArn = queueArn(sqs, queueUrl);
            String bus = events.createEventBus(request -> request.name("v2-dup-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("same").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))).subscriberArn();

            ResourceAlreadyExistsException e = assertThrows(ResourceAlreadyExistsException.class,
                    () -> events.createSubscriber(request -> request.name("same").eventBusArn(bus)
                            .invokeConfiguration(invoke -> invoke.targetArn(queueArn).roleArn(ROLE))));
            assertEquals(409, e.statusCode());
            assertEquals("Resource already exists", e.awsErrorDetails().errorMessage());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
            sqs.deleteQueue(request -> request.queueUrl(queueUrl));
        }
    }

    @Test
    void aFilterWithAWildcardIsRejected() {
        String suffix = suffix();
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-wild-" + suffix)).eventBusArn();
            InvalidInputException e = assertThrows(InvalidInputException.class, () -> events.createSubscriber(
                    request -> request.name("wild").eventBusArn(bus)
                            .invokeConfiguration(invoke -> invoke.roleArn(ROLE)
                                    .targetArn("arn:aws:sqs:us-east-1:000000000000:any"))
                            .filterConfiguration(filters -> filters.filters(filter -> filter.scope(FilterScope.DATA)
                                    .pattern("{\"source\":[{\"wildcard\":\"com.*\"}]}")))));
            assertEquals(FilterPatternCheck.WILDCARD_MESSAGE, e.awsErrorDetails().errorMessage());
            events.deleteEventBus(request -> request.eventBusArn(bus));
        }
    }

    @Test
    void aLambdaSubscriberIsCreatedAndDescribedAsGiven() {
        String suffix = suffix();
        String function = "arn:aws:lambda:us-east-1:000000000000:function:v2-handler-" + suffix;
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-lambda-" + suffix)).eventBusArn();
            String subscriber = events.createSubscriber(request -> request.name("fn").eventBusArn(bus)
                    .invokeConfiguration(invoke -> invoke.targetArn(function + ":live").roleArn(ROLE)
                            .lambdaParameters(lambda -> lambda.invocationType(InvocationType.EVENT)
                                    .qualifier("{% $events.Data.detail.q %}").invocationTimeoutSeconds("30")))
            ).subscriberArn();

            InvokeConfiguration described = events.describeSubscriber(request -> request.subscriberArn(subscriber))
                    .invokeConfiguration();
            assertEquals(function + ":live", described.targetArn());
            assertEquals(InvocationType.EVENT, described.lambdaParameters().invocationType());
            assertEquals("{% $events.Data.detail.q %}", described.lambdaParameters().qualifier());
            assertEquals("30", described.lambdaParameters().invocationTimeoutSeconds());
            assertNull(described.sqsParameters());

            events.deleteSubscriber(request -> request.subscriberArn(subscriber));
            events.deleteEventBus(request -> request.eventBusArn(bus));
        }
    }

    @Test
    void aLambdaSubscriberIsRefusedWithTheMeasuredMessages() {
        String suffix = suffix();
        String function = "arn:aws:lambda:us-east-1:000000000000:function:v2-handler-" + suffix;
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-refused-" + suffix)).eventBusArn();

            assertEquals("SqsParameters is not supported for target " + function + ". Expected LambdaParameters",
                    refused(events, bus, function, invoke -> invoke.sqsParameters(sqs -> sqs.messageGroupId("g"))));
            assertEquals("InvokeConfiguration.TargetArn: TargetArn must be in region us-east-1", refused(events, bus,
                    "arn:aws:lambda:eu-west-1:000000000000:function:f", invoke -> { }));
            assertEquals("Target resource account (123456789012) must match the subscriber account (000000000000)",
                    refused(events, bus, "arn:aws:lambda:us-east-1:123456789012:function:f", invoke -> { }));
            assertEquals("InvokeConfiguration.TargetArn: TargetArn resource must be of the form "
                    + "function:{name}[:{qualifier}]", refused(events, bus,
                    "arn:aws:lambda:us-east-1:000000000000:function", invoke -> { }));
            assertEquals("InvocationTimeoutSeconds must be between 1 and 30", refused(events, bus, function,
                    invoke -> invoke.lambdaParameters(lambda -> lambda.invocationTimeoutSeconds("31"))));
            assertEquals("InvocationTimeoutSeconds must be a valid integer or a JSONata expression", refused(events, bus,
                    function, invoke -> invoke.lambdaParameters(lambda -> lambda.invocationTimeoutSeconds("abc"))));
            assertEquals("1 validation error detected: Value at 'invokeConfiguration.lambdaParameters.invocationType' "
                    + "failed to satisfy constraint: Member must satisfy enum value set: [REQUEST_RESPONSE, EVENT]",
                    refused(events, bus, function,
                            invoke -> invoke.lambdaParameters(lambda -> lambda.invocationType("Event"))));

            events.deleteEventBus(request -> request.eventBusArn(bus));
        }
    }

    @Test
    void aDeadLetterQueueOfAnotherAccountIsRefusedWithTheMeasuredMessage() {
        String suffix = suffix();
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-dlq-refused-" + suffix)).eventBusArn();

            InvalidInputException e = assertThrows(InvalidInputException.class, () -> events.createSubscriber(
                    request -> request.name("refused").eventBusArn(bus)
                            .invokeConfiguration(invoke -> invoke
                                    .targetArn("arn:aws:lambda:us-east-1:000000000000:function:v2-handler-" + suffix)
                                    .roleArn(ROLE))
                            .onFailureConfiguration(failure -> failure
                                    .arn("arn:aws:sqs:us-east-1:123456789012:dead"))));
            assertEquals(400, e.statusCode());
            assertEquals("OnFailureConfiguration.Arn account '123456789012' must match the caller's account "
                    + "'000000000000'", e.awsErrorDetails().errorMessage());

            events.deleteEventBus(request -> request.eventBusArn(bus));
        }
    }

    @Test
    void aDeadLetterArnWithASlashedQueueNameIsRefusedWithTheModelPattern() {
        String suffix = suffix();
        String slashed = "arn:aws:sqs:us-east-1:000000000000:x/123456789012/victim";
        try (EventBridgeV2Client events = events()) {
            String bus = events.createEventBus(request -> request.name("v2-dlq-slashed-" + suffix)).eventBusArn();

            InvalidInputException e = assertThrows(InvalidInputException.class, () -> events.createSubscriber(
                    request -> request.name("refused").eventBusArn(bus)
                            .invokeConfiguration(invoke -> invoke
                                    .targetArn("arn:aws:lambda:us-east-1:000000000000:function:v2-handler-" + suffix)
                                    .roleArn(ROLE))
                            .onFailureConfiguration(failure -> failure.arn(slashed))));
            assertEquals(400, e.statusCode());
            assertEquals("1 validation error detected: Value '" + slashed + "' at 'onFailureConfiguration.arn' "
                    + "failed to satisfy constraint: Member must satisfy regular expression pattern: "
                    + "arn:aws(-[a-z0-9]+)*:sqs:[a-z][a-z0-9]*(-[a-z0-9]+)*:[0-9]{12}:"
                    + "([A-Za-z0-9_-]{1,80}|[A-Za-z0-9_-]{1,75}\\.fifo)(?![\\s\\S]).*",
                    e.awsErrorDetails().errorMessage());

            events.deleteEventBus(request -> request.eventBusArn(bus));
        }
    }

    private static String refused(EventBridgeV2Client events, String bus, String target,
                                  Consumer<InvokeConfiguration.Builder> parameters) {
        InvalidInputException e = assertThrows(InvalidInputException.class, () -> events.createSubscriber(
                request -> request.name("refused").eventBusArn(bus).invokeConfiguration(invoke -> {
                    invoke.targetArn(target).roleArn(ROLE);
                    parameters.accept(invoke);
                })));
        return e.awsErrorDetails().errorMessage();
    }

    /**
     * What is in the queue now. PutEvents answers only once its own deliveries are sent, so a look after
     * it sees everything the call delivered, and an empty look means it delivered nothing.
     */
    private static List<Message> receive(SqsClient sqs, String queueUrl) {
        return sqs.receiveMessage(request -> request.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(0))
                .messages();
    }

    private static List<Message> receiveAll(SqsClient sqs, String queueUrl) {
        return sqs.receiveMessage(request -> request.queueUrl(queueUrl).maxNumberOfMessages(10).waitTimeSeconds(0)
                .messageAttributeNames("All").visibilityTimeout(0)).messages();
    }

    private static SnsClient sns() {
        return SnsClient.builder()
                .endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static String queueArn(SqsClient sqs, String queueUrl) {
        return sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    private static EventBridgeV2Client events() {
        return EventBridgeV2Client.builder()
                .endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static SqsClient sqs() {
        return SqsClient.builder()
                .endpointOverride(endpoint())
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }

    private static URI endpoint() {
        return URI.create("http://localhost:" + RestAssured.port);
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
