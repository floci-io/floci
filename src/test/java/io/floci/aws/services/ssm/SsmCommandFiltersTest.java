package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ssm.SsmCommandFilters.Filter;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SsmCommandFiltersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Instant REQUESTED = Instant.parse("2026-07-07T00:00:00Z");

    @Test
    void invokedAfterIncludesTheInstantItNames() {
        assertTrue(matches("InvokedAfter", "2026-07-07T00:00:00Z", "Success", REQUESTED));
        assertTrue(matches("InvokedAfter", "2026-07-06T23:59:59Z", "Success", REQUESTED));
        assertFalse(matches("InvokedAfter", "2026-07-07T00:00:01Z", "Success", REQUESTED));
    }

    @Test
    void invokedBeforeExcludesTheInstantItNames() {
        assertFalse(matches("InvokedBefore", "2026-07-07T00:00:00Z", "Success", REQUESTED));
        assertTrue(matches("InvokedBefore", "2026-07-07T00:00:01Z", "Success", REQUESTED));
        assertFalse(matches("InvokedBefore", "2026-07-06T23:59:59Z", "Success", REQUESTED));
    }

    @Test
    void unparseableTimestampMatchesNothing() {
        assertFalse(matches("InvokedAfter", "yesterday", "Success", REQUESTED));
        assertFalse(matches("InvokedBefore", "yesterday", "Success", REQUESTED));
    }

    @Test
    void statusMatchesTheExactStatus() {
        assertTrue(matches("Status", "Cancelled", "Cancelled", REQUESTED));
        assertFalse(matches("Status", "Success", "Cancelled", REQUESTED));
        assertFalse(matches("Status", "cancelled", "Cancelled", REQUESTED));
    }

    @Test
    void executionTimedOutMatchesATimedOutCommandByItsDetails() {
        assertTrue(SsmCommandFilters.matches(List.of(new Filter("Status", "ExecutionTimedOut")),
                "TimedOut", "Execution Timed Out", "AWS-RunShellScript", REQUESTED));
        assertFalse(SsmCommandFilters.matches(List.of(new Filter("Status", "DeliveryTimedOut")),
                "TimedOut", "Execution Timed Out", "AWS-RunShellScript", REQUESTED));
    }

    @Test
    void executionStageSplitsRunningFromCompletedCommands() {
        for (String running : List.of("Pending", "InProgress", "Cancelling")) {
            assertTrue(matches("ExecutionStage", "Executing", running, REQUESTED), running);
            assertFalse(matches("ExecutionStage", "Complete", running, REQUESTED), running);
        }
        for (String done : List.of("Success", "Failed", "Cancelled", "TimedOut")) {
            assertTrue(matches("ExecutionStage", "Complete", done, REQUESTED), done);
            assertFalse(matches("ExecutionStage", "Executing", done, REQUESTED), done);
        }
        assertFalse(matches("ExecutionStage", "Running", "InProgress", REQUESTED));
    }

    @Test
    void documentNameMatchesTheCommandsDocument() {
        assertTrue(matches("DocumentName", "AWS-RunShellScript", "Success", REQUESTED));
        assertFalse(matches("DocumentName", "AWS-RunPowerShellScript", "Success", REQUESTED));
    }

    @Test
    void everyFilterMustMatch() {
        List<Filter> filters = List.of(new Filter("DocumentName", "AWS-RunShellScript"),
                new Filter("Status", "Failed"));
        assertFalse(SsmCommandFilters.matches(filters, "Success", "Success", "AWS-RunShellScript", REQUESTED));
        assertTrue(SsmCommandFilters.matches(filters, "Failed", "Failed", "AWS-RunShellScript", REQUESTED));
        assertTrue(SsmCommandFilters.matches(List.of(), "Failed", "Failed", "AWS-RunShellScript", REQUESTED));
    }

    @Test
    void parseReadsTheLowercaseWireMembers() {
        List<Filter> filters = SsmCommandFilters.parse(json("""
                {"Filters": [{"key": "Status", "value": "Success"}, {"key": "DocumentName", "value": "AWS-RunShellScript"}]}
                """), true);
        assertEquals(List.of(new Filter("Status", "Success"), new Filter("DocumentName", "AWS-RunShellScript")),
                filters);
        assertEquals(List.of(), SsmCommandFilters.parse(json("{}"), true));
    }

    @Test
    void parseRefusesAnUnknownKey() {
        AwsException error = assertThrows(AwsException.class, () -> SsmCommandFilters.parse(json("""
                {"Filters": [{"key": "Bogus", "value": "x"}]}
                """), true));
        assertEquals("InvalidFilterKey", error.getErrorCode());
        assertEquals("The specified key isn't valid.", error.getMessage());
        assertEquals(400, error.getHttpStatus());
    }

    @Test
    void parseRefusesMembersOfTheWrongType() {
        AwsException list = assertThrows(AwsException.class, () -> SsmCommandFilters.parse(json("""
                {"Filters": {"key": "Status", "value": "Success"}}
                """), true));
        assertEquals("SerializationException", list.getErrorCode());
        assertEquals("Start of structure or map found where not expected.", list.getMessage());
        AwsException key = assertThrows(AwsException.class, () -> SsmCommandFilters.parse(json("""
                {"Filters": [{"key": 5, "value": "Success"}]}
                """), true));
        assertEquals("SerializationException", key.getErrorCode());
        assertEquals("NUMBER_VALUE can not be converted to a String", key.getMessage());
        AwsException value = assertThrows(AwsException.class, () -> SsmCommandFilters.parse(json("""
                {"Filters": [{"key": "Status", "value": true}]}
                """), true));
        assertEquals("TRUE_VALUE can not be converted to a String", value.getMessage());
        AwsException element = assertThrows(AwsException.class, () -> SsmCommandFilters.parse(json("""
                {"Filters": ["Status"]}
                """), true));
        assertEquals("SerializationException", element.getErrorCode());
        assertEquals("STRING_VALUE can not be converted to a structure", element.getMessage());
    }

    @Test
    void parseRefusesExecutionStageWhereItDoesNotApply() {
        JsonNode request = json("""
                {"Filters": [{"key": "ExecutionStage", "value": "Complete"}]}
                """);
        assertEquals(List.of(new Filter("ExecutionStage", "Complete")), SsmCommandFilters.parse(request, true));
        AwsException error = assertThrows(AwsException.class, () -> SsmCommandFilters.parse(request, false));
        assertEquals("InvalidFilterKey", error.getErrorCode());
        assertEquals("The specified key isn't valid.", error.getMessage());
    }

    private static boolean matches(String key, String value, String status, Instant requested) {
        return SsmCommandFilters.matches(List.of(new Filter(key, value)), status,
                status, "AWS-RunShellScript", requested);
    }

    private static JsonNode json(String body) {
        return MAPPER.readTree(body);
    }
}
