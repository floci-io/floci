package io.floci.aws.services.cloudformation;

import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.lambda.LambdaExecutorService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.StreamDescription;
import software.amazon.awssdk.services.dynamodb.streams.DynamoDbStreamsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;

/**
 * A stack update changes, starts or stops the stream of a table. When a Lambda function reads the stream, it must get
 * what is written afterwards, whether the update works or rolls back. The stream, the trigger and its poller are
 * real. Only the function's container is replaced, by {@link #received}.
 */
@QuarkusTest
class CloudFormationDynamoDbStreamIntegrationTest {

    private static final String STACK_NAME = "STACK-NAME";

    /** A stack of a table, a function and the trigger between them, for each kind of table. */
    enum TableType {
        TABLE("Orders", "Trigger", """
                {
                  "Resources": {
                    "Orders": {
                      "Type": "AWS::DynamoDB::Table",
                      "Properties": {
                        "TableName": "STACK-NAME",
                        "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"}],
                        "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                        "BillingMode": "PAY_PER_REQUEST",
                        "TimeToLiveSpecification": {"AttributeName": "expiresAt", "Enabled": true},
                        "StreamSpecification": {"StreamViewType": "NEW_AND_OLD_IMAGES"}
                      }
                    },
                    "Handler": {
                      "Type": "AWS::Lambda::Function",
                      "Properties": {
                        "FunctionName": "STACK-NAME",
                        "Runtime": "nodejs22.x",
                        "Handler": "index.handler",
                        "Role": "arn:aws:iam::000000000000:role/lambda-role",
                        "Code": {"ZipFile": "exports.handler = async () => {};"}
                      }
                    },
                    "Trigger": {
                      "Type": "AWS::Lambda::EventSourceMapping",
                      "Properties": {
                        "FunctionName": {"Ref": "Handler"},
                        "EventSourceArn": {"Fn::GetAtt": ["Orders", "StreamArn"]},
                        "StartingPosition": "TRIM_HORIZON"
                      }
                    }
                  }
                }
                """),
        /**
         * What CDK 2.264.0 writes for a {@code TableV2} with {@code dynamoStream}, {@code timeToLiveAttribute}, point in
         * time recovery and a tag, and a function with a {@code DynamoEventSource}: an {@code AWS::DynamoDB::GlobalTable}
         * with one replica. Another {@code dynamoStream} changes only the {@code StreamViewType} in it.
         */
        TABLE_V2("OrdersA9B65338", "HandlerDynamoDBEventSourceSOrdersB002CD824946BF25",
                resource("/cloudformation/cdk-table-v2-with-trigger.json"));

        final String table;
        final String trigger;
        final String template;

        TableType(String table, String trigger, String template) {
            this.table = table;
            this.trigger = trigger;
            this.template = template;
        }

