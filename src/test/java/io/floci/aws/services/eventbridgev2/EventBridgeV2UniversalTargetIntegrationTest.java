package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.eventbridgev2.EventBridgeV2Client;
import software.amazon.awssdk.services.eventbridgev2.model.CreateSubscriberRequest;
import software.amazon.awssdk.services.eventbridgev2.model.DescribeSubscriberResponse;
import software.amazon.awssdk.services.eventbridgev2.model.InvalidInputException;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.Runtime;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.NoSuchKeyException;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.services.eventbridgev2.EventBridgeV2SdkFixture.receive;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A subscriber with a universal target, through the SDKs. */
@QuarkusTest
class EventBridgeV2UniversalTargetIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/EventBusDelivery";
    private static final String SEND_MESSAGE = "arn:aws:events:::aws-sdk:sqs:sendMessage";
    private static final String P = "Input evaluation failed for aws-sdk:sqs:sendMessage: ";

    private static SqsClient sqs;
    private static EventBridgeV2Client events;
    private static DynamoDbClient dynamoDb;
    private static S3Client s3;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void openClients() {
        if (events != null) {
            return;
        }
        sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
        dynamoDb = AwsTestClients.create(DynamoDbClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        events = AwsTestClients.create(EventBridgeV2Client.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterAll
    static void closeClients() {
        sqs.close();
        events.close();
        dynamoDb.close();
        s3.close();
    }

    private record Scenario(String targetUrl, String deadUrl, String bus) {
    }

    private Scenario start() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String targetUrl = queue("v2-usi-target-" + suffix);
        String deadUrl = queue("v2-usi-dead-" + suffix);
        String bus = events.createEventBus(r -> r.name("v2-usi-" + suffix)).eventBusArn();
        cleanup.register(() -> events.deleteEventBus(r -> r.eventBusArn(bus)));
        return new Scenario(targetUrl, deadUrl, bus);
    }

    private String queue(String name) {
        String url = sqs.createQueue(r -> r.queueName(name)).queueUrl();
        cleanup.register(() -> sqs.deleteQueue(r -> r.queueUrl(url)));
        return url;
    }

    private String subscribe(Scenario scenario, String input, int maxRetryAttempts) {
        return subscribe(scenario, SEND_MESSAGE, input, maxRetryAttempts);
    }

    private String subscribe(Scenario scenario, String targetArn, String input, int maxRetryAttempts) {
        String arn = events.createSubscriber(r -> r.name("usi-" + UUID.randomUUID().toString().substring(0, 8))
                .eventBusArn(scenario.bus())
                .invokeConfiguration(invoke -> invoke.targetArn(targetArn).roleArn(ROLE)
                        .universalTargetParameters(parameters -> parameters.input(input)))
                .batchConfiguration(batch -> batch.maxBatchSize(1).maxBatchWindowInSeconds(0))
                .retryPolicy(policy -> policy.maxRetryAttempts(maxRetryAttempts))
                .onFailureConfiguration(failure -> failure.arn(queueArn(scenario.deadUrl())))).subscriberArn();
        cleanup.register(() -> events.deleteSubscriber(r -> r.subscriberArn(arn)));
        return arn;
    }

    private static String queueArn(String queueUrl) {
        return sqs.getQueueAttributes(r -> r.queueUrl(queueUrl).attributeNames(QueueAttributeName.QUEUE_ARN))
                .attributes().get(QueueAttributeName.QUEUE_ARN);
    }

    private static void put(Scenario scenario) {
        events.putEvents(r -> r.eventBusArn(scenario.bus()).entries(entry -> entry.source("com.shop")
                .detailType("Order Placed").detail("{\"id\":\"o-1\"}")));
    }

    private static JsonNode json(String value) {
        return JacksonConfig.jsonMapper().readTree(value);
    }

    private static JsonNode record(Scenario scenario) {
        return json(receive(sqs, scenario.deadUrl()).getFirst().body());
    }

    @Test
    void anExpressionInput_sendsTheEventsAsAJsonArrayToTheQueue() {
        Scenario scenario = start();
        String input = "{% {\"QueueUrl\": \"" + scenario.targetUrl() + "\", \"MessageBody\": $string($events)} %}";
        String subscriberArn = subscribe(scenario, input, 0);

        put(scenario);

        JsonNode delivered = json(receive(sqs, scenario.targetUrl()).getFirst().body());
        assertEquals(1, delivered.size());
        assertEquals("o-1", delivered.at("/0/Data/detail/id").asString());
        assertEquals("com.shop", delivered.at("/0/Data/source").asString());
        assertTrue(delivered.path(0).has("Metadata"));
        assertTrue(delivered.path(0).has("SystemMetadata"));
        DescribeSubscriberResponse described = events.describeSubscriber(r -> r.subscriberArn(subscriberArn));
        assertEquals(SEND_MESSAGE, described.invokeConfiguration().targetArn());
        assertEquals(input, described.invokeConfiguration().universalTargetParameters().input());
        assertEquals(1, described.batchConfiguration().maxBatchSize());
        assertEquals(0, described.batchConfiguration().maxBatchWindowInSeconds());
        assertNull(described.transformer());
    }

    @Test
    void aFixedInput_arrivesAsWritten_withAnExpressionStringInsideItLeftAlone() {
        Scenario scenario = start();
        subscribe(scenario, "{\"QueueUrl\": \"" + scenario.targetUrl() + "\", \"MessageBody\": \"{% $events %}\"}", 0);

        put(scenario);

        assertEquals("{% $events %}", receive(sqs, scenario.targetUrl()).getFirst().body());
    }

    @Test
    void anInputThatLacksTheMembers_leavesACustomerValidationRecord() {
        Scenario scenario = start();
        String subscriberArn = subscribe(scenario, "{% {} %}", 0);

        put(scenario);

        JsonNode record = record(scenario);
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        assertEquals(P + "Request is missing required field(s) for aws-sdk:sqs:sendMessage: QueueUrl, MessageBody",
                record.path("errorMessage").asString());
        assertEquals(SEND_MESSAGE, record.path("targetArn").asString());
        assertEquals(subscriberArn, record.path("subscriberArn").asString());
        assertEquals("MaximumRetryAttempts", record.path("exhaustedRetryCondition").asString());
        assertEquals(List.of(), sqs.receiveMessage(r -> r.queueUrl(scenario.targetUrl())).messages());
    }

    @Test
    void aQueueThatDoesNotExist_leavesTheSqsErrorWithItsRequestId() {
        Scenario scenario = start();
        String missing = scenario.targetUrl() + "-missing";
        subscribe(scenario, "{\"QueueUrl\": \"" + missing + "\", \"MessageBody\": \"b\"}", 0);

        put(scenario);

        JsonNode record = record(scenario);
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        assertEquals(requestId, UUID.fromString(requestId).toString());
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        String message = record.path("errorMessage").asString();
        assertTrue(message.endsWith(" (Service: Sqs, Status Code: 400, Request ID: " + requestId
                + ") (SDK Attempt Count: 1)"), message);
    }

    @Test
    void anActionOfAJsonService_isCalled() {
        Scenario scenario = start();
        String table = "v2-usi-" + UUID.randomUUID();
        dynamoDb.createTable(r -> r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                .keySchema(key -> key.attributeName("id").keyType(KeyType.HASH))
                .attributeDefinitions(id -> id.attributeName("id").attributeType(ScalarAttributeType.S)));
        cleanup.register(() -> dynamoDb.deleteTable(r -> r.tableName(table)));
        subscribe(scenario, "arn:aws:events:::aws-sdk:dynamodb:putItem", "{% {\"TableName\": \"" + table
                + "\", \"Item\": {\"id\": {\"S\": $events[0].Data.detail.id}, \"done\": {\"Bool\": true}}} %}", 0);

        put(scenario);

        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> assertEquals(
                Map.of("id", AttributeValue.fromS("o-1"), "done", AttributeValue.fromBool(true)),
                dynamoDb.getItem(r -> r.tableName(table).key(Map.of("id", AttributeValue.fromS("o-1")))).item()));
    }

    @Test
    void theBodyOfPutObject_isStoredAsJsonText() {
        Scenario scenario = start();
        String bucket = "v2-usi-" + UUID.randomUUID();
        s3.createBucket(r -> r.bucket(bucket));
        cleanup.register(() -> s3.deleteBucket(r -> r.bucket(bucket)));
        cleanup.register(() -> s3.deleteObject(r -> r.bucket(bucket).key("a")));
        subscribe(scenario, "arn:aws:events:::aws-sdk:s3:putObject",
                "{\"Bucket\":\"" + bucket + "\",\"Key\":\"a\",\"Body\":\"h\u00e9\"}", 0);

        put(scenario);

        await().atMost(Duration.ofSeconds(20)).ignoreException(NoSuchKeyException.class).untilAsserted(() -> {
            ResponseBytes<GetObjectResponse> object = s3.getObjectAsBytes(r -> r.bucket(bucket).key("a"));
            assertEquals("\"h\u00e9\"", object.asUtf8String());
            assertEquals("text/plain; charset=UTF-8", object.response().contentType());
        });
    }

    @Test
    void anErrorOfS3_alsoNamesItsExtendedRequestId() {
        Scenario scenario = start();
        subscribe(scenario, "arn:aws:events:::aws-sdk:s3:deleteBucket", "{\"Bucket\":\"v2-usi-missing\"}", 0);

        put(scenario);

        JsonNode record = record(scenario);
        assertEquals("CUSTOMER_VALIDATION", record.path("errorCode").asString());
        String requestId = record.at("/failedMessages/0/targetRequestId").asString();
        String message = record.path("errorMessage").asString();
        assertTrue(message.matches("The specified bucket does not exist\\.? \\(Service: S3, Status Code: 404, "
                + "Request ID: " + requestId + ", Extended Request ID: [^)]+\\) \\(SDK Attempt Count: 1\\)"), message);
    }

    @Test
    void aFunctionWithoutConcurrencyLeft_leavesAThrottlingRecord() {
        Scenario scenario = start();
        String function = "v2-usi-" + UUID.randomUUID();
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            lambda.createFunction(r -> r.functionName(function).runtime(Runtime.NODEJS22_X).handler("index.handler")
                    .role(ROLE).code(code -> code.zipFile(SdkBytes.fromByteArray(
                            LambdaCodeFixtures.nodeJsZip("exports.handler = async () => ({});")))));
            try {
                lambda.putFunctionConcurrency(r -> r.functionName(function).reservedConcurrentExecutions(0));
                subscribe(scenario, "arn:aws:events:::aws-sdk:lambda:invoke",
                        "{\"FunctionName\":\"" + function + "\"}", 0);

                put(scenario);

                JsonNode record = record(scenario);
                assertEquals("THROTTLING", record.path("errorCode").asString());
                String message = record.path("errorMessage").asString();
                assertTrue(message.startsWith("Rate Exceeded. (Service: Lambda, Status Code: 429, "), message);
            } finally {
                lambda.deleteFunction(r -> r.functionName(function));
            }
        }
    }

    @Test
    void theCreateChecks_refuseWhatAwsRefuses() {
        Scenario scenario = start();
        String put = "{\"TableName\":\"t\",\"Item\":{}}";

        assertRefused(scenario, "arn:aws:events:::aws-sdk:dynamodb:getItem", "{\"TableName\":\"t\",\"Key\":{}}", true,
                "getItem API is not supported");
        assertRefused(scenario, "arn:aws:events:::aws-sdk:dynamodb:frobnicate", "{}", true,
                "The api frobnicate is not valid for the service dynamodb");
        assertRefused(scenario, "arn:aws:events:::aws-sdk:dynamodb:putItem", "{}", true,
                "UniversalTargetParameters.Input is missing required field(s): Item, TableName");
        assertRefused(scenario, "arn:aws:events:::aws-sdk:dynamodb:putItem", put, false,
                "BatchConfiguration must be provided with valid MaxBatchSize and MaxBatchWindow values for USI "
                        + "targets");
        assertRefused(scenario, "arn:aws:events:::aws-sdk:appflow:startFlow", "{\"FlowName\":\"f\"}", true,
                "Floci delivers EventBridge V2 events to a universal target only when it serves the target's service. "
                        + "It does not serve that of arn:aws:events:::aws-sdk:appflow:startFlow.");
    }

    private static void assertRefused(Scenario scenario, String targetArn, String input, boolean withBatch,
                                      String message) {
        Consumer<CreateSubscriberRequest.Builder> request = r -> {
            r.name("usi-refused").eventBusArn(scenario.bus())
                    .invokeConfiguration(invoke -> invoke.targetArn(targetArn).roleArn(ROLE)
                            .universalTargetParameters(parameters -> parameters.input(input)));
            if (withBatch) {
                r.batchConfiguration(batch -> batch.maxBatchSize(1).maxBatchWindowInSeconds(0));
            }
        };
        InvalidInputException e = assertThrows(InvalidInputException.class, () -> events.createSubscriber(request));
        assertEquals(message, e.awsErrorDetails().errorMessage());
    }
}
