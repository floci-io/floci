package io.floci.aws.services.kinesisanalytics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** A CloudWatch log stream an application writes its logs to, by the ID the application's version gave it. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record LoggingOption(String id, String logStreamArn) {
}
