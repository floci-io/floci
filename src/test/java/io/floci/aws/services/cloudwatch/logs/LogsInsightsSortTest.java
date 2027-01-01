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

    private static LogEvent event(String duration) {
        LogEvent event = new LogEvent();
        event.setMessage("{\"duration\":" + duration + "}");
        return event;
    }
}
