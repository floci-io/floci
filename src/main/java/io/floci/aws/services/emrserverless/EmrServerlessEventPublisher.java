package io.floci.aws.services.emrserverless;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.emrserverless.model.JobRun;
import io.floci.aws.services.eventbridge.EventBridgeService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The "EMR Serverless Job Run State Change" events AWS sends to the default EventBridge bus of a job run's account
 * and Region, at "every state change of a job run", with the detail of the EMR Serverless User Guide's example
 * ("Monitoring EMR Serverless with Amazon EventBridge"). {@link EmrServerlessJobRunService} takes an event as a run
 * changes, queues the events of a call once the call has written its runs, still holding them, and publishes the queue
 * once it no longer does, so a rule's target that calls EMR Serverless never waits on the call that made the change,
 * and events go out in the order their changes were made.
 */
@ApplicationScoped
public class EmrServerlessEventPublisher {

    static final String SOURCE = "aws.emr-serverless";
    static final String JOB_RUN_STATE_CHANGE = "EMR Serverless Job Run State Change";
    // The example writes its detail's times to the microsecond: "2022-05-31T21:07:42.299487Z".
    private static final DateTimeFormatter TIME =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withZone(ZoneOffset.UTC);

    /** One event, its detail written as the run changed, for the run's account and Region. */
    record Event(String detail, String accountId, String region) {}

    private final EventBridgeService eventBridgeService;
    private final ObjectMapper objectMapper;
    private final Queue<Event> queued = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean publishing = new AtomicBoolean();

    @Inject
    public EmrServerlessEventPublisher(EventBridgeService eventBridgeService, ObjectMapper objectMapper) {
        this.eventBridgeService = eventBridgeService;
        this.objectMapper = objectMapper;
    }

    /**
     * The event for {@code run} having entered its state from {@code previousState}, null for the first state Floci
     * gives a run. "flexEnabled" is there only for a Flex run, as the guide has it.
     */
    Event jobRunStateChange(JobRun run, String previousState) {
        ObjectNode detail = objectMapper.createObjectNode()
                .put("jobRunId", run.getJobRunId())
                .put("applicationId", run.getApplicationId())
                .put("arn", run.getArn())
                .put("releaseLabel", run.getReleaseLabel())
                .put("state", run.getState());
        if (previousState != null) {
            detail.put("previousState", previousState);
        }
        detail.put("createdBy", run.getCreatedBy())
                .put("updatedAt", TIME.format(run.getUpdatedAt()))
                .put("createdAt", TIME.format(run.getCreatedAt()));
        if (run.getFlexExecution() != null && Boolean.TRUE.equals(run.getFlexExecution().get("enabled"))) {
            detail.put("flexEnabled", true);
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(run.getArn());
        return new Event(detail.toString(), arn.accountId(), arn.region());
    }

    /** Queues {@code events}, in their order, behind those already queued. */
    void queue(List<Event> events) {
        queued.addAll(events);
    }

    /** Drops the events not yet published: a reset has removed their runs. */
    void discardQueued() {
        queued.clear();
    }

    /**
     * Publishes the queued events in order, naming no resources, as the example does; called once the caller no
     * longer holds the runs. A call made while another publishes, such as a rule's target calling EMR Serverless back,
     * leaves its events queued behind the rest for that call to send.
     */
    void publishQueued() {
        while (!queued.isEmpty() && publishing.compareAndSet(false, true)) {
            try {
                Event next;
                while ((next = queued.poll()) != null) {
                    publish(next);
                }
            } finally {
                publishing.set(false);
            }
        }
    }

    private void publish(Event event) {
        // In the run's account and Region, whichever call's thread publishes it.
        RequestScopes.runAs(event.accountId(), event.region(), () -> eventBridgeService.publishServiceEvent(
                SOURCE, JOB_RUN_STATE_CHANGE, event.detail(), null, event.region()));
    }
}
