package io.floci.aws.services.cognitoidentity.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;

/**
 * An identity of an identity pool. {@code logins} names the providers it has a login of, and is empty for a guest.
 * One that has lost them all is disabled, which AWS reports in their place: {@link #DISABLED} alone after an unlink,
 * and followed by the Region after a merge into another identity.
 * Which user of a provider it stands for is kept with the pool, in {@link IdentityPool#getDeveloperIdentities()}.
 *
 * @param disabled whether its last login has been unlinked, or moved to another identity by a merge. A developer
 *                 provider may be named {@code DISABLED} too, so {@code logins} does not tell.
 */
@RegisterForReflection
public record PooledIdentity(String identityId, String identityPoolId, Instant creationDate, Instant lastModifiedDate,
                             List<String> logins, Boolean disabled) {

    private static final String DISABLED = "DISABLED";

    /** An identity stored before one could be disabled has no {@code disabled}. */
    public PooledIdentity {
        disabled = Boolean.TRUE.equals(disabled);
    }

    public PooledIdentity(String identityId, String identityPoolId, Instant creationDate, Instant lastModifiedDate,
                          List<String> logins) {
        this(identityId, identityPoolId, creationDate, lastModifiedDate, logins, false);
    }

    /** This identity with other logins, which modifies it. */
    public PooledIdentity withLogins(List<String> changed, Instant modified) {
        return new PooledIdentity(identityId, identityPoolId, creationDate, modified, List.copyOf(changed));
    }

    /** This identity after an unlink of its last login. */
    public PooledIdentity unlinked(Instant modified) {
        return new PooledIdentity(identityId, identityPoolId, creationDate, modified, List.of(DISABLED), true);
    }

    /** This identity after a merge moved its logins to another one. */
    public PooledIdentity mergedAway(String region, Instant modified) {
        return new PooledIdentity(identityId, identityPoolId, creationDate, modified, List.of(DISABLED, region), true);
    }
}
