package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.stepfunctions.model.Execution;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StepFunctionsEventPublisherTest {

    private static final String SM_ARN = "arn:aws:states:eu-west-1:111122223333:stateMachine:jobs";
    private static final String EXEC_ARN = "arn:aws:states:eu-west-1:111122223333:execution:jobs:run-1";
    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    private final EventBridgeService eventBridge = mock(EventBridgeService.class);
    private final StepFunctionsEventPublisher publisher = new StepFunctionsEventPublisher(
            eventBridge, new RegionResolver("us-east-1", "000000000000"), objectMapper);

    private static Execution execution(String status) {
        Execution exec = new Execution();
        exec.setExecutionArn(EXEC_ARN);
        exec.setStateMachineArn(SM_ARN);
        exec.setName("run-1");
        exec.setInput("{\"job\":1}");
        exec.setStartDate(1_700_000_000.5);
        exec.setStatus(status);
        return exec;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> captureEntry() {
        ArgumentCaptor<List<Map<String, Object>>> cap = ArgumentCaptor.forClass(List.class);
        verify(eventBridge).putEvents(cap.capture(), eq("eu-west-1"));
        return cap.getValue().getFirst();
    }

    private JsonNode detailOf(Map<String, Object> entry) throws Exception {
        return objectMapper.readTree((String) entry.get("Detail"));
    }

    @Test
    void runningEventCarriesAwsEnvelopeAndExecutionFields() throws Exception {
        publisher.emitStatusChange(execution("RUNNING"), false);

        Map<String, Object> entry = captureEntry();
        assertEquals("aws.states", entry.get("Source"));
        assertEquals("Step Functions Execution Status Change", entry.get("DetailType"));
        ArrayNode resources = (ArrayNode) entry.get("Resources");
        assertEquals(1, resources.size());
        assertEquals(EXEC_ARN, resources.get(0).asString());

        JsonNode detail = detailOf(entry);
        assertEquals(EXEC_ARN, detail.path("executionArn").asString());
        assertEquals(SM_ARN, detail.path("stateMachineArn").asString());
        assertEquals("run-1", detail.path("name").asString());
        assertEquals("RUNNING", detail.path("status").asString());
        assertEquals(1_700_000_000_500L, detail.path("startDate").asLong());
        assertTrue(detail.path("stopDate").isNull());
        assertEquals("{\"job\":1}", detail.path("input").asString());
        assertTrue(detail.path("inputDetails").path("included").asBoolean());
        assertTrue(detail.path("output").isNull());
        assertTrue(detail.path("outputDetails").isNull());
        assertTrue(detail.path("error").isNull());
        assertTrue(detail.path("cause").isNull());
        // Present and null when unused, as in AWS's documented events, not left out.
        assertTrue(detail.has("stateMachineVersionArn"));
        assertTrue(detail.path("stateMachineVersionArn").isNull());
        assertTrue(detail.has("stateMachineAliasArn"));
        assertTrue(detail.path("stateMachineAliasArn").isNull());
        assertTrue(detail.has("redriveDate"));
        assertEquals(0, detail.path("redriveCount").asInt());
        assertEquals("NOT_REDRIVABLE", detail.path("redriveStatus").asString());
        assertEquals("Execution is RUNNING and cannot be redriven", detail.path("redriveStatusReason").asString());
    }

    @Test
    void succeededEventCarriesOutputAndStopDateInMillis() throws Exception {
        Execution exec = execution("SUCCEEDED");
        exec.setOutput("{\"done\":true}");
        exec.setStopDate(1_700_000_002.25);

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertEquals("SUCCEEDED", detail.path("status").asString());
        assertEquals(1_700_000_002_250L, detail.path("stopDate").asLong());
        assertEquals("{\"done\":true}", detail.path("output").asString());
        assertTrue(detail.path("outputDetails").path("included").asBoolean());
        assertEquals("NOT_REDRIVABLE", detail.path("redriveStatus").asString());
    }

    /**
     * The guide: "Execution Input, Output, Error, and Cause will not be included for execution status change events
     * for workflows that are encrypted using your customer managed AWS KMS key."
     */
    @Test
    void aCustomerManagedKeyLeavesInputOutputErrorAndCauseOut() throws Exception {
        Execution succeeded = execution("SUCCEEDED");
        succeeded.setOutput("{\"done\":true}");
        succeeded.setStopDate(1_700_000_002.25);
        Execution failed = execution("FAILED");
        failed.setError("Job.Broken");
        failed.setCause("boom");
        failed.setStopDate(1_700_000_003.0);
        Execution timedOut = execution("TIMED_OUT");
        timedOut.setStopDate(1_700_000_004.0);

        for (Execution exec : List.of(succeeded, failed, timedOut)) {
            publisher.emitStatusChange(exec, true);
        }

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, Object>>> cap = ArgumentCaptor.forClass(List.class);
        verify(eventBridge, times(3)).putEvents(cap.capture(), eq("eu-west-1"));
        for (List<Map<String, Object>> entries : cap.getAllValues()) {
            JsonNode detail = detailOf(entries.getFirst());
            String status = detail.path("status").asString();
            assertTrue(detail.path("input").isNull(), status);
            assertFalse(detail.path("inputDetails").path("included").asBoolean(true), status);
            assertTrue(detail.path("output").isNull(), status);
            assertTrue(detail.path("error").isNull(), status);
            assertTrue(detail.path("cause").isNull(), status);
            if ("SUCCEEDED".equals(status)) {
                assertFalse(detail.path("outputDetails").path("included").asBoolean(true));
            } else {
                assertTrue(detail.path("outputDetails").isNull(), status);
            }
            assertTrue(detail.path("stopDate").asLong() > 0, status);
        }
    }

    @Test
    void failedEventCarriesErrorAndCause() throws Exception {
        Execution exec = execution("FAILED");
        exec.setError("Job.Broken");
        exec.setCause("boom");
        exec.setStopDate(1_700_000_003.0);

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertEquals("FAILED", detail.path("status").asString());
        assertEquals("Job.Broken", detail.path("error").asString());
        assertEquals("boom", detail.path("cause").asString());
        assertTrue(detail.path("output").isNull());
        assertEquals("REDRIVABLE", detail.path("redriveStatus").asString());
        assertEquals("Execution is FAILED and is redrivable", detail.path("redriveStatusReason").asString());
    }

    @Test
    void timedOutEventNamesStatesTimeoutAndIsRedrivable() throws Exception {
        Execution exec = execution("TIMED_OUT");
        exec.setStopDate(1_700_000_004.0);

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertEquals("TIMED_OUT", detail.path("status").asString());
        assertEquals("States.Timeout", detail.path("error").asString());
        assertEquals("REDRIVABLE", detail.path("redriveStatus").asString());
        assertEquals("Execution is TIMED_OUT and is redrivable", detail.path("redriveStatusReason").asString());
    }

    @Test
    void abortedEventIsNotRedrivable() throws Exception {
        Execution exec = execution("ABORTED");
        exec.setStopDate(1_700_000_005.0);

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertEquals("ABORTED", detail.path("status").asString());
        assertEquals("NOT_REDRIVABLE", detail.path("redriveStatus").asString());
        assertEquals("Execution is ABORTED and cannot be redriven", detail.path("redriveStatusReason").asString());
        assertTrue(detail.path("outputDetails").isNull());
    }

    @Test
    void inputOverTheLimitIsExcluded() throws Exception {
        Execution exec = execution("RUNNING");
        exec.setInput(payloadOfSize(StepFunctionsEventPublisher.MAX_PAYLOAD_BYTES + 1));

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertTrue(detail.path("input").isNull());
        assertFalse(detail.path("inputDetails").path("included").asBoolean());
    }

    @Test
    void inputAtTheLimitIsIncluded() throws Exception {
        Execution exec = execution("RUNNING");
        String input = payloadOfSize(StepFunctionsEventPublisher.MAX_PAYLOAD_BYTES);
        exec.setInput(input);

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertEquals(input, detail.path("input").asString());
        assertTrue(detail.path("inputDetails").path("included").asBoolean());
    }

    @Test
    void inputIsExcludedWhenInputAndOutputTogetherExceedTheLimit() throws Exception {
        Execution exec = execution("SUCCEEDED");
        exec.setStopDate(1_700_000_002.0);
        long half = StepFunctionsEventPublisher.MAX_PAYLOAD_BYTES / 2;
        exec.setInput(payloadOfSize(half + 1));
        String output = payloadOfSize(half);
        exec.setOutput(output);

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertTrue(detail.path("input").isNull());
        assertFalse(detail.path("inputDetails").path("included").asBoolean());
        assertEquals(output, detail.path("output").asString());
        assertTrue(detail.path("outputDetails").path("included").asBoolean());
    }

    @Test
    void outputOverTheLimitIsExcluded() throws Exception {
        Execution exec = execution("SUCCEEDED");
        exec.setStopDate(1_700_000_002.0);
        exec.setOutput(payloadOfSize(StepFunctionsEventPublisher.MAX_PAYLOAD_BYTES + 1));

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertTrue(detail.path("output").isNull());
        assertFalse(detail.path("outputDetails").path("included").asBoolean());
    }

    @Test
    void sizeIsMeasuredOnTheEscapedPayload() throws Exception {
        Execution exec = execution("RUNNING");
        // Each quote escapes to two characters, so this fits raw but not escaped.
        long quotes = StepFunctionsEventPublisher.MAX_PAYLOAD_BYTES / 2 + 1;
        exec.setInput("\"".repeat((int) quotes));

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertFalse(detail.path("inputDetails").path("included").asBoolean());
    }

    // A payload whose escaped form is exactly {@code size} bytes: ASCII letters escape to themselves.
    private static String payloadOfSize(long size) {
        return "a".repeat((int) size);
    }

    @Test
    void versionAndAliasArnsAreIncludedWhenTheExecutionHasThem() throws Exception {
        Execution exec = execution("RUNNING");
        exec.setStateMachineVersionArn(SM_ARN + ":3");
        exec.setStateMachineAliasArn(SM_ARN + ":prod");

        publisher.emitStatusChange(exec, false);

        JsonNode detail = detailOf(captureEntry());
        assertEquals(SM_ARN + ":3", detail.path("stateMachineVersionArn").asString());
        assertEquals(SM_ARN + ":prod", detail.path("stateMachineAliasArn").asString());
    }

    @Test
    void putEventsFailureIsSwallowed() {
        when(eventBridge.putEvents(any(), anyString())).thenThrow(new RuntimeException("bus down"));

        publisher.emitStatusChange(execution("RUNNING"), false);
    }

    @Test
    void onlyStandardExecutionArnsAreStandard() {
        assertTrue(StepFunctionsEventPublisher.isStandard(execution("RUNNING")));

        Execution express = execution("RUNNING");
        express.setExecutionArn("arn:aws:states:eu-west-1:111122223333:express:jobs:run-1:"
                + "8f2b0c1e-5c4a-4b8e-9a51-3d6f1e2a7b90");
        assertFalse(StepFunctionsEventPublisher.isStandard(express));
    }
}
