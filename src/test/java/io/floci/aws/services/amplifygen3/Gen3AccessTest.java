package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplifygen3.Gen3OidcClient.Discovery;
import io.floci.aws.services.amplifygen3.Gen3OidcClient.ProviderException;
import io.floci.aws.services.amplifygen3.Gen3SignIn.Request;
import io.floci.aws.services.amplifygen3.Gen3SignIn.Verdict;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl.Condition;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Oidc;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.identitystore.IdentityStoreService;
import io.floci.aws.services.identitystore.model.Group;
import io.floci.aws.services.identitystore.model.User;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import io.floci.aws.testing.MutableClock;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3AccessTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ISSUER = "https://login.example.com";
    private static final String INSTANCE = "arn:aws:sso:::instance/ssoins-1";
    private static final String STORE = "d-1234567890";
    private static final String HOST = "shop.amplify.app";
    private static final String TEAM = "{\"IamIdentityCenter\":{}}";
    private static final String EMAIL_RULE =
            "{\"Rule\":{\"UserClaims\":[{\"Key\":\"email\",\"Operator\":\"ENDS_WITH\",\"Value\":\"@example.com\"}]}}";

    private final MutableClock clock = new MutableClock();
    private final AmplifyGen3TestService services =
            AmplifyGen3TestService.create(ACCOUNT, REGION, mock(CloudWatchLogsService.class), clock, 0);
    private final Gen3OidcClient client = mock(Gen3OidcClient.class);
    private final SsoAdminService identityCenter = mock(SsoAdminService.class);
    private final IdentityStoreService identityStores = mock(IdentityStoreService.class);
    private final Gen3Access access = new Gen3Access(services.gen3(), services.access(), client, identityCenter,
            identityStores, new RegionResolver(REGION, ACCOUNT), clock);
    private final Gen3SignIn signIn = new Gen3SignIn(access, services.access(),
            new Gen3Aliases(services.gen3(), services.deployments(), clock), client, identityStores, MAPPER, clock);
    private final Gen3Alias alias = new Gen3Alias(ACCOUNT, REGION, "shop", "production", "production", "arn", HOST,
            "d2", "ALL_AT_ONCE", null, 0, 0, null);

    @BeforeEach
    void createTheApp() throws ProviderException {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":"
                + "{\"ExecutionRoleArn\":\"arn:aws:iam::000000000000:role/site\"}}";
        services.gen3().createApp(json("{\"AppName\":\"shop\",\"DefaultEnvironmentsConfiguration\":["
                + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}"), REGION);
        services.deployments().putAlias(alias);
        discovers(null);
        when(identityCenter.instancesWithReadableIdentityStore(ACCOUNT)).thenReturn(List.of(new SsoInstance(INSTANCE,
                STORE, "", ACCOUNT, REGION, 0L, "ACTIVE", null, false, Map.of())));
    }

    // ---------------------------------------------------- identity provider

    @Test
    void omittedSettingsOfAProviderHaveTheirDefaults() {
        Oidc oidc = put(oidc("")).oidc();

        assertEquals(ISSUER + "/authorize", oidc.authorizationEndpoint());
        assertEquals(ISSUER + "/token", oidc.tokenEndpoint());
        assertEquals(List.of("ID", "CODE_WITH_PKCE", "NO_SCOPE"),
                List.of(oidc.tokenType(), oidc.grantType(), oidc.refreshTokenStrategy()));
        assertEquals("https://x.test/a", put(oidc(",\"AuthorizationEndpoint\":\"https://x.test/a\"")).oidc()
                .authorizationEndpoint());
    }

    @Test
    void anIssuerWithoutADiscoveryDocumentIsRefused() throws ProviderException {
        when(client.discover(ISSUER)).thenThrow(new ProviderException("no"));

        assertEquals("OIDC discovery failed for issuer '" + ISSUER + "'. Ensure the issuer URL responds to "
                + ".well-known/openid-configuration within 3 seconds.", refused("ValidationException",
                () -> put(oidc(""))));
        assertEquals("No identity provider configured for app 'shop'. Call PutIdentityProviderConfig first.",
                refused("ResourceNotFoundException", () -> access.getProvider("shop", REGION)));
        refused("ValidationException", () -> put(oidc("").replace("https:", "http:")));
        verify(client, never()).discover("http://login.example.com");
    }

    @Test
    void identityCenterDoesNotReplaceAProvider() {
        Gen3IdentityProvider first = put(oidc(""));
        clock.advance(Duration.ofMinutes(1));
        Gen3IdentityProvider second = put(oidc(""));
        assertEquals(first.createdAt(), second.createdAt());
        assertNotEquals(first.id(), second.id());

        refused("ConflictException", () -> put(TEAM));
        access.deleteProvider("shop", REGION);
        access.deleteProvider("shop", REGION);

        assertEquals(INSTANCE, put(TEAM).team().instanceArn());
        assertEquals("USER_CLAIMS rules are not supported with IDC identity providers. Only ANY_AUTHENTICATED_USER is "
                + "supported.", refused("ValidationException", () -> enable("production", EMAIL_RULE)));
        refused("ValidationException", () -> access.rotateSecret("shop", json("{\"ClientSecret\":\"s\"}"), REGION));
    }

    @Test
    void identityCenterNeedsAnInstanceAndAGroupThatExist() {
        when(identityStores.findGroup(STORE, "g1")).thenReturn(Optional.of(mock(Group.class)));
        refused("ValidationException", () -> put("{\"IamIdentityCenter\":{\"InstanceArn\":\"" + INSTANCE + "2\"}}"));
        refused("ValidationException", () -> put("{\"IamIdentityCenter\":{\"GroupId\":\"g2\"}}"));
        assertEquals("g1", put("{\"IamIdentityCenter\":{\"GroupId\":\"g1\"}}").team().groupId());

        access.deleteProvider("shop", REGION);
        when(identityCenter.instancesWithReadableIdentityStore(ACCOUNT)).thenReturn(List.of());
        refused("ValidationException", () -> put(TEAM));
    }

    // ------------------------------------------------------- access control

    @Test
    void accessControlNeedsAProviderAndKeepsIt() {
        refused("ResourceNotFoundException", () -> enable("production", "{}"));
        put(oidc(""));
        enable("production", "{}");
        assertEquals("ALL_DEPLOYMENTS", access.get("shop", "production", REGION).scope());
        assertNull(access.get("shop", "production", REGION).conditions());

        refused("ConflictException", () -> enable("production", "{}"));
        refused("ConflictException", () -> access.deleteProvider("shop", REGION));
        assertEquals("Access control is not enabled on environment 'preview' in app 'shop'.",
                refused("ResourceNotFoundException", () -> access.update("shop", "preview", json("{}"), REGION)));
        assertEquals("Environment with name 'absent' not found in app 'shop'",
                refused("ResourceNotFoundException", () -> access.disable("shop", "absent", REGION)));

        access.disable("shop", "production", REGION);
        access.disable("shop", "production", REGION);
        access.deleteProvider("shop", REGION);
        assertTrue(access.list("shop", null, null, REGION).items().isEmpty());
    }

    @Test
    void anUpdateKeepsWhatItLeavesOut() {
        put(oidc(""));
        enable("production", "{\"Rule\":{\"UserClaims\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}}");
        List<Condition> conditions = List.of(new Condition("team", "EQUALS", "blue"));

        assertFalse(access.update("shop", "production", json("{\"Scope\":\"NON_ACTIVE_DEPLOYMENTS\"}"), REGION));
        assertEquals(conditions, access.get("shop", "production", REGION).conditions());
        assertTrue(access.update("shop", "production", json("{\"Rule\":{\"AnyAuthenticatedUser\":{}}}"), REGION));
        assertNull(access.get("shop", "production", REGION).conditions());
        assertEquals("NON_ACTIVE_DEPLOYMENTS", access.get("shop", "production", REGION).scope());
    }

    @Test
    void aStandardClaimHasToBeOneTheProviderLists() throws ProviderException {
        discovers(List.of("sub"));
        put(oidc(""));

        refused("ValidationException", () -> enable("production", EMAIL_RULE));
        enable("production", EMAIL_RULE.replace("\"email\"", "\"custom\""));
    }

    @Test
    void accessControlGoesWithItsAppAndEnvironment() {
        put(oidc(""));
        services.gen3().createEnvironment("shop", json("{\"EnvironmentName\":\"qa\",\"EnvironmentRoleArn\":"
                + "\"arn:aws:iam::000000000000:role/site\"}"), REGION);
        enable("qa", "{}");
        enable("production", "{}");

        services.gen3().deleteEnvironment("shop", "qa", REGION);
        assertEquals(1, access.list("shop", null, null, REGION).items().size());
        services.gen3().deleteApp("shop", REGION);

        assertTrue(services.access().provider(REGION, "shop").isEmpty());
        assertTrue(services.access().controls(REGION, "shop").isEmpty());
    }

    // ----------------------------------------------------------- the sign-in

    @Test
    void visitorSignsInWithTheProvider() throws ProviderException {
        put(oidc(",\"AuthorizeRequestParams\":{\"prompt\":\"login\",\"state\":\"mine\"}"));
        enable("production", EMAIL_RULE);

        Response refused = visit(null, null);
        Map<String, String> query = query(refused);
        assertEquals(302, refused.getStatus());
        assertTrue(refused.getLocation().toString().startsWith(ISSUER + "/authorize?"));
        assertEquals("https://auth.amplify.app/callback", query.get("redirect_uri"));
        assertEquals(List.of("code", "client", "openid", "login", "S256"), List.of(query.get("response_type"),
                query.get("client_id"), query.get("scope"), query.get("prompt"), query.get("code_challenge_method")));
        assertNotEquals("mine", query.get("state"));

        answersWith(idToken(query.get("nonce"), "ann@example.com"), null);
        Response back = signIn.callback(query.get("state"), "c1", null);
        String visitor = cookie(refused, Gen3SignIn.VISITOR_COOKIE);
        assertEquals(400, signIn.callback(query.get("state"), "c1", null).getStatus());
        ArgumentCaptor<Map<String, String>> grant = ArgumentCaptor.captor();
        verify(client).tokens(any(), grant.capture());
        assertEquals(query.get("code_challenge"), Base64Url.encode(Digests.sha256(
                grant.getValue().get("code_verifier").getBytes(StandardCharsets.US_ASCII))));

        Response signedIn = ticket(back, visitor);
        assertEquals("http://" + HOST + "/a?b=c", signedIn.getLocation().toString());
        String session = cookie(signedIn, Gen3SignIn.SESSION_COOKIE);
        assertNull(visit(session, visitor));
        assertEquals(400, ticket(back, visitor).getStatus());

        access.update("shop", "production", json("{\"Rule\":{\"UserClaims\":[{\"Key\":\"email\",\"Value\":\"b\"}]}}"),
                REGION);
        assertEquals(403, visit(session, visitor).getStatus());
        access.update("shop", "production", json("{\"Rule\":{\"AnyAuthenticatedUser\":{}}}"), REGION);
        access.rotateSecret("shop", json("{\"ClientSecret\":\"new\"}"), REGION);
        assertNull(visit(session, visitor));
        put(oidc(""));
        assertEquals(302, visit(session, visitor).getStatus());
    }

    @Test
    void aTicketIsOfNoUseInAnotherBrowser() throws ProviderException {
        put(oidc(""));
        enable("production", "{}");
        Map<String, String> query = query(visit(null, null));
        answersWith(idToken(query.get("nonce"), "a"), null);

        Response back = signIn.callback(query.get("state"), "c1", null);

        assertEquals(400, ticket(back, "someone-else").getStatus());
        assertEquals(302, visit(null, "someone-else").getStatus());
    }

    @Test
    void aTokenThatIsNotForThisSignInIsRefused() throws ProviderException {
        put(oidc(",\"TokenValidations\":[\"client\"]"));
        enable("production", "{}");
        assertEquals(502, callbackWith(idToken("other", "a")).getStatus());
        for (String member : List.of("iss", "aud")) {
            Map<String, String> query = query(visit(null, null));
            answersWith(token(Map.of("iss", "iss".equals(member) ? "https://x.test" : ISSUER, "aud",
                    "aud".equals(member) ? List.of("x") : List.of("client"), "nonce", query.get("nonce"), "exp",
                    exp())), null);
            assertEquals(502, signIn.callback(query.get("state"), "c1", null).getStatus(), member);
        }
        assertEquals(502, callbackWith("opaque").getStatus());
        assertEquals(403, signIn.callback(query(visit(null, null)).get("state"), null, "<b>").getStatus());
    }

    @Test
    void sessionEndsWithItsTokenUnlessItCanBeRefreshed() throws ProviderException {
        put(oidc(""));
        enable("production", "{}");
        String session = signedIn("r1");
        clock.advance(Duration.ofHours(1));
        assertEquals(302, visit(session, "v").getStatus());

        put(oidc(",\"RefreshTokenStrategy\":\"OFFLINE_ACCESS_SCOPE\",\"GrantType\":\"CODE\""));
        Map<String, String> query = query(visit(null, null));
        assertEquals("openid offline_access", query.get("scope"));
        assertFalse(query.containsKey("code_challenge"));
        session = signedIn("r1");
        clock.advance(Duration.ofHours(1));
        when(client.tokens(any(), anyMap())).thenReturn(json("{\"access_token\":\"a\",\"expires_in\":60}"));
        assertNull(visit(session, "v"));
        verify(client).tokens(any(), eq(Map.of("grant_type", "refresh_token", "refresh_token", "r1")));

        clock.advance(Duration.ofMinutes(2));
        when(client.tokens(any(), anyMap())).thenThrow(new ProviderException("revoked"));
        assertEquals(302, visit(session, "v").getStatus());
    }

    @Test
    void theActiveDeploymentStaysPublicWithTheOtherScope() {
        put(oidc(""));
        enable("production", "{\"Scope\":\"NON_ACTIVE_DEPLOYMENTS\"}");
        Hosted environment = new Hosted(alias, null, null);

        assertTrue(signIn.check(environment, deployment("d2"), request(null, null)).isEmpty());
        assertTrue(signIn.check(new Hosted(null, deployment("d2"), null), deployment("d2"), request(null, null))
                .isEmpty());
        // A cookie names it, so the environment's own host serves it too.
        assertTrue(signIn.check(environment, deployment("d1"), request(null, null)).isPresent());
        assertTrue(signIn.check(environment, null, request(null, null)).isEmpty());
        access.update("shop", "production", json("{\"Scope\":\"ALL_DEPLOYMENTS\"}"), REGION);
        assertTrue(signIn.check(environment, null, request(null, null)).isPresent());
    }

    @Test
    void visitorSignsInWithIdentityCenter() {
        when(identityStores.findGroup(STORE, "g1")).thenReturn(Optional.of(mock(Group.class)));
        User user = new User("u1", STORE, MAPPER.createObjectNode(), "", "");
        when(identityStores.findUserByName(STORE, "ann")).thenReturn(Optional.of(user));
        when(identityStores.findUser(STORE, "u1")).thenReturn(Optional.of(user));
        when(identityStores.groupIdsForUser(STORE, "u1")).thenReturn(Set.of("g1"));
        put("{\"IamIdentityCenter\":{\"GroupId\":\"g1\"}}");
        enable("production", "{}");

        Response refused = visit(null, null);
        String state = query(refused).get("state");
        assertEquals("https://auth.amplify.app/identity-center?state=" + state, refused.getLocation().toString());
        assertEquals(400, signIn.team("unknown", null).getStatus());
        assertEquals(200, signIn.team(state, null).getStatus());
        assertEquals(403, signIn.team(state, "bob").getStatus());
        String visitor = cookie(refused, Gen3SignIn.VISITOR_COOKIE);
        String session = cookie(ticket(signIn.team(state, "ann"), visitor), Gen3SignIn.SESSION_COOKIE);
        assertNull(visit(session, visitor));

        when(identityStores.groupIdsForUser(STORE, "u1")).thenReturn(Set.of());
        assertEquals(403, visit(session, visitor).getStatus());
        when(identityStores.findUser(STORE, "u1")).thenReturn(Optional.empty());
        assertEquals(403, visit(session, visitor).getStatus());
        clock.advance(Duration.ofHours(8));
        assertEquals(302, visit(session, visitor).getStatus());
    }

    @Test
    void aLocalSiteSignsInAtALocalName() {
        put(oidc(""));
        enable("production", "{}");
        Request request = new Request("https", "shop.amplify.localhost.floci.io:4566", "/", null, null, null);

        Response refused = signIn.check(new Hosted(alias, null, null), null, request).orElseThrow().refusal();

        assertEquals("https://auth.amplify.localhost.floci.io:4566/callback", query(refused).get("redirect_uri"));
        // The prefix keeps the site next to this one from setting it.
        assertTrue(refused.getCookies().get("__Host-" + Gen3SignIn.VISITOR_COOKIE).isSecure());
    }

    @ParameterizedTest
    @CsvSource({"EQUALS, blue, true", "EQUALS, Blue, false", "CONTAINS, lu, true", "CONTAINS, *, false",
            "BEGINS_WITH, bl, true", "BEGINS_WITH, ue, false", "ENDS_WITH, ue, true", "ENDS_WITH, bl, false"})
    void conditionComparesTheClaim(String operator, String value, boolean matches) {
        assertEquals(matches, new Condition("team", operator, value).matches("blue"));
    }

    // --------------------------------------------------------------- helpers

    private void discovers(List<String> claims) throws ProviderException {
        when(client.discover(anyString())).thenReturn(new Discovery(ISSUER, ISSUER + "/authorize", ISSUER + "/token",
                claims, false));
    }

    private static String oidc(String more) {
        return "{\"Oidc\":{\"IssuerUrl\":\"" + ISSUER + "\",\"ClientId\":\"client\",\"ClientSecret\":\"secret\""
                + more + "}}";
    }

    private Gen3IdentityProvider put(String config) {
        return access.putProvider("shop", json("{\"IdentityProviderName\":\"own\",\"IdentityProviderConfig\":" + config
                + "}"), REGION);
    }

    private void enable(String environment, String request) {
        access.enable("shop", environment, json(request), REGION);
    }

    private static Gen3Deployment deployment(String id) {
        return new Gen3Deployment(ACCOUNT, REGION, "shop", "production", id, "arn", "up", Gen3Deployment.SOURCE_CODE,
                null, Map.of(), Map.of(), Gen3Deployment.SUCCEEDED, null, null, 0, null, null, null, null, null,
                null, null);
    }

    private static Request request(String session, String visitor) {
        return new Request("http", HOST, "/a", "b=c", session, visitor);
    }

    /** The refusal of a visitor of production, or null when they are let in. */
    private Response visit(String session, String visitor) {
        Optional<Verdict> verdict = signIn.check(new Hosted(alias, null, null), deployment("d2"),
                request(session, visitor));
        return verdict.orElseThrow().refusal();
    }

    private Response ticket(Response back, String visitor) {
        URI location = back.getLocation();
        assertEquals("http://" + HOST + Gen3SignIn.TICKET_PATH, location.toString().replaceFirst("\\?.*", ""));
        return signIn.check(new Hosted(alias, null, null), deployment("d2"), new Request("http", HOST,
                location.getRawPath(), location.getRawQuery(), null, visitor)).orElseThrow().refusal();
    }

    /** @return the session of the browser {@code v} */
    private String signedIn(String refreshToken) throws ProviderException {
        Map<String, String> query = query(visit(null, "v"));
        answersWith(idToken(query.get("nonce"), "a"), refreshToken);
        return cookie(ticket(signIn.callback(query.get("state"), "c1", null), "v"), Gen3SignIn.SESSION_COOKIE);
    }

    private Response callbackWith(String token) throws ProviderException {
        answersWith(token, null);
        return signIn.callback(query(visit(null, null)).get("state"), "c1", null);
    }

    private void answersWith(String idToken, String refreshToken) throws ProviderException {
        Map<String, String> answer = new HashMap<>(Map.of("id_token", idToken));
        if (refreshToken != null) {
            answer.put("refresh_token", refreshToken);
        }
        when(client.tokens(any(), anyMap())).thenReturn(MAPPER.valueToTree(answer));
    }

    private long exp() {
        return clock.instant().plus(Duration.ofHours(1)).getEpochSecond();
    }

    private String idToken(String nonce, String email) {
        return token(Map.of("iss", ISSUER, "aud", "client", "nonce", nonce, "email", email, "exp", exp()));
    }

    private static String token(Map<String, Object> claims) {
        return "e30." + Base64Url.encode(MAPPER.writeValueAsString(claims)) + ".sig";
    }

    private static String cookie(Response response, String name) {
        return response.getCookies().get(name).getValue();
    }

    private static Map<String, String> query(Response response) {
        Map<String, String> query = new HashMap<>();
        for (String pair : response.getLocation().getRawQuery().split("&")) {
            String[] parts = pair.split("=", 2);
            query.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return query;
    }

    private static String refused(String code, Executable call) {
        AwsException refusal = assertThrows(AwsException.class, call);
        assertEquals(code, refusal.getErrorCode());
        return refusal.getMessage();
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}
