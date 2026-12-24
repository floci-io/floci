package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.UserPool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Clock;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Verifies a Cognito user pool bearer token the same way real AppSync does: a valid RS256
 * signature from the pool's own signing key, a {@code kid} that names that key, and the pool's
 * real issuer, on top of the existing expiry/audience checks.
 *
 * <p>Local pools own their IDs. Only a missing pool can use an operator-pinned issuer and keys.
 */
@ApplicationScoped
public class CognitoAuthValidator {

    private final JwtClaimsDecoder jwtClaimsDecoder;
    private final CognitoService cognitoService;
    private final Clock clock;
    private final TrustedCognitoPools trustedPools;

    @Inject
    public CognitoAuthValidator(JwtClaimsDecoder jwtClaimsDecoder, CognitoService cognitoService, Clock clock,
                                TrustedCognitoPools trustedPools) {
        this.jwtClaimsDecoder = jwtClaimsDecoder;
        this.cognitoService = cognitoService;
        this.clock = clock;
        this.trustedPools = trustedPools;
    }

    public Map<String, Object> validate(String authorization, Map<String, Object> userPoolConfig, List<String> sourceIp) {
        Map<String, Object> claims = jwtClaimsDecoder.decode(authorization)
                .orElseThrow(AppSyncAuth::unauthorized);
        verifySignature(authorization, userPoolConfig, claims.get("iss") instanceof String issuer ? issuer : null);
        if (claims.get("sub") == null || String.valueOf(claims.get("sub")).isBlank()) {
            throw AppSyncAuth.unauthorized();
        }
        if (!unexpired(claims)) {
            throw AppSyncAuth.unauthorized();
        }
        if (!audienceMatches(claims, userPoolConfig)) {
            throw AppSyncAuth.unauthorized();
        }
        String defaultAction = coerceString(userPoolConfig == null ? null : userPoolConfig.get("defaultAction"), "ALLOW");
        return IdentityBuilder.cognito(claims, sourceIp, defaultAction);
    }

    private void verifySignature(String authorization, Map<String, Object> userPoolConfig, String issuer) {
        String poolId = userPoolConfig == null ? null : coerceString(userPoolConfig.get("userPoolId"), null);
        if (poolId == null || issuer == null) {
            throw AppSyncAuth.unauthorized();
        }
        Map<String, Object> header = jwtClaimsDecoder.decodeHeader(authorization)
                .orElseThrow(AppSyncAuth::unauthorized);
        if (!"RS256".equals(header.get("alg"))) {
            throw AppSyncAuth.unauthorized();
        }
        if (!(header.get("kid") instanceof String kid) || kid.isBlank()) {
            throw AppSyncAuth.unauthorized();
        }
        String token = jwtClaimsDecoder.rawToken(authorization).orElseThrow(AppSyncAuth::unauthorized);
        int lastDot = token.lastIndexOf('.');
        String signingInput = token.substring(0, lastDot);
        try {
            PublicKey key = signingKey(poolId, userPoolConfig, issuer, kid);
            Signature verifier = Signature.getInstance("SHA256withRSA");
            verifier.initVerify(key);
            verifier.update(signingInput.getBytes(StandardCharsets.UTF_8));
            if (!verifier.verify(Base64.getUrlDecoder().decode(token.substring(lastDot + 1)))) {
                throw AppSyncAuth.unauthorized();
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw AppSyncAuth.unauthorized();
        }
    }

    private PublicKey signingKey(String poolId, Map<String, Object> config, String issuer, String kid)
            throws GeneralSecurityException {
        UserPool pool = localPool(poolId);
        if (pool == null) {
            TrustedCognitoPools.Trust trust = trustedPools.find(config, issuer);
            if (trust == null || !trust.keys().containsKey(kid)) {
                throw AppSyncAuth.unauthorized();
            }
            return trust.keys().get(kid);
        }
        if (!issuer.equals(expectedIssuer(config)) || !kid.equals(pool.getSigningKeyId())
                || pool.getSigningPublicKey() == null) {
            throw AppSyncAuth.unauthorized();
        }
        byte[] encodedKey = Base64.getDecoder().decode(pool.getSigningPublicKey());
        return KeyFactory.getInstance("RSA").generatePublic(new X509EncodedKeySpec(encodedKey));
    }

    boolean matchesProvider(Map<String, Object> claims, Map<String, Object> userPoolConfig) {
        return claims.get("sub") != null
                && unexpired(claims)
                && issuerMatches(claims, userPoolConfig)
                && audienceMatches(claims, userPoolConfig);
    }

    private boolean unexpired(Map<String, Object> claims) {
        Long exp = asLong(claims.get("exp"));
        if (exp == null) {
            return false;
        }
        return exp > clock.instant().getEpochSecond();
    }

    private boolean issuerMatches(Map<String, Object> claims, Map<String, Object> config) {
        String iss = coerceString(claims.get("iss"), null);
        if (iss == null) {
            return false;
        }
        if (iss.equals(expectedIssuer(config))) {
            return true;
        }
        // A shadowed pin must not claim a token meant for another provider, such as OIDC.
        return trustedPools.find(config, iss) != null && localPool((String) config.get("userPoolId")) == null;
    }

    private UserPool localPool(String poolId) {
        try {
            return cognitoService.describeUserPool(poolId);
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return null;
            }
            throw AppSyncAuth.unauthorized();
        }
    }

    /**
     * The real emulator issuer for the configured pool ({@code cognitoService.getIssuer(poolId)}),
     * unless the config carries an explicit override. There is no AWS-style
     * {@code https://cognito-idp.<region>.amazonaws.com/<poolId>} guess here any more: Floci's own
     * Cognito emulator never signs a token with that issuer, so comparing against it could never
     * match a genuine emulator-issued token.
     */
    private String expectedIssuer(Map<String, Object> config) {
        if (config == null) {
            return null;
        }
        String issuer = coerceString(config.get("issuer"), null);
        if (issuer != null) {
            return issuer;
        }
        String poolId = coerceString(config.get("userPoolId"), null);
        return poolId == null ? null : cognitoService.getIssuer(poolId);
    }

    private boolean audienceMatches(Map<String, Object> claims, Map<String, Object> config) {
        if (config == null) {
            return true;
        }
        String regex = coerceString(config.get("appIdClientRegex"), null);
        String clientId = coerceString(config.get("clientId"), null);
        if (regex == null && clientId == null) {
            return true;
        }
        if (regex != null && clientMatches(claims, value -> Pattern.compile(regex).matcher(value).matches())) {
            return true;
        }
        return clientId != null && clientMatches(claims, clientId::equals);
    }

    static boolean clientMatches(Map<String, Object> claims, Predicate<String> matcher) {
        Object aud = claims.get("aud");
        if (aud instanceof String s && matcher.test(s)) {
            return true;
        }
        if (aud instanceof List<?> list) {
            for (Object item : list) {
                if (item != null && matcher.test(String.valueOf(item))) {
                    return true;
                }
            }
        }
        Object clientId = claims.get("client_id");
        return clientId != null && matcher.test(String.valueOf(clientId));
    }

    static Long asLong(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s);
            } catch (NumberFormatException e) {
                return null;
            }
        }
        return null;
    }

    static String coerceString(Object value, String fallback) {
        if (value == null) {
            return fallback;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? fallback : text;
    }
}
