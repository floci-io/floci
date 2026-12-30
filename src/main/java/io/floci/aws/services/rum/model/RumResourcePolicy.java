package io.floci.aws.services.rum.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/** The resource-based policy of an app monitor; the revision id is null until a request assigns one. */
@RegisterForReflection
public record RumResourcePolicy(String document, String revisionId) {
}
