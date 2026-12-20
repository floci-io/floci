package io.floci.aws.services.backup.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** Where a report plan delivers its reports. {@code formats} holds AWS's default, {@code ["CSV"]}, when none were sent. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ReportDeliveryChannel(
        @JsonProperty("Formats") List<String> formats,
        @JsonProperty("S3BucketName") String s3BucketName,
        @JsonProperty("S3KeyPrefix") String s3KeyPrefix) {
}
