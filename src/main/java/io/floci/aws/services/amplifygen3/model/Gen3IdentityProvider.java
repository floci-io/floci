package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/**
 * Who signs in the visitors of an app's environments with access control.
 *
 * @param id   new with each change but that of the secret, so a visitor signed in by the one before signs in again
 * @param oidc null for IAM Identity Center
 * @param team null for an OpenID Connect provider
 */
@RegisterForReflection
public record Gen3IdentityProvider(String region, String appName, String id, String name, Oidc oidc, Team team,
                                   double createdAt, double updatedAt) {

    public static final String ACTIVE = "ACTIVE";

    /**
     * @param issuer          who the provider's tokens are from by its discovery document
     * @param claimsSupported the claims that document lists, or null when it lists none
     * @param secretInForm    whether the token endpoint takes the client's secret only in the form
     */
    @RegisterForReflection
    public record Oidc(String issuerUrl, String issuer, String clientId, String clientSecret, String tokenType,
                       List<String> tokenValidations, String authorizationEndpoint, String tokenEndpoint,
                       String grantType, String refreshTokenStrategy, Map<String, String> authorizeRequestParams,
                       Map<String, String> tokenRequestParams, List<String> claimsSupported, boolean secretInForm) {

        public Oidc withSecret(String secret) {
            return new Oidc(issuerUrl, issuer, clientId, secret, tokenType, tokenValidations, authorizationEndpoint,
                    tokenEndpoint, grantType, refreshTokenStrategy, authorizeRequestParams, tokenRequestParams,
                    claimsSupported, secretInForm);
        }
    }

    /** @param groupId the only group whose members are let in, or null for every user */
    @RegisterForReflection
    public record Team(String instanceArn, String identityStoreId, String groupId) {
    }

    public String type() {
        return oidc == null ? "IAM_IDENTITY_CENTER" : "OIDC";
    }

    public Gen3IdentityProvider withSecret(String secret, double now) {
        return new Gen3IdentityProvider(region, appName, id, name, oidc.withSecret(secret), team, createdAt, now);
    }
}
