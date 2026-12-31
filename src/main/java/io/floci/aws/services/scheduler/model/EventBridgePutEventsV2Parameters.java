package io.floci.aws.services.scheduler.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** EventBridge Scheduler {@code Target.EventBridgePutEventsV2Parameters}. */
@RegisterForReflection
public record EventBridgePutEventsV2Parameters(String detailType, String source) {
}
