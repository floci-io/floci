package io.floci.aws.services.aps;

import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

class ApsWorkspaceReceiptTest {

    private static final String ACCOUNT = "741648800003";
    private static final String REGION = "eu-central-1";
    private static final ApsEndpointFormatter ENDPOINTS = new ApsEndpointFormatter(false, null, null);
    private static final TlsCertificateManager CERTIFICATES = mock(TlsCertificateManager.class);
    private final AccountAwareStorageBackend<PrometheusWorkspace> workspaces =
            spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
    private final StorageFactory factory = mock(StorageFactory.class);
    private final RegionResolver resolver = new RegionResolver(REGION, ACCOUNT);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final HttpHeaders headers = mock(HttpHeaders.class);
    private final UriInfo uriInfo = mock(UriInfo.class);

    private ApsService service() {
        return new ApsService(factory, resolver, ENDPOINTS, CERTIFICATES, mock(CortexAdminClient.class),
                () -> "http://floci.test:4566");
    }

    @BeforeEach
    void setUp() {
        when(factory.<PrometheusWorkspace>create(eq("aps"), eq("aps-workspaces.json"), any())).thenReturn(workspaces);
    }

    @Test
    void tokenReceiptSurvivesJsonRoundTripAndServiceRecreation() throws Exception {
        String token = "receipt-reload";
        Map<String, Object> request = Map.of("alias", "receipt", "clientToken", token, "tags", Map.of("team", "one"));
        ApsController first = new ApsController(service(), resolver, mapper, mock(ApsWorkspaceKeys.class));
        JsonNode initial = (JsonNode) first.createWorkspace(headers, uriInfo, request).getEntity();
        String receiptKey = ":CreateWorkspace::" + REGION + "::" + token;
        PrometheusWorkspace receipt = workspaces.get(receiptKey).orElse(null);
        assertNotNull(receipt, "the receipt belongs in StorageFactory storage, not a service-local cache");
        workspaces.put(receiptKey, mapper.readValue(mapper.writeValueAsBytes(receipt), PrometheusWorkspace.class));
        ApsController recreated = new ApsController(service(), resolver, mapper, mock(ApsWorkspaceKeys.class));
        JsonNode replay = (JsonNode) recreated.createWorkspace(headers, uriInfo, request).getEntity();
        assertEquals(initial, replay);
        assertEquals(1, workspaces.scan(key -> key.startsWith(REGION + "::")).size());
    }

    @Test
    void concurrentChangesAtPublicationCannotAlterTheReceiptOrFirstResponse() {
        doAnswer(call -> {
            call.callRealMethod();
            Map<String, PrometheusWorkspace> entries = call.getArgument(0);
            PrometheusWorkspace published = entries.entrySet().stream()
                    .filter(entry -> entry.getKey().startsWith(REGION + "::"))
                    .map(Map.Entry::getValue).findFirst().orElseThrow();
            published.setAlias("updated");
            published.getTags().put("team", "two");
            return null;
        }).when(workspaces).putAllAtomically(any());
        Map<String, Object> request = Map.of("alias", "original", "clientToken", "publication", "tags", Map.of("team", "one"));
        ApsController controller = new ApsController(service(), resolver, mapper, mock(ApsWorkspaceKeys.class));
        JsonNode initial = (JsonNode) controller.createWorkspace(headers, uriInfo, request).getEntity();
        PrometheusWorkspace receipt = workspaces.get(":CreateWorkspace::" + REGION + "::publication").orElseThrow();
        assertEquals("original", receipt.getAlias());
        assertEquals("one", initial.path("tags").path("team").asString());
        assertEquals("updated", workspaces.scan(key -> key.startsWith(REGION + "::")).getFirst().getAlias());
        JsonNode replay = (JsonNode) controller.createWorkspace(headers, uriInfo, request).getEntity();
        assertEquals(initial, replay);
    }

    @Test
    void aWorkspaceThatCannotBeStoredHasWhatItsCreateMadeUndone() {
        doThrow(new IllegalStateException("store refused")).when(workspaces).putAllAtomically(any());
        AtomicInteger undone = new AtomicInteger();
        ApsService service = service();

        IllegalStateException failed = assertThrows(IllegalStateException.class, () -> service.createWorkspace(REGION,
                "unstored", Map.of(), null, "unstored", () -> undone::incrementAndGet));

        assertEquals("store refused", failed.getMessage());
        assertEquals(1, undone.get());
        assertTrue(workspaces.scan(key -> true).isEmpty());
    }
}
