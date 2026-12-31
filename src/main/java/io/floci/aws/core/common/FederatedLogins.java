package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/**
 * Port to IAM's OIDC and SAML providers, so Cognito Identity can check a login with one before it stands for its user,
 * without depending on {@code services.iam}. Only a Floci that enforces IAM checks an OIDC login: there an identity's
 * token opens a role. A SAML assertion is always checked, as IAM holds its provider's certificate.
 */
public interface FederatedLogins {

    /** Whether logins are checked. Where they are not, every one is {@link Standing#TRUSTED}. */
    boolean checked();

    /** How {@code token} stands with the provider IAM has under {@code providerArn}, its client ids and its keys. */
    Standing withRegisteredProvider(String providerArn, String token);

    /** How {@code token} stands with a public provider, {@code provider} being its issuer without the scheme. */
    Standing withPublicProvider(String provider, String clientId, String token);

    /**
     * What the SAML assertion {@code encoded} says of its user; empty when the provider IAM has under
     * {@code providerArn} did not sign it, or it is not valid now.
     */
    Optional<SamlLogin> samlLogin(String providerArn, String encoded);

    /**
     * A verified SAML assertion: its attributes by name, with its subject as {@code sub} and the sign-in endpoint it
     * was sent to as {@code aud}, and the roles it gives its user with its provider.
     */
    record SamlLogin(JsonNode claims, List<String> roles) {
    }

    enum Standing {
        TRUSTED,
        /** The token is for none of the provider's clients, or IAM has no such provider. */
        WRONG_AUDIENCE,
        /** The provider's keys do not verify the token, or cannot be read. */
        UNVERIFIED
    }
}
