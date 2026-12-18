package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.FilterConfiguration;
import software.amazon.awssdk.services.eventbridgev2.model.PutEventsRequestEntry;
import software.amazon.awssdk.services.eventbridgev2.model.PutEventsResponse;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.Runtime;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.MessageAttributeValue;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Subscribers invoking a real function: it logs what it was invoked as and the array of events it received, and
 * the test reads that back from the function's log group.
 */
@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EventBridgeV2LambdaDeliveryDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/EventBusDelivery";
    private static final Duration DEADLINE = Duration.ofSeconds(90);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String HANDLER = """
            exports.handler = async (events, context) => {
              for (const event of [].concat(events)) {
                if ((event['detail-type'] || (event.Data || {})['detail-type']) === 'fail') {
                  throw new Error('fail');
                }
              }
              console.log('EVENTS ' + JSON.stringify({arn: context.invokedFunctionArn, events}));
              return {ok: true};
            };
            """;

    @BeforeEach
    void requireDocker() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available for the function");
    }

    @Test
    void subscribersInvokeARealFunctionWithTheEventsTheyMatched() throws Exception {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String function = "v2-target-" + suffix;
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1);
             EventBridgeV2Client events = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT,
                     Region.US_EAST_1);
             CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), ACCOUNT,
                     Region.US_EAST_1);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String functionArn = lambda.createFunction(request -> request.functionName(function)
                    .runtime(Runtime.NODEJS20_X).handler("index.handler").role(ROLE).timeout(10)
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(HANDLER)))))
                    .functionArn();
            String version = lambda.publishVersion(request -> request.functionName(function)).version();
            lambda.createAlias(request -> request.functionName(function).name("live").functionVersion(version));
            String bus = events.createEventBus(request -> request.name("v2-lambda-" + suffix)).eventBusArn();
            String queueUrl = sqs.createQueue(request -> request.queueName("v2-dead-" + suffix)).queueUrl();
            String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                    .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
            try {
                events.createSubscriber(request -> request.name("raw").eventBusArn(bus)
                        .invokeConfiguration(invoke -> invoke.targetArn(functionArn).roleArn(ROLE))
                        .filterConfiguration(filter("raw")));
                events.createSubscriber(request -> request.name("meta").eventBusArn(bus)
                        .invokeConfiguration(invoke -> invoke.targetArn(functionArn).roleArn(ROLE)
                                .lambdaParameters(parameters -> parameters.qualifier("live").invocationType("EVENT")))
                        .transformer(transformer -> transformer.type("WITH_METADATA"))
                        .batchConfiguration(batch -> batch.maxBatchSize(1))
                        .filterConfiguration(filter("meta")));
                events.createSubscriber(request -> request.name("jsonata").eventBusArn(bus)
                        .invokeConfiguration(invoke -> invoke.targetArn(functionArn).roleArn(ROLE))
                        .transformer(transformer -> transformer.type("JSONATA").jsonataConfiguration(
                                jsonata -> jsonata.expression("{% {'jsonata': $events.Data.detail.n} %}")))
                        .batchConfiguration(batch -> batch.maxBatchSize(1))
                        .filterConfiguration(filter("jsonata")));
                events.createSubscriber(request -> request.name("fail").eventBusArn(bus)
                        .invokeConfiguration(invoke -> invoke.targetArn(functionArn).roleArn(ROLE))
                        .retryPolicy(policy -> policy.maxRetryAttempts(1))
                        .onFailureConfiguration(failure -> failure.arn(queueArn))
                        .filterConfiguration(filter("fail")));

                List<PutEventsRequestEntry> entries = new ArrayList<>();
                for (int i = 0; i < 3; i++) {
                    entries.add(entry("raw", "{\"n\":" + i + "}"));
                }
                entries.add(entry("meta", "{\"n\":9}"));
                entries.add(entry("jsonata", "{\"n\":5}"));
                entries.add(entry("fail", "{\"n\":7}"));
                PutEventsResponse published = events.putEvents(request -> request.eventBusArn(bus).entries(entries));

                List<JsonNode> invocations = await().atMost(DEADLINE).pollInterval(Duration.ofMillis(500))
                        .until(() -> invocations(logs, function), found -> found.size() >= 3);

                JsonNode raw = invocations.stream().filter(invocation -> functionArn.equals(
                        invocation.path("arn").asString()) && invocation.path("events").isArray()).findFirst()
                        .orElseThrow(() -> new AssertionError("no raw invocation: " + invocations));
                assertEquals(3, raw.path("events").size(), raw.toString());
                for (int i = 0; i < 3; i++) {
                    JsonNode event = raw.path("events").get(i);
                    assertEquals("raw", event.path("detail-type").asString(), event.toString());
                    assertEquals("floci.test", event.path("source").asString(), event.toString());
                    assertEquals(i, event.at("/detail/n").asInt(), event.toString());
                }
                JsonNode meta = invocations.stream().filter(invocation -> invocation.path("arn").asString()
                        .startsWith(functionArn + ":")).findFirst()
                        .orElseThrow(() -> new AssertionError("no qualified invocation: " + invocations));
                assertTrue(meta.path("events").isObject(), meta.toString());
                JsonNode withMetadata = meta.path("events");
                assertEquals("meta", withMetadata.at("/Data/detail-type").asString(), withMetadata.toString());
                assertEquals(9, withMetadata.at("/Data/detail/n").asInt(), withMetadata.toString());
                assertTrue(withMetadata.path("Metadata").isObject(), withMetadata.toString());
                assertEquals("meta", withMetadata.at("/SystemMetadata/aws:DetailType").asString(),
                        withMetadata.toString());
                JsonNode jsonata = invocations.stream().filter(invocation -> functionArn.equals(
                        invocation.path("arn").asString()) && invocation.path("events").has("jsonata")).findFirst()
                        .orElseThrow(() -> new AssertionError("no JSONata invocation: " + invocations));
                assertEquals(5, jsonata.at("/events/jsonata").asInt(), jsonata.toString());
                assertEquals(3, invocations.size(), "one invocation for each subscriber");

                List<Message> deadLetters = await().atMost(DEADLINE).pollInterval(Duration.ofMillis(500))
                        .until(() -> sqs.receiveMessage(request -> request.queueUrl(queueUrl)
                                .messageAttributeNames("All").waitTimeSeconds(0)).messages(),
                                found -> !found.isEmpty());
                assertEquals(1, deadLetters.size(), deadLetters.toString());
                JsonNode deadLetter = MAPPER.readTree(deadLetters.getFirst().body());
                assertEquals("COMPUTE_EXECUTION_ERROR", deadLetter.path("errorCode").asString(), deadLetter.toString());
                assertEquals("MaximumRetryAttempts", deadLetter.path("exhaustedRetryCondition").asString(),
                        deadLetter.toString());
                assertEquals(1, deadLetter.path("retryAttempts").asInt(), deadLetter.toString());
                assertEquals(published.entries().get(entries.size() - 1).eventId(),
                        deadLetter.at("/failedMessages/0/eventId").asString(), deadLetter.toString());
                Map<String, MessageAttributeValue> attributes = deadLetters.getFirst().messageAttributes();
                assertEquals(Set.of("BUS_ARN", "SUBSCRIBER_ARN", "TARGET_ARN", "ERROR_CODE", "ERROR_MESSAGE",
                        "EXHAUSTED_RETRY_CONDITION", "RETRY_ATTEMPTS"), attributes.keySet());
                assertEquals(bus, attributes.get("BUS_ARN").stringValue());
                assertEquals(functionArn, attributes.get("TARGET_ARN").stringValue());
                assertEquals("COMPUTE_EXECUTION_ERROR", attributes.get("ERROR_CODE").stringValue());
                assertEquals("MaximumRetryAttempts", attributes.get("EXHAUSTED_RETRY_CONDITION").stringValue());
                assertEquals("1", attributes.get("RETRY_ATTEMPTS").stringValue());
            } finally {
                events.listSubscribers(request -> request.eventBusArn(bus)).subscribers()
                        .forEach(subscriber -> events.deleteSubscriber(request -> request
                                .subscriberArn(subscriber.subscriberArn())));
                events.deleteEventBus(request -> request.eventBusArn(bus));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
                lambda.deleteFunction(request -> request.functionName(function));
            }
        }
    }

    private static FilterConfiguration filter(String detailType) {
        return FilterConfiguration.builder()
                .filters(pattern -> pattern.scope("DATA").pattern("{\"detail-type\":[\"" + detailType + "\"]}"))
                .build();
    }

    private static PutEventsRequestEntry entry(String detailType, String detail) {
        return PutEventsRequestEntry.builder().source("floci.test").detailType(detailType).detail(detail).build();
    }

    private static List<JsonNode> invocations(CloudWatchLogsClient logs, String function) throws Exception {
        List<FilteredLogEvent> found;
        try {
            found = logs.filterLogEvents(request -> request.logGroupName("/aws/lambda/" + function)).events();
        } catch (ResourceNotFoundException notYet) {
            return List.of();
        }
        List<JsonNode> invocations = new ArrayList<>();
        for (FilteredLogEvent event : found) {
            int start = event.message().indexOf("EVENTS ");
            if (start >= 0) {
                invocations.add(MAPPER.readTree(event.message().substring(start + "EVENTS ".length())));
            }
        }
        return invocations;
    }
}
