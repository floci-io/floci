package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerLogSink;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Sends container log lines to CloudWatch Logs. An {@link AwsException} from creating a log group or stream,
 * most often because it already exists, is not a failure here.
 */
@ApplicationScoped
public class CloudWatchLogsContainerLogSink implements ContainerLogSink {

    private final CloudWatchLogsService cloudWatchLogsService;

    @Inject
    public CloudWatchLogsContainerLogSink(CloudWatchLogsService cloudWatchLogsService) {
        this.cloudWatchLogsService = cloudWatchLogsService;
    }

    @Override
    public void ensureGroup(String accountId, String logGroup, String kmsKeyArn, String region) {
        try {
            cloudWatchLogsService.createLogGroupForAccount(accountId, logGroup, null, null, false, kmsKeyArn,
                    region);
        } catch (AwsException e) {
            if (kmsKeyArn != null && "ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                RequestScopes.runAs(accountId, region,
                        () -> cloudWatchLogsService.associateKmsKey(logGroup, kmsKeyArn, region));
            }
        }
    }

    @Override
    public void ensureStream(String accountId, String logGroup, String logStream, String region) {
        try {
            cloudWatchLogsService.createLogStreamForAccount(accountId, logGroup, logStream, region);
        } catch (AwsException ignored) {
            // Already exists
        }
    }

    @Override
    public void putEvents(String accountId, String logGroup, String logStream, List<Event> events, String region) {
        List<Map<String, Object>> logEvents = new ArrayList<>(events.size());
        for (Event event : events) {
            Map<String, Object> logEvent = new HashMap<>();
            logEvent.put("timestamp", event.timestamp());
            logEvent.put("message", event.message());
            logEvents.add(logEvent);
        }
        cloudWatchLogsService.putLogEventsForAccount(accountId, logGroup, logStream, logEvents, region);
    }
}
