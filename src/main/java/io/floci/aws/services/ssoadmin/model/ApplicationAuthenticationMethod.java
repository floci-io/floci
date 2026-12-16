package io.floci.aws.services.ssoadmin.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

@RegisterForReflection
public record ApplicationAuthenticationMethod(
        String applicationArn,
        String authenticationMethodType,
        JsonNode authenticationMethod) {}
