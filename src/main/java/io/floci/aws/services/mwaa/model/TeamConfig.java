package io.floci.aws.services.mwaa.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The DAG folder of a team of a multi-team environment, in the environment's own bucket or another. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TeamConfig(
        @JsonProperty("SourceBucketArn") String sourceBucketArn,
        @JsonProperty("DagS3Path") String dagS3Path) {
}
