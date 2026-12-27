package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.EventBridgePutRawEventsParameters;
import io.floci.aws.services.scheduler.model.SageMakerPipelineParameters;
import io.floci.aws.services.scheduler.model.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SchedulerRequestShapesTest {

    private static final String SOURCE_PATTERN =
            "(?=[/\\.\\-_A-Za-z0-9]+)((?!aws\\.).*)|(\\$(\\.[\\w_-]+(\\[(\\d+|\\*)\\])*)*)";

    static Stream<Arguments> refusedEvents() {
        String longType = "d".repeat(129);
        String longSource = "s".repeat(257);
        return Stream.of(
                Arguments.of(null, "s", "Value null at '%s.detailType'", "Member must not be null"),
                Arguments.of("d", null, "Value null at '%s.source'", "Member must not be null"),
                Arguments.of("", "s", "Value '' at '%s.detailType'",
                        "Member must have length greater than or equal to 1"),
                Arguments.of(longType, "s", "Value '" + longType + "' at '%s.detailType'",
                        "Member must have length less than or equal to 128"),
                Arguments.of("d", longSource, "Value '" + longSource + "' at '%s.source'",
                        "Member must have length less than or equal to 256"),
                Arguments.of("d", "aws.ec2", "Value 'aws.ec2' at '%s.source'",
                        "Member must satisfy regular expression pattern: " + SOURCE_PATTERN),
                Arguments.of("d", " s", "Value ' s' at '%s.source'",
                        "Member must satisfy regular expression pattern: " + SOURCE_PATTERN));
    }

    @ParameterizedTest
    @MethodSource("refusedEvents")
    void eventParametersOutsideTheModelAreRefused(String detailType, String source, String value, String constraint) {
        assertRefused(value.formatted("target.eventBridgePutEventsV2Parameters"), constraint,
                events(detailType, source));
    }

    static Stream<Arguments> acceptedEvents() {
        return Stream.of(
                Arguments.of("d".repeat(128), "s".repeat(256)),
                Arguments.of("d", "awsome"),
                Arguments.of("<aws.scheduler.execution-id>", "app.<aws.scheduler.execution-id>"));
    }

    @ParameterizedTest
    @MethodSource("acceptedEvents")
    void eventParametersInsideTheModelAreAccepted(String detailType, String source) {
        assertDoesNotThrow(() -> SchedulerRequestShapes.checkParameters(events(detailType, source)));
    }

    static Stream<Arguments> refusedMetadata() {
        String keyRules = "Map keys must satisfy constraint: [Member must have length less than or equal to 128, "
                + "Member must have length greater than or equal to 1, "
                + "Member must satisfy regular expression pattern: [^/]+]";
        String valueRules = "Map value must satisfy constraint: "
                + "[Member must have length greater than or equal to 1, Member must not be null]";
        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("app", null);
        return Stream.of(
                Arguments.of(Map.of("a/b", "v"), keyRules),
                Arguments.of(Map.of("", "v"), keyRules),
                Arguments.of(Map.of("k".repeat(129), "v"), keyRules),
                Arguments.of(Map.of("app", ""), valueRules),
                Arguments.of(nullValue, valueRules),
                Arguments.of(entries(101), "Member must have length less than or equal to 100"));
    }

    @ParameterizedTest
    @MethodSource("refusedMetadata")
    void metadataOutsideTheModelIsRefused(Map<String, String> metadata, String constraint) {
        Target target = rawEvents(metadata);
        assertRefused("Value '" + target.getEventBridgePutRawEventsParameters().metadata()
                + "' at 'target.eventBridgePutRawEventsParameters.metadata'", constraint, target);
    }

    static Stream<Map<String, String>> acceptedMetadata() {
        return Stream.of(Map.of(), entries(100), Map.of("k".repeat(128), "v".repeat(5000)));
    }

    @ParameterizedTest
    @MethodSource("acceptedMetadata")
    void metadataInsideTheModelIsAccepted(Map<String, String> metadata) {
        assertDoesNotThrow(() -> SchedulerRequestShapes.checkParameters(rawEvents(metadata)));
    }

    @Test
    void anEcsTargetNeedsATaskDefinition() {
        Target target = target();
        target.setEcsParameters(new EcsParameters());
        assertRefused("Value null at 'target.ecsParameters.taskDefinitionArn'", "Member must not be null", target);

        target.getEcsParameters().setTaskDefinitionArn("");
        assertRefused("Value '' at 'target.ecsParameters.taskDefinitionArn'",
                "Member must have length greater than or equal to 1", target);
    }

    @Test
    void aPipelineParameterIsNotNull() {
        Target target = target();
        target.setSageMakerPipelineParameters(new SageMakerPipelineParameters(Collections.singletonList(null)));
        AwsException refusal = assertThrows(AwsException.class, () -> SchedulerRequestShapes.checkParameters(target));
        assertEquals("ValidationException", refusal.getErrorCode());
        assertTrue(refusal.getMessage().contains("target.sageMakerPipelineParameters.pipelineParameterList"),
                refusal.getMessage());
    }

    @Test
    void aPipelineParameterNeedsANameAndAValue() {
        Target target = target();
        target.setSageMakerPipelineParameters(new SageMakerPipelineParameters(
                List.of(new SageMakerPipelineParameters.Parameter("n", "v"),
                        new SageMakerPipelineParameters.Parameter("n", null))));
        AwsException refusal = assertThrows(AwsException.class, () -> SchedulerRequestShapes.checkParameters(target));
        assertEquals("ValidationException", refusal.getErrorCode());
        assertTrue(refusal.getMessage().contains("Value null at 'target.sageMakerPipelineParameters."
                + "pipelineParameterList.2.member.value'"), refusal.getMessage());
    }

    private static void assertRefused(String value, String constraint, Target target) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> SchedulerRequestShapes.checkParameters(target));
        assertEquals("ValidationException", refusal.getErrorCode());
        assertEquals("1 validation error detected: " + value + " failed to satisfy constraint: " + constraint,
                refusal.getMessage());
    }

    private static Map<String, String> entries(int count) {
        return IntStream.range(0, count).boxed().collect(Collectors.toMap(i -> "k" + i, i -> "v"));
    }

    private static Target events(String detailType, String source) {
        Target target = target();
        target.setEventBridgePutEventsV2Parameters(new EventBridgePutEventsV2Parameters(detailType, source));
        return target;
    }

    private static Target rawEvents(Map<String, String> metadata) {
        Target target = target();
        target.setEventBridgePutRawEventsParameters(new EventBridgePutRawEventsParameters(metadata));
        return target;
    }

    private static Target target() {
        return new Target("arn:aws:events:us-east-1:000000000000:event-busv2/b/a1b2c3d4e5f6g7h8i9j0k1l2m",
                "arn:aws:iam::000000000000:role/scheduler-role", "{}", null);
    }
}
