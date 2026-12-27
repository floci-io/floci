package io.floci.aws.services.account.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;

/** The last primary email update of an account, with the passcode sent to the new address while it is pending. */
@RegisterForReflection
public record PrimaryEmailUpdate(String email, String passcode, String status, Instant updatedAt) {
}
