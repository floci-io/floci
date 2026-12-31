package io.floci.aws.core.common;

import java.time.Instant;
import java.util.Optional;

/**
 * Port to the sessions STS opens for identity pools, so Cognito Identity can give its identities a role's credentials
 * without depending on {@code services.iam}.
 */
public interface IdentityPoolSessions {

    /**
     * A session of {@code roleArn}, opened with {@code token}, the pool's own for the identity; a {@code guest}'s is
     * limited by the session policies Cognito gives one. Empty where STS refuses the role.
     */
    Optional<Session> open(String roleArn, String token, boolean guest);

    /**
     * The provider whose token opened the session {@code accessKeyId}, its issuer's name for an identity pool's. Empty
     * for a key no web identity token opened.
     */
    Optional<String> providerOf(String accessKeyId);

    record Session(String accessKeyId, String secretKey, String sessionToken, Instant expiration) {
    }
}
