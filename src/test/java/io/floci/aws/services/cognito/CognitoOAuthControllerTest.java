package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cognito.model.CognitoAuthorizationCode;
import io.floci.aws.services.cognito.model.CognitoAuthorizationTransaction;
import io.floci.aws.services.cognito.model.CognitoManagedLoginSession;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class CognitoOAuthControllerTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-16T00:00:00Z"), ZoneOffset.UTC);
    private static final String POOL_ID = "us-east-1_pool";
    private static final String CLIENT_ID = "cognito-client";
    private static final String CALLBACK_URI = "https://application.example.test/callback";
    private static final String RFC_7636_VERIFIER = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk";
    private static final String RFC_7636_CHALLENGE = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
    /** Three dot-separated parts, as an access or ID token has. */
    private static final String ACCESS_TOKEN_SHAPE = jwtShape("{\"alg\":\"RS256\"}", "signature");

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final CognitoService cognitoService = mock(CognitoService.class);
    private final CognitoFederationService federationService = mock(CognitoFederationService.class);
    private CognitoFederationStateStore stateStore;
    private CognitoOAuthController controller;
    private UserPoolClient client;

    @BeforeEach
    void setUp() {
        stateStore = new CognitoFederationStateStore(CLOCK);
        CognitoManagedLoginService managedLoginService = new CognitoManagedLoginService(cognitoService, stateStore, CLOCK);
        controller = new CognitoOAuthController(cognitoService, objectMapper, federationService, stateStore,
                managedLoginService);
        client = client();
        when(cognitoService.describeUserPoolClient(CLIENT_ID)).thenReturn(client);
    }

    @Test
    void authorizeRedirectsToConfiguredIdentityProvider() {
        when(federationService.beginAuthorization(POOL_ID, CLIENT_ID, CALLBACK_URI, List.of("openid"), List.of("openid"),
                "nonce", "ExampleOidc", " relying-party-state ", RFC_7636_CHALLENGE))
                .thenReturn("https://provider.example.test/authorize?state=provider-state");

        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid", "nonce",
                "ExampleOidc", " relying-party-state ", RFC_7636_CHALLENGE, "S256", null, null);

        assertEquals(302, response.getStatus());
        assertEquals("https://provider.example.test/authorize?state=provider-state", response.getHeaderString("Location"));
    }

    @Test
    void authorizeReturnsInvalidClientForUnknownClient() {
        when(cognitoService.describeUserPoolClient("missing-client"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Client not found", 400));

        Response response = controller.authorize(requestContext(null), "missing-client", CALLBACK_URI, "code", "openid", null,
                "ExampleOidc", null, null, null, null, null);

        assertOAuthError(response, "invalid_client");
    }

    @Test
    void authorizeReturnsInvalidRequestForUnregisteredRedirectUri() {
        Response response = controller.authorize(requestContext(null), CLIENT_ID, "https://other.example.test/callback", "code", "openid",
                null, "ExampleOidc", null, null, null, null, null);

        assertOAuthError(response, "invalid_request");
    }

    @Test
    void authorizeReturnsUnsupportedResponseTypeForTokenResponse() {
        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "token", "openid", null, "ExampleOidc",
                null, null, null, null, null);

        assertOAuthError(response, "unsupported_response_type");
    }

    @Test
    void authorizeWithoutIdentityProviderRedirectsToTheLoginEndpointWithTheRequest() {
        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid email",
                "nonce", null, "state & more", RFC_7636_CHALLENGE, "S256", null, null);

        assertEquals(302, response.getStatus());
        assertEquals("/cognito-idp/login?response_type=code&client_id=" + CLIENT_ID
                        + "&redirect_uri=https%3A%2F%2Fapplication.example.test%2Fcallback&scope=openid+email"
                        + "&state=state+%26+more&nonce=nonce&code_challenge=" + RFC_7636_CHALLENGE
                        + "&code_challenge_method=S256",
                response.getHeaderString("Location"));
    }

    /** AWS: "managed login fills the username field with your hint value", so the redirect carries it. */
    @Test
    void authorizeCarriesTheLoginHintToTheLoginEndpoint() {
        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid",
                null, null, "s1", null, null, "user@example.com", null);

        assertEquals(302, response.getStatus());
        assertEquals("/cognito-idp/login?response_type=code&client_id=" + CLIENT_ID
                        + "&redirect_uri=https%3A%2F%2Fapplication.example.test%2Fcallback&scope=openid&state=s1"
                        + "&login_hint=user%40example.com",
                response.getHeaderString("Location"));
    }

    @Test
    void authorizeWithCognitoProviderOnACustomDomainRedirectsToItsLoginPath() {
        Response response = controller.authorize(requestContext(POOL_ID), CLIENT_ID, CALLBACK_URI, "code", null, null,
                "COGNITO", null, null, null, null, null);

        assertEquals(302, response.getStatus());
        assertEquals("/login?response_type=code&client_id=" + CLIENT_ID
                + "&redirect_uri=https%3A%2F%2Fapplication.example.test%2Fcallback", response.getHeaderString("Location"));
    }

    @Test
    void authorizeRejectsExplicitNativeProviderForAClientWithoutCognito() {
        client.setSupportedIdentityProviders(List.of("ExampleOidc"));

        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid", null,
                "COGNITO", null, null, null, null, null);

        assertOAuthError(response, "invalid_request");
    }

    @Test
    void authorizeOffersProviderSelectionForAClientWithoutCognito() {
        client.setSupportedIdentityProviders(List.of("ExampleOidc"));

        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid",
                null, null, null, null, null, null, null);

        assertEquals(302, response.getStatus());
        assertEquals("/cognito-idp/login?response_type=code&client_id=" + CLIENT_ID
                + "&redirect_uri=https%3A%2F%2Fapplication.example.test%2Fcallback&scope=openid",
                response.getHeaderString("Location"));
    }

    @ParameterizedTest
    @CsvSource(nullValues = "null", value = {
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM, plain",
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM, null",
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM, s256",
            "null, S256",
            "too-short, S256",
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-c=, S256",
            "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cMx, S256"})
    void authorizeRejectsUnusablePkceParametersForEitherProvider(String challenge, String method) {
        for (String provider : new String[] {null, "ExampleOidc"}) {
            Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid", null,
                    provider, null, challenge, method, null, null);

            assertOAuthError(response, "invalid_request");
            String description = ((JsonNode) response.getEntity()).path("error_description").asString();
            assertTrue(description.startsWith("code_challenge"), description);
        }
    }

    /** AWS redirects an unallowed scope to the callback, in this parameter order, before any provider is involved. */
    @Test
    void authorizeRedirectsAScopeTheClientIsNotAllowedToTheCallbackForEitherProvider() {
        for (String provider : new String[] {null, "COGNITO", "ExampleOidc"}) {
            Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid phone",
                    null, provider, "s1", null, null, null, null);

            assertEquals(302, response.getStatus());
            assertEquals(CALLBACK_URI + "?error_description=invalid_scope&state=s1&error=invalid_request",
                    response.getHeaderString("Location"));
        }
        Response withoutState = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code",
                "aws.cognito.signin.user.admin", null, null, null, null, null, null, null);
        assertEquals(CALLBACK_URI + "?error_description=invalid_scope&error=invalid_request",
                withoutState.getHeaderString("Location"));
        verify(federationService, never()).beginAuthorization(any(), any(), any(), any(), any(), any(), any(), any(),
                any());
    }

    /**
     * Federation asks the provider for what the request named, its {@code authorize_scopes} aside, as
     * before; the grant governs only Cognito's own code. A request without a scope therefore asks the
     * provider for none, while its code is granted every scope the client allows.
     */
    @Test
    void authorizeWithoutAScopeAsksTheProviderForNoneWhileTheCodeGetsEveryAllowedScope() throws Exception {
        IdentityProvider provider = new IdentityProvider();
        provider.setUserPoolId(POOL_ID);
        provider.setProviderName("ExampleOidc");
        provider.setProviderType("OIDC");
        provider.setProviderDetails(Map.of("authorize_url", "https://provider.example.test/authorize",
                "client_id", "provider-client"));
        when(cognitoService.describeIdentityProvider(POOL_ID, "ExampleOidc")).thenReturn(provider);
        when(cognitoService.getIdentityProviderCallbackEndpoint(POOL_ID))
                .thenReturn("http://localhost:4566/cognito-idp/oauth2/idpresponse");
        when(cognitoService.provisionFederatedUser(eq(POOL_ID), eq(CLIENT_ID), eq(provider), eq("provider-subject"),
                any(), any()))
                .thenReturn(user());
        CognitoOidcClient oidcClient = mock(CognitoOidcClient.class);
        when(oidcClient.exchangeCode(eq(provider), eq("provider-code"), any()))
                .thenReturn(objectMapper.readTree("{\"access_token\":\"provider-access-token\"}"));
        when(oidcClient.fetchClaims(provider, "provider-access-token"))
                .thenReturn(objectMapper.readTree("{\"sub\":\"provider-subject\"}"));
        CognitoOAuthController federating = new CognitoOAuthController(cognitoService, objectMapper,
                new CognitoFederationService(cognitoService, stateStore, oidcClient, CLOCK), stateStore,
                new CognitoManagedLoginService(cognitoService, stateStore, CLOCK));

        String toProvider = federating.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", null, null,
                "ExampleOidc", "s1", null, null, null, null).getHeaderString("Location");
        String toCallback = federating.idpResponse(requestContext(null), queryParameter(toProvider, "state"),
                "provider-code", null, null).getHeaderString("Location");

        assertTrue(toProvider.startsWith("https://provider.example.test/authorize?"), toProvider);
        assertEquals("", queryParameter(toProvider, "scope"));
        assertEquals(List.of("openid", "email"), storedCode(toCallback).scopes());
    }

    @Test
    void authorizeWithASessionBindsTheCodeToTheScopesGrantedThen() {
        when(cognitoService.adminGetUser(POOL_ID, "session-user")).thenReturn(user("session-user"));
        String sessionId = stateStore.putSession(new CognitoManagedLoginSession(POOL_ID, "session-user",
                CLOCK.instant(), CLOCK.instant().plusSeconds(60)));

        String withoutScope = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", null, null,
                null, null, null, null, null, sessionId).getHeaderString("Location");
        String withScope = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "email email",
                null, null, null, null, null, null, sessionId).getHeaderString("Location");

        assertEquals(List.of("openid", "email"), storedCode(withoutScope).scopes());
        assertEquals(List.of("email"), storedCode(withScope).scopes());
    }

    @Test
    void authorizeWithASessionOfThePoolRedirectsWithACodeCarryingTheNonceAndChallenge() {
        when(cognitoService.adminGetUser(POOL_ID, "session-user")).thenReturn(user("session-user"));
        String sessionId = stateStore.putSession(new CognitoManagedLoginSession(POOL_ID, "session-user",
                CLOCK.instant(), CLOCK.instant().plusSeconds(60)));

        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", "openid", "nonce",
                null, "relying-party-state", RFC_7636_CHALLENGE, "S256", null, sessionId);

        assertEquals(302, response.getStatus());
        String location = response.getHeaderString("Location");
        assertTrue(location.startsWith(CALLBACK_URI + "?code="), location);
        assertTrue(location.endsWith("&state=relying-party-state"), location);
        String code = location.substring((CALLBACK_URI + "?code=").length(), location.indexOf("&state="));
        CognitoAuthorizationCode storedCode = stateStore.consumeAuthorizationCode(code).orElseThrow();
        assertEquals("session-user", storedCode.userId());
        assertEquals("nonce", storedCode.nonce());
        assertEquals(RFC_7636_CHALLENGE, storedCode.codeChallenge());
    }

    /** The code of an authorize that the session lets skip the form keeps when the user signed in. */
    @Test
    void authorizeWithASessionGivesTheCodeTheTimeTheUserSignedIn() {
        when(cognitoService.adminGetUser(POOL_ID, "session-user")).thenReturn(user("session-user"));
        Instant signedIn = CLOCK.instant().minusSeconds(600);
        String sessionId = stateStore.putSession(new CognitoManagedLoginSession(POOL_ID, "session-user",
                signedIn, signedIn.plusSeconds(3600)));

        String location = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", null, null,
                null, null, null, null, null, sessionId).getHeaderString("Location");

        assertEquals(signedIn, storedCode(location).authTime());
    }

    @Test
    void authorizeIgnoresASessionOfAnotherPool() {
        String sessionId = stateStore.putSession(new CognitoManagedLoginSession("us-east-1_other", "session-user",
                CLOCK.instant(), CLOCK.instant().plusSeconds(60)));

        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", null, null,
                null, null, null, null, null, sessionId);

        assertEquals(302, response.getStatus());
        assertTrue(response.getHeaderString("Location").startsWith("/cognito-idp/login?"));
        assertTrue(stateStore.findSession(sessionId).isPresent(), "another pool's session is left alone");
    }

    @Test
    void authorizeEndsTheSessionOfADisabledUser() {
        CognitoUser disabled = user("session-user");
        disabled.setEnabled(false);
        when(cognitoService.adminGetUser(POOL_ID, "session-user")).thenReturn(disabled);
        String sessionId = stateStore.putSession(new CognitoManagedLoginSession(POOL_ID, "session-user",
                CLOCK.instant(), CLOCK.instant().plusSeconds(60)));

        Response response = controller.authorize(requestContext(null), CLIENT_ID, CALLBACK_URI, "code", null, null,
                null, null, null, null, null, sessionId);

        assertTrue(response.getHeaderString("Location").startsWith("/cognito-idp/login?"));
        assertTrue(stateStore.findSession(sessionId).isEmpty());
    }

    @Test
    void idpResponseReturnsInvalidRequestForUnknownState() {
        Response response = controller.idpResponse(requestContext(null), "unknown-state", "provider-code", null, null);

        assertOAuthError(response, "invalid_request");
    }

    @Test
    void idpResponseRedirectsProviderErrorToApplication() {
        String state = putTransaction("relying-party-state");

        Response response = controller.idpResponse(requestContext(null), state, null, "access_denied", "The provider refused access");

        assertEquals(302, response.getStatus());
        assertEquals(CALLBACK_URI + "?error=access_denied&error_description=The+provider+refused+access&state=relying-party-state",
                response.getHeaderString("Location"));
    }

    @Test
    void idpResponseRedirectsAuthorizationCodeToApplication() {
        String state = putTransaction("relying-party-state");
        when(federationService.completeAuthorization(any(CognitoAuthorizationTransaction.class), eq("provider-code")))
                .thenReturn("authorization-code");

        Response response = controller.idpResponse(requestContext(null), state, "provider-code", null, null);

        assertEquals(302, response.getStatus());
        assertEquals(CALLBACK_URI + "?code=authorization-code&state=relying-party-state", response.getHeaderString("Location"));
    }

    /**
     * A refused first federated sign-in goes back to the app's callback URL, as "Errors that Amazon Cognito appends
     * to request parameters" lays out ({@code error_description}, then {@code error}).
     */
    @Test
    void idpResponseRedirectsARejectedPreSignUpToApplication() {
        String state = putTransaction("relying-party-state");
        when(federationService.completeAuthorization(any(CognitoAuthorizationTransaction.class), eq("provider-code")))
                .thenThrow(rejectedPreSignUp());

        Response response = controller.idpResponse(requestContext(null), state, "provider-code", null, null);

        assertEquals(302, response.getStatus());
        assertEquals(CALLBACK_URI + "?error_description=PreSignUp+failed+with+error+Not+on+the+list."
                + "&state=relying-party-state&error=invalid_request", response.getHeaderString("Location"));
    }

    @Test
    void samlIdpResponseRedirectsARejectedPreSignUpToApplication() {
        String state = putTransaction("relying-party-state");
        when(federationService.completeSamlAuthorization(any(CognitoAuthorizationTransaction.class), eq(state),
                eq("saml-response"))).thenThrow(rejectedPreSignUp());

        Response response = controller.samlIdpResponse(requestContext(null),
                form("SAMLResponse", "saml-response", "RelayState", state));

        assertEquals(302, response.getStatus());
        assertEquals(CALLBACK_URI + "?error_description=PreSignUp+failed+with+error+Not+on+the+list."
                + "&state=relying-party-state&error=invalid_request", response.getHeaderString("Location"));
    }

    private static CognitoService.PreSignUpRejected rejectedPreSignUp() {
        return new CognitoService.PreSignUpRejected(new AwsException("UserLambdaValidationException",
                "PreSignUp failed with error Not on the list.", 400));
    }

    @Test
    void tokenRedeemsAuthorizationCodeOnce() throws Exception {
        String code = stateStore.putAuthorizationCode(new CognitoAuthorizationCode(
                POOL_ID, CLIENT_ID, "federated-user", CALLBACK_URI, List.of("openid"), null, null,
                CLOCK.instant(), CLOCK.instant().plusSeconds(60)));
        when(cognitoService.describeUserPool(POOL_ID)).thenReturn(pool());
        when(cognitoService.adminGetUser(POOL_ID, "federated-user")).thenReturn(user());
        when(cognitoService.generateAuthResultForHostedAuth(any(CognitoUser.class), any(UserPool.class), eq(client), eq(null), any(), any()))
                .thenReturn(Map.of("AccessToken", "access-token", "IdToken", "id-token", "RefreshToken", "refresh-token",
                        "ExpiresIn", 3600, "TokenType", "Bearer"));

        MultivaluedHashMap<String, String> form = form("grant_type", "authorization_code", "client_id", CLIENT_ID,
                "code", code, "redirect_uri", CALLBACK_URI);
        Response first = controller.token(null, requestContext(null), form);
        Response replay = controller.token(null, requestContext(null), form);

        assertEquals(200, first.getStatus());
        JsonNode body = (JsonNode) first.getEntity();
        assertEquals("access-token", body.path("access_token").asString());
        assertEquals("id-token", body.path("id_token").asString());
        assertEquals("refresh-token", body.path("refresh_token").asString());
        assertEquals(3600, body.path("expires_in").asInt());
        assertOAuthError(replay, "invalid_grant");
    }

    @Test
    void tokenMintsTheTokensWithTheTimeTheCodesUserSignedIn() {
        Instant signedIn = CLOCK.instant().minusSeconds(600);
        String code = stateStore.putAuthorizationCode(new CognitoAuthorizationCode(
                POOL_ID, CLIENT_ID, "federated-user", CALLBACK_URI, List.of("openid"), null, null,
                signedIn, CLOCK.instant().plusSeconds(60)));
        when(cognitoService.describeUserPool(POOL_ID)).thenReturn(pool());
        when(cognitoService.adminGetUser(POOL_ID, "federated-user")).thenReturn(user());
        when(cognitoService.generateAuthResultForHostedAuth(any(CognitoUser.class), any(UserPool.class), eq(client), eq(null), any(), any()))
                .thenReturn(Map.of("AccessToken", "access-token", "RefreshToken", "refresh-token",
                        "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertEquals(200, response.getStatus());
        verify(cognitoService).generateAuthResultForHostedAuth(any(CognitoUser.class), any(UserPool.class), eq(client),
                eq(null), eq(List.of("openid")), eq(signedIn));
    }

    /** AWS leaves {@code id_token} out of the response, rather than sending it as null, without openid. */
    @Test
    void tokenLeavesTheIdTokenOutWhenNoneWasMinted() {
        String code = putAuthorizationCode();
        when(cognitoService.generateAuthResultForHostedAuth(any(CognitoUser.class), any(UserPool.class), eq(client), eq(null), any(), any()))
                .thenReturn(Map.of("AccessToken", "access-token", "RefreshToken", "refresh-token",
                        "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertEquals(200, response.getStatus());
        JsonNode body = (JsonNode) response.getEntity();
        assertEquals(List.of("access_token", "refresh_token", "expires_in", "token_type"), fieldNames(body));
    }

    @Test
    void tokenRejectsAuthorizationCodeForAnotherClient() {
        String code = stateStore.putAuthorizationCode(new CognitoAuthorizationCode(
                POOL_ID, "other-client", "federated-user", CALLBACK_URI, List.of("openid"), null, null,
                CLOCK.instant(), CLOCK.instant().plusSeconds(60)));

        Response response = controller.token(null, requestContext(null), form("grant_type", "authorization_code",
                "client_id", CLIENT_ID, "code", code, "redirect_uri", CALLBACK_URI));

        assertOAuthError(response, "invalid_grant");
    }

    @Test
    void tokenDoesNotConsumeAuthorizationCodeWhenRedirectUriIsInvalid() {
        String code = putAuthorizationCode();

        Response invalid = controller.token(null, requestContext(null), form("grant_type", "authorization_code", "client_id", CLIENT_ID,
                "code", code, "redirect_uri", "https://application.example.test/other"));
        Response valid = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertOAuthError(invalid, "invalid_grant");
        assertEquals(200, valid.getStatus());
    }

    @Test
    void tokenDoesNotConsumeAuthorizationCodeWhenClientDoesNotMatch() {
        UserPoolClient otherClient = client("other-client");
        when(cognitoService.describeUserPoolClient("other-client")).thenReturn(otherClient);
        String code = putAuthorizationCode();

        Response invalid = controller.token(null, requestContext(null), form("grant_type", "authorization_code", "client_id", "other-client",
                "code", code, "redirect_uri", CALLBACK_URI));
        Response valid = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertOAuthError(invalid, "invalid_grant");
        assertEquals(200, valid.getStatus());
    }

    @Test
    void tokenDoesNotConsumeAuthorizationCodeWhenClientSecretIsInvalid() {
        client.setClientSecret("correct-secret");
        String code = putAuthorizationCode();

        Response invalid = controller.token(null, requestContext(null), form("grant_type", "authorization_code", "client_id", CLIENT_ID,
                "client_secret", "wrong-secret", "code", code, "redirect_uri", CALLBACK_URI));
        Response valid = controller.token(null, requestContext(null), form("grant_type", "authorization_code", "client_id", CLIENT_ID,
                "client_secret", "correct-secret", "code", code, "redirect_uri", CALLBACK_URI));

        assertOAuthError(invalid, "invalid_client");
        assertEquals(200, valid.getStatus());
    }

    @Test
    void tokenDoesNotConsumeAuthorizationCodeWhenDomainDoesNotMatch() {
        String code = putAuthorizationCode();

        Response invalid = controller.token(null, requestContext("other-pool"), validAuthorizationCodeForm(code));
        Response valid = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertOAuthError(invalid, "invalid_grant");
        assertEquals(200, valid.getStatus());
    }

    @Test
    void tokenRejectsMismatchedBasicAndFormClientAuthentication() {
        Response response = controller.token(basicAuthorization(CLIENT_ID, "header-secret"), requestContext(null),
                form("grant_type", "authorization_code", "client_id", CLIENT_ID, "client_secret", "form-secret",
                        "code", "authorization-code", "redirect_uri", CALLBACK_URI));

        assertOAuthError(response, "invalid_request");
    }

    /** RFC 7636 appendix B: the S256 challenge of a known verifier. */
    @Test
    void pkceAcceptsTheRfc7636ExampleVerifierAndNothingElse() {
        assertNull(CognitoOAuthController.pkceError(RFC_7636_CHALLENGE, RFC_7636_VERIFIER));
        assertNotNull(CognitoOAuthController.pkceError(RFC_7636_CHALLENGE, RFC_7636_VERIFIER.replace('d', 'e')));
        assertNotNull(CognitoOAuthController.pkceError(RFC_7636_CHALLENGE, null));
        assertNotNull(CognitoOAuthController.pkceError(RFC_7636_CHALLENGE, RFC_7636_CHALLENGE));
        assertNotNull(CognitoOAuthController.pkceError(RFC_7636_CHALLENGE, "short"));
        assertNotNull(CognitoOAuthController.pkceError(RFC_7636_CHALLENGE, RFC_7636_VERIFIER + "!"));
        assertNotNull(CognitoOAuthController.pkceError(null, RFC_7636_VERIFIER));
        assertNull(CognitoOAuthController.pkceError(null, null));
    }

    /** The client has no secret: a public client proves itself with the verifier alone. */
    @Test
    void tokenRedeemsAPkceCodeForAPublicClientWithTheMatchingVerifier() {
        String code = putAuthorizationCode(null, RFC_7636_CHALLENGE);

        Response response = controller.token(null, requestContext(null),
                withVerifier(validAuthorizationCodeForm(code), RFC_7636_VERIFIER));

        assertEquals(200, response.getStatus());
        assertEquals("access-token", ((JsonNode) response.getEntity()).path("access_token").asString());
    }

    @Test
    void tokenRejectsAWrongVerifierAndSpendsTheCode() {
        String code = putAuthorizationCode(null, RFC_7636_CHALLENGE);

        Response wrong = controller.token(null, requestContext(null),
                withVerifier(validAuthorizationCodeForm(code), RFC_7636_VERIFIER.replace('d', 'e')));
        Response retry = controller.token(null, requestContext(null),
                withVerifier(validAuthorizationCodeForm(code), RFC_7636_VERIFIER));

        assertOAuthError(wrong, "invalid_grant");
        assertOAuthError(retry, "invalid_grant");
    }

    @Test
    void tokenRejectsAPkceCodeWithoutAVerifier() {
        String code = putAuthorizationCode(null, RFC_7636_CHALLENGE);

        Response response = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertOAuthError(response, "invalid_grant");
        assertTrue(stateStore.findAuthorizationCode(code).isEmpty());
    }

    @Test
    void tokenRejectsAVerifierForACodeIssuedWithoutAChallenge() {
        String code = putAuthorizationCode(null, null);

        Response response = controller.token(null, requestContext(null),
                withVerifier(validAuthorizationCodeForm(code), RFC_7636_VERIFIER));

        assertOAuthError(response, "invalid_grant");
    }

    @Test
    void tokenPutsTheNonceInTheIdTokenOnly() {
        String code = putAuthorizationCode("request-nonce", null);
        ArgumentCaptor<CognitoService.ClaimsOverride> override = ArgumentCaptor.forClass(CognitoService.ClaimsOverride.class);
        when(cognitoService.generateAuthResultForHostedAuth(any(CognitoUser.class), any(UserPool.class), eq(client), override.capture(), any(), any()))
                .thenReturn(Map.of("AccessToken", "access-token", "IdToken", "id-token", "RefreshToken", "refresh-token",
                        "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertEquals(200, response.getStatus());
        assertEquals(Map.of("nonce", "request-nonce"), override.getValue().idClaimsToAddOrOverride());
        assertNull(override.getValue().accessClaimsToAddOrOverride());
        assertNull(override.getValue().groupsToOverride());
    }

    /**
     * Redemption must mint through the hosted-auth path, which is what fires PreTokenGeneration;
     * the plain {@code generateAuthResult} does not, and using it here silently drops the trigger.
     * The code's requested scopes travel with it, so a V2 lambda sees what was asked for.
     */
    @Test
    void tokenMintsThroughTheHostedAuthPathSoPreTokenGenerationFires() {
        String code = putAuthorizationCode(null, null);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> scopes = ArgumentCaptor.forClass(List.class);

        Response response = controller.token(null, requestContext(null), validAuthorizationCodeForm(code));

        assertEquals(200, response.getStatus());
        verify(cognitoService).generateAuthResultForHostedAuth(any(CognitoUser.class), any(UserPool.class), eq(client),
                any(), scopes.capture(), any());
        assertEquals(List.of("openid"), scopes.getValue(), "the code's granted scopes reach the trigger");
        verify(cognitoService, never()).generateAuthResult(any(CognitoUser.class), any(UserPool.class), any(), any());
    }

    /** AWS: a public client names itself; without refresh token rotation, no new refresh token is issued. */
    @Test
    void tokenRefreshesThroughTheSharedRefreshForAPublicClient() {
        refreshesTo(Map.of("AccessToken", "access-token", "IdToken", "id-token", "ExpiresIn", 3600,
                "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(null), refreshForm());

        assertEquals(200, response.getStatus());
        assertEquals(MediaType.APPLICATION_JSON_TYPE, response.getMediaType());
        assertEquals("no-store", response.getHeaderString("Cache-Control"));
        JsonNode body = (JsonNode) response.getEntity();
        assertEquals(List.of("access_token", "id_token", "expires_in", "token_type"), fieldNames(body));
        assertEquals("access-token", body.path("access_token").asString());
        assertEquals("id-token", body.path("id_token").asString());
        assertEquals(3600, body.path("expires_in").asInt());
        assertEquals("Bearer", body.path("token_type").asString());
    }

    @Test
    void tokenRefreshLeavesTheIdTokenOutWhenNoneWasMinted() {
        refreshesTo(Map.of("AccessToken", "access-token", "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(null), refreshForm());

        assertEquals(200, response.getStatus());
        assertEquals(List.of("access_token", "expires_in", "token_type"), fieldNames((JsonNode) response.getEntity()));
    }

    /** AWS: Basic credentials authenticate a confidential client, with or without a client_id in the body. */
    @Test
    void tokenRefreshAuthenticatesAConfidentialClientWithBasicCredentials() {
        client.setClientSecret("client-secret");
        refreshesTo(Map.of("AccessToken", "access-token", "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response withoutClientId = controller.token(basicAuthorization(CLIENT_ID, "client-secret"),
                requestContext(null), form("grant_type", "refresh_token", "refresh_token", "refresh-token"));
        Response withClientId = controller.token(basicAuthorization(CLIENT_ID, "client-secret"),
                requestContext(null), refreshForm());

        assertEquals(200, withoutClientId.getStatus());
        assertEquals(200, withClientId.getStatus());
    }

    @Test
    void tokenRefreshAuthenticatesAConfidentialClientWithTheSecretInTheBody() {
        client.setClientSecret("client-secret");
        refreshesTo(Map.of("AccessToken", "access-token", "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(null), form("grant_type", "refresh_token",
                "client_id", CLIENT_ID, "client_secret", "client-secret", "refresh_token", "refresh-token"));

        assertEquals(200, response.getStatus());
    }

    /** AWS refreshes for the client of the Basic header when the body names another. */
    @Test
    void tokenRefreshTakesTheClientOfTheBasicHeaderOverTheBody() {
        UserPoolClient confidential = client("confidential-client");
        confidential.setClientSecret("client-secret");
        when(cognitoService.describeUserPoolClient("confidential-client")).thenReturn(confidential);
        when(cognitoService.getTokensFromRefreshToken("confidential-client", "refresh-token"))
                .thenReturn(Map.of("AuthenticationResult",
                        Map.of("AccessToken", "access-token", "ExpiresIn", 3600, "TokenType", "Bearer")));

        Response response = controller.token(basicAuthorization("confidential-client", "client-secret"),
                requestContext(null), refreshForm());

        assertEquals(200, response.getStatus());
        verify(cognitoService, never()).getTokensFromRefreshToken(eq(CLIENT_ID), any());
    }

    /** AWS: a missing secret, or a wrong one in the body or the Basic header, is the same 400. */
    @Test
    void tokenRefreshRefusesAConfidentialClientWithoutItsSecret() throws Exception {
        client.setClientSecret("client-secret");
        Map<String, Response> responses = new LinkedHashMap<>();
        responses.put("no secret", controller.token(null, requestContext(null), refreshForm()));
        responses.put("wrong secret in the body", controller.token(null, requestContext(null),
                form("grant_type", "refresh_token", "client_id", CLIENT_ID, "client_secret", "wrong-secret",
                        "refresh_token", "refresh-token")));
        responses.put("wrong secret in Basic", controller.token(basicAuthorization(CLIENT_ID, "wrong-secret"),
                requestContext(null), form("grant_type", "refresh_token", "refresh_token", "refresh-token")));

        for (Map.Entry<String, Response> response : responses.entrySet()) {
            assertOAuthBody(response.getKey(), response.getValue(),
                    "{\"error\":\"invalid_client\",\"error_description\":\"invalid_client_secret\"}");
        }
        verify(cognitoService, never()).getTokensFromRefreshToken(any(), any());
    }

    /**
     * AWS answers 400 invalid_client, without a description, for a client it cannot identify, and
     * checks the client before the refresh token. A public client has no secret to send in Basic.
     */
    @Test
    void tokenRefreshRefusesAClientItCannotIdentifyBeforeLookingAtTheToken() throws Exception {
        when(cognitoService.describeUserPoolClient("missing-client"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Client not found", 400));
        Map<String, Response> responses = new LinkedHashMap<>();
        responses.put("unknown client", controller.token(null, requestContext(null),
                form("grant_type", "refresh_token", "client_id", "missing-client", "refresh_token", "not-a-token")));
        responses.put("no client", controller.token(null, requestContext(null),
                form("grant_type", "refresh_token", "refresh_token", "refresh-token")));
        responses.put("public client in Basic", controller.token(basicAuthorization(CLIENT_ID, ""),
                requestContext(null), form("grant_type", "refresh_token", "refresh_token", "refresh-token")));
        responses.put("malformed Basic", controller.token("Basic not-base64!", requestContext(null),
                refreshForm()));
        responses.put("client of another pool on a custom domain", controller.token(null,
                requestContext("other-pool"), refreshForm()));

        for (Map.Entry<String, Response> response : responses.entrySet()) {
            assertOAuthBody(response.getKey(), response.getValue(), "{\"error\":\"invalid_client\"}");
        }
        verify(cognitoService, never()).getTokensFromRefreshToken(any(), any());
    }

    /** AWS: an empty or absent refresh_token. */
    @Test
    void tokenRefreshWithoutARefreshTokenIsInvalidRequest() throws Exception {
        Response absent = controller.token(null, requestContext(null),
                form("grant_type", "refresh_token", "client_id", CLIENT_ID));
        Response empty = controller.token(null, requestContext(null),
                form("grant_type", "refresh_token", "client_id", CLIENT_ID, "refresh_token", ""));

        String expected = "{\"error\":\"invalid_request\",\"error_description\":\"invalid_refresh_token\"}";
        assertOAuthBody("absent", absent, expected);
        assertOAuthBody("empty", empty, expected);
        verify(cognitoService, never()).getTokensFromRefreshToken(any(), any());
    }

    @Test
    void tokenRefreshOnTheCustomDomainOfTheClientsPoolRefreshes() {
        refreshesTo(Map.of("AccessToken", "access-token", "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(POOL_ID), refreshForm());

        assertEquals(200, response.getStatus());
    }

    /** AWS refreshes at the token endpoint whatever the client's ExplicitAuthFlows and OAuth settings. */
    @Test
    void tokenRefreshDoesNotRequireTheRefreshFlowOrAnOAuthClient() {
        client.setExplicitAuthFlows(List.of("ALLOW_USER_PASSWORD_AUTH"));
        client.setAllowedOAuthFlowsUserPoolClient(false);
        client.setAllowedOAuthFlows(List.of());
        client.setSupportedIdentityProviders(List.of());
        refreshesTo(Map.of("AccessToken", "access-token", "ExpiresIn", 3600, "TokenType", "Bearer"));

        Response response = controller.token(null, requestContext(null), refreshForm());

        assertEquals(200, response.getStatus());
    }

    @Test
    void tokenWithoutAGrantTypeIsInvalidRequestWithoutADescription() throws Exception {
        Response response = controller.token(null, requestContext(null),
                form("client_id", CLIENT_ID, "refresh_token", "refresh-token"));

        assertOAuthBody("no grant_type", response, "{\"error\":\"invalid_request\"}");
    }

    /** AWS: an invalid, expired or revoked refresh token, or one of another client, without a description. */
    @ParameterizedTest
    @CsvSource({
            "NotAuthorizedException, Invalid Refresh Token",
            "NotAuthorizedException, Refresh Token has expired",
            "NotAuthorizedException, Refresh Token has been revoked",
            "NotAuthorizedException, Refresh Token has different Client",
            "UserNotFoundException, User does not exist."
    })
    void tokenRefreshMapsARefusedRefreshTokenToInvalidGrant(String errorCode, String message) throws Exception {
        when(cognitoService.getTokensFromRefreshToken(CLIENT_ID, "refresh-token"))
                .thenThrow(new AwsException(errorCode, message, 400));

        Response response = controller.token(null, requestContext(null), refreshForm());

        assertOAuthBody(message, response, "{\"error\":\"invalid_grant\"}");
    }

    @Test
    void revokeAnswersOkWithAnEmptyBodyForAPublicClient() {
        Response response = controller.revoke(null, requestContext(null),
                form("token", "refresh-token", "client_id", CLIENT_ID));

        assertEquals(200, response.getStatus());
        assertNull(response.getEntity());
        verify(cognitoService).revokeToken(CLIENT_ID, "refresh-token", null);
    }

    @Test
    void revokeAuthenticatesAConfidentialClientWithBasicCredentials() {
        Response response = controller.revoke(basicAuthorization(CLIENT_ID, "client-secret"), requestContext(null),
                form("token", "refresh-token"));

        assertEquals(200, response.getStatus());
        verify(cognitoService).revokeToken(CLIENT_ID, "refresh-token", "client-secret");
    }

    /** AWS takes a secret only from the Basic header: client_secret_post does not authenticate a revocation. */
    @Test
    void revokeIgnoresAClientSecretInTheForm() {
        Response response = controller.revoke(null, requestContext(null),
                form("token", "refresh-token", "client_id", CLIENT_ID, "client_secret", "client-secret"));

        assertEquals(200, response.getStatus());
        verify(cognitoService).revokeToken(CLIENT_ID, "refresh-token", null);
    }

    @ParameterizedTest
    @CsvSource({
            "InvalidParameterException, Invalid parameter in request",
            "UnsupportedOperationException, Unsupported operation"
    })
    void revokeAnswersARequestTheServiceRefusesWithInvalidRequest(String errorCode, String description) {
        doThrow(new AwsException(errorCode, "reason", 400)).when(cognitoService)
                .revokeToken(CLIENT_ID, "refresh-token", null);

        Response response = controller.revoke(null, requestContext(null),
                form("token", "refresh-token", "client_id", CLIENT_ID));

        assertOAuthError(response, "invalid_request", description);
        assertNull(response.getHeaderString(HttpHeaders.WWW_AUTHENTICATE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ResourceNotFoundException", "UnauthorizedException"})
    void revokeAnswersAClientTheServiceRefusesWithInvalidClient(String errorCode) {
        doThrow(new AwsException(errorCode, "reason", 400)).when(cognitoService)
                .revokeToken(CLIENT_ID, "refresh-token", null);

        Response response = controller.revoke(null, requestContext(null),
                form("token", "refresh-token", "client_id", CLIENT_ID));

        assertInvalidClient(response);
    }

    @Test
    void revokeAnswersAJwtTheServiceRefusesWithUnsupportedTokenType() {
        doThrow(new AwsException("UnsupportedTokenTypeException", "Only refresh tokens can be revoked", 400))
                .when(cognitoService).revokeToken(CLIENT_ID, ACCESS_TOKEN_SHAPE, null);

        Response response = controller.revoke(null, requestContext(null),
                form("token", ACCESS_TOKEN_SHAPE, "client_id", CLIENT_ID));

        assertEquals(400, response.getStatus());
        assertEquals("{\"error\":\"unsupported_token_type\"}", response.getEntity().toString());
    }

    /**
     * AWS answers 200 for a token that is not valid. Only a JWT is an unsupported token type, which AWS
     * decides by its shape: three parts, a signature, and a header naming an {@code alg}.
     */
    @ParameterizedTest
    @MethodSource("tokensThatAreNotJwts")
    void revokeAnswersOkForATokenThatIsNotAJwt(String token) {
        doThrow(new AwsException("UnsupportedTokenTypeException", "Only refresh tokens can be revoked", 400))
                .when(cognitoService).revokeToken(CLIENT_ID, token, null);

        Response response = controller.revoke(null, requestContext(null),
                form("token", token, "client_id", CLIENT_ID));

        assertEquals(200, response.getStatus());
        assertNull(response.getEntity());
    }

    /** The token is checked first: a request without one is invalid_request even when it names no client. */
    @Test
    void revokeWithoutATokenIsInvalidRequest() {
        for (MultivaluedHashMap<String, String> form : List.of(form(), form("token", " ", "client_id", CLIENT_ID))) {
            Response response = controller.revoke(null, requestContext(null), form);

            assertOAuthError(response, "invalid_request", "Invalid parameter in request");
        }
        verify(cognitoService, never()).revokeToken(any(), any(), any());
    }

    @Test
    void revokeOnACustomDomainRefusesAClientOfAnotherPool() {
        Response response = controller.revoke(null, requestContext("other-pool"),
                form("token", "refresh-token", "client_id", CLIENT_ID));

        assertInvalidClient(response);
        verify(cognitoService, never()).revokeToken(any(), any(), any());
    }

    @Test
    void revokeOnACustomDomainRefusesAnUnknownClient() {
        when(cognitoService.describeUserPoolClient("missing-client"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Client not found", 400));

        Response response = controller.revoke(null, requestContext(POOL_ID),
                form("token", "refresh-token", "client_id", "missing-client"));

        assertInvalidClient(response);
        verify(cognitoService, never()).revokeToken(any(), any(), any());
    }

    @Test
    void revokeOnTheCustomDomainOfTheClientsPoolRevokes() {
        Response response = controller.revoke(null, requestContext(POOL_ID),
                form("token", "refresh-token", "client_id", CLIENT_ID));

        assertEquals(200, response.getStatus());
        verify(cognitoService).revokeToken(CLIENT_ID, "refresh-token", null);
    }

    /**
     * Credentials that name no client, or that cannot be trusted: no client_id, a Basic header with an
     * empty secret (as a public client might send), a malformed one, or one that disagrees with client_id.
     */
    @Test
    void revokeRefusesCredentialsThatDoNotAuthenticateAClient() {
        List<String[]> requests = List.of(
                new String[] {null, null},
                new String[] {basicAuthorization(CLIENT_ID, ""), null},
                new String[] {"Basic !!!", null},
                new String[] {basicAuthorization(CLIENT_ID, "client-secret"), "other-client"});
        for (String[] request : requests) {
            MultivaluedHashMap<String, String> form = request[1] == null
                    ? form("token", "refresh-token") : form("token", "refresh-token", "client_id", request[1]);

            Response response = controller.revoke(request[0], requestContext(null), form);

            assertInvalidClient(response);
        }
        verify(cognitoService, never()).revokeToken(any(), any(), any());
    }

    private String putTransaction(String relyingPartyState) {
        return stateStore.putTransaction(new CognitoAuthorizationTransaction(POOL_ID, CLIENT_ID, CALLBACK_URI,
                List.of("openid"), "nonce", "ExampleOidc", relyingPartyState, null, CLOCK.instant().plusSeconds(60)));
    }

    private String putAuthorizationCode() {
        return putAuthorizationCode(null, null);
    }

    private String putAuthorizationCode(String nonce, String codeChallenge) {
        String code = stateStore.putAuthorizationCode(new CognitoAuthorizationCode(
                POOL_ID, CLIENT_ID, "federated-user", CALLBACK_URI, List.of("openid"), nonce, codeChallenge,
                CLOCK.instant(), CLOCK.instant().plusSeconds(60)));
        when(cognitoService.describeUserPool(POOL_ID)).thenReturn(pool());
        when(cognitoService.adminGetUser(POOL_ID, "federated-user")).thenReturn(user());
        when(cognitoService.generateAuthResultForHostedAuth(any(CognitoUser.class), any(UserPool.class), eq(client), eq(null), any(), any()))
                .thenReturn(Map.of("AccessToken", "access-token", "IdToken", "id-token", "RefreshToken", "refresh-token",
                        "ExpiresIn", 3600, "TokenType", "Bearer"));
        return code;
    }

    private static MultivaluedHashMap<String, String> withVerifier(MultivaluedHashMap<String, String> form,
                                                                   String codeVerifier) {
        form.add("code_verifier", codeVerifier);
        return form;
    }

    private void refreshesTo(Map<String, Object> authenticationResult) {
        when(cognitoService.getTokensFromRefreshToken(CLIENT_ID, "refresh-token"))
                .thenReturn(Map.of("AuthenticationResult", authenticationResult));
    }

    private static MultivaluedHashMap<String, String> refreshForm() {
        return form("grant_type", "refresh_token", "client_id", CLIENT_ID, "refresh_token", "refresh-token");
    }

    private static MultivaluedHashMap<String, String> validAuthorizationCodeForm(String code) {
        return form("grant_type", "authorization_code", "client_id", CLIENT_ID, "code", code, "redirect_uri", CALLBACK_URI);
    }

    private static UserPoolClient client() {
        return client(CLIENT_ID);
    }

    private static UserPoolClient client(String clientId) {
        UserPoolClient result = new UserPoolClient();
        result.setClientId(clientId);
        result.setUserPoolId(POOL_ID);
        result.setAllowedOAuthFlowsUserPoolClient(true);
        result.setAllowedOAuthFlows(List.of("code"));
        result.setAllowedOAuthScopes(List.of("openid", "email"));
        result.setCallbackURLs(List.of(CALLBACK_URI));
        result.setSupportedIdentityProviders(List.of("COGNITO"));
        return result;
    }

    private static UserPool pool() {
        UserPool result = new UserPool();
        result.setId(POOL_ID);
        return result;
    }

    private static CognitoUser user() {
        return user("federated-user");
    }

    private static CognitoUser user(String username) {
        CognitoUser result = new CognitoUser();
        result.setUsername(username);
        result.setUserPoolId(POOL_ID);
        return result;
    }

    private static ContainerRequestContext requestContext(String poolId) {
        return requestContext(poolId, new MultivaluedHashMap<>());
    }

    /** A request context whose query string carries the given parameters, as a GET-shaped OAuth call would. */
    private static ContainerRequestContext requestContext(String poolId, MultivaluedMap<String, String> query) {
        ContainerRequestContext result = mock(ContainerRequestContext.class);
        when(result.getProperty(CognitoCustomDomainFilter.POOL_PROPERTY)).thenReturn(poolId);

        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:4566/"));
        when(result.getUriInfo()).thenReturn(uriInfo);

        return result;
    }
    static Stream<String> tokensThatAreNotJwts() {
        return Stream.of("not-a-token", "a.b.c",
                jwtShape("{\"kid\":\"x\"}", "signature"),
                jwtShape("{\"alg\":5}", "signature"),
                jwtShape("{\"alg\":\"RS256\"}", ""),
                jwtShape("{\"alg\":\"RS256\"}", "signature.extra"));
    }

    private static String jwtShape(String header, String signature) {
        return Base64Url.encode(header)
                + ".payload." + signature;
    }

    private static MultivaluedHashMap<String, String> form(String... values) {
        MultivaluedHashMap<String, String> result = new MultivaluedHashMap<>();
        for (int index = 0; index < values.length; index += 2) {
            result.add(values[index], values[index + 1]);
        }
        return result;
    }

    private static String basicAuthorization(String clientId, String clientSecret) {
        String credentials = clientId + ":" + clientSecret;
        return "Basic " + Base64.getEncoder().encodeToString(credentials.getBytes(StandardCharsets.UTF_8));
    }

    /** The code a redirect to the callback carries, as the state store holds it. */
    private CognitoAuthorizationCode storedCode(String location) {
        assertTrue(location.startsWith(CALLBACK_URI + "?code="), location);
        return stateStore.findAuthorizationCode(queryParameter(location, "code")).orElseThrow();
    }

    /** A query parameter of {@code location}, decoded, or null when it has none of that name. */
    private static String queryParameter(String location, String name) {
        for (String pair : URI.create(location).getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts[0].equals(name)) {
                return parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            }
        }
        return null;
    }

    private static List<String> fieldNames(JsonNode body) {
        List<String> names = new ArrayList<>();
        body.propertyNames().iterator().forEachRemaining(names::add);
        return names;
    }

    /** A 400 whose JSON body is exactly {@code expectedBody}, without a WWW-Authenticate challenge. */
    private void assertOAuthBody(String message, Response response, String expectedBody) throws Exception {
        assertEquals(400, response.getStatus(), message);
        assertEquals(objectMapper.readTree(expectedBody), response.getEntity(), message);
        assertNull(response.getHeaderString(HttpHeaders.WWW_AUTHENTICATE), message);
    }

    private void assertOAuthError(Response response, String error) {
        assertOAuthError(response, 400, error);
    }

    @Test
    void tokenPrefersABodyParameterToTheSameOneInTheQueryString() {
        MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        query.add("client_id", "missing-client");

        Response response = controller.token(null, requestContext(null, query), form("grant_type", "authorization_code",
                "client_id", CLIENT_ID, "code", "not-a-code", "redirect_uri", CALLBACK_URI));

        // The body names the known client, so the call gets as far as the unknown code: had the
        // query won, the answer would have been invalid_client instead.
        assertOAuthError(response, "invalid_grant");
    }
    private void assertOAuthError(Response response, String error, String description) {
        assertOAuthError(response, 400, error);
        assertEquals(description, ((JsonNode) response.getEntity()).path("error_description").asString());
    }

    /** AWS's answer to every client the revocation endpoint cannot authenticate. */
    private void assertInvalidClient(Response response) {
        assertOAuthError(response, 401, "invalid_client");
        assertEquals("Invalid client credentials in request",
                ((JsonNode) response.getEntity()).path("error_description").asString());
        assertEquals("Basic", response.getHeaderString(HttpHeaders.WWW_AUTHENTICATE));
    }

    private void assertOAuthError(Response response, int status, String error) {
        assertEquals(status, response.getStatus());
        assertNotNull(response.getEntity());
        JsonNode body = (JsonNode) response.getEntity();
        assertEquals(error, body.path("error").asString());
        assertTrue(body.hasNonNull("error_description"));
    }
}