        private static String resource(String path) {
            try (InputStream in = TableType.class.getResourceAsStream(path)) {
                return new String(in.readAllBytes(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
    }

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-view-type");

    @InjectMock
    LambdaExecutorService executor;

    @InjectSpy
    DynamoDbService dynamoDb;

    @Inject
    ObjectMapper mapper;

    /** The stream records the function was called with, in order. */
    private final List<JsonNode> received = new CopyOnWriteArrayList<>();

    @BeforeEach
    void recordWhatTheFunctionReceives() {
        when(executor.invoke(any(), any(), eq(InvocationType.RequestResponse))).thenAnswer(call -> {
            mapper.readTree(call.<byte[]>getArgument(1)).path("Records").forEach(received::add);
            return new InvokeResult(200, null, new byte[0], null, "request");
        });
    }

    @ParameterizedTest
    @EnumSource
    void afterAnUpdateTheFunctionReceivesTheNewStream(TableType type) {
        stack.create(template(type, "NEW_AND_OLD_IMAGES").toString());
        String oldStream = latestStream();
        putOrder("before");
        JsonNode before = awaitReceived("before");
        assertEquals(oldStream, before.path("eventSourceARN").asString());
        assertTrue(before.path("dynamodb").has("NewImage"));

        stack.update(template(type, "KEYS_ONLY").toString(), "UPDATE_COMPLETE");

        String newStream = latestStream();
        assertNotEquals(oldStream, newStream);
        assertStream(oldStream, "DISABLED", "NEW_AND_OLD_IMAGES");
        assertStream(newStream, "ENABLED", "KEYS_ONLY");
        assertEquals(newStream, onlyTrigger().eventSourceArn());

        putOrder("after");
        JsonNode after = awaitReceived("after");
        assertEquals(newStream, after.path("eventSourceARN").asString());
        // The same event, only without the image: a function that reads NewImage has to be changed with the view type.
        assertEquals("KEYS_ONLY", after.path("dynamodb").path("StreamViewType").asString());
        assertFalse(after.path("dynamodb").has("NewImage"));
    }

    @ParameterizedTest
    @EnumSource
    void afterAFailedUpdateTheFunctionReceivesTheOriginalStreamAgain(TableType type) {
        stack.create(template(type, "NEW_AND_OLD_IMAGES").toString());
        String originalStream = latestStream();
        String trigger = onlyTrigger().uuid();
        putOrder("before-rollback");
        awaitReceived("before-rollback");

        stack.update(failingAfter(type.trigger, template(type, "KEYS_ONLY")), "UPDATE_ROLLBACK_COMPLETE");

        putOrder("after-rollback");
        JsonNode after = awaitReceived("after-rollback");
        assertEquals(originalStream, after.path("eventSourceARN").asString());
        assertTrue(after.path("dynamodb").has("NewImage"));

        assertEquals(originalStream, latestStream());
        assertStream(originalStream, "ENABLED", "NEW_AND_OLD_IMAGES");
        assertStream(onlyStreamBesides(originalStream), "DISABLED", "KEYS_ONLY");
        assertEquals(trigger, onlyTrigger().uuid());
        assertEquals(1, receivedWithKey("before-rollback").size(), "a record from before the update is not sent again");
    }

    /** The first rollback fails, and the user asks for it again with ContinueUpdateRollback. */
    @ParameterizedTest
    @EnumSource
    void afterARetriedRollbackTheFunctionReceivesTheOriginalStreamAgain(TableType type) {
        stack.create(template(type, "NEW_AND_OLD_IMAGES").toString());
        String originalStream = latestStream();
        doThrow(new IllegalStateException("simulated restore failure")).doCallRealMethod()
                .when(dynamoDb).restoreStream(eq(stack.name()), eq(originalStream), any(), any());
        stack.update(failingAfter(type.trigger, template(type, "KEYS_ONLY")), "UPDATE_ROLLBACK_FAILED");

        CfnStackWaits.continueUpdateRollback(stack.name(), null);
        CfnStackWaits.awaitStatus(stack.name(), "UPDATE_ROLLBACK_COMPLETE");

        putOrder("after-retry");
        assertEquals(originalStream, awaitReceived("after-retry").path("eventSourceARN").asString());
        assertEquals(originalStream, latestStream());
        assertStream(originalStream, "ENABLED", "NEW_AND_OLD_IMAGES");
    }

    @ParameterizedTest
    @EnumSource
    void anUpdateThatKeepsTheViewTypeKeepsTheStreamAndTheTrigger(TableType type) {
        ObjectNode template = template(type, "KEYS_ONLY");
        stack.create(template.toString());
        String stream = latestStream();
        String trigger = onlyTrigger().uuid();

        ((ObjectNode) tableProperties(type, template).path("TimeToLiveSpecification")).put("Enabled", false);
        stack.update(template.toString(), "UPDATE_COMPLETE");

        assertEquals(stream, latestStream());
        assertEquals(trigger, onlyTrigger().uuid());
    }

    @ParameterizedTest
    @EnumSource
    void aFailedUpdateThatTurnsTheStreamOffTurnsItOnAgain(TableType type) {
        ObjectNode template = onlyTheTable(type, template(type, "NEW_IMAGE"));
        stack.create(template.toString());
        String stream = latestStream();

        tableProperties(type, template).remove("StreamSpecification");
        stack.update(failingAfter(type.table, template), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(stream, latestStream());
        assertStream(stream, "ENABLED", "NEW_IMAGE");
    }

    @ParameterizedTest
    @EnumSource
    void aFailedUpdateThatTurnsTheStreamOnTurnsItOffAgain(TableType type) {
        ObjectNode template = onlyTheTable(type, template(type, "NEW_IMAGE"));
        JsonNode stream = tableProperties(type, template).remove("StreamSpecification");
        stack.create(template.toString());

        tableProperties(type, template).set("StreamSpecification", stream);
        stack.update(failingAfter(type.table, template), "UPDATE_ROLLBACK_COMPLETE");

        assertStream(latestStream(), "DISABLED", "NEW_IMAGE");
        assertNull(stack.client(DynamoDbClient.builder())
                .describeTable(request -> request.tableName(stack.name())).table().streamSpecification());
    }

    private ObjectNode template(TableType type, String viewType) {
        return (ObjectNode) mapper.readTree(type.template.replace(STACK_NAME, stack.name())
                .replace("NEW_AND_OLD_IMAGES", viewType));
    }

    private static ObjectNode tableProperties(TableType type, ObjectNode template) {
        return (ObjectNode) template.path("Resources").path(type.table).path("Properties");
    }

    private static ObjectNode onlyTheTable(TableType type, ObjectNode template) {
        ((ObjectNode) template.path("Resources")).retain(type.table);
        return template;
    }

    /** {@code template} with one more resource, which fails after {@code logicalId} is done. */
    private String failingAfter(String logicalId, ObjectNode template) {
        String failing = CfnStackWaits.failingResourceAfter(logicalId);
        ((ObjectNode) template.path("Resources"))
                .setAll((ObjectNode) mapper.readTree("{" + failing.substring(failing.indexOf('"')) + "}"));
        return template.toString();
    }

    private void putOrder(String key) {
        stack.client(DynamoDbClient.builder())
                .putItem(request -> request.tableName(stack.name()).item(Map.of("pk", AttributeValue.fromS(key))));
    }

    private JsonNode awaitReceived(String key) {
        await("the function receives " + key).atMost(Duration.ofSeconds(15))
                .until(() -> !receivedWithKey(key).isEmpty());
        return receivedWithKey(key).getFirst();
    }

    private List<JsonNode> receivedWithKey(String key) {
        return received.stream()
                .filter(record -> key.equals(record.path("dynamodb").path("Keys").path("pk").path("S").asString()))
                .toList();
    }

    private String latestStream() {
        return stack.client(DynamoDbClient.builder())
                .describeTable(request -> request.tableName(stack.name())).table().latestStreamArn();
    }

    /** The stream a failed update left, which shows that the update had changed the view type before it failed. */
    private String onlyStreamBesides(String streamArn) {
        List<String> others = stack.client(DynamoDbStreamsClient.builder())
                .listStreams(request -> request.tableName(stack.name())).streams().stream()
                .map(stream -> stream.streamArn()).filter(arn -> !arn.equals(streamArn)).toList();
        assertEquals(1, others.size());
        return others.getFirst();
    }

    private void assertStream(String streamArn, String status, String viewType) {
        StreamDescription stream = stack.client(DynamoDbStreamsClient.builder())
                .describeStream(request -> request.streamArn(streamArn)).streamDescription();
        assertEquals(status, stream.streamStatusAsString());
        assertEquals(viewType, stream.streamViewTypeAsString());
    }

    private EventSourceMappingConfiguration onlyTrigger() {
        List<EventSourceMappingConfiguration> triggers = stack.client(LambdaClient.builder())
                .listEventSourceMappings(request -> request.functionName(stack.name())).eventSourceMappings();
        assertEquals(1, triggers.size());
        return triggers.getFirst();
    }
}
