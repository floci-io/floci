package io.floci.aws.services.cognitoidentity.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/** The public key of a deleted identity pool, kept until {@code lastTokenExpiry} for the tokens it has signed. */
@RegisterForReflection
public record RetiredKey(String identityPoolId, String keyId, String publicKey, Instant lastTokenExpiry) {
}
