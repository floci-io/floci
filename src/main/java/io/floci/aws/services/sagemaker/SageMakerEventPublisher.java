package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;

/** Publishes SageMaker state changes to the resource owner's default EventBridge bus. */
@ApplicationScoped
class SageMakerEventPublisher {
    private static final Logger LOG = Logger.getLogger(SageMakerEventPublisher.class);
    private static final String SOURCE = "aws.sagemaker";
    private static final String ENDPOINT_STATE_CHANGE = "SageMaker Endpoint State Change";
    private static final String TRAINING_JOB_STATE_CHANGE = "SageMaker Training Job State Change";

    private final EventBridgeService events;
    private final ServiceRegistry registry;
    private final ObjectMapper mapper;
    private final Queue<StateChange> queued = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean publishing = new AtomicBoolean();

    private record StateChange(String type, String detail, String arn, String accountId, String region) {
    }

    @Inject
    SageMakerEventPublisher(EventBridgeService events, ServiceRegistry registry, ObjectMapper mapper) {
        this.events = events;
        this.registry = registry;
        this.mapper = mapper;
    }

    void queueEndpoint(EndpointResource endpoint, List<Map<String, Object>> variants) {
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
        queued.add(new StateChange(ENDPOINT_STATE_CHANGE, detail.toString(), endpoint.endpointArn,
                endpoint.accountId, endpoint.region));
    }

    void queueTrainingJob(TrainingJobResource job, String accountId, long modifiedAt) {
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
        queued.add(new StateChange(TRAINING_JOB_STATE_CHANGE, detail.toString(), job.trainingJobArn,
                accountId, job.region));
    }

    /** Drain after releasing the SageMaker lock because an EventBridge target can call SageMaker back. */
    void publishQueued() {
        while (!queued.isEmpty() && publishing.compareAndSet(false, true)) {
            try {
                StateChange change;
                while ((change = queued.poll()) != null) {
                    publish(change);
                }
            } finally {
                publishing.set(false);
            }
        }
    }

    private void publish(StateChange change) {
        try {
            if (registry.isServiceEnabled("events")) {
                RequestScopes.runAs(change.accountId(), change.region(), () ->
                        events.publishServiceEvent(SOURCE, change.type(), change.detail(), change.arn(), change.region()));
            }
        } catch (RuntimeException e) {
            LOG.warnv(e, "Could not publish SageMaker state change for {0}", change.arn());
        }
    }
}
