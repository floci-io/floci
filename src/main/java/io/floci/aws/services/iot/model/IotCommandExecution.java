package io.floci.aws.services.iot.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

import java.time.Instant;

/**
 * One execution of a command on a thing or MQTT client. Its status is not stored: with no device
 * report it is CREATED until {@code executionTimeoutSeconds} have passed and TIMED_OUT afterwards.
 * {@code request} is the StartCommandExecution request, kept to compare a reused clientToken.
 */
@RegisterForReflection
public record IotCommandExecution(String executionId, String commandArn, String namespace, String targetArn,
                                  JsonNode parameters, long executionTimeoutSeconds, Instant createdAt,
                                  String clientToken, JsonNode request) {
}
