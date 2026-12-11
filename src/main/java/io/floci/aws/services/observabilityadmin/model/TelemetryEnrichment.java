package io.floci.aws.services.observabilityadmin.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The resource tags for telemetry feature of one Region of an account: whether it runs, and the Resource Explorer
 * managed view its first start created, which a later start reads again.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record TelemetryEnrichment(boolean running, String managedViewArn) {
}
