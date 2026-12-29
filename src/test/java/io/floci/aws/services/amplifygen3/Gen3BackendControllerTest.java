package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.amplifygen3.Gen3Site.Hosted;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Branch.Key;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Gen3BackendControllerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SIGNED = "AWS4-HMAC-SHA256 "
            + "Credential=test/20261229/us-east-1/amplifygen3/aws4_request, SignedHeaders=host, Signature=0";

    private final Gen3Branch branch = new Gen3Branch(ACCOUNT, "us-east-1", "shop", "preview", "dev", "arn", "b1", "dev",
            0, Gen3Branch.READY, null, List.of(new Key("1", "old", Key.INACTIVE, 0, 0),
                    new Key("2", "current", Key.ACTIVE, 0, 0)));
    private final Gen3Site site = mock(Gen3Site.class);
    private final RequestContext requestContext = mock(RequestContext.class);
    private final RoutingContext routing = mock(RoutingContext.class);
    private final CurrentVertxRequest current = mock(CurrentVertxRequest.class);
    private final Gen3BackendController backend = new Gen3BackendController(mock(Gen3DataApi.class), site,
            requestContext, current);

    @BeforeEach
    void routeToTheBranch() {
        when(current.getCurrent()).thenReturn(routing);
        when(routing.get(Gen3BackendFilter.BRANCH_KEY)).thenReturn(branch);
        when(requestContext.getAccountId()).thenReturn(ACCOUNT);
        when(site.hosted(any())).thenReturn(Optional.empty());
    }

    @Test
    void aRequestNeedsAKeyOfTheBranch() {
        refused("No apikey was sent.", Map.of());
        refused("The apikey is not a valid key for this backend.", Map.of("apikey", "old"));
        refused("The bearer token is not valid for this backend.",
                Map.of("apikey", "current", "Authorization", "Bearer current"));
        assertEquals(404, ask("GET", "/auth", Map.of("apikey", "current")).getStatus());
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

    private Response ask(String method, String uri, Map<String, String> headers) {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.method()).thenReturn(HttpMethod.valueOf(method));
        when(request.uri()).thenReturn(uri);
        when(request.getHeader("User-Agent")).thenReturn("test");
        headers.forEach((name, value) -> when(request.getHeader(name)).thenReturn(value));
        when(routing.request()).thenReturn(request);
        return backend.get(null);
    }
}
