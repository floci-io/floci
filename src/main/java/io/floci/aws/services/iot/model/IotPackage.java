package io.floci.aws.services.iot.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

@RegisterForReflection
public record IotPackage(String packageName, String packageArn, String description, String defaultVersionName,
                         Instant creationDate, Instant lastModifiedDate, Map<String, String> tags) {
}
