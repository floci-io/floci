package io.floci.aws.services.aps;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CortexAdminClientTest {

    private static final String TENANT = "111111111111_ws-1";

    /** A request the fake Cortex received. */
    private record Received(String method, String rawPath, String tenant, String contentType, String body) {
    }

    /** An answer the fake Cortex gives. */
    private record Answer(int status, String body) {
    }

    private final CortexSidecarManager manager = mock(CortexSidecarManager.class);
    private final List<Received> received = new CopyOnWriteArrayList<>();
    private final Map<String, Answer> answers = new ConcurrentHashMap<>();
    private HttpServer fakeCortex;
    private CortexAdminClient client;
    private String url;

    @BeforeEach
    void startFakeCortex() throws IOException {
        fakeCortex = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        fakeCortex.createContext("/", this::answer);
        fakeCortex.start();
        url = "http://" + InetAddress.getLoopbackAddress().getHostAddress() + ":" + fakeCortex.getAddress().getPort();
        client = new CortexAdminClient(manager);
    }

    @AfterEach
    void stopFakeCortex() {
        if (fakeCortex != null) {
            fakeCortex.stop(0);
        }
    }

    @Test
    void aRuleGroupIsPostedToItsEncodedNamespaceAsTheTenant() {
        assertNull(client.putRuleGroup(url, TENANT, "ns a/b%", "name: g\nrules: []\n"));

        Received request = received.get(0);
        assertEquals("POST", request.method());
        assertEquals("/api/v1/rules/ns%20a%2Fb%25", request.rawPath());
        assertEquals(TENANT, request.tenant());
        assertEquals("application/yaml", request.contentType());
        assertEquals("name: g\nrules: []\n", request.body());
    }

    @Test
    void cortexsRefusalIsItsReason() {
        answers.put("POST /api/v1/rules/ns", new Answer(400, "invalid recording rule name: bad name\n"));
        answers.put("POST /api/v1/alerts", new Answer(400, "\n"));

        assertEquals("invalid recording rule name: bad name", client.putRuleGroup(url, TENANT, "ns", "name: g\n"));
        assertEquals("", client.putAlertManagerDefinition(url, TENANT, "alertmanager_config: ''\n"));
    }

    @Test
    void aCortexThatFailsIsAnInternalError() {
        answers.put("POST /api/v1/alerts", new Answer(500, "storage unavailable"));
        answers.put("DELETE /api/v1/rules/ns", new Answer(500, "storage unavailable"));

        AwsException put = assertThrows(AwsException.class,
                () -> client.putAlertManagerDefinition(url, TENANT, "alertmanager_config: ''\n"));
        assertEquals("InternalServerException", put.getErrorCode());
        assertThrows(AwsException.class, () -> client.deleteNamespace(url, TENANT, "ns"));
    }

    @Test
    void aClientErrorOtherThanCortexsRefusalIsCortexFailingNotTheRequest() {
        // An external Cortex behind an authenticating proxy, say: nothing in the rules decides it.
        answers.put("POST /api/v1/rules/ns", new Answer(401, "no credentials"));
        answers.put("POST /api/v1/alerts", new Answer(404, "404 page not found"));

        AwsException rules = assertThrows(AwsException.class,
                () -> client.putRuleGroup(url, TENANT, "ns", "name: g\n"));
        AwsException definition = assertThrows(AwsException.class,
                () -> client.putAlertManagerDefinition(url, TENANT, "alertmanager_config: ''\n"));

        assertEquals("InternalServerException", rules.getErrorCode());
        assertEquals("InternalServerException", definition.getErrorCode());
    }

    @Test
    void theGroupsHeldAreReadFromCortexsAnswerAndNoneWhenItHasNone() {
        answers.put("GET /api/v1/rules/ns", new Answer(200, """
                ns:
                    - name: first
                      rules: []
                    - name: "second group"
                      rules: []
                """));
        answers.put("GET /api/v1/rules/empty", new Answer(404, "no rule groups found\n"));

        assertEquals(List.of("first", "second group"), client.ruleGroupNames(url, TENANT, "ns"));
        assertEquals(List.of(), client.ruleGroupNames(url, TENANT, "empty"));
    }

    @Test
    void theNamespacesOfEveryTenantAreReadFromTheRulersListingAsNoTenant() {
        // Cortex v1.22's answer, as it gives it.
        answers.put("GET /ruler/rule_groups", new Answer(200, """
                222222222222_ws-b:
                    ns1:
                        - name: g1
                          rules:
                            - record: r1
                              expr: vector(1)
                111111111111_ws-a:
                    ns/slash:
                        - name: g2
                          rules:
                            - alert: A2
                              expr: vector(1)
                    ns1:
                        - name: g1
                          rules:
                            - record: r1
                              expr: vector(1)
                """));

        assertEquals(Map.of("111111111111_ws-a", Set.of("ns/slash", "ns1"), "222222222222_ws-b", Set.of("ns1")),
                client.ruleNamespaces(url));
        assertNull(received.get(0).tenant());
    }

    @Test
    void theTenantsWithAnAlertmanagerConfigurationAreReadFromItsListingAsNoTenant() {
        answers.put("GET /multitenant_alertmanager/configs", new Answer(200, """
                111111111111_ws-a:
                  template_files: {}
                  alertmanager_config: |
                    route:
                      receiver: default
                    receivers:
                    - name: default
                """));

        assertEquals(Set.of("111111111111_ws-a"), client.alertManagerTenants(url));
        assertNull(received.get(0).tenant());
    }

    @Test
    void anEmptyListingHoldsNothingAndOneLongerThanYamlsDefaultLimitIsReadWhole() {
        answers.put("GET /ruler/rule_groups", new Answer(200, "{}\n"));
        answers.put("GET /multitenant_alertmanager/configs", new Answer(200, ""));

        assertEquals(Map.of(), client.ruleNamespaces(url));
        assertEquals(Set.of(), client.alertManagerTenants(url));

        // Past the 3 MiB SnakeYAML refuses by default: every tenant's configurations, read already.
        StringBuilder big = new StringBuilder();
        for (int i = 0; big.length() <= 4 * 1024 * 1024; i++) {
            big.append(String.format("%012d_ws-%d:%n  template_files: {}%n  alertmanager_config: |%n    %s%n", i, i,
                    "x".repeat(1000)));
        }
        answers.put("GET /multitenant_alertmanager/configs", new Answer(200, big.toString()));
        assertTrue(client.alertManagerTenants(url).contains("000000000000_ws-0"));
    }

    @Test
    void aListingThatFailsOrIsNoYamlIsCortexFailing() {
        answers.put("GET /ruler/rule_groups", new Answer(500, "ruler down"));
        answers.put("GET /multitenant_alertmanager/configs", new Answer(200, "a: [b"));

        assertEquals("InternalServerException",
                assertThrows(AwsException.class, () -> client.ruleNamespaces(url)).getErrorCode());
        assertEquals("InternalServerException",
                assertThrows(AwsException.class, () -> client.alertManagerTenants(url)).getErrorCode());
    }

    @Test
    void deletingWhatCortexNoLongerHoldsIsDone() {
        answers.put("DELETE /api/v1/rules/ns/g", new Answer(404, "not found"));

        client.deleteRuleGroup(url, TENANT, "ns", "g");
        client.deleteAlertManagerDefinition(url, TENANT);

        assertEquals("/api/v1/alerts", received.get(1).rawPath());
    }

    @Test
    void deletingATenantAsksEachPartOfCortexEvenWhenOneFails() {
        answers.put("POST /multitenant_alertmanager/delete_tenant_config", new Answer(500, "failed"));

        assertFalse(client.deleteTenant(url, TENANT));

        assertEquals(List.of("/ruler/delete_tenant_config", "/multitenant_alertmanager/delete_tenant_config",
                "/purger/delete_tenant"), received.stream().map(Received::rawPath).toList());
        assertTrue(received.stream().allMatch(request -> TENANT.equals(request.tenant())));
    }

    @Test
    void deletingATenantCortexDeletesWhollyIsSaidSo() {
        assertTrue(client.deleteTenant(url, TENANT));
    }

    @Test
    void noCortexThatCanStartIsNoneReady() {
        when(manager.ready()).thenThrow(new IllegalStateException("no Docker"));

        assertEquals(Optional.empty(), client.ready());
        assertThrows(IllegalStateException.class, client::require);
    }

    private void answer(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        String rawPath = exchange.getRequestURI().getRawPath();
        received.add(new Received(exchange.getRequestMethod(), rawPath,
                exchange.getRequestHeaders().getFirst("X-Scope-OrgID"),
                exchange.getRequestHeaders().getFirst("Content-Type"), body));
        Answer answer = answers.getOrDefault(exchange.getRequestMethod() + " " + rawPath, new Answer(202, ""));
        byte[] bytes = answer.body().getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(answer.status(), bytes.length == 0 ? -1 : bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }
}
