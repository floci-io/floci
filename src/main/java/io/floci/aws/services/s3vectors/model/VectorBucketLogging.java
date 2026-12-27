package io.floci.aws.services.s3vectors.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * Where a vector bucket's server access logs go: the general purpose bucket, the prefix of the log objects' keys, and
 * the date their keys are partitioned by, {@code EventTime} or {@code DeliveryTime}.
 */
@RegisterForReflection
public record VectorBucketLogging(String targetBucket, String targetPrefix, String partitionDateSource) {
}
