package io.floci.aws.services.securityhub.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A custom action target. */
@RegisterForReflection
public record SecurityHubActionTarget(String arn, String name, String description) {
}
