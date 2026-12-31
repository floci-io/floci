package io.floci.aws.services.appsync.graphql.auth;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigatewayv2.JwtSignatureVerifier;
import io.floci.aws.services.appsync.graphql.AppSyncTransportException;
import io.floci.aws.services.appsync.model.AdditionalAuthenticationProvider;
import io.floci.aws.services.appsync.model.ApiKey;
import io.floci.aws.services.appsync.model.AuthenticationType;
import io.floci.aws.services.appsync.model.GraphqlApi;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.testing.LocalOidcIssuer;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthMiddlewareTest {

    @Mock ApiKeyAuthValidator apiKeyAuthValidator;
    @Mock IamAuthValidator iamAuthValidator;
    @Mock CognitoAuthValidator cognitoAuthValidator;
    @Mock OidcAuthValidator oidcAuthValidator;
    @Mock LambdaAuthorizerValidator lambdaAuthorizerValidator;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final JwtClaimsDecoder decoder = new JwtClaimsDecoder(mapper);
    private AuthMiddleware middleware;
    private AuthRequestInfo info;

    @BeforeEach
    void setUp() {
        middleware = middlewareWith(cognitoAuthValidator, oidcAuthValidator);
        info = new AuthRequestInfo("{ hello }", null, Map.of(), List.of("127.0.0.1"),
                "req", "000000000000", "us-east-1", Map.of(), "{ hello }");
    }

    private AuthMiddleware middlewareWith(CognitoAuthValidator pools, OidcAuthValidator oidc) {
        return new AuthMiddleware(apiKeyAuthValidator, iamAuthValidator, pools, oidc, lambdaAuthorizerValidator, decoder);
    }

    @Test
    void headerMapApiKeySuccess() {
        GraphqlApi api = api(AuthenticationType.API_KEY);
        when(apiKeyAuthValidator.validate("api-1", "da2-abc")).thenReturn(new ApiKey());

        AppSyncAuthContext ctx = middleware.authenticate(Map.of("x-api-key", "da2-abc"), api, info);

        assertEquals(AppSyncAuth.AUTH_TYPE_API_KEY, ctx.authType());
        assertNull(ctx.identity());
        assertEquals(AuthenticationType.API_KEY, ctx.authenticationType());
    }

    @Test
    void missingCredentialsIs401() {
        GraphqlApi api = api(AuthenticationType.API_KEY);
        AppSyncTransportException ex = assertThrows(AppSyncTransportException.class,
                () -> middleware.authenticate(Map.of(), api, info));
        assertEquals(401, ex.getHttpStatus());
        assertEquals(AppSyncAuth.MISSING_AUTHORIZATION_HEADER, ex.getMessage());
    }

    @Test
    void classifiedUnconfiguredModeIs401() {
        GraphqlApi api = api(AuthenticationType.API_KEY);
        assertThrows(AppSyncTransportException.class, () -> middleware.authenticate(
                Map.of("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/appsync/aws4_request"),
                api, info));
    }

    @Test
    void sigV4WinsOverApiKeyAndDoesNotFallBack() {
        GraphqlApi api = api(AuthenticationType.AWS_IAM);
        AdditionalAuthenticationProvider extra = new AdditionalAuthenticationProvider();
        extra.setAuthenticationType(AuthenticationType.API_KEY);
        api.setAdditionalAuthenticationProviders(List.of(extra));
        when(iamAuthValidator.validateRequest(any(), eq("api-1"), any())).thenReturn(Map.of("user", "test"));

        AppSyncAuthContext ctx = middleware.authenticate(Map.of(
                "x-api-key", "da2-abc",
                "Authorization", "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/appsync/aws4_request"),
                api, info);

        assertEquals(AuthenticationType.AWS_IAM, ctx.authenticationType());
        verify(apiKeyAuthValidator, never()).validate(any(), any());
    }

    @Test
    void sigV4DoesNotFallBackToApiKeyWhenIamIsNotConfigured() {
        GraphqlApi api = api(AuthenticationType.API_KEY);
        AppSyncTransportException ex = assertThrows(AppSyncTransportException.class, () -> middleware.authenticate(Map.of(
                "x-api-key", "da2-abc",
                "Authorization", "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/appsync/aws4_request"),
                api, info));
        assertEquals(401, ex.getHttpStatus());
        verify(apiKeyAuthValidator, never()).validate(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ", ""})
    void jwtIsNotSentToLambda(String scheme) {
        GraphqlApi api = cognitoAndLambdaApi();

        Map<String, Object> claims = Map.of(
                "sub", "s",
                "iss", "https://cognito-idp.us-east-1.amazonaws.com/pool",
                "exp", 9999999999L);
        String jwt = JwtClaimsDecoder.encode(new HashMap<>(claims), JacksonConfig.jsonMapper());
        when(cognitoAuthValidator.matchesProvider(any(), any())).thenReturn(true);
        when(cognitoAuthValidator.validate(any(), any(), any())).thenReturn(Map.of("sub", "s"));

        AppSyncAuthContext ctx = middleware.authenticate(Map.of("Authorization", scheme + jwt), api, info);

        assertEquals(AuthenticationType.AMAZON_COGNITO_USER_POOLS, ctx.authenticationType());
        verify(lambdaAuthorizerValidator, never()).authorize(any(), any(), any(), any());
    }

    @Test
    void bareJwtWithoutBearerPrefixAuthenticatesAgainstCognito() {
        GraphqlApi api = api(AuthenticationType.AMAZON_COGNITO_USER_POOLS);
        api.setUserPoolConfig(Map.of("userPoolId", "pool", "awsRegion", "us-east-1"));
        String jwt = JwtClaimsDecoder.encode(new HashMap<>(Map.of("sub", "s", "exp", 9999999999L)), JacksonConfig.jsonMapper());
        when(cognitoAuthValidator.matchesProvider(any(), any())).thenReturn(true);
        when(cognitoAuthValidator.validate(any(), any(), any())).thenReturn(Map.of("sub", "s"));

        AppSyncAuthContext ctx = middleware.authenticate(Map.of("Authorization", jwt), api, info);

        assertEquals(AuthenticationType.AMAZON_COGNITO_USER_POOLS, ctx.authenticationType());
        verify(lambdaAuthorizerValidator, never()).authorize(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Bearer ", ""})
    void rejectedJwtIs401AndNotSentToLambda(String scheme) {
        GraphqlApi api = cognitoAndLambdaApi();
        String jwt = JwtClaimsDecoder.encode(new HashMap<>(Map.of("sub", "s")), JacksonConfig.jsonMapper());

        AppSyncTransportException ex = assertThrows(AppSyncTransportException.class,
                () -> middleware.authenticate(Map.of("Authorization", scheme + jwt), api, info));

        assertEquals(401, ex.getHttpStatus());
        verify(lambdaAuthorizerValidator, never()).authorize(any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"prefix:%s", "%s:suffix"})
    void wrappedJwtStillReachesLambdaWhenCognitoIsConfigured(String wrapper) {
        GraphqlApi api = cognitoAndLambdaApi();
        String token = wrapper.formatted(JwtClaimsDecoder.encode(new HashMap<>(Map.of("sub", "s")), JacksonConfig.jsonMapper()));
        when(lambdaAuthorizerValidator.authorize(eq("api-1"), eq(token), any(), any()))
                .thenReturn(new LambdaAuthorizerResult(true, List.of(), Map.of(), null, 10));

        AppSyncAuthContext ctx = middleware.authenticate(Map.of("Authorization", token), api, info);

        assertEquals(AppSyncAuth.AUTH_TYPE_LAMBDA, ctx.authType());
    }

    @Test
    void jwtWithRandomAlphanumericPrefixStillReachesLambda() {
        GraphqlApi api = cognitoAndLambdaApi();
        String token = "x7f" + JwtClaimsDecoder.encode(new HashMap<>(Map.of("sub", "s")), JacksonConfig.jsonMapper());
        when(lambdaAuthorizerValidator.authorize(eq("api-1"), eq(token), any(), any()))
                .thenReturn(new LambdaAuthorizerResult(true, List.of(), Map.of(), null, 10));

        AppSyncAuthContext ctx = middleware.authenticate(Map.of("Authorization", token), api, info);

        assertEquals(AppSyncAuth.AUTH_TYPE_LAMBDA, ctx.authType());
        verify(cognitoAuthValidator, never()).validate(any(), any(), any());
    }

    @Test
    void opaqueTokenInvokesLambda() {
        GraphqlApi api = api(AuthenticationType.AWS_LAMBDA);
        api.setLambdaAuthorizerConfig(Map.of("authorizerUri", "fn"));
        when(lambdaAuthorizerValidator.authorize(eq("api-1"), eq("ABC123"), any(), any()))
                .thenReturn(new LambdaAuthorizerResult(true, List.of(), Map.of("apple", "green"), null, 10));

        AppSyncAuthContext ctx = middleware.authenticate(Map.of("Authorization", "ABC123"), api, info);

        assertEquals(AppSyncAuth.AUTH_TYPE_LAMBDA, ctx.authType());
        assertEquals("green", ((Map<?, ?>) ctx.identity().get("resolverContext")).get("apple"));
    }

    @Nested
    @ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
    class ExternalCognito {
        private static final String POOL_ID = "us-east-1_example";
        private final Clock clock = Clock.fixed(Instant.parse("2026-01-01T00:00:00Z"), ZoneOffset.UTC);
        private final GraphqlApi api = api(AuthenticationType.AMAZON_COGNITO_USER_POOLS);

        @Mock CognitoService cognito;
        private LocalOidcIssuer issuer;
        private CognitoAuthValidator pools;
        private Map<String, String> headers;

        @BeforeEach
        void configurePool(@TempDir Path directory) throws Exception {
            issuer = LocalOidcIssuer.start();
            api.setUserPoolConfig(Map.of("userPoolId", POOL_ID, "awsRegion", "us-east-1",
                    "defaultAction", "ALLOW", "appIdClientRegex", "client-1"));
            when(cognito.getIssuer(POOL_ID)).thenReturn("http://localhost:4566/" + POOL_ID);
            TrustedCognitoPools trusted = AuthTestFixtures.trust(directory, POOL_ID, issuer.url(),
                    List.of(AuthTestFixtures.signingKey(issuer.keyId(), issuer.publicKey())));
            pools = new CognitoAuthValidator(decoder, cognito, clock, trusted);
            long now = clock.instant().getEpochSecond();
            String claims = mapper.writeValueAsString(Map.of("iss", issuer.url(), "sub", "abc", "aud", "client-1",
                    "iat", now - 10, "exp", now + 3600, "cognito:groups", List.of("Editors")));
            headers = Map.of("Authorization", issuer.sign(claims));
        }

        @AfterEach
        void stopIssuer() {
            issuer.close();
        }

        @Test
        void explicitlyTrustedExternalPoolPreservesIdentity() {
            when(cognito.describeUserPool(POOL_ID))
                    .thenThrow(new AwsException("ResourceNotFoundException", "User pool not found", 400));
            AppSyncAuthContext context = middlewareWith(pools, oidcAuthValidator).authenticate(headers, api, info);
            assertEquals(AuthenticationType.AMAZON_COGNITO_USER_POOLS, context.authenticationType());
            assertEquals("abc", context.identity().get("sub"));
            assertEquals(issuer.url(), context.identity().get("issuer"));
            assertEquals(List.of("Editors"), context.identity().get("groups"));
            assertEquals(0, issuer.requests());
        }

        @Test
        void localPoolShadowsItsExternalPinWithoutBlockingIndependentOidc() {
            when(cognito.describeUserPool(POOL_ID)).thenReturn(new UserPool());
            try (JwtSignatureVerifier verifier = AuthTestFixtures.loopbackVerifier(mapper)) {
                AuthMiddleware auth = middlewareWith(pools, new OidcAuthValidator(decoder, verifier, clock));
                assertEquals(401, assertThrows(AppSyncTransportException.class,
                        () -> auth.authenticate(headers, api, info)).getHttpStatus());

                AdditionalAuthenticationProvider oidc = new AdditionalAuthenticationProvider();
                oidc.setAuthenticationType(AuthenticationType.OPENID_CONNECT);
                oidc.setOpenIDConnectConfig(Map.of("issuer", issuer.url(), "clientId", "client-1"));
                api.setAdditionalAuthenticationProviders(List.of(oidc));
                AppSyncAuthContext result = auth.authenticate(headers, api, info);
                assertEquals(AuthenticationType.OPENID_CONNECT, result.authenticationType());
                assertEquals("abc", result.identity().get("sub"));
            }
        }
    }

    private static GraphqlApi cognitoAndLambdaApi() {
        GraphqlApi api = api(AuthenticationType.AMAZON_COGNITO_USER_POOLS);
        api.setUserPoolConfig(Map.of("userPoolId", "pool", "awsRegion", "us-east-1"));
        AdditionalAuthenticationProvider lambda = new AdditionalAuthenticationProvider();
        lambda.setAuthenticationType(AuthenticationType.AWS_LAMBDA);
        api.setAdditionalAuthenticationProviders(List.of(lambda));
        return api;
    }

    private static GraphqlApi api(AuthenticationType type) {
        GraphqlApi api = new GraphqlApi();
        api.setApiId("api-1");
        api.setAuthenticationType(type);
        return api;
    }
}
