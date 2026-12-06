package io.floci.aws.services.cognitoidentity;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.cognitoidentity.CognitoIdentityService.SigningKeyView;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Serves the AWS-shaped OIDC discovery document and JWKS for Cognito Identity
 * ({@code /.well-known/openid-configuration} and {@code /.well-known/jwks_uri}) so relying
 * parties can verify RS512 OpenID tokens minted by {@code GetOpenIdTokenForDeveloperIdentity}.
 *
 * <p>Real S3 bucket names cannot start with a dot, so {@code /.well-known/*} never collides
 * with path-style S3 bucket routes.
 */
@ApplicationScoped
@Path("/.well-known")
@Produces(MediaType.APPLICATION_JSON)
public class CognitoIdentityWellKnownController {

    private static final String GLOBAL_HOST = ServicePrincipals.of("cognito-identity");
    private static final Pattern HOST_REGION_PATTERN =
            Pattern.compile("^cognito-identity\\.([a-z]{2,4}-[a-z-]+-\\d+)\\.", Pattern.CASE_INSENSITIVE);

    private final CognitoIdentityService cognitoIdentityService;
    private final RegionResolver regionResolver;
    private final EmulatorConfig config;

    @Inject
    public CognitoIdentityWellKnownController(CognitoIdentityService cognitoIdentityService,
                                              RegionResolver regionResolver,
                                              EmulatorConfig config) {
        this.cognitoIdentityService = cognitoIdentityService;
        this.regionResolver = regionResolver;
        this.config = config;
    }

    @GET
    @Path("/openid-configuration")
    public Response openIdConfiguration(@Context HttpHeaders headers) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("issuer", resolveDiscoveryIssuer(headers));
        body.put("jwks_uri", config.effectiveBaseUrl() + "/.well-known/jwks_uri");
        body.put("response_types_supported", List.of("id_token"));
        body.put("subject_types_supported", List.of("public"));
        body.put("id_token_signing_alg_values_supported", List.of("RS512"));
        body.put("scopes_supported", List.of("openid"));
        body.put("claims_supported", List.of("sub", "aud", "iss", "exp", "iat", "amr"));
        return Response.ok(body).build();
    }

    @GET
    @Path("/jwks_uri")
    public Response keys() {
        List<Map<String, Object>> keys = new ArrayList<>();
        for (SigningKeyView key : cognitoIdentityService.listSigningKeys()) {
            Map<String, Object> jwk = new LinkedHashMap<>();
            jwk.put("kty", "RSA");
            jwk.put("use", "sig");
            jwk.put("kid", key.keyId());
            jwk.put("alg", "RS512");
            jwk.put("n", Base64Url.encodeUnsigned(key.publicKey().getModulus()));
            jwk.put("e", Base64Url.encodeUnsigned(key.publicKey().getPublicExponent()));
            keys.add(jwk);
        }
        return Response.ok(Map.of("keys", keys)).build();
    }

    private String resolveDiscoveryIssuer(HttpHeaders headers) {
        if (headers != null) {
            String host = headers.getHeaderString(HttpHeaders.HOST);
            if (host != null && !host.isBlank()) {
                String trimmed = host.trim();
                int colon = trimmed.indexOf(':');
                String hostname = (colon >= 0 ? trimmed.substring(0, colon) : trimmed).toLowerCase(Locale.ROOT);
                if (GLOBAL_HOST.equals(hostname)) {
                    return "https://" + GLOBAL_HOST;
                }
                Matcher matcher = HOST_REGION_PATTERN.matcher(hostname);
                if (matcher.find()) {
                    String label = matcher.group(1);
                    if (AwsRegions.isRegionId(label)) {
                        return CognitoIdentityService.issuerForRegion(label);
                    }
                }
            }
        }
        return CognitoIdentityService.issuerForRegion(regionResolver.resolveRegion(headers));
    }
}
