package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.core.common.concurrent.MonitorWait;
import io.floci.aws.core.common.concurrent.WorkerResetFence;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.SecondaryStatusTransition;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.core.lifecycle.Resettable;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Delivers immutable snapshots of persisted state changes in order, outside the SageMaker service lock.
 * Delivery is best effort because the state transition has already succeeded. A slow target can delay
 * subsequent events, while the bounded queue keeps it from delaying SageMaker operations.
 */
@ApplicationScoped
class SageMakerEventPublisher implements Resettable, AccountPurgeable {
    private static final Logger LOG = Logger.getLogger(SageMakerEventPublisher.class);
    private static final String SOURCE = "aws.sagemaker";
    private static final String ENDPOINT_STATE_CHANGE = "SageMaker Endpoint State Change";
    private static final String TRAINING_JOB_STATE_CHANGE = "SageMaker Training Job State Change";
    private static final int MAX_PENDING_EVENTS = 256;
    private static final Duration DELIVERY_DRAIN_TIMEOUT = Duration.ofMillis(WorkerResetFence.DRAIN_TIMEOUT_MILLIS);

    private final EventBridgeService events;
    private final ServiceRegistry registry;
    private final ObjectMapper mapper;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("sagemaker-events").factory());
    private final Object deliveryLock = new Object();
    // Guarded by deliveryLock. The worker claims an event and marks it in flight in one step.
    private final Queue<StateChange> queued = new ArrayDeque<>();
    private final Set<String> purgedAccounts = new HashSet<>();
    private StateChange inFlight;
    private long generation;
    private boolean draining;
    private boolean paused;
    private boolean stopped;

    private record StateChange(String type, String detail, String arn, String accountId, String region) {
    }

    @Inject
    SageMakerEventPublisher(EventBridgeService events, ServiceRegistry registry, ObjectMapper mapper) {
        this.events = events;
        this.registry = registry;
        this.mapper = mapper;
    }

    long admissionGeneration() {
        synchronized (deliveryLock) {
            return paused || stopped ? -1 : generation;
        }
    }

    boolean enabled(long admittedIn) {
        synchronized (deliveryLock) {
            return canEnqueue(admittedIn) && registry.isServiceEnabled("events");
        }
    }

    private boolean canEnqueue(long admittedIn) {
        return admittedIn == generation && !paused && !stopped;
    }

    void queueEndpoint(EndpointResource endpoint, List<Map<String, Object>> variants, long admittedIn) {
        ObjectNode detail = mapper.createObjectNode()
                .put("EndpointName", endpoint.endpointName)
                .put("EndpointArn", endpoint.endpointArn)
                .put("EndpointConfigName", endpoint.endpointConfigName)
                .put("EndpointStatus", "InService".equals(endpoint.endpointStatus)
                        ? "IN_SERVICE" : endpoint.endpointStatus.toUpperCase(Locale.ROOT))
                .put("CreationTime", endpoint.creationTime)
                .put("LastModifiedTime", endpoint.lastModifiedTime);
        ArrayNode productionVariants = detail.putArray("ProductionVariants");
        for (Map<String, Object> variant : variants) {
            ObjectNode entry = productionVariants.addObject();
            entry.set("VariantName", mapper.valueToTree(variant.get("VariantName")));
            entry.set("DesiredWeight", mapper.valueToTree(variant.getOrDefault("InitialVariantWeight", 1.0)));
            if (variant.get("InitialInstanceCount") != null) {
                entry.set("DesiredInstanceCount", mapper.valueToTree(variant.get("InitialInstanceCount")));
            }
        }
        detail.set("Tags", mapper.valueToTree(endpoint.tags));
        if (endpoint.failureReason != null) {
            detail.put("FailureReason", endpoint.failureReason);
        }
        enqueue(new StateChange(ENDPOINT_STATE_CHANGE, detail.toString(), endpoint.endpointArn,
                endpoint.accountId, endpoint.region), admittedIn);
    }

    void queueTrainingJob(TrainingJobResource job, String accountId, long modifiedAt, long admittedIn) {
        ObjectNode detail = mapper.createObjectNode()
                .put("TrainingJobName", job.trainingJobName)
                .put("TrainingJobArn", job.trainingJobArn)
                .put("TrainingJobStatus", job.trainingJobStatus)
                .put("SecondaryStatus", job.secondaryStatus)
                .put("CreationTime", Long.toString(job.creationTime))
                .put("LastModifiedTime", Long.toString(modifiedAt));
        detail.set("AlgorithmSpecification", mapper.valueToTree(job.algorithmSpecification));
        detail.set("HyperParameters", mapper.valueToTree(job.hyperParameters));
        detail.set("InputDataConfig", mapper.valueToTree(job.inputDataConfig));
        detail.set("OutputDataConfig", mapper.valueToTree(job.outputDataConfig));
        detail.set("ResourceConfig", mapper.valueToTree(job.resourceConfig));
        detail.set("StoppingCondition", mapper.valueToTree(job.stoppingCondition));
        detail.set("Tags", mapper.valueToTree(job.tags));
        if (job.roleArn != null) {
            detail.put("RoleArn", job.roleArn);
        }
        ArrayNode transitions = detail.putArray("SecondaryStatusTransitions");
        for (SecondaryStatusTransition transition : job.secondaryStatusTransitionsSnapshot()) {
            ObjectNode entry = transitions.addObject()
                    .put("Status", transition.status)
                    .put("StartTime", Long.toString(transition.startTime));
            if (transition.endTime > 0) {
                entry.put("EndTime", Long.toString(transition.endTime));
            }
            if (transition.statusMessage != null) {
                entry.put("StatusMessage", transition.statusMessage);
            }
        }
        if (job.trainingStartTime > 0) {
            detail.put("TrainingStartTime", Long.toString(job.trainingStartTime));
        }
        if (job.trainingEndTime > 0) {
            detail.put("TrainingEndTime", Long.toString(job.trainingEndTime));
        }
        if (job.failureReason != null) {
            detail.put("FailureReason", job.failureReason);
        }
        if (job.modelArtifactsS3ModelArtifacts != null) {
            detail.putObject("ModelArtifacts").put("S3ModelArtifacts", job.modelArtifactsS3ModelArtifacts);
        }
        enqueue(new StateChange(TRAINING_JOB_STATE_CHANGE, detail.toString(), job.trainingJobArn,
                accountId, job.region), admittedIn);
    }

    private void enqueue(StateChange change, long admittedIn) {
        synchronized (deliveryLock) {
            if (!canEnqueue(admittedIn) || purgedAccounts.contains(change.accountId())) {
                return;
            }
            if (queued.size() >= MAX_PENDING_EVENTS) {
                LOG.warnv("Dropped SageMaker state change for {0} because the event queue is full", change.arn());
                return;
            }
            queued.add(change);
            if (!draining) {
                worker.execute(this::drain);
                draining = true;
            }
        }
    }

    private void drain() {
        while (true) {
            StateChange change;
            synchronized (deliveryLock) {
                change = paused || stopped ? null : queued.poll();
                if (change == null) {
                    draining = false;
                    return;
                }
                inFlight = change;
            }
            try {
                RequestScopes.runAs(change.accountId(), change.region(), () ->
                        events.publishServiceEvent(SOURCE, change.type(), change.detail(), change.arn(), change.region()));
            } catch (RuntimeException e) {
                LOG.warnv(e, "Could not publish SageMaker state change for {0}", change.arn());
            } finally {
                synchronized (deliveryLock) {
                    inFlight = null;
                    deliveryLock.notifyAll();
                }
            }
        }
    }

    @Override
    public void beforeReset() {
        synchronized (deliveryLock) {
            paused = true;
            generation++;
            queued.clear();
            awaitDelivery(null);
        }
    }

    @Override
    public void clear() {
        synchronized (deliveryLock) {
            queued.clear();
            purgedAccounts.clear();
        }
    }

    @Override
    public void afterReset() {
        synchronized (deliveryLock) {
            paused = false;
        }
    }

    @Override
    public void purgeAccount(String accountId) {
        synchronized (deliveryLock) {
            // A permanent closure stays in effect until a full reset, including while storage is being purged.
            purgedAccounts.add(accountId);
            queued.removeIf(change -> accountId.equals(change.accountId()));
            awaitDelivery(accountId);
        }
    }

    /** Refuse the wipe if a current delivery can still write into the stores being cleared. */
    private void awaitDelivery(String accountId) {
        try {
            if (!MonitorWait.until(deliveryLock, () -> inFlight == null
                    || (accountId != null && !accountId.equals(inFlight.accountId())), DELIVERY_DRAIN_TIMEOUT)) {
                throw new IllegalStateException("SageMaker EventBridge delivery did not finish before state removal");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for SageMaker EventBridge delivery", e);
        }
    }

    @PreDestroy
    void shutdown() {
        synchronized (deliveryLock) {
            stopped = true;
            queued.clear();
            worker.shutdownNow();
        }
    }
}
