package io.floci.aws.core.common;

/**
 * Port to IAM's OIDC providers, so Cognito Identity can check a login with one before it stands for its user, without
 * depending on {@code services.iam}. Only a Floci that enforces IAM checks: there an identity's token opens a role.
 */
public interface FederatedLogins {

    /** Whether logins are checked. Where they are not, every one is {@link Standing#TRUSTED}. */
    boolean checked();

    /** How {@code token} stands with the provider IAM has under {@code providerArn}, its client ids and its keys. */
    Standing withRegisteredProvider(String providerArn, String token);

    /** How {@code token} stands with a public provider, {@code provider} being its issuer without the scheme. */
    Standing withPublicProvider(String provider, String clientId, String token);

    enum Standing {
        TRUSTED,
        /** The token is for none of the provider's clients, or IAM has no such provider. */
        WRONG_AUDIENCE,
        /** The provider's keys do not verify the token, or cannot be read. */
        UNVERIFIED
    }
}
