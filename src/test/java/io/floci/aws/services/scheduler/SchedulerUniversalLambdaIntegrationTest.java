package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.stream.Stream;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.attribute;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

@QuarkusTest
class SchedulerUniversalLambdaIntegrationTest {

    private static final String UNIVERSAL_INVOKE = "arn:aws:scheduler:::aws-sdk:lambda:invoke";
    private static final String MISSING_FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:sched-missing";
    private static final String PARSE_PREFIX = "Could not parse request body into json: Could not parse payload into json: ";
    private static final String SOURCE = " at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled)";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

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
    void createHarness() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() {
        harness.cleanUp();
    }

    static Stream<Arguments> payloadsThatAreNotJson() {
        return Stream.of(
                Arguments.of("x", "Unrecognized token 'x': was expecting (JSON String, Number, Array, Object or token"
                        + " 'null', 'true' or 'false')\n" + SOURCE + "; line: 1, column: 1]"),
                Arguments.of("   ", "No payload content found"));
    }

    @ParameterizedTest
    @MethodSource("payloadsThatAreNotJson")
    void aPayloadThatIsNotJsonGoesToTheDeadLetterQueueBeforeTheFunctionIsLookedUp(String payload, String problem) {
        String input = input(payload);

        Message message = fire(input);

        assertEquals("InvalidRequestContentException", attribute(message, "ERROR_CODE"));
        assertEquals(PARSE_PREFIX + problem, attribute(message, "ERROR_MESSAGE"));
        assertEquals("0", attribute(message, "RETRY_ATTEMPTS"));
        assertFalse(message.getMessageAttributes().containsKey("EXHAUSTED_RETRY_CONDITION"));
        assertEquals(input, message.getBody());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{} x", "{\"a\":1}{\"b\":2}"})
    void aPayloadWhoseFirstValueIsJsonReachesTheFunctionLookup(String payload) {
        Message message = fire(input(payload));

        assertEquals("ResourceNotFoundException", attribute(message, "ERROR_CODE"));
    }

    private Message fire(String input) {
        String dlqName = uniqueName("ulambda-dlq");
        String dlqUrl = harness.createQueue(dlqName);
        harness.fireOnce(UNIVERSAL_INVOKE, input, dlqName);
        return harness.deadLetter(dlqUrl);
    }

    private static String input(String payload) {
        return MAPPER.createObjectNode()
                .put("FunctionName", MISSING_FUNCTION)
                .put("InvocationType", "Event")
                .put("Payload", payload)
                .toString();
    }
}
