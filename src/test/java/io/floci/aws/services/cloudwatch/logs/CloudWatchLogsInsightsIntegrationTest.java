package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.GetQueryResultsResponse;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class CloudWatchLogsInsightsIntegrationTest {

    @Test
    void sdkQueriesAggregateAndFilterJsonLogEvents() {
        String group = "/floci/insights/" + UUID.randomUUID();
        long first = Instant.now().minus(1, ChronoUnit.HOURS)
                .truncatedTo(ChronoUnit.HOURS).plusSeconds(10).toEpochMilli();
        try (CloudWatchLogsClient logs = AwsTestClients.create(
                CloudWatchLogsClient.builder(), "test", Region.US_EAST_1)) {
            logs.createLogGroup(request -> request.logGroupName(group));
            try {
                logs.createLogStream(request -> request.logGroupName(group).logStreamName("stream"));
                logs.putLogEvents(request -> request.logGroupName(group).logStreamName("stream")
                        .logEvents(List.of(
                                InputLogEvent.builder().timestamp(first).message(
                                        "{\"id\":\"demo\",\"labels\":{\"result\":\"failure\"}}").build(),
                                InputLogEvent.builder().timestamp(first + 1000).message(
                                        "{\"id\":\"other\"}").build())));

                GetQueryResultsResponse stats = query(logs, group, first,
                        "fields @timestamp | stats count(*) as total by bin(1h) | limit 50");
                assertEquals("Complete", stats.statusAsString());
                assertEquals(1, stats.results().size());
                assertEquals("2", stats.results().getFirst().stream()
                        .filter(field -> field.field().equals("total")).findFirst().orElseThrow().value());
                assertEquals(2.0, stats.statistics().recordsMatched());

                assertEquals(1, query(logs, group, first,
                        "fields id | filter ispresent(labels.result) | limit 50").results().size());
                assertEquals(1, query(logs, group, first,
                        "fields id | filter @message like /demo/ | limit 50").results().size());
            } finally {
                logs.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    private static GetQueryResultsResponse query(CloudWatchLogsClient logs, String group, long first, String expression) {
        String queryId = logs.startQuery(request -> request.logGroupName(group)
                .startTime(first / 1000 - 1).endTime(first / 1000 + 3600)
                .queryString(expression)).queryId();
        return logs.getQueryResults(request -> request.queryId(queryId));
    }
}
