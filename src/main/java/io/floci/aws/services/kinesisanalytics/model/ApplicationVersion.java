package io.floci.aws.services.kinesisanalytics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * The configuration an application had in a version a later one replaced, and the status it had when that happened.
 * {@code createTimestamp} and {@code lastUpdateTimestamp} are null for a version made before Floci kept them.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record ApplicationVersion(long applicationVersionId, ApplicationStatus applicationStatus,
                                 String serviceExecutionRole, String codeS3Bucket, String codeS3Key,
                                 String codeS3ObjectVersion, int parallelism, boolean snapshotsEnabled,
                                 Map<String, Map<String, String>> environmentProperties,
                                 List<LoggingOption> loggingOptions, List<VpcConfiguration> vpcConfigurations,
                                 Instant createTimestamp, Instant lastUpdateTimestamp) {
}
