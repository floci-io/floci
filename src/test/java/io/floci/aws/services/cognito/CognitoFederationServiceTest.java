package io.floci.aws.services.cognito;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.CognitoAuthorizationCode;
import io.floci.aws.services.cognito.model.CognitoAuthorizationTransaction;
import io.floci.aws.services.cognito.model.CognitoGroup;
import io.floci.aws.services.cognito.model.CognitoUser;
import io.floci.aws.services.cognito.model.IdentityProvider;
import io.floci.aws.services.cognito.model.ResourceServer;
import io.floci.aws.services.cognito.model.RevokedTokenInfo;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import io.floci.aws.services.cognito.model.UserPoolDomain;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.SamlMetadata;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoFederationServiceTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-09-16T00:00:00Z"), ZoneOffset.UTC);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CLIENT_ID = "cognito-client";

    private HttpServer oidcServer;
    private CognitoService cognitoService;
    private InMemoryStorage<String, CognitoUser> userStore;
    private CognitoFederationStateStore stateStore;
    private CognitoFederationService federationService;
    private UserPool pool;
    private final AtomicReference<Request> tokenRequest = new AtomicReference<>();
    private final AtomicReference<Request> claimsRequest = new AtomicReference<>();
    private volatile int tokenStatus;
    private volatile String tokenResponse;
    private volatile int claimsStatus;
    private volatile String claimsResponse;

    @BeforeEach
    void setUp() throws IOException {
        oidcServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        oidcServer.createContext("/token", this::handleToken);
        oidcServer.createContext("/userinfo", this::handleClaims);
        oidcServer.start();

        userStore = new InMemoryStorage<>();
        cognitoService = new CognitoService(
                new InMemoryStorage<String, UserPool>(),
                new InMemoryStorage<String, UserPoolClient>(),
                new InMemoryStorage<String, ResourceServer>(),
                new InMemoryStorage<String, UserPoolDomain>(),
                new InMemoryStorage<String, IdentityProvider>(),
                userStore,
                new InMemoryStorage<String, CognitoGroup>(),
                new InMemoryStorage<String, RevokedTokenInfo>(),
                "http://localhost:4566",
                new RegionResolver("us-east-1", "000000000000"),
                null,
                mock(AcmService.class),
                null,
                null,
                null);
        stateStore = new CognitoFederationStateStore(CLOCK);
        federationService = new CognitoFederationService(
                cognitoService, stateStore, new CognitoOidcClient(MAPPER), CLOCK);
        pool = cognitoService.createUserPool(Map.of("PoolName", "FederationPool", "Schema", List.of(
                Map.of("Name", "note", "AttributeDataType", "String", "Mutable", true))), "us-east-1");
        tokenStatus = 200;
        tokenResponse = "{\"access_token\":\"provider-access-token\"}";
        claimsStatus = 200;
        claimsResponse = "{\"sub\":\"provider-subject\",\"iss\":\"https://issuer.example.test\","
                + "\"email\":\"alice@example.test\",\"name\":\"Alice Provider\"}";
    }

    @AfterEach
    void tearDown() {
        oidcServer.stop(0);
    }

    @Test
    void beginAuthorizationRejectsProviderWithoutAuthorizeEndpoint() {
        createProvider(Map.of(
                "client_id", "provider-client",
                "token_url", endpoint("/token"),
                "attributes_url", endpoint("/userinfo")), Map.of());

        AwsException exception = assertThrows(AwsException.class, () -> federationService.beginAuthorization(
                pool.getId(), "cognito-client", "https://application.example.test/callback",
                List.of("openid"), "nonce-value", "ExampleOidc"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void beginAuthorizationRejectsNonOidcProviderBeforeStoringState() {
        createProvider("ExampleFacebook", "Facebook", Map.of(
                "client_id", "provider-client",
                "authorize_url", "https://provider.example.test/authorize",
                "token_url", endpoint("/token"),
                "attributes_url", endpoint("/userinfo")), Map.of());

        AwsException exception = assertThrows(AwsException.class, () -> federationService.beginAuthorization(
                pool.getId(), "cognito-client", "https://application.example.test/callback",
                List.of("openid"), "nonce-value", "ExampleFacebook"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertNull(tokenRequest.get());
        assertNull(claimsRequest.get());
    }

    @Test
    void beginAuthorizationStoresRelyingPartyStateInTransaction() {
        createDefaultProvider();

        String redirect = federationService.beginAuthorization(
                pool.getId(), "cognito-client", "https://application.example.test/callback",
                List.of("openid"), List.of("openid"), "nonce-value", "ExampleOidc", "relying-party-state", null);

        CognitoAuthorizationTransaction transaction = stateStore.consumeTransaction(queryValue(redirect, "state")).orElseThrow();
        assertEquals("relying-party-state", transaction.relyingPartyState());
    }

    @Test
    void completeAuthorizationCarriesTheNonceCodeChallengeAndSignInTimeIntoTheCode() {
        createDefaultProvider();
        String challenge = "E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM";
        String redirect = federationService.beginAuthorization(
                pool.getId(), "cognito-client", "https://application.example.test/callback",
                List.of("openid"), List.of("openid"), "nonce-value", "ExampleOidc", null, challenge);

        String authorizationCode = federationService.completeAuthorization(queryValue(redirect, "state"), "provider-code");

        CognitoAuthorizationCode storedCode = stateStore.consumeAuthorizationCode(authorizationCode).orElseThrow();
        assertEquals("nonce-value", storedCode.nonce());
        assertEquals(challenge, storedCode.codeChallenge());
        assertEquals(CLOCK.instant(), storedCode.authTime(), "the user signed in when the provider sent them back");
        assertFalse(redirect.contains(challenge), "the challenge stays with Cognito: " + redirect);
    }

    @Test
    void completeAuthorizationRejectsNonOidcProvider() {
        createProvider("ExampleFacebook", "Facebook", Map.of(
                "client_id", "provider-client",
                "authorize_url", "https://provider.example.test/authorize",
                "token_url", endpoint("/token"),
                "attributes_url", endpoint("/userinfo")), Map.of());
        String state = putTransaction("ExampleFacebook");

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
        assertNull(tokenRequest.get());
        assertNull(claimsRequest.get());
    }

    @Test
    void completeAuthorizationRejectsProviderWithoutTokenEndpoint() {
        createProvider(Map.of(
                "client_id", "provider-client",
                "authorize_url", "https://provider.example.test/authorize",
                "attributes_url", endpoint("/userinfo")), Map.of());
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationRejectsProviderWithoutClaimsEndpoint() {
        createProvider(Map.of(
                "client_id", "provider-client",
                "authorize_url", "https://provider.example.test/authorize",
                "token_url", endpoint("/token")), Map.of());
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationConvertsInvalidTokenEndpointUriToAwsException() {
        createProvider(Map.of(
                "client_id", "provider-client",
                "authorize_url", "https://provider.example.test/authorize",
                "token_url", "http://[invalid",
                "attributes_url", endpoint("/userinfo")), Map.of());
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationRejectsUnsupportedTokenEndpointScheme() {
        createProvider(Map.of(
                "client_id", "provider-client",
                "authorize_url", "https://provider.example.test/authorize",
                "token_url", "ftp://provider.example.test/token",
                "attributes_url", endpoint("/userinfo")), Map.of());
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationRejectsUnsupportedClaimsEndpointScheme() {
        createProvider(Map.of(
                "client_id", "provider-client",
                "authorize_url", "https://provider.example.test/authorize",
                "token_url", endpoint("/token"),
                "attributes_url", "ftp://provider.example.test/userinfo"), Map.of());
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationRejectsFailedTokenExchange() {
        createDefaultProvider();
        tokenStatus = 400;
        tokenResponse = "{\"error\":\"invalid_grant\"}";
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationRejectsFailedClaimsRequest() {
        createDefaultProvider();
        claimsStatus = 503;
        claimsResponse = "{\"error\":\"temporarily_unavailable\"}";
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("NotAuthorizedException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationRejectsClaimsWithoutSubject() {
        createDefaultProvider();
        claimsResponse = "{\"email\":\"alice@example.test\"}";
        String state = beginAuthorization();

        AwsException exception = assertThrows(AwsException.class,
                () -> federationService.completeAuthorization(state, "provider-code"));

        assertEquals("InvalidParameterException", exception.getErrorCode());
    }

    @Test
    void completeAuthorizationMapsClaimsAndUsesOidcRequests() {
        createDefaultProvider();
        String state = beginAuthorization();

        String authorizationCode = federationService.completeAuthorization(state, "provider code");

        CognitoAuthorizationCode storedCode = stateStore.consumeAuthorizationCode(authorizationCode).orElseThrow();
        CognitoUser user = cognitoService.adminGetUser(pool.getId(), storedCode.userId());
        assertEquals("alice@example.test", user.getAttributes().get("email"));
        assertEquals("Alice Provider", user.getAttributes().get("name"));
        assertEquals("ExampleOidc", user.getFederatedProviderName());
        assertEquals("provider-subject", user.getFederatedSubject());

        Request observedTokenRequest = tokenRequest.get();
        assertNotNull(observedTokenRequest);
        assertEquals("POST", observedTokenRequest.method());
        assertEquals("authorization_code", formValue(observedTokenRequest.body(), "grant_type"));
        assertEquals("provider-client", formValue(observedTokenRequest.body(), "client_id"));
        assertEquals("provider-secret", formValue(observedTokenRequest.body(), "client_secret"));
        assertEquals("provider code", formValue(observedTokenRequest.body(), "code"));
        assertEquals(cognitoService.getIdentityProviderCallbackEndpoint(pool.getId()),
                formValue(observedTokenRequest.body(), "redirect_uri"));

        Request observedClaimsRequest = claimsRequest.get();
        assertNotNull(observedClaimsRequest);
        assertEquals("GET", observedClaimsRequest.method());
        assertEquals("Bearer provider-access-token", observedClaimsRequest.authorization());
    }

    @Test
    void completeAuthorizationProvisionsNewFederatedUser() {
        createDefaultProvider();

        CognitoAuthorizationCode storedCode = completeAndConsumeAuthorizationCode();
        CognitoUser user = cognitoService.adminGetUser(pool.getId(), storedCode.userId());

        assertEquals(pool.getId(), user.getUserPoolId());
        assertEquals("EXTERNAL_PROVIDER", user.getUserStatus());
        assertTrue(user.isEnabled());
        assertFalse(user.getUsername().isBlank());
        assertNotNull(user.getAttributes().get("sub"));
    }

    @Test
    void completeAuthorizationReconcilesExistingFederatedUserWithoutLosingOtherAttributes() {
        createDefaultProvider();
        CognitoAuthorizationCode firstCode = completeAndConsumeAuthorizationCode();
        CognitoUser firstUser = cognitoService.adminGetUser(pool.getId(), firstCode.userId());
        cognitoService.adminUpdateUserAttributes(pool.getId(), firstUser.getUsername(),
                Map.of("custom:note", "preserve-me", "email", "old@example.test"));
        claimsResponse = "{\"sub\":\"provider-subject\",\"iss\":\"https://issuer.example.test\","
                + "\"email\":\"new@example.test\",\"name\":\"Updated Provider\"}";

        CognitoAuthorizationCode secondCode = completeAndConsumeAuthorizationCode();
        CognitoUser reconciledUser = cognitoService.adminGetUser(pool.getId(), secondCode.userId());

        assertEquals(firstUser.getUsername(), reconciledUser.getUsername());
        assertEquals("new@example.test", reconciledUser.getAttributes().get("email"));
        assertEquals("Updated Provider", reconciledUser.getAttributes().get("name"));
        assertEquals("preserve-me", reconciledUser.getAttributes().get("custom:note"));
    }

    @Test
    void googleAuthorizationUsesDefaultsWithoutChangingStoredDetails() {
        Map<String, String> details = Map.of("client_id", "google-client", "client_secret", "google-secret",
                "authorize_scopes", "openid email profile");
        createProvider("Google", "Google", details, Map.of("email", "email"));

        String redirect = federationService.beginAuthorization(pool.getId(), "cognito-client",
                "https://application.example.test/callback", List.of("openid"), "google-nonce", "Google");

        assertTrue(redirect.startsWith("https://accounts.google.com/o/oauth2/v2/auth?"), redirect);
        assertEquals("google-client", queryValue(redirect, "client_id"));
        assertEquals("openid email profile", queryValue(redirect, "scope"));
        assertEquals("google-nonce", queryValue(redirect, "nonce"));
        assertFalse(redirect.contains("google-secret"));
        assertEquals(details, cognitoService.describeIdentityProvider(pool.getId(), "Google").getProviderDetails());
    }

    @Test
    void googleEndpointOverridesComeOnlyFromServerConfiguration() {
        Map<String, String> supplied = Map.of("client_id", "google-client",
                "authorize_url", "https://untrusted.example/authorize", "token_url", "https://untrusted.example/token",
                "attributes_url", "https://untrusted.example/userinfo", "oidc_issuer", "https://untrusted.example");
        IdentityProvider provider = createProvider("Google", "Google", supplied, Map.of());

        IdentityProvider effective = new CognitoOidcClient(MAPPER).googleProvider(provider);

        assertEquals("https://accounts.google.com/o/oauth2/v2/auth", effective.getProviderDetails().get("authorize_url"));
        assertEquals("https://oauth2.googleapis.com/token", effective.getProviderDetails().get("token_url"));
        assertEquals("https://openidconnect.googleapis.com/v1/userinfo", effective.getProviderDetails().get("attributes_url"));
        assertEquals("https://accounts.google.com", effective.getProviderDetails().get("oidc_issuer"));
        assertEquals(supplied, provider.getProviderDetails());
    }

    @Test
    void googleSignInDiscoversConfiguredIssuerAndMapsUserInfoClaims() throws Exception {
        CognitoFederationService googleFederation = googleFederation(discovery(), 200);
        Map<String, String> details = Map.of("client_id", "google-client", "client_secret", "google-secret",
                "authorize_scopes", "openid email profile");
        createProvider("Google", "Google", details, Map.of("email", "email", "email_verified", "email_verified",
                "name", "name", "given_name", "given_name", "family_name", "family_name", "picture", "picture"));
        claimsResponse = """
                {"sub":"google-subject","email":"google@example.test","email_verified":true,
                 "name":"Google User","given_name":"Google","family_name":"User","picture":"https://picture.example/user"}
                """;

        String redirect = googleFederation.beginAuthorization(pool.getId(), "cognito-client",
                "https://application.example.test/callback", List.of("openid"), "nonce-value", "Google");
        assertTrue(redirect.startsWith(endpoint("/authorize") + "?"), redirect);
        assertEquals("openid email profile", queryValue(redirect, "scope"));
        String code = googleFederation.completeAuthorization(queryValue(redirect, "state"), "provider-code");
        CognitoAuthorizationCode storedCode = stateStore.consumeAuthorizationCode(code).orElseThrow();
        CognitoUser user = cognitoService.adminGetUser(pool.getId(), storedCode.userId());

        assertEquals("Google_google-subject", user.getUsername());
        assertEquals("google@example.test", user.getAttributes().get("email"));
        assertEquals("true", user.getAttributes().get("email_verified"));
        assertEquals("Google User", user.getAttributes().get("name"));
        assertEquals("Google", user.getAttributes().get("given_name"));
        assertEquals("User", user.getAttributes().get("family_name"));
        assertEquals("https://picture.example/user", user.getAttributes().get("picture"));
        assertEquals("google-client", formValue(tokenRequest.get().body(), "client_id"));
        assertEquals("google-secret", formValue(tokenRequest.get().body(), "client_secret"));
        assertEquals("Bearer provider-access-token", claimsRequest.get().authorization());
        assertEquals(details, cognitoService.describeIdentityProvider(pool.getId(), "Google").getProviderDetails());
    }

    @Test
    void googleSignInRejectsUntrustedOrIncompleteDiscoveryBeforeExchangingCredentials() throws Exception {
        createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        for (String body : List.of(discovery().replace(endpoint(""), "https://other-issuer.example"),
                "{\"issuer\":\"" + endpoint("") + "\"}",
                discovery().replace(endpoint("/token"), "file:///tmp/token"), "[]")) {
            CognitoFederationService googleFederation = googleFederation(body, 200);
            assertThrows(AwsException.class, () -> googleFederation.beginAuthorization(pool.getId(), "cognito-client",
                    "https://application.example.test/callback", List.of("openid"), null, "Google"));
            oidcServer.removeContext("/.well-known/openid-configuration");
        }
        assertNull(tokenRequest.get());
        assertNull(claimsRequest.get());
    }

    @Test
    void googleSignInReportsDiscoveryFailureWithoutLeakingTheResponse() throws Exception {
        createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        CognitoFederationService googleFederation = googleFederation("sensitive response", 503);

        AwsException failure = assertThrows(AwsException.class, () -> googleFederation.beginAuthorization(
                pool.getId(), "cognito-client", "https://application.example.test/callback", List.of("openid"), null, "Google"));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertFalse(failure.getMessage().contains("sensitive response"));
        assertNull(tokenRequest.get());
        assertNull(claimsRequest.get());
    }

    @Test
    void googleProvisioningUsesSubjectAndReconcilesTheSameUser() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        CognitoUser first = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "first@example.test"));
        CognitoUser second = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "updated@example.test"));

        assertEquals("Google_google-subject", first.getUsername());
        assertEquals(first.getUsername(), second.getUsername());
        assertEquals("updated@example.test", second.getAttributes().get("email"));
        JsonNode identity = MAPPER.readTree(second.getAttributes().get("identities")).get(0);
        assertEquals("Google", identity.path("providerName").asString());
        assertEquals("Google", identity.path("providerType").asString());
        assertEquals("google-subject", identity.path("userId").asString());
    }

    @Test
    void googleProvisioningDoesNotReplaceAnUnlinkedUserWithTheSameUsername() {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        cognitoService.adminCreateUser(pool.getId(), "Google_google-subject", Map.of("email", "local@example.test"),
                "Password123!");

        AwsException failure = assertThrows(AwsException.class, () -> cognitoService.provisionFederatedUser(
                pool.getId(), CLIENT_ID, provider, "google-subject", null, Map.of("email", "external@example.test")));

        assertEquals("UsernameExistsException", failure.getErrorCode());
        assertEquals("local@example.test", cognitoService.adminGetUser(pool.getId(), "Google_google-subject")
                .getAttributes().get("email"));
    }

    // Catches: Floci following a redirect from an identity provider's endpoint, which can lead its own request
    // anywhere the redirect names, a metadata address included.
    @Test
    void googleSignInDoesNotFollowDiscoveryRedirect() throws Exception {
        createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        AtomicInteger redirectedHits = new AtomicInteger();
        oidcServer.createContext("/.well-known/openid-configuration", exchange -> {
            exchange.getResponseHeaders().set("Location", endpoint("/redirected-discovery"));
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        oidcServer.createContext("/redirected-discovery", exchange -> {
            redirectedHits.incrementAndGet();
            writeResponse(exchange, 200, discovery());
        });
        CognitoFederationService googleFederation = new CognitoFederationService(cognitoService, stateStore,
                new CognitoOidcClient(MAPPER, endpoint("")), CLOCK);

        AwsException failure = assertThrows(AwsException.class, () -> googleFederation.beginAuthorization(
                pool.getId(), "cognito-client", "https://application.example.test/callback", List.of("openid"),
                null, "Google"));

        assertEquals("NotAuthorizedException", failure.getErrorCode());
        assertEquals(0, redirectedHits.get());
    }

    @Test
    void googleCallbackSucceedsWhenDiscoveryOutageOccursAfterAuthorization() throws Exception {
        createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        CognitoFederationService googleFederation = googleFederation(discovery(), 200);

        String redirect = googleFederation.beginAuthorization(pool.getId(), "cognito-client",
                "https://application.example.test/callback", List.of("openid"), "nonce-value", "Google");
        assertTrue(redirect.startsWith(endpoint("/authorize") + "?"), redirect);

        // Simulate a discovery outage after the authorization transaction has begun.
        oidcServer.removeContext("/.well-known/openid-configuration");

        String code = googleFederation.completeAuthorization(queryValue(redirect, "state"), "provider-code");
        CognitoAuthorizationCode storedCode = stateStore.consumeAuthorizationCode(code).orElseThrow();
        CognitoUser user = cognitoService.adminGetUser(pool.getId(), storedCode.userId());

        assertEquals("Google_provider-subject", user.getUsername());
        assertNotNull(tokenRequest.get());
        assertNotNull(claimsRequest.get());
    }

    /** Also when the user's identities attribute, which a deployment may have stored without it, does not name it. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aNewUserCannotTakeTheIdentityAFederatedUserSignsInWith(boolean recorded) {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        CognitoUser federated = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider,
                "google-subject", null, Map.of());
        String identities = federated.getAttributes().get("identities");
        if (!recorded) {
            CognitoUserFixtures.changeStoredUser(cognitoService, userStore, pool.getId(), federated.getUsername(),
                    user -> user.getAttributes().remove("identities"));
        }

        AwsRefusals.assertRefused("InvalidParameterException", "Cannot modify the non-mutable attribute identities",
                () -> cognitoService.adminCreateUser(pool.getId(), "alice", Map.of("identities", identities),
                        "Password123!"));
        assertEquals(federated.getUsername(), cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider,
                "google-subject", null, Map.of()).getUsername());
    }

    @Test
    void signInKeepsTheLinkedIdentityAsRecorded() {
        IdentityProvider provider = createProvider("ExampleSaml", "SAML",
                Map.of("MetadataFile", SamlMetadata.forEntity("https://idp.example.test")), Map.of());
        cognitoService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");
        cognitoService.adminLinkProviderForUser(pool.getId(), "alice", "ExampleSaml", "saml-subject");
        String linked = cognitoService.adminGetUser(pool.getId(), "alice").getAttributes().get("identities");

        CognitoUser signedIn = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "saml-subject",
                "https://idp.example.test", Map.of());

        assertEquals("alice", signedIn.getUsername());
        assertEquals(linked, signedIn.getAttributes().get("identities"));
        JsonNode identity = MAPPER.readTree(linked).get(0);
        assertEquals("SAML", identity.path("providerType").asString());
        assertTrue(identity.path("issuer").isNull());
        assertEquals("false", identity.path("primary").stringValue());
    }

    @Test
    void signInFillsInTheProviderTypeOfAnIdentityLinkedBeforeTheProviderWasRegistered() {
        cognitoService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");
        cognitoService.adminLinkProviderForUser(pool.getId(), "alice", "ExampleSaml", "saml-subject");
        IdentityProvider provider = createProvider("ExampleSaml", "SAML",
                Map.of("MetadataFile", SamlMetadata.forEntity("https://idp.example.test")), Map.of());

        CognitoUser signedIn = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "saml-subject",
                "https://idp.example.test", Map.of());

        JsonNode identities = MAPPER.readTree(signedIn.getAttributes().get("identities"));
        assertEquals(1, identities.size());
        assertEquals("SAML", identities.get(0).path("providerType").asString());
        assertTrue(identities.get(0).path("issuer").isNull());
    }

    @Test
    void signInKeepsTheValuesOfAnIdentityStoredWithBooleanAndNumber() {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        String username = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of()).getUsername();
        CognitoUserFixtures.changeStoredUser(cognitoService, userStore, pool.getId(), username,
                user -> user.getAttributes().put("identities", """
                [{"userId":"google-subject","providerName":"Google","providerType":"Google","issuer":null,
                  "primary":false,"dateCreated":1642699117273}]
                """));

        CognitoUser signedIn = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of());

        assertEquals(MAPPER.readTree("""
                [{"userId":"google-subject","providerName":"Google","providerType":"Google","issuer":null,
                  "primary":"false","dateCreated":"1642699117273"}]
                """), MAPPER.readTree(signedIn.getAttributes().get("identities")));
    }

    @Test
    void googleProvisioningReconcilesUserLinkedViaAdminLinkProviderForUser() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        cognitoService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");
        cognitoService.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-subject");

        CognitoUser reconciled = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "updated@example.test"));

        assertEquals("alice", reconciled.getUsername());
        assertEquals("updated@example.test", reconciled.getAttributes().get("email"));
        JsonNode identity = MAPPER.readTree(reconciled.getAttributes().get("identities")).get(0);
        assertEquals("Google", identity.path("providerName").asString());
        assertEquals("google-subject", identity.path("userId").asString());

        // Verify no duplicate user was created.
        assertTrue(cognitoService.listUsers(pool.getId(), null).stream()
                .noneMatch(u -> "Google_google-subject".equals(u.getUsername())));
    }

    @Test
    void googleProvisioningPreservesLinkedUserProfileStatusOnResignIn() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        cognitoService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");
        cognitoService.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-subject");

        // First federated sign-in.
        CognitoUser first = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "updated@example.test"));
        String statusAfterFirst = first.getUserStatus();

        // Second federated sign-in.
        CognitoUser second = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "updated2@example.test"));

        assertEquals("alice", second.getUsername());
        assertEquals(statusAfterFirst, second.getUserStatus(),
                "Linked profile status must be preserved across repeated federated sign-ins");
    }

    @Test
    void googleProvisioningPreservesPermanentPasswordStatusOnResignIn() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        CognitoUser first = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "user@example.test"));
        cognitoService.adminSetUserPassword(pool.getId(), first.getUsername(), "PermanentPass1!", true);

        CognitoUser afterPassword = cognitoService.adminGetUser(pool.getId(), first.getUsername());
        assertEquals("CONFIRMED", afterPassword.getUserStatus());

        // Re-sign-in via federation must not revert to EXTERNAL_PROVIDER.
        CognitoUser second = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "user2@example.test"));

        assertEquals("CONFIRMED", second.getUserStatus(),
                "Permanent-password profile must keep CONFIRMED across federated re-sign-in");
    }

    @Test
    void googleProvisioningReconcilesUserLinkedWithGeneratedUsername() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        cognitoService.adminCreateUser(pool.getId(), "Google_google-subject",
                Map.of("email", "pre-created@example.test"), "Password123!");
        cognitoService.adminLinkProviderForUser(pool.getId(), "Google_google-subject", "Google", "google-subject");

        CognitoUser reconciled = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "reconciled@example.test"));

        assertEquals("Google_google-subject", reconciled.getUsername());
        assertEquals("reconciled@example.test", reconciled.getAttributes().get("email"));
        assertEquals("reconciled@example.test", cognitoService.adminGetUser(pool.getId(), "Google_google-subject")
                .getAttributes().get("email"));
    }

    @Test
    void disabledLinkedUserCannotAuthenticateViaFederation() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        cognitoService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");
        cognitoService.adminLinkProviderForUser(pool.getId(), "alice", "Google", "google-subject");
        cognitoService.adminDisableUser(pool.getId(), "alice");

        AwsException ex = assertThrows(AwsException.class, () ->
                cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                        Map.of("email", "updated@example.test")));

        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("User is disabled.", ex.getMessage());
        assertFalse(cognitoService.adminGetUser(pool.getId(), "alice").isEnabled());
    }

    @Test
    void disabledFederatedUserCannotReauthenticate() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        CognitoUser provisioned = cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                Map.of("email", "alice@example.test"));
        assertEquals("Google_google-subject", provisioned.getUsername());
        assertTrue(provisioned.isEnabled());

        cognitoService.adminDisableUser(pool.getId(), provisioned.getUsername());
        assertFalse(cognitoService.adminGetUser(pool.getId(), provisioned.getUsername()).isEnabled());

        AwsException ex = assertThrows(AwsException.class, () ->
                cognitoService.provisionFederatedUser(pool.getId(), CLIENT_ID, provider, "google-subject", null,
                        Map.of("email", "updated@example.test")));

        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("User is disabled.", ex.getMessage());
        assertFalse(cognitoService.adminGetUser(pool.getId(), provisioned.getUsername()).isEnabled());
    }

    @Test
    void completeAuthorizationFailsWhenLinkedUserIsDisabled() throws Exception {
        createProvider("Google", "Google", Map.of("client_id", "google-client", "client_secret", "google-secret"),
                Map.of("email", "email"));
        cognitoService.adminCreateUser(pool.getId(), "alice", Map.of("email", "alice@example.test"), "Password123!");
        cognitoService.adminLinkProviderForUser(pool.getId(), "alice", "Google", "provider-subject");
        cognitoService.adminDisableUser(pool.getId(), "alice");

        CognitoFederationService service = googleFederation(discovery(), 200);
        String state = service.beginAuthorization(pool.getId(), "cognito-client",
                "https://client.example/callback", List.of("openid", "email"), List.of("openid", "email"),
                "nonce-123", "Google", "rp-state", null);

        tokenResponse = """
                {"access_token":"provider-access-token","token_type":"Bearer"}
                """;
        claimsResponse = """
                {"sub":"provider-subject","email":"alice@example.test"}
                """;

        AwsException ex = assertThrows(AwsException.class, () ->
                service.completeAuthorization(queryValue(state, "state"), "provider-code"));
        assertEquals("NotAuthorizedException", ex.getErrorCode());
        assertEquals("User is disabled.", ex.getMessage());
        assertFalse(cognitoService.adminGetUser(pool.getId(), "alice").isEnabled());
    }

    @Test
    void googleProvisioningRacesSafelyWithAdminCreateUser() throws Exception {
        IdentityProvider provider = createProvider("Google", "Google", Map.of("client_id", "google-client"), Map.of());
        String targetUsername = "Google_concurrent-subject";

        for (int i = 0; i < 10; i++) {
            UserPool racePool = cognitoService.createUserPool(Map.of("PoolName", "race-pool-" + i), "us-east-1");
            cognitoService.createIdentityProvider(racePool.getId(), provider.getProviderName(),
                    provider.getProviderType(), provider.getProviderDetails(), provider.getAttributeMapping(), List.of());

            ExecutorService executor = Executors.newFixedThreadPool(2);
            CountDownLatch start = new CountDownLatch(1);
            AtomicInteger successes = new AtomicInteger();
            AtomicInteger usernameExistsExceptions = new AtomicInteger();

            Future<?> federatedTask = executor.submit(() -> {
                try {
                    start.await();
                    cognitoService.provisionFederatedUser(racePool.getId(), CLIENT_ID, provider, "concurrent-subject", null,
                            Map.of("email", "federated@example.test"));
                    successes.incrementAndGet();
                } catch (AwsException e) {
                    if ("UsernameExistsException".equals(e.getErrorCode())) {
                        usernameExistsExceptions.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            Future<?> adminTask = executor.submit(() -> {
                try {
                    start.await();
                    cognitoService.adminCreateUser(racePool.getId(), targetUsername,
                            Map.of("email", "admin@example.test"), "Password123!");
                    successes.incrementAndGet();
                } catch (AwsException e) {
                    if ("UsernameExistsException".equals(e.getErrorCode())) {
                        usernameExistsExceptions.incrementAndGet();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            start.countDown();
            federatedTask.get(5, TimeUnit.SECONDS);
            adminTask.get(5, TimeUnit.SECONDS);
            executor.shutdown();

            assertEquals(1, successes.get(), "Exactly one creation should succeed");
            assertEquals(1, usernameExistsExceptions.get(), "Exactly one operation should receive UsernameExistsException");

            CognitoUser user = cognitoService.adminGetUser(racePool.getId(), targetUsername);
            assertNotNull(user);
            String email = user.getAttributes().get("email");
            assertTrue("federated@example.test".equals(email) || "admin@example.test".equals(email));
        }
    }

    @Test
    void completeAuthorizationStoresAwsCompatibleIdentityFields() throws Exception {
        createDefaultProvider();

        CognitoAuthorizationCode storedCode = completeAndConsumeAuthorizationCode();
        CognitoUser user = cognitoService.adminGetUser(pool.getId(), storedCode.userId());
        JsonNode identity = MAPPER.readTree(user.getAttributes().get("identities")).get(0);
        List<String> fieldNames = new ArrayList<>();
        identity.propertyNames().iterator().forEachRemaining(fieldNames::add);

        assertEquals(List.of("dateCreated", "userId", "providerName", "providerType", "issuer", "primary"),
                fieldNames);
        assertEquals("provider-subject", identity.path("userId").asString());
        assertEquals("ExampleOidc", identity.path("providerName").asString());
        assertEquals("OIDC", identity.path("providerType").asString());
        assertEquals("https://issuer.example.test", identity.path("issuer").asString());
        assertEquals("true", identity.path("primary").stringValue());
        assertTrue(Long.parseLong(identity.path("dateCreated").stringValue()) > 0L);
    }

    private IdentityProvider createDefaultProvider() {
        return createProvider(Map.of(
                "client_id", "provider-client",
                "client_secret", "provider-secret",
                "authorize_url", "https://provider.example.test/authorize",
                "token_url", endpoint("/token"),
                "attributes_url", endpoint("/userinfo")),
                Map.of("email", "email", "name", "name"));
    }

    private IdentityProvider createProvider(Map<String, String> details, Map<String, String> attributeMapping) {
        return createProvider("ExampleOidc", "OIDC", details, attributeMapping);
    }

    private IdentityProvider createProvider(String providerName, String providerType, Map<String, String> details,
                                            Map<String, String> attributeMapping) {
        return cognitoService.createIdentityProvider(pool.getId(), providerName, providerType, details,
                attributeMapping, List.of());
    }

    private CognitoAuthorizationCode completeAndConsumeAuthorizationCode() {
        String authorizationCode = federationService.completeAuthorization(beginAuthorization(), "provider-code");
        return stateStore.consumeAuthorizationCode(authorizationCode).orElseThrow();
    }

    private String beginAuthorization() {
        String redirect = federationService.beginAuthorization(
                pool.getId(), "cognito-client", "https://application.example.test/callback",
                List.of("openid"), "nonce-value", "ExampleOidc");
        return queryValue(redirect, "state");
    }

    private String putTransaction(String providerName) {
        return stateStore.putTransaction(new CognitoAuthorizationTransaction(
                pool.getId(), "cognito-client", "https://application.example.test/callback",
                List.of("openid"), "nonce-value", providerName, null, null, CLOCK.instant().plusSeconds(60)));
    }

    private String endpoint(String path) {
        return "http://127.0.0.1:" + oidcServer.getAddress().getPort() + path;
    }

    private String discovery() {
        return """
                {"issuer":"%s","authorization_endpoint":"%s","token_endpoint":"%s","userinfo_endpoint":"%s"}
                """.formatted(endpoint(""), endpoint("/authorize"), endpoint("/token"), endpoint("/userinfo"));
    }

    private CognitoFederationService googleFederation(String discovery, int status) {
        oidcServer.createContext("/.well-known/openid-configuration", exchange -> writeResponse(exchange, status, discovery));
        return new CognitoFederationService(cognitoService, stateStore,
                new CognitoOidcClient(MAPPER, endpoint("")), CLOCK);
    }

    private void handleToken(HttpExchange exchange) throws IOException {
        tokenRequest.set(new Request(exchange.getRequestMethod(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                exchange.getRequestHeaders().getFirst("Authorization")));
        writeResponse(exchange, tokenStatus, tokenResponse);
    }

    private void handleClaims(HttpExchange exchange) throws IOException {
        claimsRequest.set(new Request(exchange.getRequestMethod(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8),
                exchange.getRequestHeaders().getFirst("Authorization")));
        writeResponse(exchange, claimsStatus, claimsResponse);
    }

    private void writeResponse(HttpExchange exchange, int status, String response) throws IOException {
        byte[] body = response.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }

    private String queryValue(String uri, String name) {
        String query = URI.create(uri).getRawQuery();
        for (String pair : query.split("&")) {
            String[] parts = pair.split("=", 2);
            if (parts.length == 2 && name.equals(URLDecoder.decode(parts[0], StandardCharsets.UTF_8))) {
                return URLDecoder.decode(parts[1], StandardCharsets.UTF_8);
            }
        }
        throw new AssertionError("Query parameter " + name + " was absent from " + uri);
    }

    private String formValue(String form, String name) {
        return queryValue("https://form.example.test/?" + form, name);
    }

    private record Request(String method, String body, String authorization) {
    }
}
