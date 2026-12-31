package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.FederatedLogins;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.OidcIssuerKeyLookup;
import io.floci.aws.core.common.WebIdentityTokenVerifier;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.SAMLProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

/**
 * Verifies a login as STS does: an OIDC provider's token against the keys of its issuer, and a SAML provider's
 * assertion against the certificate IAM has for it.
 */
@ApplicationScoped
public class FederatedLoginVerifier implements FederatedLogins {

    private static final Logger LOG = Logger.getLogger(FederatedLoginVerifier.class);

    private final EmulatorConfig config;
    private final IamService iamService;
    private final WebIdentityTokenVerifier tokenVerifier;
    private final OidcIssuerKeyLookup hostedIssuerKeys;
    private final JwtSignatureVerifier publishedKeys;
    private final SAMLProviderService samlProviders;
    private final Clock clock;

    @Inject
    public FederatedLoginVerifier(EmulatorConfig config, IamService iamService, WebIdentityTokenVerifier tokenVerifier,
                                  OidcIssuerKeyLookup hostedIssuerKeys, JwtSignatureVerifier publishedKeys,
                                  SAMLProviderService samlProviders, Clock clock) {
        this.config = config;
        this.iamService = iamService;
        this.tokenVerifier = tokenVerifier;
        this.hostedIssuerKeys = hostedIssuerKeys;
        this.publishedKeys = publishedKeys;
        this.samlProviders = samlProviders;
        this.clock = clock;
    }

    @Override
    public boolean checked() {
        return config.services().iam().enforcementEnabled();
    }

    @Override
    public Standing withRegisteredProvider(String providerArn, String token) {
        if (!checked()) {
            return Standing.TRUSTED;
        }
        Optional<OpenIDConnectProvider> provider = iamService.findOpenIDConnectProvider(
                AwsArnUtils.parse(providerArn).accountId(), providerArn);
        // As at STS: "If the azp parameter is present, check this value against listed client IDs in your OIDC
        // provider. If the azp parameter isn't present, check the aud parameter" (Cognito Developer Guide).
        return provider.isEmpty() ? Standing.WRONG_AUDIENCE
                : standing(provider.get().getUrl(), provider.get().getClientIdList(),
                        IamAuthorizedActions.webIdentityClaims().audience(), token);
    }

    @Override
    public Standing withPublicProvider(String provider, String clientId, String token) {
        // The guide's Google login on Android asks for a token with the audience "audience:server:client_id:" and the
        // app's client id. Google sets such a token's azp to the Android client's own.
        return checked() ? standing(provider, List.of(clientId), List.of(WebIdentityTokenVerifier.AUDIENCE_CLAIM),
                token) : Standing.TRUSTED;
    }

    @Override
    public Optional<SamlLogin> samlLogin(String providerArn, String encoded) {
        Optional<SAMLProvider> provider = samlProviders.find(providerArn);
        if (provider.isEmpty()) {
            return Optional.empty();
        }
        try {
            SAMLAssertionVerifier.Verified verified =
                    SAMLAssertionVerifier.read(encoded, provider.get(), clock.instant());
            ObjectNode claims = JacksonConfig.jsonMapper().createObjectNode();
            verified.attributes().forEach((name, values) -> {
                ArrayNode held = claims.putArray(name);
                values.forEach(value -> held.add(value));
            });
            claims.put("sub", verified.subject());
            claims.put("aud", verified.recipient());
            return Optional.of(new SamlLogin(claims, verified.roles().stream()
                    .filter(pair -> pair.principalArn().equals(providerArn))
                    .map(SAMLAssertionVerifier.RolePair::roleArn).distinct().toList()));
        } catch (SAMLAssertionVerifier.InvalidAssertionException e) {
            LOG.debugv("Refusing a login with {0}: {1}", providerArn, e.getMessage());
            return Optional.empty();
        }
    }

    /** How {@code token} stands, its audience being the first of {@code audienceClaims} it sets. */
    private Standing standing(String provider, List<String> clientIds, List<String> audienceClaims, String token) {
        // IAM takes only https issuers, and stores them without the scheme.
        String issuer = "https://" + provider;
        Optional<JsonNode> claims = tokenVerifier.peekClaims(token);
        // Google writes its issuer either way, and Cognito matches it with the name the login is keyed by.
        String declared = tokenVerifier.peekIssuer(token).orElse(null);
        if (claims.isEmpty() || !issuer.equals(declared) && !provider.equals(declared)) {
            return Standing.UNVERIFIED;
        }
        if (!isFor(claims.get(), audienceClaims, clientIds)) {
            return Standing.WRONG_AUDIENCE;
        }
        Optional<RSAPublicKey> key = hostedIssuerKeys.findVerificationKey(issuer)
                .or(() -> publishedKey(tokenVerifier, publishedKeys, issuer, token));
        if (key.isEmpty()) {
            return Standing.UNVERIFIED;
        }
        try {
            tokenVerifier.verify(token, key.get(), declared, clientIds, audienceClaims);
            return Standing.TRUSTED;
        } catch (WebIdentityTokenVerifier.InvalidTokenException e) {
            LOG.debugv("Refusing a login with {0}: {1}", provider, e.getMessage());
            return Standing.UNVERIFIED;
        }
    }

    /** Whether the first of {@code audienceClaims} the token sets names one of {@code clientIds}. */
    private static boolean isFor(JsonNode claims, List<String> audienceClaims, List<String> clientIds) {
        return audienceClaims.stream().map(claims::path)
                .filter(claim -> !claim.isMissingNode() && !claim.isNull()).findFirst()
                .filter(claim -> claim.isArray()
                        ? claim.valueStream().anyMatch(value -> clientIds.contains(JsonNodes.asText(value, null)))
                        : clientIds.contains(JsonNodes.asText(claim, null)))
                .isPresent();
    }

    /**
     * The key {@code issuer} publishes that {@code token} names as its signer, fetched from its {@code jwks_uri}; for
     * a token naming no key (no {@code kid}, or a null one), the key it publishes when its set holds only one. A
     * {@code kid} that is no key id names a key no issuer publishes, so its token gets none. The IAM User Guide names
     * no {@code kid} rule, so this follows OpenID Connect Core 1.0, which asks for one only where the key set holds
     * several. Empty when the keys cannot be fetched or none is that key.
     */
    static Optional<RSAPublicKey> publishedKey(WebIdentityTokenVerifier tokenVerifier,
                                               JwtSignatureVerifier publishedKeys, String issuer, String token) {
        Optional<String> keyId = tokenVerifier.peekKeyId(token);
        if (keyId.isEmpty() && !tokenVerifier.namesNoKey(token)) {
            return Optional.empty();
        }
        try {
            return publishedKeys.signingKey(issuer, keyId.orElse(null));
        } catch (JwtSignatureVerifier.JwtVerificationException e) {
            LOG.debugv("Cannot fetch the keys of OIDC issuer {0}: {1}", issuer, e.getMessage());
            return Optional.empty();
        }
    }
}
