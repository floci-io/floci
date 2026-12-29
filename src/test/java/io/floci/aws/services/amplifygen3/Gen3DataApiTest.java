package io.floci.aws.services.amplifygen3;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.aws.services.amplify.SiteServerProxy;
import io.floci.aws.services.amplify.SiteServerProxy.Call;
import io.floci.aws.services.amplifygen3.Gen3PostgRest.Api;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class Gen3DataApiTest {

    private static final String CONFLICT = "{\"code\":\"%s\",\"message\":\"%s\",\"details\":null,\"hint\":null}";

    private final Gen3Branch branch = new Gen3Branch("000000000000", "us-east-1", "shop", "preview", "dev", "arn", "b1",
            "dev", 0, Gen3Branch.READY, null, List.of(), null, null, null, null);
    private final Gen3Databases databases = mock(Gen3Databases.class);
    private final Gen3DataApi dataApi = new Gen3DataApi(databases, mock(Gen3BranchStore.class), new SiteServerProxy(),
            new ObjectMapper());
    private final AtomicReference<Headers> asked = new AtomicReference<>();
    private volatile int status = 200;
    private volatile String answer = "[]";
    private HttpServer postgRest;
    private Api api;

    @BeforeEach
    void startPostgRest() throws IOException, SQLException {
        postgRest = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        postgRest.createContext("/", exchange -> {
            asked.set(exchange.getRequestHeaders());
            exchange.getResponseHeaders().add("Proxy-Status", "PostgREST; error=23505");
            byte[] bytes = answer.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        postgRest.start();
        api = new Api(new EndpointInfo("127.0.0.1", postgRest.getAddress().getPort()), "service");
        when(databases.api(any(), any())).thenReturn(api);
    }

    @AfterEach
    void stopPostgRest() {
        postgRest.stop(0);
    }

    @Test
    void postgRestSeesNeitherTheKeyNorTheRange() {
        Map<String, String> headers = Map.of("apikey", "k", "Range", "0-1", "Origin", "http://a", "Accept", "a/b");

        assertEquals(200, ask(headers, false).getStatus());
        for (String kept : List.of("apikey", "Range", "Origin", "Authorization")) {
            assertNull(asked.get().getFirst(kept), kept);
        }
        assertEquals("a/b", asked.get().getFirst("Accept"));

        ask(Map.of("Authorization", "AWS4-HMAC-SHA256 signed"), true);
        assertEquals("{\"role\":\"service_role\"}", claimsSent());

        dataApi.answer(branch, call(Map.of()), null, new ObjectMapper().readTree("{\"role\":\"authenticated\"}"))
                .build();
        assertEquals("{\"role\":\"authenticated\"}", claimsSent());
    }

    @ParameterizedTest
    @CsvSource({"23505, duplicate key", "23503, no such key", "23P01, overlaps",
            "42501, new row violates row-level security policy for table \"\"notes\"\""})
    void aConflictNamesItsCauseToTheServiceRoleOnly(String code, String message) {
        status = 409;
        answer = CONFLICT.formatted(code, message.replace("\"", "'"));

        Response refused = ask(Map.of(), false);
        assertEquals(409, refused.getStatus());
        assertTrue(refused.getEntity().toString().contains("\"WRITE_CONFLICT\""));
        assertFalse(refused.getEntity().toString().contains(code));
        assertNull(refused.getHeaderString("Proxy-Status"));

        assertEquals(answer, text(ask(Map.of(), true)));
    }

    @Test
    void aMissingGrantAndADeadlockAreTold() {
        status = 401;
        answer = CONFLICT.formatted("42501", "permission denied for table notes");
        Response denied = ask(Map.of(), false);
        assertEquals(401, denied.getStatus());
        assertEquals(answer, text(denied));

        status = 500;
        answer = CONFLICT.formatted("40P01", "deadlock detected");
        Response deadlock = ask(Map.of(), false);
        assertEquals(503, deadlock.getStatus());
        assertEquals("1", deadlock.getHeaderString("Retry-After"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"count=planned", "return=minimal, count=estimated"})
    void onlyAnExactCountIsMade(String prefer) {
        Response refused = ask(Map.of("Prefer", prefer), false);

        assertEquals(400, refused.getStatus());
        assertTrue(refused.getEntity().toString().contains("COUNT_NOT_SUPPORTED"));
        verifyNoInteractions(databases);
    }

    @Test
    void aPreferenceIsAscii() {
        assertTrue(ask(Map.of("Prefer", "return=\u00e9"), false).getEntity().toString().contains("PREFER_NOT_ASCII"));
    }

    @Test
    void oneThatStoppedIsAskedAgainOnceItRuns() throws IOException, SQLException {
        Api stopped = new Api(new EndpointInfo("127.0.0.1", 1), "gone");
        when(databases.api(any(), any())).thenReturn(stopped);
        when(databases.revived(any(), eq(stopped), any())).thenReturn(api);

        assertEquals(200, ask(Map.of(), false).getStatus());
    }

    @Test
    void aDatabaseThatDoesNotStartIsUnavailable() throws IOException, SQLException {
        when(databases.api(any(), any())).thenThrow(new SQLException("no Docker"));

        Response unavailable = ask(Map.of(), false);
        assertEquals(503, unavailable.getStatus());
        assertTrue(unavailable.getEntity().toString().contains("DB_UNAVAILABLE"));
    }

    private Response ask(Map<String, String> headers, boolean service) {
        return dataApi.answer(branch, call(headers), null, service ? Gen3DataApi.SERVICE : null).build();
    }

    private static Call call(Map<String, String> headers) {
        return new Call("GET", "b1.amplify-backend.localhost", "/notes", List.copyOf(headers.entrySet()), null, -1,
                Duration.ofSeconds(10));
    }

    private String claimsSent() {
        String token = asked.get().getFirst("Authorization").substring("Bearer ".length());
        return new String(Base64.getUrlDecoder().decode(token.split("\\.")[1]), StandardCharsets.UTF_8);
    }

    private static String text(Response response) {
        return new String((byte[]) response.getEntity(), StandardCharsets.UTF_8);
    }
}
