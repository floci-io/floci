package io.floci.aws.services.iot.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The {@code versionUpdateByJobsConfig} member of the software package catalog's configuration. */
@RegisterForReflection
public record IotPackageConfiguration(boolean enabled, String roleArn) {
}
