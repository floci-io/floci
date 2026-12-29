package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.IamEnforcementFilter.CallerRefusal;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.amplifygen3.Gen3Auth.Verified;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Branch.Key;
import io.netty.handler.codec.http.QueryStringDecoder;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Gen3BackendControllerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SIGNED = "AWS4-HMAC-SHA256 "
            + "Credential=test/20261229/us-east-1/amplifygen3/aws4_request, SignedHeaders=host, Signature=0";

    private final Gen3Branch branch = new Gen3Branch(ACCOUNT, "us-east-1", "shop", "preview", "dev", "arn", "b1", "dev",
            0, Gen3Branch.READY, null, List.of(new Key("1", "old", Key.INACTIVE, 0, 0),
                    new Key("2", "current", Key.ACTIVE, 0, 0)), null, null, null, null);
    private final Gen3Site site = mock(Gen3Site.class);
    private final RequestContext requestContext = mock(RequestContext.class);
    private final RoutingContext routing = mock(RoutingContext.class);
    private final CurrentVertxRequest current = mock(CurrentVertxRequest.class);
    private final Gen3DataApi dataApi = mock(Gen3DataApi.class);
    private final Gen3Auth auth = mock(Gen3Auth.class);
    private final Gen3BackendHost host = mock(Gen3BackendHost.class);
    private final IamEnforcementFilter iam = mock(IamEnforcementFilter.class);
    private final Gen3BackendController backend = new Gen3BackendController(dataApi, auth,
            host, site, iam, requestContext, current, new ObjectMapper());

    @BeforeEach
    void routeToTheBranch() {
        when(current.getCurrent()).thenReturn(routing);
        when(routing.get(Gen3BackendFilter.BRANCH_KEY)).thenReturn(branch);
        when(requestContext.getAccountId()).thenReturn(ACCOUNT);
        when(site.hosted(any())).thenReturn(Optional.empty());
        when(host.url(any())).thenReturn("http://b1.test:4566");
    }

    @ParameterizedTest
    @CsvSource({"sign-in?redirect_uri=https://app.test/a, 401", "sign-in?key=old&redirect_uri=https://app.test/a, 401",
        "sign-in?key=current&redirect_uri=https://app.test/a, 200",
        "sign-up?key=current&lang=zh&redirect_uri=http://b1.test:4566/, 200",
        "sign-in?key=current&redirect_uri=https://shop.amplify.app/, 200",
        "sign-in?key=current&redirect_uri=shop://in/here, 200", "sign-in?key=current&redirect_uri=shop://out, 400",
        "sign-in?key=current&redirect_uri=notes:///open/1, 200",
        "sign-in?key=current&redirect_uri=notes:///opened, 400",
        "sign-in?key=current&redirect_uri=notes:open, 400", "sign-in?key=current&redirect_uri=other:///open, 400",
        "sign-in?key=current&redirect_uri=https://app.test.evil.test/, 400",
        "sign-in?key=current&redirect_uri=/notes, 400", "sign-in?key=current&to=*, 400", "sign-in?key=current, 400",
        "sign-in?key=current&lang=fr&redirect_uri=https://app.test/a, 400",
        "return?key=current&redirect_uri=https://evil.test/, 400",
        "other?key=current&redirect_uri=https://app.test/a, 404"})
    void theManagedPageOpensForATrustedAddressOnly(String page, int status) {
        hosts("shop.amplify.app", "preview");
        settings("{\"trustedOrigins\":[\"https://app.test\",\"shop://in\",\"notes:///open\"],"
                + "\"platform\":{\"hostedUi\":{\"enabled\":true}}}");

        Response response = ask("GET", "/auth/ui/" + page, Map.of());

        assertEquals(status, response.getStatus());
        if (status == 200 || status == 400) {
            assertEquals("DENY", response.getHeaderString("X-Frame-Options"));
        }
        verifyNoInteractions(auth);
    }

    @Test
    void theManagedPageIsOffUnlessTheSettingsTurnItOn() {
        assertEquals(404, ask("GET", "/auth/ui/sign-in?key=current&redirect_uri=http://b1.test:4566/", Map.of())
                .getStatus());
    }

    @Test
    void theNameOfTheAppCannotEndTheScriptOfTheManagedPage() {
        settings("{\"appName\":\"</script><b>\",\"platform\":{\"hostedUi\":{\"enabled\":true}}}");

        String page = ask("GET", "/auth/ui/sign-in?key=current&redirect_uri=http://b1.test:4566/",
                Map.of("Accept-Language", "fr, es-MX;q=0.8")).getEntity().toString();

        assertTrue(page.contains("\\u003c/script>\\u003cb>"));
        assertTrue(page.contains("<html lang=\"es\">"));
        assertFalse(page.contains("{nonce}"));
    }

    @Test
    void theSignInServerSendsTheUserBackFromTheManagedPage() {
        settings("{\"platform\":{\"hostedUi\":{\"enabled\":true}}}");
        hosts("shop.amplify.app", "preview");
        when(auth.answer(any(), any(), any(), any(), anyBoolean())).thenAnswer(call -> Response.ok());

        // https://shop.amplify.app/a
        ask("GET", "/auth/ui/return?key=current&to=aHR0cHM6Ly9zaG9wLmFtcGxpZnkuYXBwL2E", Map.of());

        verify(auth).answer(any(), any(), any(), eq(List.of("https://shop.amplify.app")), eq(false));
    }

    @Test
    void aSignatureActsForAnAdmin() {
        when(auth.answer(any(), any(), any(), any(), anyBoolean())).thenAnswer(call -> Response.ok());

        ask("GET", "/auth/admin/list-users", Map.of("Authorization", SIGNED));
        verify(auth).answer(any(), any(), any(), any(), eq(true));
    }

    @Test
    void aSignedRequestNeedsConnectOnTheBranch() {
        when(iam.signedCallerRefusalWithoutResourcePolicy(eq(SIGNED), eq("amplifygen3:Connect"), eq(branch.arn()),
                any(), isNull())).thenReturn(Optional.of(new CallerRefusal("arn", null, "no")))
                .thenThrow(new AwsException("UnrecognizedClientException", "unknown", 403));

        for (String path : List.of("/auth/admin/list-users", "/rest/notes")) {
            Response refused = ask("GET", path, Map.of("Authorization", SIGNED));
            assertEquals(403, refused.getStatus());
            assertTrue(refused.getEntity().toString().contains("\"code\":\"FORBIDDEN\",\"message\":\"Forbidden\""));
        }
        verifyNoInteractions(auth, dataApi);
    }

    private void settings(String document) {
        when(routing.get(Gen3BackendFilter.BRANCH_KEY)).thenReturn(branch.withAuth(document, Map.of()));
    }

    @Test
    void aRequestNeedsAKeyOfTheBranch() {
        refused("No apikey was sent.", Map.of());
        refused("The apikey is not a valid key for this backend.", Map.of("apikey", "old"));
        refused("The bearer token is not valid for this backend.",
                Map.of("apikey", "current", "Authorization", "Basic current"));
        assertEquals(404, ask("GET", "/authors", Map.of("apikey", "current")).getStatus());
    }

    @Test
    void theTokenOfAUserSaysWhoAsksTheDataApi() throws IOException, SQLException {
        JsonNode claims = new ObjectMapper().readTree("{\"sub\":\"u1\"}");
        when(auth.verify(any(), eq("good"))).thenReturn(new Verified(claims, false));
        when(auth.verify(any(), eq("bad"))).thenReturn(Verified.INVALID);
        when(auth.verify(any(), eq("ended"))).thenReturn(new Verified(null, true));
        when(auth.verify(any(), eq("later"))).thenThrow(new SQLException("no Docker"));
        when(dataApi.answer(any(), any(), any(), any())).thenAnswer(call -> Response.ok());

        assertEquals(200, ask("GET", "/rest/notes", bearer("good")).getStatus());
        verify(dataApi).answer(any(), any(), any(), same(claims));
        refused("The bearer token is not valid for this backend.", bearer("bad"));
        refused("invalid credential", bearer("ended"));
        assertEquals(503, ask("GET", "/rest/notes", bearer("later")).getStatus());

        ask("GET", "/rest/notes", Map.of("Authorization", SIGNED));
        verify(dataApi).answer(any(), any(), any(), same(Gen3DataApi.SERVICE));
    }

    @Test
    void theSignInLearnsWhichOriginsAreSitesOfTheEnvironment() {
        hosts("shop.amplify.app", "preview");
        hosts("prod.amplify.app", "production");
        when(auth.answer(any(), any(), any(), any(), anyBoolean())).thenAnswer(call -> Response.ok());

        ask("POST", "/auth/sign-in/email", Map.of("apikey", "current", "Origin", "https://prod.amplify.app"),
                "{\"callbackURL\":\"https://shop.amplify.app/in?a=b\",\"redirectTo\":\"/here\"}");
        verify(auth).answer(any(), any(), any(), eq(List.of("https://shop.amplify.app")), eq(false));

        ask("POST", "/auth/sign-out", Map.of("apikey", "current", "Origin", "https://example.com"), "no JSON");
        verify(auth).answer(any(), any(), any(), eq(List.of()), eq(false));
    }

    @ParameterizedTest
    @CsvSource({"GET, /auth/verify-email?token=t, 200", "GET, /auth/magic-link/verify?token=t, 200",
        "GET, /auth/reset-password/t?callbackURL=u, 200", "GET, /auth/delete-user/callback?token=t, 200",
        "GET, /auth/callback/google?code=c, 200", "POST, /auth/callback/apple, 200", "POST, /auth/opened, 401",
        "POST, /auth/reset-password/t, 401", "GET, /auth/get-session, 401"})
    void whatABrowserIsSentToNeedsNoKey(String method, String uri, int status) {
        when(auth.answer(any(), any(), any(), any(), anyBoolean())).thenAnswer(call -> Response.ok());

        assertEquals(status, ask(method, uri, Map.of()).getStatus());
    }

    @Test
    void theContainerKnowsTheSameLinks() throws IOException {
        String script = Files.readString(Path.of("src/main/resources/amplifygen3/auth-server.mjs"));

        assertTrue(script.replace("\\/", "/").contains("^/auth/(" + Gen3BackendController.EMAIL_LINKS + ")$"));
    }

    @Test
    void theMethodsNeedNoContainer() {
        Response methods = ask("GET", "/auth/methods", Map.of("apikey", "current"));

        assertTrue(methods.getEntity().toString().startsWith("{\"emailAndPassword\":{\"enabled\":true"));
        verifyNoInteractions(auth);
    }

    @Test
    void aBodyForTheSignInIsSmaller() {
        String large = "a".repeat(1024 * 1024 + 1);
        assertEquals(413, ask("POST", "/auth/sign-in/email", Map.of("apikey", "current"), large).getStatus());
    }

    @Test
    void aTrustedOriginMayAskFromABrowser() {
        settings("{\"trustedOrigins\":[\"http://dev.test\"]}");

        assertEquals("http://dev.test", ask("GET", "/health", Map.of("Origin", "http://dev.test"))
                .getHeaderString("Access-Control-Allow-Origin"));
        assertNull(ask("GET", "/health", Map.of("Origin", "http://other.test"))
                .getHeaderString("Access-Control-Allow-Origin"));
    }

    @Test
    void aSignatureOfTheAccountNeedsNoKey() {
        assertEquals(404, ask("GET", "/other", Map.of("Authorization", SIGNED)).getStatus());

        when(requestContext.getAccountId()).thenReturn("111111111111");
        Response refused = ask("GET", "/other", Map.of("Authorization", SIGNED));
        assertEquals(403, refused.getStatus());
        assertTrue(refused.getEntity().toString().contains("\"FORBIDDEN\""));
    }

    @Test
    void healthNeedsNoKeyAndEveryRequestAUserAgent() {
        Response health = ask("GET", "/health", Map.of());
        assertEquals("ok", health.getEntity());
        assertNotNull(health.getHeaderString("x-request-id"));

        HttpServerRequest silent = mock(HttpServerRequest.class);
        when(silent.method()).thenReturn(HttpMethod.GET);
        when(routing.request()).thenReturn(silent);
        assertEquals(403, backend.get(null).getStatus());
    }

    @Test
    void onlyTheSitesOfTheEnvironmentMayAskFromABrowser() {
        hosts("shop.amplify.app", "preview");
        hosts("prod.amplify.app", "production");
        Map<String, String> preflight = Map.of("Access-Control-Request-Method", "POST",
                "Access-Control-Request-Headers", "apikey,content-type");

        Response own = ask("OPTIONS", "/rest/notes", with(preflight, "https://shop.amplify.app"));
        assertEquals(204, own.getStatus());
        assertEquals("https://shop.amplify.app", own.getHeaderString("Access-Control-Allow-Origin"));
        assertEquals("apikey,content-type", own.getHeaderString("Access-Control-Allow-Headers"));

        for (String origin : List.of("https://prod.amplify.app", "https://example.com", "null", "a b")) {
            assertNull(ask("OPTIONS", "/rest/notes", with(preflight, origin))
                    .getHeaderString("Access-Control-Allow-Origin"), origin);
        }
        assertNotNull(ask("GET", "/health", Map.of("Origin", "http://dev.test"))
                .getHeaderString("Access-Control-Expose-Headers"));
        assertEquals("https://shop.amplify.app", ask("GET", "/health", Map.of("Origin", "https://shop.amplify.app"))
                .getHeaderString("Access-Control-Allow-Origin"));
    }

    @Test
    void theHostIsUnderTheHostnameOfFloci() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        TlsCertificateManager certificates = mock(TlsCertificateManager.class);
        Gen3BackendHost host = new Gen3BackendHost(config, certificates);
        when(config.effectiveBaseUrl()).thenReturn("https://floci.test:4566");
        when(config.hostname()).thenReturn(Optional.of("floci.test"));
        assertEquals("https://b1.amplify-backend.floci.test:4566", host.url(branch));
        assertEquals(Optional.of("b1"), Gen3BackendHost.branchIdOf("B1.amplify-backend.floci.test:4566"));
        assertEquals(Optional.empty(), Gen3BackendHost.branchIdOf("amplify-backend.localhost"));

        when(config.hostname()).thenReturn(Optional.of("127.0.0.1"));
        host.ensureCertified();
        verify(certificates).ensureHosts(List.of("*.amplify-backend.localhost.floci.io"));
    }

    private void hosts(String host, String environment) {
        Gen3Alias alias = new Gen3Alias(ACCOUNT, "us-east-1", "shop", environment, environment, "arn", host, "d1",
                Gen3Rollouts.ALL_AT_ONCE, null, 0, 0, null);
        when(site.hosted(host)).thenReturn(Optional.of(new Hosted(alias, null, null)));
    }

    private void refused(String message, Map<String, String> headers) {
        Response response = ask("GET", "/rest/notes", headers);
        assertEquals(401, response.getStatus());
        assertEquals("{\"code\":\"invalid_credential\",\"message\":\"" + message
                + "\",\"details\":null,\"hint\":null}", response.getEntity());
    }

    private static Map<String, String> with(Map<String, String> headers, String origin) {
        return Map.of("Access-Control-Request-Method", headers.get("Access-Control-Request-Method"),
                "Access-Control-Request-Headers", headers.get("Access-Control-Request-Headers"), "Origin", origin);
    }

    private static Map<String, String> bearer(String token) {
        return Map.of("apikey", "current", "Authorization", "Bearer " + token);
    }

    private Response ask(String method, String uri, Map<String, String> headers) {
        return ask(method, uri, headers, null);
    }

    private Response ask(String method, String uri, Map<String, String> headers, String body) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.method()).thenReturn(HttpMethod.valueOf(method));
        when(request.uri()).thenReturn(uri);
        when(request.getHeader("User-Agent")).thenReturn("test");
        Map<String, List<String>> query = new QueryStringDecoder(uri).parameters();
        when(request.getParam(anyString())).thenAnswer(call -> query.getOrDefault(call.<String>getArgument(0),
                List.of()).stream().findFirst().orElse(null));
        headers.forEach((name, value) -> when(request.getHeader(name)).thenReturn(value));
        when(request.headers()).thenReturn(MultiMap.caseInsensitiveMultiMap().addAll(headers));
        when(request.scheme()).thenReturn("http");
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(80, "127.0.0.1"));
        when(request.authority()).thenReturn(HostAndPort.create("b1.amplify-backend.floci.test", 80));
        when(routing.request()).thenReturn(request);
        if (body == null) {
            return backend.get(null);
        }
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        when(request.getHeader("Content-Length")).thenReturn(String.valueOf(bytes.length));
        return backend.post(new ByteArrayInputStream(bytes));
    }
}
