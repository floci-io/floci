package io.floci.aws.services.resourcegroupstagging.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The last compliance report an account started.
 *
 * @param startedAt when it was started, in epoch seconds
 * @param errorMessage why it could not be written, null when it was
 */
@RegisterForReflection
public record ComplianceReport(String organizationId, String s3Location, long startedAt, String errorMessage) {
}
