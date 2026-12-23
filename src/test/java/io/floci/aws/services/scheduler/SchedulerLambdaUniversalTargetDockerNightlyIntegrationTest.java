package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.FilteredLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.ResourceNotFoundException;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.Runtime;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class SchedulerLambdaUniversalTargetDockerNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/SchedulerInvoke";
    private static final String UNIVERSAL_INVOKE = "arn:aws:scheduler:::aws-sdk:lambda:invoke";
    private static final Duration DEADLINE = Duration.ofSeconds(90);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String HANDLER = """
            exports.handler = async (event) => {
              console.log('EVENT ' + JSON.stringify(event));
              return {ok: true};
            };
            """;

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    private SchedulerTestHarness harness;

    @BeforeEach
    void setUp() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.isAvailable(), "Docker daemon must be available for the function");
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() throws Exception {
        if (harness != null) {
            harness.cleanUp();
        }
    }

    @Test
    void payloadArrivesAsTheEventAndAMissingPayloadArrivesAsAnEmptyObject() throws Exception {
        String function = "sched-fn-" + UUID.randomUUID().toString().substring(0, 8);
        String marker = UUID.randomUUID().toString();
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1);
             CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), ACCOUNT,
                     Region.US_EAST_1)) {
            createFunction(lambda, function);
            try {
                fire("{\"InvocationType\":\"Event\",\"FunctionName\":\"" + function + "\",\"Qualifier\":\"$LATEST\","
                        + "\"Payload\":\"{\\\"m\\\":\\\"" + marker + "\\\"}\"}", null);

                List<JsonNode> events = await().atMost(DEADLINE).pollInterval(Duration.ofMillis(500))
                        .until(() -> events(logs, function), found -> found.size() >= 1);
                assertEquals(marker, events.get(0).path("m").asString(), events.toString());

                fire("{\"InvocationType\":\"Event\",\"FunctionName\":\"" + function + "\"}", null);

                List<JsonNode> both = await().atMost(DEADLINE).pollInterval(Duration.ofMillis(500))
                        .until(() -> events(logs, function), found -> found.size() >= 2);
                assertEquals(2, both.size(), both.toString());
                assertEquals("{}", both.get(1).toString());
            } finally {
                lambda.deleteFunction(request -> request.functionName(function));
            }
        }
    }

    @Test
    void aQualifierThatDiffersFromTheFunctionNameQualifierGoesToTheDeadLetterQueue() {
        String function = "sched-fn-" + UUID.randomUUID().toString().substring(0, 8);
        String dlqName = uniqueName("sched-fn-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String functionArn = createFunction(lambda, function);
            try {
                fire("{\"InvocationType\":\"Event\",\"FunctionName\":\"" + functionArn
                        + ":7\",\"Qualifier\":\"1\"}", dlqName);

                List<Message> dead = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION);
                assertEquals(1, dead.size());
                Message message = dead.get(0);
                assertEquals("InvalidParameterValueException",
                        message.getMessageAttributes().get("ERROR_CODE").getStringValue());
                assertEquals("The derived qualifier from the function name does not match the specified qualifier.",
                        message.getMessageAttributes().get("ERROR_MESSAGE").getStringValue());
                assertEquals("0", message.getMessageAttributes().get("RETRY_ATTEMPTS").getStringValue());
            } finally {
                lambda.deleteFunction(request -> request.functionName(function));
            }
        }
    }

    private static String createFunction(LambdaClient lambda, String function) {
        try {
            return lambda.createFunction(request -> request.functionName(function)
                    .runtime(Runtime.NODEJS20_X).handler("index.handler").role(ROLE).timeout(10)
                    .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(HANDLER)))))
                    .functionArn();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private void fire(String input, String dlqName) {
        harness.fireOnce(UNIVERSAL_INVOKE, input, dlqName);
    }

    private static List<JsonNode> events(CloudWatchLogsClient logs, String function) throws Exception {
        List<FilteredLogEvent> found;
        try {
            found = logs.filterLogEvents(request -> request.logGroupName("/aws/lambda/" + function)).events();
        } catch (ResourceNotFoundException notYet) {
            return List.of();
        }
        List<JsonNode> events = new ArrayList<>();
        for (FilteredLogEvent event : found) {
            int start = event.message().indexOf("EVENT ");
            if (start >= 0) {
                events.add(MAPPER.readTree(event.message().substring(start + "EVENT ".length())));
            }
        }
        return events;
    }
}
