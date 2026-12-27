package io.floci.aws.services.servicequotas.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/** The Automatic Management settings of an account in a Region; {@code exclusions} holds quota codes by service. */
@RegisterForReflection
public record AutoManagement(String optInLevel, String optInType, String notificationArn,
                             Map<String, List<String>> exclusions) {
}
