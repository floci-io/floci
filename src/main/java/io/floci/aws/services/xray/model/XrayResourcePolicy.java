package io.floci.aws.services.xray.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/** A resource policy of an account in a Region. {@code revision} counts its documents, from 1. */
@RegisterForReflection
public record XrayResourcePolicy(String name, String document, long revision, Instant lastUpdated) {
}
