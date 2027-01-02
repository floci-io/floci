package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.model.ApiGatewayResource;
import io.floci.aws.services.apigateway.model.RestApi;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2OpenApiImporter;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiGatewayRootResourceLookupTest {

    private static final String REGION = "us-east-1";

    private AccountAwareStorageBackend<RestApi> apiStore;
    private AccountAwareStorageBackend<ApiGatewayResource> resourceStore;
    private ApiGatewayService service;

    @BeforeEach
    void setUp() {
        apiStore = spy(AccountAwareStorageBackend.inMemory("000000000000"));
        resourceStore = spy(AccountAwareStorageBackend.inMemory("000000000000"));
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation -> {
            String fileName = invocation.getArgument(1);
            return switch (fileName) {
                case "apigateway-apis.json" -> apiStore;
                case "apigateway-resources.json" -> resourceStore;
                default -> AccountAwareStorageBackend.inMemory("000000000000");
            };
        });
        service = new ApiGatewayService(storageFactory, mock(EmulatorConfig.class),
                mock(TlsCertificateManager.class), new RegionResolver(REGION, "000000000000"));
    }

    @Test
    void newApisResolveTheirRootsWithoutScanningResources() {
        for (int i = 0; i < 3; i++) {
            RestApi api = service.createRestApi(REGION, Map.of("name", "api-" + i));
            assertNotNull(api.getRootResourceId());
        }
        clearInvocations(resourceStore);

        for (RestApi api : service.getRestApis(REGION)) {
            assertEquals(Optional.of(api.getRootResourceId()),
                    service.findRootResourceId(REGION, api.getId()));
        }

        verify(resourceStore, never()).scan(any());
    }

    @Test
    void persistedApisWithoutRootIdsFallBackToTheResourceStore() {
        RestApi api = service.createRestApi(REGION, Map.of("name", "legacy-api"));
        String rootResourceId = api.getRootResourceId();
        api.setRootResourceId(null);
        clearInvocations(resourceStore);

        assertEquals(Optional.of(rootResourceId), service.findRootResourceId(REGION, api.getId()));

        verify(resourceStore).scan(any());
    }

    @Test
    void listRenderingUsesTheRootIdAlreadyCarriedByTheApi() throws Exception {
        RestApi api = new RestApi();
        api.setId("api-id");
        api.setName("direct-root-read");
        api.setRootResourceId("root-id");

        ApiGatewayService mockedService = mock(ApiGatewayService.class);
        when(mockedService.getRestApiPage(REGION, null, null))
                .thenReturn(new PaginatedResult<>(List.of(api), null));
        RegionResolver regionResolver = mock(RegionResolver.class);
        HttpHeaders headers = mock(HttpHeaders.class);
        when(regionResolver.resolveRegion(headers)).thenReturn(REGION);
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        ApiGatewayController controller = new ApiGatewayController(mockedService,
                mock(ApiGatewayV2Service.class), mock(ApiGatewayV2OpenApiImporter.class),
                regionResolver, objectMapper, null, null);

        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        Response response = controller.getRestApis(headers, uriInfo, null, null);
        JsonNode body = objectMapper.readTree((String) response.getEntity());

        assertEquals("root-id", body.path("item").get(0).path("rootResourceId").asString());
        verify(mockedService, never()).findRootResourceId(anyString(), anyString());
    }
}
