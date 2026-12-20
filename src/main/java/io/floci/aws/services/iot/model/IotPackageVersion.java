package io.floci.aws.services.iot.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

@RegisterForReflection
public record IotPackageVersion(String packageName, String versionName, String packageVersionArn, String description,
                                Map<String, String> attributes, S3Location artifact, String recipe, String status,
                                Instant creationDate, Instant lastModifiedDate, Map<String, String> tags) {

    @RegisterForReflection
    public record S3Location(String bucket, String key, String version) {
    }
}
