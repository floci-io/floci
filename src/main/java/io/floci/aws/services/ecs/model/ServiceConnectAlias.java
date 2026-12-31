package io.floci.aws.services.ecs.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * A Service Connect client alias as a task of a service in the namespace resolves it: {@code dnsName} on {@code port}
 * answers at the loopback {@code address} the task's proxy listens on, which forwards each connection to an instance of
 * the Cloud Map service {@code cloudMapServiceId}, as ECS's Service Connect proxy does at 127.255.0.0/16.
 */
@RegisterForReflection
public record ServiceConnectAlias(String dnsName, int port, String address, String cloudMapServiceId) {
}
