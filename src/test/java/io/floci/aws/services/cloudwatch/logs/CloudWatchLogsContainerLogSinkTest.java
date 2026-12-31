package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerLogSink;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

class CloudWatchLogsContainerLogSinkTest {

    private final CloudWatchLogsService cloudWatchLogsService = mock(CloudWatchLogsService.class);
    private final ContainerLogSink sink = new CloudWatchLogsContainerLogSink(cloudWatchLogsService);

    @Test
    void ensuresTheGroupAndStreamInTheOwningAccount() {
        sink.ensureGroup("555555555555", "/aws/lambda/example", "us-east-1");
        sink.ensureStream("555555555555", "/aws/lambda/example", "stream", "us-east-1");

        verify(cloudWatchLogsService).createLogGroupForAccount(
                "555555555555", "/aws/lambda/example", null, null, false, null, "us-east-1");
        verify(cloudWatchLogsService).createLogStreamForAccount(
                "555555555555", "/aws/lambda/example", "stream", "us-east-1");
    }

    @Test
    void aGroupCanHaveAKmsKey() {
        sink.ensureGroup("555555555555", "airflow-etl-Task", "arn:aws:kms:us-east-1:555555555555:key/k", "us-east-1");

        verify(cloudWatchLogsService).createLogGroupForAccount("555555555555", "airflow-etl-Task", null, null, false,
                "arn:aws:kms:us-east-1:555555555555:key/k", "us-east-1");
    }

    @Test
    void anExistingGroupTakesTheKmsKeyItIsGivenAndKeepsItsOwnWithout() {
        doThrow(new AwsException("ResourceAlreadyExistsException", "exists", 400)).when(cloudWatchLogsService)
                .createLogGroupForAccount(any(), any(), any(), any(), anyBoolean(), any(), any());

        sink.ensureGroup("555555555555", "airflow-etl-Task", "us-east-1");
        verify(cloudWatchLogsService, never()).associateKmsKey(any(), any(), any());

        sink.ensureGroup("555555555555", "airflow-etl-Task", "arn:aws:kms:us-east-1:555555555555:key/k", "us-east-1");
        verify(cloudWatchLogsService).associateKmsKey("airflow-etl-Task",
                "arn:aws:kms:us-east-1:555555555555:key/k", "us-east-1");
    }

    // Catches: an existing log group or stream reported as a failure, which the streamer would log as a warning.
    @Test
    void anExistingGroupOrStreamIsNotAFailure() {
        AwsException exists = new AwsException("ResourceAlreadyExistsException", "exists", 400);
        doThrow(exists).when(cloudWatchLogsService).createLogGroupForAccount(any(), any(), any(), any(), anyBoolean(), any(), any());
        doThrow(exists).when(cloudWatchLogsService).createLogStreamForAccount(any(), any(), any(), any());

        assertDoesNotThrow(() -> sink.ensureGroup(null, "/aws/lambda/example", "us-east-1"));
        assertDoesNotThrow(() -> sink.ensureStream(null, "/aws/lambda/example", "stream", "us-east-1"));
    }

    @Test
    void anyOtherFailureReachesTheCaller() {
        doThrow(new IllegalStateException("broken")).when(cloudWatchLogsService)
                .createLogGroupForAccount(any(), any(), any(), any(), anyBoolean(), any(), any());

        assertThrows(IllegalStateException.class, () -> sink.ensureGroup(null, "/aws/lambda/example", "us-east-1"));
    }

    @Test
    void putsTheEventsInOrderAsTimestampAndMessage() {
        sink.putEvents("555555555555", "/aws/lambda/example", "stream",
                List.of(new ContainerLogSink.Event(1L, "first"), new ContainerLogSink.Event(2L, "second")),
                "us-east-1");

        verify(cloudWatchLogsService).putLogEventsForAccount(eq("555555555555"), eq("/aws/lambda/example"),
                eq("stream"), eq(List.of(Map.of("timestamp", 1L, "message", "first"),
                        Map.of("timestamp", 2L, "message", "second"))), eq("us-east-1"));
    }
}
