package io.floci.aws.services.ssooidc;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.ApplicationAccessScope;
import io.floci.aws.services.ssoadmin.model.ApplicationGrant;
import io.floci.aws.services.ssoadmin.model.TrustedTokenIssuer;
import io.floci.aws.services.ssooidc.model.AuthorizationCode;
import io.floci.aws.services.ssooidc.model.DeviceAuthorization;
import io.floci.aws.services.ssooidc.model.RegisteredClient;
import io.floci.aws.services.ssooidc.model.TokenSession;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

@ApplicationScoped
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class SsoOidcController {
    private static final Logger LOG = Logger.getLogger(SsoOidcController.class);

    private static final Set<String> IAM_GRANT_TYPES = Set.of(
            "authorization_code",
            "refresh_token",
            "urn:ietf:params:oauth:grant-type:jwt-bearer",
            "urn:ietf:params:oauth:grant-type:token-exchange");

    private final SsoOidcService service;
    private final SsoAdminService ssoAdminService;
    private final ApplicationPolicyAuthorizer applicationPolicies;
    private final RequestContext requestContext;
    private final ObjectMapper objectMapper;
    private final JwtSignatureVerifier jwtSignatureVerifier;
    private final String localPrincipalId;

    @Inject
    public SsoOidcController(SsoOidcService service, SsoAdminService ssoAdminService,
                             ApplicationPolicyAuthorizer applicationPolicies, RequestContext requestContext, ObjectMapper objectMapper,
                             JwtSignatureVerifier jwtSignatureVerifier, EmulatorConfig config) {
        this.service = service;
        this.ssoAdminService = ssoAdminService;
        this.applicationPolicies = applicationPolicies;
        this.requestContext = requestContext;
        this.objectMapper = objectMapper;
        this.jwtSignatureVerifier = jwtSignatureVerifier;
        this.localPrincipalId = config.services().ssooidc().localPrincipalId().filter(id -> !id.isBlank()).orElse(null);
    }

    @POST
    @Path("/client/register")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response registerClient(String body) {
        try {
            RegisteredClient client = service.registerClient(readTree(body));
            ObjectNode response = objectMapper.createObjectNode();
            response.put("clientId", client.clientId());
            response.put("clientSecret", client.clientSecret());
            response.put("clientIdIssuedAt", client.clientIdIssuedAt());
            response.put("clientSecretExpiresAt", client.clientSecretExpiresAt());
            response.put("authorizationEndpoint", service.authorizationEndpoint());
            response.put("tokenEndpoint", service.tokenEndpoint());
            return Response.ok(response).build();
        } catch (SsoOidcException e) {
            return oidcError(e.status(), e.error(), e.getMessage());
        } catch (RuntimeException e) {
            return oidcError(500, "server_error", "The request could not be processed");
        }
    }

    @POST
    @Path("/device_authorization")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response startDeviceAuthorization(String body) {
        try {
            DeviceAuthorization authorization = service.startDeviceAuthorization(readTree(body));
            ObjectNode response = objectMapper.createObjectNode();
            response.put("deviceCode", authorization.deviceCode());
            response.put("userCode", authorization.userCode());
            response.put("verificationUri", service.verificationUri());
            response.put("verificationUriComplete", service.verificationUriComplete(authorization));
            response.put("expiresIn", (int) (authorization.expiresAtEpochSeconds()
                    - System.currentTimeMillis() / 1000L));
            response.put("interval", authorization.intervalSeconds());
            return Response.ok(response).build();
        } catch (SsoOidcException e) {
            return oidcError(e.status(), e.error(), e.getMessage());
        } catch (RuntimeException e) {
            return oidcError(500, "server_error", "The request could not be processed");
        }
    }

    @POST
    @Path("/token")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createToken(String body,
                                @QueryParam("aws_iam") String awsIam,
                                @HeaderParam("Authorization") String authorizationHeader) {
        try {
            JsonNode request = readTree(body);
            if ("t".equals(awsIam)) {
                return createTokenWithIam(request, authorizationHeader);
            }
            TokenSession session = service.createToken(request);
            return tokenResponse(session, null, null, null);
        } catch (SsoOidcException e) {
            return oidcError(e.status(), e.error(), e.getMessage());
        } catch (RuntimeException e) {
            return oidcError(500, "server_error", "The request could not be processed");
        }
    }

    private Response createTokenWithIam(JsonNode request, String authorizationHeader) {
        if (authorizationHeader == null || !authorizationHeader.startsWith("AWS4-HMAC-SHA256 ")) {
            throw new SsoOidcException("access_denied", "CreateTokenWithIAM requires Signature Version 4", 400);
        }
        String applicationArn = requiredText(request, "clientId");
        String grantType = requiredText(request, "grantType");
        if (!IAM_GRANT_TYPES.contains(grantType)) {
            throw new SsoOidcException("unsupported_grant_type", "Unsupported grant type: " + grantType, 400);
        }
        try {
            ssoAdminService.applicationForOidc(applicationArn);
        } catch (RuntimeException e) {
            throw new SsoOidcException("invalid_client", "Application is invalid", 401);
        }
        if (!applicationPolicies.allows(applicationArn, "CreateTokenWithIAM")) {
            throw new SsoOidcException("access_denied", "The IAM principal is not authorized by the application policy", 400);
        }

        ApplicationGrant grant;
        try {
            grant = ssoAdminService.applicationGrantForOidc(applicationArn, grantType);
        } catch (RuntimeException e) {
            throw new SsoOidcException("unauthorized_client", "The application is not configured for this grant", 400);
        }
        List<String> scopes;
        if ("refresh_token".equals(grantType) && (request.get("scope") == null || request.get("scope").isNull())) {
            scopes = service.requireRefreshToken(applicationArn, requiredText(request, "refreshToken")).scopes();
        } else {
            scopes = resolveIamScopes(applicationArn, request);
        }
        if ("urn:ietf:params:oauth:grant-type:jwt-bearer".equals(grantType)) {
            validateJwtBearerGrant(request, grant);
        }
        if ("urn:ietf:params:oauth:grant-type:token-exchange".equals(grantType)) {
            validateTokenExchangeTarget(request, applicationArn);
        }
        TokenSession session = service.createIamToken(request, applicationArn, scopes);
        String issuedTokenType = "urn:ietf:params:oauth:token-type:access_token";
        if ("urn:ietf:params:oauth:grant-type:token-exchange".equals(grantType)) {
            String requested = SsoOidcService.optionalText(request, "requestedTokenType");
            if (requested != null) {
                issuedTokenType = requested;
            }
        }
        String idToken = localIdToken(applicationArn, requestContext.getAccountId());
        String identityContext = Base64Url.encode(requestContext.getAccountId() + ":" + applicationArn);
        return tokenResponse(session, scopes, issuedTokenType, new String[]{idToken, identityContext});
    }

    private Response tokenResponse(TokenSession session, List<String> scopes,
                                   String issuedTokenType, String[] iamDetails) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("accessToken", session.accessToken());
        if (session.refreshToken() != null) {
            response.put("refreshToken", session.refreshToken());
        }
        response.put("expiresIn", Math.max(0, (int) (session.accessTokenExpiresAtEpochSeconds()
                - System.currentTimeMillis() / 1000L)));
        response.put("tokenType", "Bearer");
        if (scopes != null) {
            ArrayNode scopeArray = response.putArray("scope");
            scopes.forEach(scopeArray::add);
        }
        if (issuedTokenType != null) {
            response.put("issuedTokenType", issuedTokenType);
        }
        if (iamDetails != null) {
            response.put("idToken", iamDetails[0]);
            response.putObject("awsAdditionalDetails").put("identityContext", iamDetails[1]);
        }
        return Response.ok(response).build();
    }

    private List<String> resolveIamScopes(String applicationArn, JsonNode request) {
        LinkedHashSet<String> configured = new LinkedHashSet<>();
        configured.add("openid");
        configured.add("aws");
        configured.add("sts:identity_context");
        ssoAdminService.applicationAccessScopesForOidc(applicationArn).stream()
                .map(ApplicationAccessScope::scope)
                .forEach(configured::add);
        JsonNode requested = request.get("scope");
        if (requested == null || requested.isNull()) {
            return List.copyOf(configured);
        }
        if (!requested.isArray()) {
            throw new SsoOidcException("invalid_request", "scope must be an array", 400);
        }
        LinkedHashSet<String> scopes = new LinkedHashSet<>();
        for (JsonNode scope : requested) {
            if (!scope.isString() || !configured.contains(scope.stringValue(null))) {
                throw new SsoOidcException("invalid_scope", "Requested scope is not configured for the application", 400);
            }
            scopes.add(scope.stringValue(null));
        }
        return List.copyOf(scopes);
    }

    /**
     * Checks a JWT Bearer assertion as the IAM Identity Center User Guide requires of a trusted token issuer's tokens
     * ("Prerequisites and considerations for trusted token issuers"): "The token must be signed and in JSON Web Token
     * (JWT) format using the RS256 algorithm", with the {@code iss}, {@code sub}, {@code aud} and {@code exp} claims,
     * and its signature verified with the public keys the issuer's OIDC discovery endpoint gives. The guide also
     * supports the optional claims of RFC 7523, whose {@code nbf} is a time before which a token is not accepted.
     */
    private void validateJwtBearerGrant(JsonNode request, ApplicationGrant grant) {
        String assertion = requiredText(request, "assertion");
        String[] parts = assertion.split("\\.", -1);
        if (parts.length != 3) {
            throw new SsoOidcException("invalid_grant", "assertion must be a JWT", 400);
        }
        JsonNode claims;
        try {
            claims = objectMapper.readTree(Base64.getUrlDecoder().decode(parts[1]));
        } catch (Exception e) {
            throw new SsoOidcException("invalid_grant", "assertion JWT payload is invalid", 400);
        }
        long now = Instant.now().getEpochSecond();
        if (!claims.path("exp").isNumber()) {
            throw new SsoOidcException("invalid_grant", "assertion must contain exp", 400);
        }
        if (JsonNodes.asLong(claims.path("exp"), 0) <= now) {
            throw new SsoOidcException("expired_token", "assertion has expired", 400);
        }
        if (claims.has("nbf") && (!claims.path("nbf").isNumber() || JsonNodes.asLong(claims.path("nbf"), 0) > now)) {
            throw new SsoOidcException("invalid_grant", "assertion is not valid yet", 400);
        }
        String issuer = requiredClaim(claims, "iss");
        requiredClaim(claims, "sub");
        Set<String> audiences = jwtAudiences(claims.get("aud"));
        if (audiences.isEmpty()) {
            throw new SsoOidcException("invalid_grant", "assertion must contain aud", 400);
        }
        for (JsonNode configuredIssuer : grant.grant().path("JwtBearer").path("AuthorizedTokenIssuers")) {
            if (issuedBy(configuredIssuer, issuer, audiences) && signedBy(issuer, assertion)) {
                return;
            }
        }
        // One message for all three, so that the answer does not tell which of them an assertion got right.
        throw new SsoOidcException("invalid_grant", "assertion issuer, audience or signature is not authorized", 400);
    }

    private static String requiredClaim(JsonNode claims, String name) {
        JsonNode claim = claims.path(name);
        if (!claim.isString() || claim.stringValue().isBlank()) {
            throw new SsoOidcException("invalid_grant", "assertion must contain " + name, 400);
        }
        return claim.stringValue();
    }

    /** Whether the grant's trusted token issuer is the assertion's, for one of the audiences the grant gives it. */
    private boolean issuedBy(JsonNode configuredIssuer, String issuer, Set<String> audiences) {
        String issuerArn = JsonNodes.asText(configuredIssuer.path("TrustedTokenIssuerArn"), null);
        if (issuerArn == null) {
            return false;
        }
        TrustedTokenIssuer trusted;
        try {
            trusted = ssoAdminService.getTrustedTokenIssuer(issuerArn);
        } catch (AwsException e) {
            LOG.debugv("A JWT Bearer grant names a trusted token issuer that cannot be read: {0}", e.getMessage());
            return false;
        }
        if (!issuer.equals(trusted.oidcJwtConfiguration().issuerUrl())) {
            return false;
        }
        JsonNode configuredAudiences = configuredIssuer.path("AuthorizedAudiences");
        if (!configuredAudiences.isArray()) {
            return true;
        }
        for (JsonNode audience : configuredAudiences) {
            if (audience.isString() && audiences.contains(audience.stringValue())) {
                return true;
            }
        }
        return false;
    }

    /**
     * Whether the assertion's signature verifies with a key {@code issuer} publishes: the one its {@code kid} names, or
     * for an assertion naming none the issuer's key when its set holds only one. The trusted token issuer
     * requirements name no {@code kid}, so this follows OpenID Connect Core 1.0, which asks for one only where the key
     * set holds several.
     */
    private boolean signedBy(String issuer, String assertion) {
        try {
            jwtSignatureVerifier.verifyAllowingNoKid(assertion, issuer);
            return true;
        } catch (JwtSignatureVerifier.JwtVerificationException e) {
            LOG.debugv("A JWT Bearer assertion of issuer {0} does not verify: {1}", issuer, e.getMessage());
            return false;
        }
    }

    private static Set<String> jwtAudiences(JsonNode aud) {
        LinkedHashSet<String> result = new LinkedHashSet<>();
        if (aud == null) {
            return result;
        }
        if (aud.isString()) {
            result.add(aud.stringValue(null));
        } else if (aud.isArray()) {
            for (JsonNode value : aud) {
                if (value.isString()) {
                    result.add(value.stringValue(null));
                }
            }
        }
        return result;
    }

    private void validateTokenExchangeTarget(JsonNode request, String targetApplicationArn) {
        String subjectToken = requiredText(request, "subjectToken");
        TokenSession subject = service.requireAccessToken(subjectToken);
        if (targetApplicationArn.equals(subject.clientId()) || !AwsArnUtils.looksLikeArn(subject.clientId())) {
            throw new SsoOidcException("invalid_grant", "Subject token must come from a different IAM application", 400);
        }
        boolean authorizedTarget = ssoAdminService.applicationAccessScopesForOidc(subject.clientId()).stream()
                .filter(scope -> subject.scopes().contains(scope.scope()))
                .anyMatch(scope -> scope.authorizedTargets().contains(targetApplicationArn));
        if (!authorizedTarget) {
            throw new SsoOidcException("invalid_grant", "Subject token does not authorize the requested application", 400);
        }
    }

    private String localIdToken(String applicationArn, String accountId) {
        ObjectNode header = objectMapper.createObjectNode().put("alg", "none").put("typ", "JWT");
        long now = Instant.now().getEpochSecond();
        ObjectNode claims = objectMapper.createObjectNode()
                .put("sub", accountId)
                .put("aud", applicationArn)
                .put("iat", now)
                .put("exp", now + 3600);
        return Base64Url.encode(header.toString()) + "."
                + Base64Url.encode(claims.toString()) + ".";
    }

    private String resolveLocalPrincipal(String requestedPrincipalId) {
        if (requestedPrincipalId != null && !requestedPrincipalId.equals(localPrincipalId)) {
            throw new SsoOidcException("access_denied",
                    "principal_id is not authorized by the local OIDC configuration", 403);
        }
        return localPrincipalId;
    }

    private static String requiredText(JsonNode request, String field) {
        JsonNode value = request == null ? null : request.get(field);
        if (value == null || !value.isString() || value.stringValue(null).isBlank()) {
            throw new SsoOidcException("invalid_request", field + " is required", 400);
        }
        return value.stringValue(null);
    }

    @GET
    @Path("/device")
    public Response authorizeDevice(@QueryParam("user_code") String userCode,
                                    @QueryParam("principal_id") String principalId) {
        try {
            DeviceAuthorization authorization = service.authorizeDevice(userCode, resolveLocalPrincipal(principalId));
            return Response.ok(objectMapper.createObjectNode()
                    .put("status", "authorized")
                    .put("userCode", authorization.userCode())).build();
        } catch (SsoOidcException e) {
            return oidcError(e.status(), e.error(), e.getMessage());
        }
    }

    @GET
    @Path("/authorize")
    public Response authorizeCode(@QueryParam("response_type") String responseType,
                                  @QueryParam("client_id") String clientId,
                                  @QueryParam("redirect_uri") String redirectUri,
                                  @QueryParam("code_challenge") String codeChallenge,
                                  @QueryParam("code_challenge_method") String codeChallengeMethod,
                                  @QueryParam("state") String state,
                                  @QueryParam("principal_id") String principalId) {
        try {
            if (!"code".equals(responseType)) {
                throw new SsoOidcException("invalid_request", "response_type must be code", 400);
            }
            if (!"S256".equals(codeChallengeMethod)) {
                throw new SsoOidcException("invalid_request", "code_challenge_method must be S256", 400);
            }
            AuthorizationCode authorization;
            if (AwsArnUtils.looksLikeArn(clientId)) {
                ApplicationGrant grant = ssoAdminService.applicationGrantForOidc(clientId, "authorization_code");
                List<String> redirects = new ArrayList<>();
                grant.grant().path("AuthorizationCode").path("RedirectUris")
                        .forEach(uri -> { if (uri.isString()) redirects.add(uri.stringValue(null)); });
                authorization = service.createAuthorizationCodeForPrincipal(
                        clientId, redirectUri, codeChallenge, redirects, resolveLocalPrincipal(principalId));
            } else {
                RegisteredClient client = service.requireClient(clientId);
                authorization = service.createAuthorizationCodeForPrincipal(
                        clientId, redirectUri, codeChallenge, client.redirectUris(), resolveLocalPrincipal(principalId));
            }
            String separator = redirectUri.contains("?") ? "&" : "?";
            String location = redirectUri + separator + "code="
                    + URLEncoder.encode(authorization.code(), StandardCharsets.UTF_8);
            if (state != null) {
                location += "&state=" + URLEncoder.encode(state, StandardCharsets.UTF_8);
            }
            return Response.seeOther(URI.create(location)).build();
        } catch (SsoOidcException e) {
            return oidcError(e.status(), e.error(), e.getMessage());
        }
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new SsoOidcException("invalid_request", "Request body must be valid JSON", 400);
        }
    }

    private Response oidcError(int status, String error, String description) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("error", error);
        response.put("error_description", description);
        // AWS SDKs read the modeled exception from this header, not from the OAuth "error" body
        // member: without it a pending device authorization is not retried and `aws sso login` fails.
        return Response.status(status).type(MediaType.APPLICATION_JSON)
                .header("x-amzn-ErrorType", exceptionName(error))
                .entity(response).build();
    }

    /** OAuth error code to the SSO OIDC exception name, e.g. authorization_pending to AuthorizationPendingException. */
    static String exceptionName(String error) {
        // The one modeled exception not named after its OAuth code.
        if ("server_error".equals(error)) {
            return "InternalServerException";
        }
        StringBuilder name = new StringBuilder();
        for (String part : error.split("_")) {
            if (!part.isEmpty()) {
                name.append(Character.toUpperCase(part.charAt(0))).append(part.substring(1));
            }
        }
        return name.append("Exception").toString();
    }
}
