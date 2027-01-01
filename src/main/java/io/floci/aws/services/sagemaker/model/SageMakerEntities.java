package io.floci.aws.services.sagemaker.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

@RegisterForReflection
public final class SageMakerEntities {
    private SageMakerEntities() {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ModelResource {
        public String modelName;
        public String modelArn;
        public Map<String, Object> primaryContainer = new LinkedHashMap<>();
        public List<Map<String, Object>> containers = new ArrayList<>();
        public String executionRoleArn;
        public long creationTime;
        public String region;
        public String accountId;
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EndpointConfigResource {
        public String endpointConfigName;
        public String endpointConfigArn;
        public List<Map<String, Object>> productionVariants = new ArrayList<>();
        /** The request's AsyncInferenceConfig; null for an endpoint that answers its invocations itself. */
        public Map<String, Object> asyncInferenceConfig;
        public long creationTime;
        public String region;
        public String accountId;
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EndpointResource {
        public String endpointName;
        public String endpointArn;
        public String endpointConfigName;
        public String endpointStatus;
        public String failureReason;
        public long creationTime;
        public long lastModifiedTime;
        public String region;
        public String accountId;
        public String containerId;
        public String invokeHost;
        public int invokePort;
        /** The production variant whose model the running container serves, null while none runs. */
        public String hostedVariant;
        /** The desired variants of this deployment. Null for records persisted before variants were captured. */
        public List<Map<String, Object>> productionVariants;
        /** The AsyncInferenceConfig the endpoint was last created or updated with; null for a synchronous one. */
        public Map<String, Object> asyncInferenceConfig;
        // Bumped every time a start (create or update) is kicked off; a start worker only
        // persists its result while it is still the current one for this endpoint, so a
        // superseding update or a delete does not get overwritten by a stale worker finishing
        // late.
        public long generation;
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TrainingJobResource {
        public String trainingJobName;
        public String trainingJobArn;
        public String trainingJobStatus;
        public String secondaryStatus;
        public String failureReason;
        public long creationTime;
        public long trainingStartTime;
        public long trainingEndTime;
        public String region;
        public String accountId;
        public Map<String, Object> algorithmSpecification = new LinkedHashMap<>();
        public List<Map<String, Object>> inputDataConfig = new ArrayList<>();
        public Map<String, Object> outputDataConfig = new LinkedHashMap<>();
        public Map<String, String> environment = new LinkedHashMap<>();
        public Map<String, Object> resourceConfig = new LinkedHashMap<>();
        public Map<String, Object> stoppingCondition = new LinkedHashMap<>();
        public Map<String, String> hyperParameters = new LinkedHashMap<>();
        public String roleArn;
        public long lastModifiedTime;
        public List<SecondaryStatusTransition> secondaryStatusTransitions = new ArrayList<>();
        public String modelArtifactsS3ModelArtifacts;
        public boolean restartCleanupPending;
        public String containerId;
        public Map<String, String> tags = new LinkedHashMap<>();

        public synchronized void recordSecondaryStatus(String status, long timestamp, String message) {
            this.secondaryStatus = status;
            this.lastModifiedTime = timestamp;
            if (!secondaryStatusTransitions.isEmpty()) {
                SecondaryStatusTransition previous =
                        secondaryStatusTransitions.get(secondaryStatusTransitions.size() - 1);
                if (previous.endTime == 0) {
                    previous.endTime = timestamp;
                }
                if (Objects.equals(previous.status, status)) {
                    if (message != null) {
                        previous.statusMessage = message;
                    }
                    return;
                }
            }
            SecondaryStatusTransition transition = new SecondaryStatusTransition();
            transition.status = status;
            transition.startTime = timestamp;
            if ("Completed".equals(status) || "Failed".equals(status)
                    || "Stopped".equals(status) || "MaxRuntimeExceeded".equals(status)) {
                transition.endTime = timestamp;
            }
            transition.statusMessage = message;
            secondaryStatusTransitions.add(transition);
        }

        public synchronized List<SecondaryStatusTransition> secondaryStatusTransitionsSnapshot() {
            return new ArrayList<>(secondaryStatusTransitions);
        }
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SecondaryStatusTransition {
        public String status;
        public long startTime;
        public long endTime;
        public String statusMessage;
    }
}
