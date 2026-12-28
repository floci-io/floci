package io.floci.aws.services.cognitoidentity.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * An identity of an identity pool. {@code logins} names the providers it has a login of, and is empty for a guest.
 * Which user of a provider it stands for is kept with the pool, in {@link IdentityPool#getDeveloperIdentities()}.
 */
@RegisterForReflection
public record PooledIdentity(String identityId, String identityPoolId, Instant creationDate, Instant lastModifiedDate,
                             List<String> logins) {
}
