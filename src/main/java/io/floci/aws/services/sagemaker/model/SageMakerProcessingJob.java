package io.floci.aws.services.sagemaker.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.Map;

/** A stored processing job. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SageMakerProcessingJob {
    public String processingJobName;
    public String processingJobArn;
    /** Tells this job from one of the same name created after a reset. */
    public String runId;
    public String processingJobStatus;
    public String exitMessage;
    public String failureReason;
    public long creationTime;
    public long lastModifiedTime;
    public long processingStartTime;
    public long processingEndTime;
    public String region;
    public String accountId;
    /** The members of the request that DescribeProcessingJob answers as they were given, with their defaults. */
    public Map<String, Object> definition = new LinkedHashMap<>();
    public Map<String, String> tags = new LinkedHashMap<>();
}
