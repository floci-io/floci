package io.floci.aws.services.iam.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/**
 * The use of an access key that IAM recorded last: when, the Region of the request and the namespace of the service
 * it was made to. One value, so that a reader never sees the date of one use with the service of another.
 *
 * @see <a href="https://docs.aws.amazon.com/IAM/latest/APIReference/API_AccessKeyLastUsed.html">AccessKeyLastUsed</a>
 */
@RegisterForReflection
public record AccessKeyLastUsed(Instant lastUsedDate, String region, String serviceName) {}
