package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.util.List;
import java.util.Map;

/**
 * The verified claims of a web-identity JWT.
 *
 * @param issuer   the {@code iss} claim
 * @param subject  the {@code sub} claim. For IRSA, {@code system:serviceaccount:<ns>:<sa>}
 * @param audiences the claim the token's audience is read from, {@code aud} unless the verifier was given others
 *                  ({@code azp} before {@code aud} for AWS STS), normalized to a list (JWT allows string or array)
 * @param principalTags the session tags the token passes, from either of the two claim formats
 *                      AWS publishes for them, and empty when it passes none
 * @param transitiveTagKeys the keys among those tags the token asks to set as transitive, from
 *                          either format, and empty when it asks for none
 * @param claims the token's whole payload, for a claim a caller names itself: the source identity the
 *               generated table says a token carries
 */
public record WebIdentityToken(String issuer, String subject, List<String> audiences,
                               Map<String, String> principalTags,
                               List<String> transitiveTagKeys, JsonNode claims) {

    public WebIdentityToken(String issuer, String subject, List<String> audiences) {
        this(issuer, subject, audiences, Map.of(), List.of());
    }

    public WebIdentityToken(String issuer, String subject, List<String> audiences,
                            Map<String, String> principalTags, List<String> transitiveTagKeys) {
        this(issuer, subject, audiences, principalTags, transitiveTagKeys, MissingNode.getInstance());
    }
}
