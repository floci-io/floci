package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** The body of UpdateAccessEntry. A member the request leaves out is null, and the entry keeps what it had. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record UpdateAccessEntryRequest(List<String> kubernetesGroups, String username, String clientRequestToken) {}
