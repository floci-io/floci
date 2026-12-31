package io.floci.aws.core.common;

import java.security.interfaces.RSAPublicKey;
import java.util.Optional;

/**
 * Port to the keys Cognito identity pools sign their OpenID tokens with, so STS can verify one without depending on
 * {@code services.cognitoidentity}. Every pool of a Region shares one issuer, so a key is found by the pool.
 */
public interface IdentityPoolTokenKeys {

    /**
     * The key of the pool {@code identityPoolId}, the audience of every token it signs, in whatever account it is or,
     * once deleted, was. Empty where {@code issuer} is not the pool's, or Floci has no such pool.
     */
    Optional<PoolKey> findSigningKey(String issuer, String identityPoolId);

    /**
     * A pool's public key, null for a pool that has signed nothing, with its account and the issuer the IAM User Guide
     * lists identity pools under, which a Region with an issuer of its own shares the rules of.
     */
    record PoolKey(String identityPoolId, String accountId, String listedIssuer, RSAPublicKey key) {
    }
}
