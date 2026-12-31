package io.floci.aws.services.amplifygen3;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplifygen3.Gen3Auth.Verified;
import io.floci.aws.services.amplifygen3.Gen3Databases.AuthDatabase;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Gen3AuthTest {

    private static final String URL = "http://b1.amplify-backend.floci.test";
    private static final String TOKEN = "e30." + Base64.getUrlEncoder().withoutPadding()
            .encodeToString(("{\"iss\":\"" + URL + "\"}").getBytes(StandardCharsets.UTF_8)) + ".s";

    private final ObjectMapper mapper = new ObjectMapper();
    private final Gen3Branch branch = new Gen3Branch("000000000000", "us-east-1", "shop", "preview", "dev", "arn", "b1",
            "dev", 0, Gen3Branch.READY, null, List.of(), null, null, null, null);
    private final Gen3AuthSidecar sidecar = mock(Gen3AuthSidecar.class);
    private final Gen3Databases databases = mock(Gen3Databases.class);
    private final Gen3BackendHost host = mock(Gen3BackendHost.class);
    private final Gen3AuthProviders providers = mock(Gen3AuthProviders.class);
    private final Gen3Auth auth = new Gen3Auth(sidecar, databases, mock(Gen3BranchStore.class), host,
            new SiteServerProxy(), new Gen3AuthEmails(mock(SesService.class), mapper),
            providers, mapper);

    private record Asked(String request, Map<String, List<String>> headers, String body) {
    }

    private final List<Asked> asked = new CopyOnWriteArrayList<>();
    private volatile String instance;
    private volatile String answer = "{}";
    private HttpServer server;

    @BeforeEach
    void startTheSidecar() throws IOException, SQLException {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", this::handle);
        server.start();
        when(sidecar.ensureReady()).thenReturn("http://127.0.0.1:" + server.getAddress().getPort());
        when(sidecar.key()).thenReturn("key");
        when(host.url(any())).thenReturn(URL);
        when(databases.authDatabase(any(), any())).thenReturn(new AuthDatabase("10.0.0.2", "secret"));
    }

    @AfterEach
    void stopTheSidecar() {
        server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
        asked.add(new Asked(request, Map.copyOf(exchange.getRequestHeaders()),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8)));
        int status = 200;
        if (request.startsWith("PUT")) {
            instance = null;
        } else if (instance != null) {
            if (!instance.isEmpty()) {
                exchange.getResponseHeaders().add("x-instance", instance);
            }
            status = 503;
        }
        exchange.getResponseHeaders().add("Set-Cookie", "amplifygen3.session_token=a; Path=/");
        exchange.getResponseHeaders().add("Set-Cookie", "amplifygen3.other=; Max-Age=0");
        byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Test
    void theFirstRequestSetsTheInstanceUpOnTheDatabaseOfTheBranch() {
        assertEquals(200, ask(branch, Map.of()).getStatus());
        ask(branch, Map.of());

        assertEquals(List.of("PUT /instances/b1", "GET /instances/b1/auth/get-session?a=b",
                "GET /instances/b1/auth/get-session?a=b"), requests());
        JsonNode sent = mapper.readTree(asked.getFirst().body());
        assertEquals("10.0.0.2", sent.at("/database/host").stringValue());
        assertEquals("auth_server", sent.at("/database/user").stringValue());
        assertEquals("secret", sent.path("secret").stringValue());
        assertEquals(URL, sent.path("baseURL").stringValue());
        assertTrue(sent.at("/options/emailAndPassword/enabled").booleanValue());
    }

    @Test
    void eachRequestCarriesTheKeyOfTheSidecarAndNoneOfTheCaller() {
        ask(branch, Map.of("X-Floci-Key", "guess"));

        assertEquals(2, asked.size());
        for (Asked request : asked) {
            assertEquals(List.of("key"), request.headers().get("X-floci-key"));
        }
    }

    @Test
    void oneThatLostItsDatabaseIsSetUpAndAskedAgain() {
        ask(branch, Map.of());
        instance = "no-database";

        assertEquals(200, ask(branch, Map.of()).getStatus());
        assertEquals(List.of("GET /instances/b1/auth/get-session?a=b", "PUT /instances/b1",
                "GET /instances/b1/auth/get-session?a=b"), requests().subList(2, 5));
    }

    @Test
    void newSettingsSetTheInstanceUpAgain() {
        ask(branch, Map.of());
        ask(branch.withAuth("{\"appName\":\"Shop\"}", Map.of()), Map.of());

        assertEquals("PUT /instances/b1", requests().get(2));
        assertEquals("Shop", mapper.readTree(asked.get(2).body()).at("/options/appName").stringValue());

        ask(branch.withAuth("{\"appName\":\"Shop\"}", Map.of("SECRET", "new")), Map.of());
        assertEquals("PUT /instances/b1", requests().get(4));
    }

    @Test
    void aUserPoolMadeAfterwardsSetsTheInstanceUpAgain() {
        ask(branch, Map.of());
        when(providers.haveOwnPool(any())).thenReturn(true);
        ask(branch, Map.of());

        assertEquals(2, requests().stream().filter(request -> request.startsWith("PUT")).count());
    }

    @Test
    void aBrowserAppOnAnotherSiteKeepsTheCookiesItself() {
        Response response = ask(branch, Map.of("X-AmplifyGen3-Session", "a=b; c=d", "Cookie", "e=f", "apikey", "k",
                "x-trusted-origins", "[\"https://evil.test\"]"));

        assertEquals(List.of("a=b; c=d"), header("Cookie"));
        assertNull(header("Apikey"));
        assertEquals(List.of("[\"https://shop.amplify.app\"]"), header("X-trusted-origins"));
        assertNull(response.getHeaderString("Set-Cookie"));
        assertEquals("[\"amplifygen3.session_token=a; Path=/\",\"amplifygen3.other=; Max-Age=0\"]",
                response.getHeaderString(Gen3Auth.SET_SESSION));
    }

    @Test
    void anyOtherClientGetsCookies() {
        Response response = ask(branch, Map.of("Cookie", "e=f"));

        assertEquals(List.of("e=f"), header("Cookie"));
        assertEquals(2, response.getHeaders().get("Set-Cookie").size());
        assertNull(response.getHeaderString(Gen3Auth.SET_SESSION));
    }

    @Test
    void aTokenIsCheckedByTheInstance() throws IOException, SQLException {
        answer = "{\"claims\":{\"sub\":\"u1\"}}";
        assertEquals("u1", auth.verify(branch, TOKEN).claims().path("sub").stringValue());
        answer = "{\"refused\":\"ended\"}";
        assertEquals(new Verified(null, true), auth.verify(branch, TOKEN));
        answer = "{\"refused\":\"invalid\"}";
        assertEquals(Verified.INVALID, auth.verify(branch, TOKEN));
    }

    @Test
    void aFaultIsNotAWrongToken() throws SQLException {
        ask(branch, Map.of());
        instance = "";
        answer = "{\"message\":\"no\"}";

        assertThrows(IOException.class, () -> auth.verify(branch, TOKEN));
    }

    @Test
    void theSidecarIsLookedForOnlyWhenItIsNotWhereItWas() {
        ask(branch, Map.of());
        ask(branch, Map.of());
        verify(sidecar, times(1)).ensureReady();

        String moved = sidecar.ensureReady();
        server.stop(0);
        assertEquals(503, ask(branch, Map.of()).getStatus());
        assertTrue(moved.startsWith("http://"));
        verify(sidecar, times(3)).ensureReady();
    }

    @Test
    void aSidecarBehindTlsIsNotAskedInPlainText() {
        when(sidecar.ensureReady()).thenReturn("https://127.0.0.1:" + server.getAddress().getPort());

        assertEquals(503, ask(branch, Map.of()).getStatus());
        assertTrue(asked.isEmpty());
    }

    @Test
    void whatIsNoTokenOfTheBackendStartsNothing() throws IOException, SQLException {
        for (String token : List.of("current", "a.b.c", "e30.e30.s")) {
            assertEquals(Verified.INVALID, auth.verify(branch, token), token);
        }
        verifyNoInteractions(sidecar, databases);
    }

    @Test
    void aLanguageTheBackendDoesNotSupportIsRefused() {
        Response refused = ask(branch, Map.of("X-AmplifyGen3-Locale", "xx"));

        assertEquals(400, refused.getStatus());
        assertTrue(refused.getEntity().toString().contains("UNSUPPORTED_LOCALE"));
        verifyNoInteractions(sidecar);
    }

    @Test
    void aDatabaseThatDoesNotStartIsUnavailable() throws SQLException {
        when(databases.authDatabase(any(), any())).thenThrow(new SQLException("no Docker"));

        Response unavailable = ask(branch, Map.of());
        assertEquals(503, unavailable.getStatus());
        assertEquals("1", unavailable.getHeaderString("Retry-After"));
        assertTrue(unavailable.getEntity().toString().contains("DATABASE_UNAVAILABLE"));
    }

    @Test
    void onlyFlociSaysThatARequestWasSigned() {
        ask(branch, Map.of("X-Signed", "true"));
        assertNull(header("X-signed"));

        ask(branch, Map.of(), true);
        assertEquals(List.of("true"), header("X-signed"));
    }

    private Response ask(Gen3Branch asked, Map<String, String> headers) {
        return ask(asked, headers, false);
    }

    private Response ask(Gen3Branch asked, Map<String, String> headers, boolean signed) {
        return auth.answer(asked, new Call("GET", "b1.amplify-backend.floci.test", "/auth/get-session?a=b",
                List.copyOf(headers.entrySet()), null, -1, Duration.ofSeconds(10)), null,
                List.of("https://shop.amplify.app"), signed).build();
    }

    private List<String> header(String name) {
        return asked.getLast().headers().get(name);
    }

    private List<String> requests() {
        return asked.stream().map(Asked::request).toList();
    }
}
