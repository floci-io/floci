package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.TestTime;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Tests custom-resource callback deadlines through the dispatcher with a virtual clock. */
class CustomResourceProviderFrameworkTest {

    private static final String SERVICE_TOKEN =
            "arn:aws:lambda:us-east-1:000000000000:function:framework-onEvent";
    private static final String WAITER_ARN =
            "arn:aws:states:us-east-1:000000000000:stateMachine:waiter";
    private static final Duration ASYNC_BUDGET = Duration.ofMinutes(3);
    private static final Duration SYNCHRONOUS_BUDGET = Duration.ofSeconds(10);

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final TestTime time = TestTime.create();
    private LambdaService lambdaService;
    private CustomResourceResponseStore store;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        ProviderFrameworkDetector detector = new ProviderFrameworkDetector(lambdaService);
        store = new CustomResourceResponseStore(detector, time::nanoTime, TimelineResponse::new);
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn("http://floci:4566");

        provisioner = CfnProvisionerFixture.builder()
                .lambda(lambdaService)
                .objectMapper(mapper)
                .customResourceResponseStore(store)
                .reachableEndpoint(endpoint)
                .config(mock(EmulatorConfig.class))
                .build();
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "my-stack",
                "stack/id", Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }

    private ObjectNode props() {
        ObjectNode props = mapper.createObjectNode();
        props.put("ServiceToken", SERVICE_TOKEN);
        return props;
    }

    /** Registers the ServiceToken as a framework.onEvent Lambda: env carries the two async markers. */
    private void stubFrameworkOnEvent() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("framework-onEvent");
        fn.setFunctionArn(SERVICE_TOKEN);
        fn.setEnvironment(Map.of(
                "USER_ON_EVENT_FUNCTION_ARN", "arn:aws:lambda:us-east-1:000000000000:function:onEvent",
                "USER_IS_COMPLETE_FUNCTION_ARN", "arn:aws:lambda:us-east-1:000000000000:function:isComplete",
                "WAITER_STATE_MACHINE_ARN", WAITER_ARN));
        when(lambdaService.getFunction(eq("us-east-1"), eq(SERVICE_TOKEN))).thenReturn(fn);
    }

    /** Registers the ServiceToken as an onEvent-ONLY provider: no isComplete/waiter markers. */
    private void stubOnEventOnly() {
        LambdaFunction fn = new LambdaFunction();
        fn.setFunctionName("framework-onEvent");
        fn.setFunctionArn(SERVICE_TOKEN);
        fn.setEnvironment(Map.of(
                "USER_ON_EVENT_FUNCTION_ARN", "arn:aws:lambda:us-east-1:000000000000:function:onEvent"));
        when(lambdaService.getFunction(eq("us-east-1"), eq(SERVICE_TOKEN))).thenReturn(fn);
    }

    private void stubDeferredPut(String status, String physicalId, Map<String, String> data, Duration delay) {
        when(lambdaService.invoke(any(), eq(SERVICE_TOKEN), any(), eq(InvocationType.RequestResponse)))
                .thenAnswer(inv -> {
                    String token = tokenOf(inv.getArgument(2));
                    ObjectNode response = mapper.createObjectNode();
                    response.put("Status", status);
                    if (physicalId != null) {
                        response.put("PhysicalResourceId", physicalId);
                    }
                    if (data != null) {
                        ObjectNode dataNode = response.putObject("Data");
                        data.forEach(dataNode::put);
                    }
                    if (!"SUCCESS".equals(status)) {
                        response.put("Reason", "onTimeout: resource never became complete");
                    }
                    time.scheduler().schedule(() -> store.complete(token, response),
                            delay.toNanos(), TimeUnit.NANOSECONDS);
                    return new InvokeResult(200, null, "null".getBytes(), null, "req-1");
                });
    }

    private void stubNoPut() {
        when(lambdaService.invoke(any(), eq(SERVICE_TOKEN), any(), eq(InvocationType.RequestResponse)))
                .thenReturn(new InvokeResult(200, null, "null".getBytes(), null, "req-1"));
    }

    private StackResource provisionExample() {
        return provisioner.provision("Example", "Custom::Example",
                props(), engine(), "us-east-1", "000000000000", "my-stack");
    }

    private String tokenOf(byte[] payload) throws Exception {
        JsonNode event = mapper.readTree(payload);
        String responseUrl = event.get("ResponseURL").asString();
        return responseUrl.substring(responseUrl.lastIndexOf('/') + 1);
    }

    @Test
    void frameworkOnEventAwaitsAsyncPutAndPropagatesData() {
        stubFrameworkOnEvent();
        Duration justInsideTheBudget = ASYNC_BUDGET.minusNanos(1);
        stubDeferredPut("SUCCESS", "example-id", Map.of("Result", "ready"), justInsideTheBudget);

        StackResource r = provisionExample();

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("example-id", r.getPhysicalId());
        assertEquals("ready", r.getAttributes().get("Result"));
        assertEquals(TestTime.DEFAULT_START.plus(justInsideTheBudget), time.now());
    }

    @Test
    void onEventOnlyProviderStillSucceedsViaSynchronousPut() {
        stubOnEventOnly();
        // Synchronous PUT during the invoke, exactly as an onEvent-only framework.onEvent does.
        when(lambdaService.invoke(any(), eq(SERVICE_TOKEN), any(), eq(InvocationType.RequestResponse)))
                .thenAnswer(inv -> {
                    String token = tokenOf(inv.getArgument(2));
                    ObjectNode response = mapper.createObjectNode();
                    response.put("Status", "SUCCESS");
                    response.put("PhysicalResourceId", "moved");
                    store.complete(token, response);
                    return new InvokeResult(200, null, "null".getBytes(), null, "req-1");
                });

        StackResource r = provisionExample();

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("moved", r.getPhysicalId());
    }

    @Test
    void asyncPutThatNeverArrivesFailsCleanlyWithinBudget() {
        stubFrameworkOnEvent();
        stubNoPut();

        StackResource r = provisionExample();

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("Timed out"),
                "expected a bounded timeout failure, got: " + r.getStatusReason());
        assertTrue(r.getStatusReason().contains("No custom-resource activity for PT3M"),
                "expected the three-minute idle budget, got: " + r.getStatusReason());
        assertEquals(TestTime.DEFAULT_START.plus(ASYNC_BUDGET), time.now());
    }

    @Test
    void asyncPutThatWouldArriveJustAfterTheBudgetIsNotWaitedFor() {
        stubFrameworkOnEvent();
        stubDeferredPut("SUCCESS", "example-id", null, ASYNC_BUDGET.plusNanos(1));

        StackResource r = provisionExample();

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("No custom-resource activity for PT3M"),
                "expected the three-minute idle budget, got: " + r.getStatusReason());
        assertEquals(TestTime.DEFAULT_START.plus(ASYNC_BUDGET), time.now());
        assertEquals(1, time.pendingTasks(), "the late PUT must still be outstanding");
    }

    @Test
    void aPlainHandlerThatNeverRespondsFailsAfterTheTenSecondSynchronousBudget() {
        stubOnEventOnly();
        stubNoPut();

        StackResource r = provisionExample();

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("No custom-resource activity for PT10S"),
                "expected the ten-second idle budget, got: " + r.getStatusReason());
        assertEquals(TestTime.DEFAULT_START.plus(SYNCHRONOUS_BUDGET), time.now());
    }

    @Test
    void aPlainHandlerWhoseResponseLandsJustInsideTheSynchronousBudgetStillSucceeds() {
        stubOnEventOnly();
        Duration justInsideTheBudget = SYNCHRONOUS_BUDGET.minusNanos(1);
        stubDeferredPut("SUCCESS", "late-but-alive", null, justInsideTheBudget);

        StackResource r = provisionExample();

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("late-but-alive", r.getPhysicalId());
        assertEquals(TestTime.DEFAULT_START.plus(justInsideTheBudget), time.now());
    }

    @Test
    void waiterOnTimeoutFailurePropagatesAsResourceFailure() {
        stubFrameworkOnEvent();
        stubDeferredPut("FAILED", null, null, Duration.ofMinutes(2));

        StackResource r = provisionExample();

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("onTimeout"),
                "expected the onTimeout FAILED reason to surface, got: " + r.getStatusReason());
        assertEquals(TestTime.DEFAULT_START.plus(Duration.ofMinutes(2)), time.now());
    }

    /** Advances virtual time until the callback completes or its idle budget expires. */
    private final class TimelineResponse extends CompletableFuture<JsonNode> {
        @Override
        public JsonNode get(long timeout, TimeUnit unit) throws InterruptedException, ExecutionException,
                TimeoutException {
            time.advanceUntil(this::isDone, Duration.ofNanos(unit.toNanos(timeout)));
            return super.get(0, TimeUnit.NANOSECONDS);
        }
    }
}
