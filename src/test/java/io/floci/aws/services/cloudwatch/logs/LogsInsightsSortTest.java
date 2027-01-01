package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LogsInsightsSortTest {

    @Test
    void sortsNumericFieldsBeforeApplyingLimit() {
        List<LogEvent> events = List.of(event("95"), event("1200"), event("8"), event("300"));

        LogsInsightsQuery query = LogsInsightsQuery.parse("fields duration | sort duration desc | limit 1");

        assertEquals("1200", query.evaluate(events, 100).rows().getFirst().get("duration"));
    }

    @Test
    void sortsTextBeforeNumbersInGroupedResults() {
        List<LogEvent> events = List.of(event("95"), event("1200"), event("\"unknown\""), event("\"0008\""), event("8"));

        LogsInsightsQuery query = LogsInsightsQuery.parse("stats count(*) by duration | sort duration asc");

        assertEquals(List.of("unknown", "0008", "8", "95", "1200"),
                query.evaluate(events, 100).rows().stream().map(row -> row.get("duration")).toList());
    }

    @Test
    void sortsCloudWatchExamplesInBothDirections() {
        List<String> expected = List.of("!:", "#", "*%04", "0#", "5A", "111A", "2345_", "@", "@_", "A",
                "A9876fghj", "a12345hfh", "0", "01", "1", "2", "3");

        assertEquals(expected, sortedMessages(expected.reversed(), "asc"));
        assertEquals(expected.reversed(), sortedMessages(expected, "desc"));
    }

    @Test
    void comparesEachDigitRunByLengthThenValue() {
        String longRun = "9".repeat(1000);
        List<String> expected = List.of("", "Job", "job", "job2", "job2a2", "job2a9", "job2a10",
                "job9", "job02", "job10", "job" + longRun, "job1" + longRun);

        assertEquals(expected, sortedMessages(expected.reversed(), "asc"));
    }

    @Test
    void sortsGroupKeysBeforeApplyingLimit() {
        List<LogEvent> events = List.of(event("\"job2\""), event("\"job10\""), event("\"job2\""));

        LogsInsightsQuery query = LogsInsightsQuery.parse("stats count(*) by duration | sort duration desc | limit 1");

        assertEquals("job10", query.evaluate(events, 100).rows().getFirst().get("duration"));
    }

    private static List<String> sortedMessages(List<String> values, String direction) {
        List<LogEvent> events = values.stream().map(value -> {
            LogEvent event = new LogEvent();
            event.setMessage(value);
            return event;
        }).toList();
        LogsInsightsQuery query = LogsInsightsQuery.parse("fields @message | sort @message " + direction);

        return query.evaluate(events, 100).rows().stream().map(row -> row.get("@message")).toList();
    }

    private static LogEvent event(String duration) {
        LogEvent event = new LogEvent();
        event.setMessage("{\"duration\":" + duration + "}");
        return event;
    }
}
