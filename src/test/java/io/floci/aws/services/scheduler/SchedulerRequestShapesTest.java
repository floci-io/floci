package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.scheduler.model.AwsVpcConfiguration;
import io.floci.aws.services.scheduler.model.EcsParameters;
import io.floci.aws.services.scheduler.model.EventBridgePutEventsV2Parameters;
import io.floci.aws.services.scheduler.model.EventBridgePutRawEventsParameters;
import io.floci.aws.services.scheduler.model.FlexibleTimeWindow;
import io.floci.aws.services.scheduler.model.NetworkConfiguration;
import io.floci.aws.services.scheduler.model.SageMakerPipelineParameters;
import io.floci.aws.services.scheduler.model.ScheduleRequest;
import io.floci.aws.services.scheduler.model.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.scheduler.TargetCheckTestSupport.assertValidationException;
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
        assertDoesNotThrow(() -> SchedulerRequestShapes.checkConstraints(schedule(events(detailType, source))));
    }

    static Stream<Arguments> refusedMetadata() {
        String keyRules = "Map keys must satisfy constraint: [Member must have length less than or equal to 128, "
                + "Member must have length greater than or equal to 1, "
                + "Member must satisfy regular expression pattern: [^/]+]";
        String valueRules = "Map value must satisfy constraint: "
                + "[Member must have length greater than or equal to 1]";
        return Stream.of(
                Arguments.of(Map.of("a/b", "v"), keyRules),
                Arguments.of(Map.of("", "v"), keyRules),
                Arguments.of(Map.of("k".repeat(129), "v"), keyRules),
                Arguments.of(Map.of("app", ""), valueRules),
                Arguments.of(entries(101), "Member must have length less than or equal to 100"));
    }

    @ParameterizedTest
    @MethodSource("refusedMetadata")
    void metadataOutsideTheModelIsRefused(Map<String, String> metadata, String constraint) {
        Target target = rawEvents(metadata);
        assertRefused("Value '" + new HashMap<>(target.getEventBridgePutRawEventsParameters().metadata())
                + "' at 'target.eventBridgePutRawEventsParameters.metadata'", constraint, target);
    }

    @Test
    void metadataIsQuotedInTheOrderAwsQuotesIt() {
        assertRefused("Value '{zz=3, a=2, x-y=5, content-type=4, b/=1}' at "
                        + "'target.eventBridgePutRawEventsParameters.metadata'",
                "Map keys must satisfy constraint: [Member must have length less than or equal to 128, "
                        + "Member must have length greater than or equal to 1, "
                        + "Member must satisfy regular expression pattern: [^/]+]",
                rawEvents(Map.of("b/", "1", "a", "2", "zz", "3", "content-type", "4", "x-y", "5")));
    }

    static Stream<Map<String, String>> acceptedMetadata() {
        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("app", null);
        return Stream.of(Map.of(), entries(100), Map.of("k".repeat(128), "v".repeat(5000)), nullValue);
    }

    @ParameterizedTest
    @MethodSource("acceptedMetadata")
    void metadataInsideTheModelIsAccepted(Map<String, String> metadata) {
        assertDoesNotThrow(() -> SchedulerRequestShapes.checkConstraints(schedule(rawEvents(metadata))));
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

    static Stream<Arguments> refusedEcsTags() {
        String longText = "v".repeat(257);
        String keyRules = "Map keys must satisfy constraint: [Member must have length less than or equal to 128, "
                + "Member must have length greater than or equal to 1]";
        String valueRules = "Map value must satisfy constraint: [Member must have length less than or equal to 256, "
                + "Member must have length greater than or equal to 1";
        return Stream.of(
                Arguments.of(List.of(Map.of(longText, "core")), keyRules),
                Arguments.of(List.of(Map.of("key", "team", "value", "")), valueRules),
                Arguments.of(List.of(Map.of("key", "team", "value", longText)), valueRules),
                Arguments.of(Collections.nCopies(51, Map.of("key", "team", "value", "core")),
                        "Member must have length less than or equal to 50"));
    }

    @ParameterizedTest
    @MethodSource("refusedEcsTags")
    void ecsTagsOutsideTheModelAreRefused(List<Map<String, Object>> tags, String constraint) {
        Target target = ecs(parameters -> parameters.setTags(tags));
        AwsException refusal = assertThrows(AwsException.class,
                () -> SchedulerRequestShapes.checkConstraints(schedule(target)));
        assertEquals("ValidationException", refusal.getErrorCode());
        assertTrue(refusal.getMessage().contains("target.ecsParameters.tags"), refusal.getMessage());
        assertTrue(refusal.getMessage().contains(constraint), refusal.getMessage());
    }

    @Test
    void anEcsTargetPropagatesTheTagsOfItsTaskDefinitionOnly() {
        assertRefused("Value 'SERVICE' at 'target.ecsParameters.propagateTags'",
                "Member must satisfy enum value set: [TASK_DEFINITION]",
                ecs(parameters -> parameters.setPropagateTags("SERVICE")));
    }

    static Stream<Arguments> refusedEcsSettings() {
        return Stream.of(
                refusedEcs("Value '11' at 'taskCount'", "Member must have value less than or equal to 10",
                        ecs -> ecs.setTaskCount(11)),
                refusedEcs("Value '0' at 'taskCount'", "Member must have value greater than or equal to 1",
                        ecs -> ecs.setTaskCount(0)),
                refusedEcs("Value 'LAMBDA' at 'launchType'",
                        "Member must satisfy enum value set: [FARGATE, EXTERNAL, EC2]",
                        ecs -> ecs.setLaunchType("LAMBDA")),
                refusedEcs("Value '' at 'group'", "Member must have length greater than or equal to 1",
                        ecs -> ecs.setGroup("")),
                refusedEcs("Value at 'placementConstraints'", "Member must have length less than or equal to 10",
                        ecs -> ecs.setPlacementConstraints(Collections.nCopies(11, Map.of("type", "memberOf")))),
                refusedEcs("Value 'nearest' at 'placementStrategy.1.member.type'",
                        "Member must satisfy enum value set: [binpack, random, spread]",
                        ecs -> ecs.setPlacementStrategy(List.of(Map.of("type", "nearest")))),
                refusedEcs("Value 'MAYBE' at 'networkConfiguration.awsvpcConfiguration.assignPublicIp'",
                        "Member must satisfy enum value set: [ENABLED, DISABLED]",
                        ecs -> ecs.setNetworkConfiguration(network(List.of("subnet-a"), "MAYBE"))),
                refusedEcs("Value null at 'networkConfiguration.awsvpcConfiguration.subnets'",
                        "Member must not be null", ecs -> ecs.setNetworkConfiguration(network(null, "ENABLED"))));
    }

    private static Arguments refusedEcs(String value, String constraint, Consumer<EcsParameters> setting) {
        return Arguments.of(value.replace("at '", "at 'target.ecsParameters."), constraint, setting);
    }

    @ParameterizedTest
    @MethodSource("refusedEcsSettings")
    void ecsSettingsOutsideTheModelAreRefused(String value, String constraint, Consumer<EcsParameters> setting) {
        assertRefused(value, constraint, ecs(setting));
    }

    @Test
    void ecsSettingsInsideTheModelAreAccepted() {
        assertDoesNotThrow(() -> SchedulerRequestShapes.checkConstraints(schedule(ecs(parameters -> {
            parameters.setTags(Collections.nCopies(50, Map.of("key", "team", "value", "v".repeat(256))));
            parameters.setPropagateTags("TASK_DEFINITION");
            parameters.setPlatformVersion("1.4.0");
            parameters.setReferenceId("");
            parameters.setTaskCount(10);
            parameters.setLaunchType("EXTERNAL");
            parameters.setGroup("batch");
            parameters.setNetworkConfiguration(network(List.of("subnet-a"), null));
            parameters.setPlacementConstraints(List.of(Map.of("type", "distinctInstance")));
            parameters.setPlacementStrategy(List.of(Map.of("type", "spread", "field", "instanceId")));
            parameters.setCapacityProviderStrategy(List.of(Map.of("capacityProvider", "FARGATE_SPOT", "weight", 1)));
        }))));
    }

    @Test
    void aNullPipelineParameterBreaksNoConstraint() {
        assertDoesNotThrow(() -> SchedulerRequestShapes.checkConstraints(
                schedule(pipeline(Collections.singletonList(null)))));
    }

    @Test
    void aPipelineParameterNeedsANameAndAValue() {
        assertRefused("Value null at 'target.sageMakerPipelineParameters.pipelineParameterList.2.member.value'",
                "Member must not be null", pipeline(List.of(new SageMakerPipelineParameters.Parameter("n", "v"),
                        new SageMakerPipelineParameters.Parameter("n", null))));
    }

    @Test
    void aPipelineListThatIsTooLongIsQuotedAndNoMoreThanTenViolationsAreNamed() {
        List<SageMakerPipelineParameters.Parameter> parameters =
                Collections.nCopies(201, new SageMakerPipelineParameters.Parameter("n", null));
        String path = "target.sageMakerPipelineParameters.pipelineParameterList";
        String quoted = IntStream.range(0, 201).mapToObj(i -> "SageMakerPipelineParameter(name=n, value=null)")
                .collect(Collectors.joining(", ", "[", "]"));
        String missing = IntStream.rangeClosed(1, 9).mapToObj(i -> "; Value null at '" + path + "." + i
                + ".member.value' failed to satisfy constraint: Member must not be null").collect(Collectors.joining());

        assertValidationException("10 validation errors detected: Value '" + quoted + "' at '" + path
                + "' failed to satisfy constraint: Member must have length less than or equal to 200" + missing,
                () -> SchedulerRequestShapes.checkConstraints(schedule(pipeline(parameters))));
    }

    @Test
    void violationsOfTheWholeRequestAreNamedInTheOrderAwsNamesThem() {
        ScheduleRequest request = schedule(new Target(null, "r", "", null));
        request.setName("bad name!");
        request.setGroupName("");
        request.setScheduleExpression(null);
        request.setScheduleExpressionTimezone("");
        request.setFlexibleTimeWindow(new FlexibleTimeWindow("BAD", 1441));
        request.setState("ON");
        request.setActionAfterCompletion("KEEP");

        assertValidationException("10 validation errors detected: "
                + "Value null at 'scheduleExpression' failed to satisfy constraint: Member must not be null; "
                + "Value 'BAD' at 'flexibleTimeWindow.mode' failed to satisfy constraint: Member must satisfy enum "
                + "value set: [FLEXIBLE, OFF]; "
                + "Value '1441' at 'flexibleTimeWindow.maximumWindowInMinutes' failed to satisfy constraint: Member "
                + "must have value less than or equal to 1440; "
                + "Value '' at 'scheduleExpressionTimezone' failed to satisfy constraint: Member must have length "
                + "greater than or equal to 1; "
                + "Value '' at 'target.input' failed to satisfy constraint: Member must have length greater than or "
                + "equal to 1; "
                + "Value 'r' at 'target.roleArn' failed to satisfy constraint: Member must satisfy regular expression "
                + "pattern: arn:aws[a-z-]*:iam::\\d{12}:role\\/[\\w+=,.@\\/-]+; "
                + "Value null at 'target.arn' failed to satisfy constraint: Member must not be null; "
                + "Value '' at 'groupName' failed to satisfy constraint: Member must have length greater than or "
                + "equal to 1; "
                + "Value '' at 'groupName' failed to satisfy constraint: Member must satisfy regular expression "
                + "pattern: [0-9a-zA-Z-_.]+; "
                + "Value 'KEEP' at 'actionAfterCompletion' failed to satisfy constraint: Member must satisfy enum "
                + "value set: [DELETE, NONE]", () -> SchedulerRequestShapes.checkConstraints(request));
    }

    @Test
    void aMissingSubnetListIsNotAnEmptyOne() {
        Target target = target();
        target.setEcsParameters(new EcsParameters());
        target.getEcsParameters().setTaskDefinitionArn("arn:aws:ecs:us-east-1:000000000000:task-definition/t:1");
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(new AwsVpcConfiguration());
        target.getEcsParameters().setNetworkConfiguration(network);
        String path = "'target.ecsParameters.networkConfiguration.awsvpcConfiguration.subnets'";

        assertRefused("Value null at " + path, "Member must not be null", target);
        network.getAwsvpcConfiguration().setSubnets(List.of());
        assertRefused("Value '[]' at " + path, "Member must have length greater than or equal to 1", target);
    }

    @Test
    void datesHaveNoConstraint() {
        ScheduleRequest request = schedule(target());
        request.setStartDate(Instant.EPOCH);
        request.setEndDate(Instant.EPOCH);

        assertDoesNotThrow(() -> SchedulerRequestShapes.checkConstraints(request));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "[] | Start of list found where not expected",
            "{\"Name\":1} | NUMBER_VALUE can not be converted to a String",
            "{\"StartDate\":\"x\"} | STRING_VALUE can not be converted to milliseconds since epoch",
            "{\"FlexibleTimeWindow\":{\"MaximumWindowInMinutes\":\"5\"}} | STRING_VALUE can not be converted to an Integer",
            "{\"Target\":{\"EcsParameters\":{\"Tags\":\"x\"}}} | Expected list or null",
            "{\"Target\":{\"EcsParameters\":{\"Tags\":[\"x\"]}}} | Expected map or null",
            "{\"Target\":[],\"Description\":1} | NUMBER_VALUE can not be converted to a String"})
    void aValueOfAnotherTypeIsNamedInTheOrderOfTheMembersNames(String body, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> SchedulerRequestShapes.checkTypes(JacksonConfig.jsonMapper().readTree(body)));
        assertEquals("SerializationException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    private static void assertRefused(String value, String constraint, Target target) {
        assertValidationException("1 validation error detected: " + value + " failed to satisfy constraint: "
                + constraint, () -> SchedulerRequestShapes.checkConstraints(schedule(target)));
    }

    private static Map<String, String> entries(int count) {
        return IntStream.range(0, count).boxed().collect(Collectors.toMap(i -> "k" + i, i -> "v"));
    }

    private static ScheduleRequest schedule(Target target) {
        ScheduleRequest request = new ScheduleRequest();
        request.setName("s");
        request.setScheduleExpression("rate(1 hour)");
        request.setFlexibleTimeWindow(new FlexibleTimeWindow("OFF", null));
        request.setTarget(target);
        return request;
    }

    private static Target pipeline(List<SageMakerPipelineParameters.Parameter> parameters) {
        Target target = target();
        target.setSageMakerPipelineParameters(new SageMakerPipelineParameters(parameters));
        return target;
    }

    private static NetworkConfiguration network(List<String> subnets, String assignPublicIp) {
        AwsVpcConfiguration vpc = new AwsVpcConfiguration();
        vpc.setSubnets(subnets);
        vpc.setAssignPublicIp(assignPublicIp);
        NetworkConfiguration network = new NetworkConfiguration();
        network.setAwsvpcConfiguration(vpc);
        return network;
    }

    private static Target ecs(Consumer<EcsParameters> settings) {
        EcsParameters parameters = new EcsParameters();
        parameters.setTaskDefinitionArn("web:1");
        settings.accept(parameters);
        Target target = target();
        target.setEcsParameters(parameters);
        return target;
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
