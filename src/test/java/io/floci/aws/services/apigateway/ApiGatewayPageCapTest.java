package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The 500-item page cap, on every collection that pages through {@code pageById}. */
class ApiGatewayPageCapTest {

    private static final String REGION = "us-east-1";
    private static final int ITEMS = 501;

    /** One page of a collection that already holds {@link #ITEMS} items. */
    @FunctionalInterface
    private interface Pager {
        PaginatedResult<?> page(Integer limit, String position);
    }

    private static ApiGatewayService newService() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        return new ApiGatewayService(storageFactory, mock(EmulatorConfig.class),
                mock(TlsCertificateManager.class), new RegionResolver(REGION, "000000000000"));
    }

    private static String newApi(ApiGatewayService service) {
        return service.createRestApi(REGION, Map.of("name", "capped")).getId();
    }

    private static Pager restApis(ApiGatewayService service) {
        for (int i = 0; i < ITEMS; i++) {
            service.createRestApi(REGION, Map.of("name", "capped-" + i));
        }
        return (limit, position) -> service.getRestApiPage(REGION, limit, position);
    }

    private static Pager resources(ApiGatewayService service) {
        String apiId = newApi(service);
        String rootId = service.getResources(REGION, apiId).get(0).getId();
        for (int i = 0; service.getResources(REGION, apiId).size() < ITEMS; i++) {
            service.createResource(REGION, apiId, rootId, Map.of("pathPart", "capped-" + i));
        }
        return (limit, position) -> service.getResourcePage(REGION, apiId, limit, position);
    }

    private static Pager deployments(ApiGatewayService service) {
        String apiId = newApi(service);
        for (int i = 0; i < ITEMS; i++) {
            service.createDeployment(REGION, apiId, Map.of());
        }
        return (limit, position) -> service.getDeploymentsPage(REGION, apiId, String.valueOf(limit), position);
    }

    private static Pager authorizers(ApiGatewayService service) {
        String apiId = newApi(service);
        for (int i = 0; service.getAuthorizers(REGION, apiId).size() < ITEMS; i++) {
            service.createAuthorizer(REGION, apiId, Map.of("name", "capped-" + i, "type", "TOKEN",
                    "identitySource", "method.request.header.Authorization"));
        }
        return (limit, position) -> service.getAuthorizerPage(REGION, apiId, limit, position);
    }

    private static Pager apiKeys(ApiGatewayService service) {
        for (int i = 0; i < ITEMS; i++) {
            service.createApiKey(REGION, Map.of("name", "capped-" + i));
        }
        return (limit, position) -> service.getApiKeyPage(REGION, null, null, limit, position);
    }

    private static Pager usagePlans(ApiGatewayService service) {
        for (int i = 0; i < ITEMS; i++) {
            service.createUsagePlan(REGION, Map.of("name", "capped-" + i));
        }
        return (limit, position) -> service.getUsagePlanPage(REGION, null, limit, position);
    }

    private static Pager usagePlanKeys(ApiGatewayService service) {
        String planId = service.createUsagePlan(REGION, Map.of("name", "capped")).getId();
        for (int i = 0; i < ITEMS; i++) {
            String keyId = service.createApiKey(REGION, Map.of("name", "capped-" + i)).getId();
            service.createUsagePlanKey(REGION, planId, Map.of("keyId", keyId, "keyType", "API_KEY"));
        }
        return (limit, position) -> service.getUsagePlanKeyPage(REGION, planId, limit, position);
    }

    private static Pager requestValidators(ApiGatewayService service) {
        String apiId = newApi(service);
        for (int i = 0; service.getRequestValidators(REGION, apiId).size() < ITEMS; i++) {
            service.createRequestValidator(REGION, apiId, Map.of("name", "capped-" + i));
        }
        return (limit, position) -> service.getRequestValidatorPage(REGION, apiId, limit, position);
    }

    private static Pager models(ApiGatewayService service) {
        String apiId = newApi(service);
        for (int i = 0; service.getModels(REGION, apiId).size() < ITEMS; i++) {
            service.createModel(REGION, apiId, Map.of("name", "capped" + i));
        }
        return (limit, position) -> service.getModelPage(REGION, apiId, limit, position);
    }

    private static Pager documentationParts(ApiGatewayService service) {
        String apiId = newApi(service);
        for (int i = 0; i < ITEMS; i++) {
            service.createDocumentationPart(REGION, apiId, Map.of(
                    "location", Map.of("type", "MODEL", "name", "capped" + i), "properties", "{}"));
        }
        return (limit, position) ->
                service.getDocumentationParts(REGION, apiId, null, null, null, null, limit, position);
    }

    private static Pager basePathMappings(ApiGatewayService service) {
        String apiId = newApi(service);
        String domainName = "capped.example.com";
        service.createDomainName(REGION, Map.of("domainName", domainName, "endpointType", "REGIONAL"));
        for (int i = 0; i < ITEMS; i++) {
            service.createBasePathMapping(REGION, domainName, Map.of("basePath", "capped-" + i, "restApiId", apiId));
        }
        return (limit, position) ->
                service.getBasePathMappingsPage(REGION, domainName, String.valueOf(limit), position);
    }

    private static Pager vpcLinks(ApiGatewayService service) {
        for (int i = 0; i < ITEMS; i++) {
            service.createVpcLink(REGION, Map.of("name", "capped-" + i,
                    "targetArns", List.of("capped-target")));
        }
        return (limit, position) -> service.getVpcLinkPage(REGION, limit, position);
    }

    static Stream<Named<Function<ApiGatewayService, Pager>>> collections() {
        return Stream.of(
                Named.of("GetRestApis", ApiGatewayPageCapTest::restApis),
                Named.of("GetResources", ApiGatewayPageCapTest::resources),
                Named.of("GetDeployments", ApiGatewayPageCapTest::deployments),
                Named.of("GetAuthorizers", ApiGatewayPageCapTest::authorizers),
                Named.of("GetApiKeys", ApiGatewayPageCapTest::apiKeys),
                Named.of("GetUsagePlans", ApiGatewayPageCapTest::usagePlans),
                Named.of("GetUsagePlanKeys", ApiGatewayPageCapTest::usagePlanKeys),
                Named.of("GetRequestValidators", ApiGatewayPageCapTest::requestValidators),
                Named.of("GetModels", ApiGatewayPageCapTest::models),
                Named.of("GetDocumentationParts", ApiGatewayPageCapTest::documentationParts),
                Named.of("GetBasePathMappings", ApiGatewayPageCapTest::basePathMappings),
                Named.of("GetVpcLinks", ApiGatewayPageCapTest::vpcLinks));
    }

    @ParameterizedTest
    @MethodSource("collections")
    void aLimitAboveTheCapReturnsFiveHundredAndAUsablePosition(Function<ApiGatewayService, Pager> collection) {
        Pager pager = collection.apply(newService());

        PaginatedResult<?> first = pager.page(ITEMS, null);
        assertEquals(500, first.items().size());
        assertNotNull(first.nextToken());

        PaginatedResult<?> last = pager.page(ITEMS, first.nextToken());
        assertEquals(1, last.items().size());
        assertNull(last.nextToken());
    }

    @ParameterizedTest
    @MethodSource("collections")
    void theLargestIntegerLimitIsCappedTheSameWay(Function<ApiGatewayService, Pager> collection) {
        Pager pager = collection.apply(newService());

        PaginatedResult<?> first = pager.page(Integer.MAX_VALUE, null);
        assertEquals(500, first.items().size());
        assertNotNull(first.nextToken());
    }
}
