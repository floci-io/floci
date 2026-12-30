package io.floci.aws.services.amazonmq.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** A broker engine: a request names it in any case, and a configuration reports the spelling AWS gives it. */
@RegisterForReflection
public enum MqEngine {
    ACTIVEMQ("ActiveMQ"),
    RABBITMQ("RabbitMQ");

    private final String displayName;

    MqEngine(String displayName) {
        this.displayName = displayName;
    }

    public String displayName() {
        return displayName;
    }
}
