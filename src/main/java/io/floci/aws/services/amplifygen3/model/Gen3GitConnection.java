package io.floci.aws.services.amplifygen3.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

/**
 * The access to an account at a Git provider.
 *
 * @param provider     {@code GITHUB} or {@code GITLAB}
 * @param owner        the account, as the provider spells it
 * @param organization whether {@code owner} is an organization of the user the token is of
 * @param token        an access token of the provider, which no operation returns
 * @param webhook      names the connection in the URL the provider delivers events to
 * @param secret       proves that a delivery is of the provider
 */
@RegisterForReflection
public record Gen3GitConnection(String region, String provider, String owner, boolean organization, String token,
                                String webhook, String secret) {

    public static final String GITHUB = "GITHUB";
    public static final String GITLAB = "GITLAB";

    @Override
    public String toString() {
        return provider + " connection of " + owner + " in " + region;
    }
}
