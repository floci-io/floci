package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * The "MWAA Environment Status Change" events Amazon MWAA sends to the default EventBridge bus. AWS publishes no
 * example of one: the detail is the API's {@code Environment} in lower camel case, as the Lambda function of the user
 * guide's "Automate managing your own environment endpoints" tutorial reads it.
 */
@ApplicationScoped
public class MwaaEventPublisher {

    private static final Logger LOG = Logger.getLogger(MwaaEventPublisher.class);

    static final String SOURCE = "aws.airflow";
    static final String STATUS_CHANGE = "MWAA Environment Status Change";
    /** The API marks it sensitive, and a rule can send the event anywhere. */
    private static final String SENSITIVE = "AirflowConfigurationOptions";
    /** Lower camel case without the members that are not set; the keys of the tags are the user's own. */
    private static final ApiShapeConverter.Rules DETAIL =
            new ApiShapeConverter.Rules(Map.of(), Set.of("Tags"), Set.of(), true);
    private static final long SHUTDOWN_SECONDS = 5;

    private final EventBridgeService eventBridgeService;
    private final ObjectMapper objectMapper;
    private final ExecutorService publisher = Executors.newVirtualThreadPerTaskExecutor();
    /** The last event queued of each environment, by ARN: its own leave in order, and wait for no other's target. */
    private final Map<String, CompletableFuture<Void>> lastEvents = new ConcurrentHashMap<>();
    private volatile boolean stopping;

    @Inject
    public MwaaEventPublisher(EventBridgeService eventBridgeService, ObjectMapper objectMapper) {
        this.eventBridgeService = eventBridgeService;
        this.objectMapper = objectMapper;
    }

    @PreDestroy
    void shutdown() {
        stopping = true;
        try {
            CompletableFuture.allOf(lastEvents.values().toArray(CompletableFuture[]::new))
                    .get(SHUTDOWN_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException | TimeoutException e) {
            LOG.warnv("Floci stopped before the status change events of {0} MWAA environment(s) were sent: {1}",
                    lastEvents.size(), e);
        }
        publisher.shutdownNow();
    }

    /** Sends the event of the environment, as it is now, being in {@code status}. */
    void statusChanged(Environment environment, EnvironmentStatus status, String accountId, String region) {
        if (stopping) {
            LOG.debugv("Floci is stopping: MWAA environment {0} going {1} is not sent to EventBridge",
                    environment.getName(), status);
            return;
        }
        String detail = detail(environment, status).toString();
        String arn = environment.getArn();
        Runnable publish = () -> RequestScopes.runAs(accountId, region,
                () -> eventBridgeService.publishServiceEvent(SOURCE, STATUS_CHANGE, detail, arn, region));
        CompletableFuture<Void> event = lastEvents.compute(arn, (key, last) -> last == null
                ? CompletableFuture.runAsync(publish, publisher)
                : last.exceptionally(failure -> null).thenRunAsync(publish, publisher));
        event.whenComplete((done, failure) -> {
            lastEvents.remove(arn, event);
            if (failure != null) {
                LOG.warnv(failure, "Could not send MWAA environment {0} going {1} to EventBridge", arn, status);
            }
        });
    }

    ObjectNode detail(Environment environment, EnvironmentStatus status) {
        ObjectNode members = objectMapper.valueToTree(environment);
        members.remove(SENSITIVE);
        members.put("Status", status.name());
        return (ObjectNode) ApiShapeConverter.convert(members, DETAIL);
    }
}
