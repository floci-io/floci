package io.floci.aws.services.cloudwatch.logs;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.InputLogEvent;
import software.amazon.awssdk.services.cloudwatchlogs.model.InvalidParameterException;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * PutLogEvents stores a batch in the order it arrives rather than sorting it, so the chronological
 * order AWS requires of the batch has to be checked on the request. A batch running backwards is
 * refused before anything is stored, and one AWS accepts must stay accepted.
 */
@QuarkusTest
class CloudWatchLogsEventOrderIntegrationTest {

    private static final String STREAM = "app";

    @Test
    void putLogEventsRefusesABatchWhoseTimestampsRunBackwards() {
        String group = "/event-order/" + UUID.randomUUID();
        long now = Instant.now().toEpochMilli();
        try (CloudWatchLogsClient logs = client()) {
            logs.createLogGroup(request -> request.logGroupName(group));
            try {
                logs.createLogStream(request -> request.logGroupName(group).logStreamName(STREAM));

                InvalidParameterException error = assertThrows(InvalidParameterException.class,
                        () -> put(logs, group, List.of(now + 1_000, now)));
                assertEquals(400, error.statusCode());
                assertEquals("Log events in a single PutLogEvents request must be in chronological order.",
                        error.awsErrorDetails().errorMessage());
                assertEquals(0, events(logs, group).size());

                put(logs, group, List.of(now, now, now + 1_000));
                assertEquals(3, events(logs, group).size());
            } finally {
                logs.deleteLogGroup(request -> request.logGroupName(group));
            }
        }
    }

    private static void put(CloudWatchLogsClient logs, String group, List<Long> timestamps) {
        // logEvents(Consumer...) is varargs and replaces the list, so one call has to carry the batch.
        logs.putLogEvents(request -> request.logGroupName(group).logStreamName(STREAM)
                .logEvents(timestamps.stream()
                        .map(timestamp -> InputLogEvent.builder().timestamp(timestamp).message("x").build())
                        .toList()));
    }

    private static List<String> events(CloudWatchLogsClient logs, String group) {
        return logs.getLogEvents(request -> request.logGroupName(group).logStreamName(STREAM))
                .events().stream().map(event -> event.message()).toList();
    }

    private static CloudWatchLogsClient client() {
        return CloudWatchLogsClient.builder()
                .endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }
}
