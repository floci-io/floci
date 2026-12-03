package io.floci.aws.services.ssoadmin.model;

import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

@RegisterForReflection
public record ApplicationGrant(String applicationArn, String grantType, JsonNode grant) {}
