package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.model.Integration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ApiGatewayIntegrationPatchServiceTest {
    private static final String REGION = "us-east-1";
    private ApiGatewayService service;

    @BeforeEach
    void setup() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        service = new ApiGatewayService(factory, mock(EmulatorConfig.class), mock(TlsCertificateManager.class),
                new RegionResolver(REGION, "000000000000"));
    }

    @Test
    void aStoredMappingWithoutASourceCanStillBeRemoved() {
        String apiId = service.createRestApi(REGION, Map.of("name", "legacy-mapping")).getId();
        String rootId = service.getResources(REGION, apiId).get(0).getId();
        service.putMethod(REGION, apiId, rootId, "GET", Map.of("authorizationType", "NONE"));
        service.putIntegration(REGION, apiId, rootId, "GET", Map.of("type", "MOCK"));
        // State stored before mapping sources were checked can hold a mapping without a source.
        Map<String, String> legacy = new HashMap<>();
        legacy.put("integration.request.header.x", null);
        service.getIntegration(REGION, apiId, rootId, "GET").setRequestParameters(legacy);

        Integration updated = service.updateIntegration(REGION, apiId, rootId, "GET",
                List.of(Map.of("op", "remove", "path", "/requestParameters/integration.request.header.x")));

        assertEquals(Map.of(), updated.getRequestParameters());
        assertEquals(Map.of(), service.getIntegration(REGION, apiId, rootId, "GET").getRequestParameters());
    }

    /**
     * Every writer of a method's integration, its integration responses, and DeleteMethod share the
     * service monitor, so a whole write and a patch of the same method cannot undo each other.
     */
    @Test
    void everyIntegrationWriterTakesTheServiceMonitor() throws NoSuchMethodException {
        for (Method writer : List.of(
                ApiGatewayService.class.getMethod("deleteMethod",
                        String.class, String.class, String.class, String.class),
                ApiGatewayService.class.getMethod("putIntegration",
                        String.class, String.class, String.class, String.class, Map.class),
                ApiGatewayService.class.getMethod("updateIntegration",
                        String.class, String.class, String.class, String.class, List.class),
                ApiGatewayService.class.getMethod("deleteIntegration",
                        String.class, String.class, String.class, String.class),
                ApiGatewayService.class.getMethod("putIntegrationResponse",
                        String.class, String.class, String.class, String.class, String.class, Map.class),
                ApiGatewayService.class.getMethod("updateIntegrationResponse",
                        String.class, String.class, String.class, String.class, String.class, List.class),
                ApiGatewayService.class.getMethod("deleteIntegrationResponse",
                        String.class, String.class, String.class, String.class, String.class))) {
            assertTrue(Modifier.isSynchronized(writer.getModifiers()), writer.getName());
        }
    }
}
