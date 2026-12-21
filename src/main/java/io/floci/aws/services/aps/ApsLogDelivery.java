package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerLogSink;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Puts an AMP event, a workspace's or a scraper's, in the log stream of the log group its logging configuration names.
 */
final class ApsLogDelivery {

    private static final Logger LOG = Logger.getLogger(ApsLogDelivery.class);

    private ApsLogDelivery() {
    }

    /**
     * Puts {@code event} in {@code logStream} of the log group {@code logGroupArn} names, creating the stream the first
     * time. A log group deleted since the configuration was made takes nothing: the event is dropped.
     */
    static void send(ContainerLogSink sink, String logGroupArn, String logStream, ContainerLogSink.Event event) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(logGroupArn);
        String logGroup = ApsService.logGroupName(arn);
        try {
            sink.putEvents(arn.accountId(), logGroup, logStream, List.of(event), arn.region());
        } catch (AwsException expected) {
            // The stream is created the first time an event goes to it, or again after someone deleted it.
            sink.ensureStream(arn.accountId(), logGroup, logStream, arn.region());
            try {
                sink.putEvents(arn.accountId(), logGroup, logStream, List.of(event), arn.region());
            } catch (AwsException e) {
                LOG.debugv("Dropped an AMP event for log group {0}: {1}", logGroupArn, e.getMessage());
            }
        }
    }
}
