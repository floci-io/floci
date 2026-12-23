package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.stepfunctions.StepFunctionsService;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.when;

/**
 * The execution role of a rule's deliveries to an event bus of another account, a Kinesis stream and a Step Functions
 * state machine, with IAM enforcement on: a role of the rule's account that trusts EventBridge, looked up in a real
 * {@link IamService} with a real trust evaluation. A refused delivery delivers nothing.
 */
// The invoker builds its API destination client; the class opens no socket.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EventBridgeTargetRoleTest {

    private static final String ACCOUNT = "111111111111";
    private static final String OTHER = "222222222222";
    private static final String RULE = "arn:aws:events:us-east-1:" + ACCOUNT + ":rule/orders";
    private static final String OTHER_BUS = "arn:aws:events:us-east-1:" + OTHER + ":event-bus/central";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/orders";
    private static final String OTHER_STREAM = "arn:aws:kinesis:us-east-1:" + OTHER + ":stream/orders";
    private static final String MACHINE = "arn:aws:states:us-east-1:" + ACCOUNT + ":stateMachine:orders";
    private static final String EVENT = "{\"id\":\"e-1\",\"source\":\"orders\",\"detail-type\":\"Placed\","
            + "\"account\":\"" + ACCOUNT + "\",\"region\":\"us-east-1\",\"detail\":{\"n\":1}}";

    private IamService iamService;
    private EmulatorConfig config;
    private EventBridgeService eventBridgeService;
    private KinesisService kinesisService;
    private StepFunctionsService stepFunctionsService;
    private EventBridgeInvoker invoker;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(Instant.parse("2030-01-01T00:00:00Z"));
        iamService = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false, clock);
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(config.baseUrl()).thenReturn("http://localhost:4566");

        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        Instance<ScpProvider> scps = mock(Instance.class);
        ServiceRoleAuthorizer serviceRoles = new ServiceRoleAuthorizer(config, iamService, evaluator,
                new AssumeRolePolicyEvaluator(mapper, evaluator), scps);

        eventBridgeService = mock(EventBridgeService.class);
        when(eventBridgeService.putEvents(anyList(), anyString(), anyString()))
                .thenReturn(new EventBridgeService.PutEventsResult(0, List.of()));
        kinesisService = mock(KinesisService.class);
        stepFunctionsService = mock(StepFunctionsService.class);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(ACCOUNT);
        when(resolver.getRegion()).thenReturn("us-east-1");
        invoker = new EventBridgeInvoker(mock(LambdaService.class), mock(SqsService.class), mock(SnsService.class),
                null, null, kinesisService, eventBridgeService, null, null, stepFunctionsService,
                mock(RedshiftDataService.class), null, mock(ServiceRegistry.class), resolver, mapper, config, null,
                null, serviceRoles);
    }

    @ParameterizedTest
    @ValueSource(strings = {OTHER_BUS, STREAM, MACHINE})
    void aTargetWithoutARoleIsNotDeliveredTo(String target) {
        assertRefused(target, null);
    }

    @ParameterizedTest
    @ValueSource(strings = {OTHER_BUS, STREAM, MACHINE})
    void aTargetWhoseRoleDoesNotTrustEventBridgeIsNotDeliveredTo(String target) {
        assertRefused(target, role(trust("lambda.amazonaws.com", "")));
    }

    // Catches: a stream of another account refused, which the user guide lists among the targets in other accounts.
    @ParameterizedTest
    @ValueSource(strings = {OTHER_BUS, STREAM, OTHER_STREAM, MACHINE})
    void aTargetWhoseRoleTrustsEventBridgeIsDeliveredTo(String target) {
        invoker.invokeTarget(target(target, role(trust("events.amazonaws.com", ""))), EVENT, "us-east-1", RULE);

        assertDelivered(target);
    }

    // Catches: the trust checked without the rule, so a role that trusts EventBridge for one rule serves every rule.
    @Test
    void aRoleThatTrustsEventBridgeForAnotherRuleIsNotUsed() {
        assertRefused(STREAM, role(trust("events.amazonaws.com",
                ",\"Condition\":{\"ArnEquals\":{\"aws:SourceArn\":\"" + RULE + "-archive\"}}")));
    }

    // Catches: a role of the target's account taken, where the user guide says "This execution role must be in the same
    // account as the event bus".
    @Test
    void aRoleOfTheTargetsAccountIsNotUsed() {
        assertRefused(OTHER_STREAM, "arn:aws:iam::" + OTHER + ":role/delivery");
    }

    @ParameterizedTest
    @ValueSource(strings = {OTHER_BUS, STREAM, MACHINE})
    void withoutIamEnforcementNoTargetNeedsARole(String target) {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);

        invoker.invokeTarget(target(target, null), EVENT, "us-east-1", RULE);

        assertDelivered(target);
    }

    private void assertRefused(String target, String roleArn) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> invoker.invokeTarget(target(target, roleArn), EVENT, "us-east-1", RULE));

        assertEquals("AccessDeniedException", refusal.getErrorCode());
        assertEquals(List.of(), delivered());
    }

    private void assertDelivered(String target) {
        assertEquals(List.of(target), delivered());
    }

    /** The ARNs of the targets something was sent to. */
    private List<String> delivered() {
        return Stream.of(eventBridgeService, kinesisService, stepFunctionsService)
                .flatMap(service -> mockingDetails(service).getInvocations().stream())
                .flatMap(call -> switch (call.getMethod().getName()) {
                    case "putEvents" ->
                            Stream.of("arn:aws:events:us-east-1:" + call.getArgument(2) + ":event-bus/central");
                    case "putRecordForAccount" -> Stream.of("arn:aws:kinesis:us-east-1:" + call.getArgument(0)
                            + ":stream/" + call.getArgument(1));
                    case "startExecution" -> Stream.of(call.<String>getArgument(0));
                    default -> Stream.<String>empty();
                }).toList();
    }

    private String role(String trustPolicy) {
        return iamService.createRole("delivery", "/", trustPolicy, null, 3600, null).getArn();
    }

    private static String trust(String service, String condition) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"%s}]}""".formatted(service, condition);
    }

    private static Target target(String arn, String roleArn) {
        Target target = new Target("t-1", arn, null, null);
        target.setRoleArn(roleArn);
        return target;
    }
}
