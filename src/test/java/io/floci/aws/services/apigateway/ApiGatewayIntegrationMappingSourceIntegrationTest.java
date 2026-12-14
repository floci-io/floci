package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.GetIntegrationResponse;
import software.amazon.awssdk.services.apigateway.model.GetMethodResponse;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;
import software.amazon.awssdk.services.apigateway.model.PutMode;
import software.amazon.awssdk.services.apigateway.model.PutRestApiResponse;
import software.amazon.awssdk.services.apigateway.model.Resource;
import software.amazon.awssdk.services.apigateway.model.UpdateIntegrationResponse;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An integration maps only method request parameters its method declares, and keys its cache only
 * on them or on the integration request parameters it maps. PutIntegration, an import and an
 * UpdateIntegration patch refuse an undeclared source, compared with its case, and an unparseable
 * one, with the messages measured against real AWS; the body, context and stage variables and a
 * static value need no declaration. An imported method may map what the import declares on it: its
 * path's variables and the path's own parameters. An import ignores an integration of an unknown
 * type, with its warning, whatever it maps.
 */
@QuarkusTest
class ApiGatewayIntegrationMappingSourceIntegrationTest {

    private static final String MAPPING_ERROR =
            "Invalid mapping expression specified: Validation Result: warnings : [], errors : [";

    private static final String IMPORT_DEFINITION = """
            openapi: 3.0.0
            info:
              title: mapping-source-import
              version: "1.0"
            paths:
              /items/{id}:
                parameters:
                  - in: query
                    name: shared
                    schema:
                      type: string
                get:
                  responses:
                    "200":
                      description: ok
                  x-amazon-apigateway-integration:
                    type: http
                    httpMethod: GET
                    uri: http://example.com/{id}
                    requestParameters:
                      integration.request.path.id: method.request.path.id
                      integration.request.querystring.s: %s
                    cacheKeyParameters:
                      - %s
                    responses:
                      default:
                        statusCode: "200"
            """;

    private ApiGatewayClient apigw;
    private String apiId;
    private String resourceId;

    @BeforeEach
    void createMethod() {
        apigw = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1, Apache5HttpClient.builder());
        apiId = apigw.createRestApi(b -> b.name("mapping-source")).id();
        String rootId = apigw.getResources(b -> b.restApiId(apiId)).items().get(0).id();
        resourceId = apigw.createResource(b -> b.restApiId(apiId).parentId(rootId).pathPart("{id}")).id();
        apigw.putMethod(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET").authorizationType("NONE")
                .requestParameters(Map.of("method.request.path.id", true,
                        "method.request.querystring.q", false,
                        "method.request.header.X-Trace", false)));
    }

    @AfterEach
    void deleteApi() {
        try {
            apigw.deleteRestApi(b -> b.restApiId(apiId));
        } finally {
            apigw.close();
        }
    }

    @Test
    void sourcesThatNeedNoDeclarationOrAreDeclaredAreStored() {
        Map<String, String> sources = Map.of(
                "integration.request.path.id", "method.request.path.id",
                "integration.request.querystring.all", "method.request.multivaluequerystring.q",
                "integration.request.header.trace", "method.request.multivalueheader.X-Trace",
                "integration.request.header.body", "method.request.body",
                "integration.request.header.name", "method.request.body.name",
                "integration.request.header.first", "method.request.body[0].price",
                "integration.request.header.request", "context.requestId",
                "integration.request.header.stage", "stageVariables.anything",
                "integration.request.header.fixed", "'literal'");
        List<String> keys = List.of("method.request.path.id", "method.request.querystring.q",
                "method.request.header.X-Trace");

        putIntegration(sources, keys);

        GetMethodResponse method = apigw.getMethod(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET"));
        assertEquals(sources, method.methodIntegration().requestParameters());
        assertEquals(keys, method.methodIntegration().cacheKeyParameters());
    }

    @Test
    void aSourceMustNameADeclaredParameterWithItsCase() {
        for (String source : List.of("method.request.path.nope", "method.request.querystring.nope",
                "method.request.header.Nope", "method.request.querystring.Q", "method.request.header.x-trace",
                "method.request.multivaluequerystring.nope")) {
            BadRequestException error = assertThrows(BadRequestException.class,
                    () -> putIntegration(Map.of("integration.request.header.x", source), List.of()), source);
            assertEquals(MAPPING_ERROR + "Invalid mapping expression parameter specified: " + source + "]",
                    error.awsErrorDetails().errorMessage(), source);
        }
    }

    @Test
    void anUnparseableSourceIsRefused() {
        BadRequestException error = assertThrows(BadRequestException.class,
                () -> putIntegration(Map.of("integration.request.header.x", "foo.bar"), List.of()));
        assertEquals(MAPPING_ERROR + "Invalid mapping expression specified: foo.bar]",
                error.awsErrorDetails().errorMessage());
    }

    @Test
    void aCacheKeyMustBeADeclaredParameterAsTheMethodNamesIt() {
        for (String key : List.of("method.request.path.nope", "method.request.querystring.nope",
                "method.request.header.x-trace", "context.requestId", "method.request.multivaluequerystring.q",
                "integration.request.header.y", "foo")) {
            BadRequestException error = assertThrows(BadRequestException.class,
                    () -> putIntegration(Map.of(), List.of(key)), key);
            assertEquals("Invalid cache key parameter specified", error.awsErrorDetails().errorMessage(), key);
        }
    }

    @Test
    void aCacheKeyMayBeAnIntegrationParameterTheIntegrationMaps() {
        Map<String, String> mapping = Map.of("integration.request.header.y", "method.request.header.X-Trace");
        putIntegration(mapping, List.of("integration.request.header.y"));

        GetIntegrationResponse integration = getIntegration();
        assertEquals(mapping, integration.requestParameters());
        assertEquals(List.of("integration.request.header.y"), integration.cacheKeyParameters());
        BadRequestException unmapped = assertThrows(BadRequestException.class,
                () -> putIntegration(mapping, List.of("integration.request.header.z")));
        assertEquals("Invalid cache key parameter specified", unmapped.awsErrorDetails().errorMessage());
    }

    @Test
    void removingADeclarationDropsItFromTheCacheKeysButKeepsItsMapping() {
        Map<String, String> mapping = Map.of("integration.request.querystring.q2", "method.request.querystring.q");
        putIntegration(mapping, List.of("method.request.querystring.q", "method.request.header.X-Trace"));

        apigw.updateMethod(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET")
                .patchOperations(p -> p.op(Op.REMOVE).path("/requestParameters/method.request.querystring.q")));

        GetIntegrationResponse integration = getIntegration();
        assertEquals(mapping, integration.requestParameters());
        assertEquals(List.of("method.request.header.X-Trace"), integration.cacheKeyParameters());
    }

    @Test
    void theSourcesAreCheckedBeforeTheCacheKeys() {
        BadRequestException error = assertThrows(BadRequestException.class,
                () -> putIntegration(Map.of("integration.request.header.x", "method.request.path.nope"),
                        List.of("method.request.path.nope2")));
        assertEquals(MAPPING_ERROR + "Invalid mapping expression parameter specified: method.request.path.nope]",
                error.awsErrorDetails().errorMessage());
    }

    @Test
    void anImportedIntegrationMayMapAndKeyOnWhatThePathDeclares() {
        importDefinition("method.request.querystring.shared", "method.request.querystring.shared");

        String importedId = importedResourceId();
        GetMethodResponse method = apigw.getMethod(b -> b.restApiId(apiId).resourceId(importedId).httpMethod("GET"));
        assertEquals(Map.of("integration.request.path.id", "method.request.path.id",
                        "integration.request.querystring.s", "method.request.querystring.shared"),
                method.methodIntegration().requestParameters());
        assertEquals(List.of("method.request.querystring.shared"),
                method.methodIntegration().cacheKeyParameters());
    }

    @Test
    void anImportRefusesAnUndeclaredSourceOrCacheKey() {
        String envelope = "Errors found during import:\n\tUnable to put integration on 'GET' for resource at path "
                + "'/items/{id}': ";

        BadRequestException source = assertThrows(BadRequestException.class,
                () -> importDefinition("method.request.querystring.nope", "method.request.querystring.shared"));
        assertEquals(envelope + MAPPING_ERROR
                        + "Invalid mapping expression parameter specified: method.request.querystring.nope]",
                source.awsErrorDetails().errorMessage());

        BadRequestException cacheKey = assertThrows(BadRequestException.class,
                () -> importDefinition("method.request.querystring.shared", "method.request.querystring.nope"));
        assertEquals(envelope + "Invalid cache key parameter specified", cacheKey.awsErrorDetails().errorMessage());
    }

    @Test
    void anImportIgnoresAnIntegrationOfAnUnknownTypeWhateverItMaps() {
        String definition = IMPORT_DEFINITION.replace("type: http", "type: bogus")
                .formatted("method.request.querystring.nope", "method.request.querystring.nope");
        PutRestApiResponse imported = apigw.putRestApi(b -> b.restApiId(apiId).mode(PutMode.OVERWRITE)
                .body(SdkBytes.fromUtf8String(definition)));

        String warning = "Unknown integration type 'bogus' for 'GET /items/{id}'. Ignoring.";
        assertTrue(imported.warnings().contains(warning), String.valueOf(imported.warnings()));
        String importedId = importedResourceId();
        assertNull(apigw.getMethod(b -> b.restApiId(apiId).resourceId(importedId).httpMethod("GET"))
                .methodIntegration());
    }

    @Test
    void updateIntegrationPatchesTheMappingsAndCacheKeys() {
        putIntegration(Map.of("integration.request.path.id", "method.request.path.id"),
                List.of("method.request.path.id"));

        UpdateIntegrationResponse updated = updateIntegration(
                patch(Op.ADD, "/requestParameters/integration.request.header.x", "method.request.header.X-Trace"),
                patch(Op.REPLACE, "/requestParameters/integration.request.path.id", "'fixed'"),
                patch(Op.ADD, "/cacheKeyParameters/method.request.querystring.q", ""),
                // AWS lists a key added twice twice, and a remove drops one listing.
                patch(Op.ADD, "/cacheKeyParameters/method.request.path.id", null),
                patch(Op.REMOVE, "/cacheKeyParameters/method.request.path.id", null));

        Map<String, String> sources = Map.of("integration.request.path.id", "'fixed'",
                "integration.request.header.x", "method.request.header.X-Trace");
        List<String> keys = List.of("method.request.querystring.q", "method.request.path.id");
        assertEquals(sources, updated.requestParameters());
        assertEquals(keys, updated.cacheKeyParameters());
        GetIntegrationResponse stored = getIntegration();
        assertEquals(sources, stored.requestParameters());
        assertEquals(keys, stored.cacheKeyParameters());

        updateIntegration(patch(Op.REMOVE, "/requestParameters/integration.request.header.x", null));
        assertEquals(Map.of("integration.request.path.id", "'fixed'"), getIntegration().requestParameters());
    }

    @Test
    void removingAMappingDropsTheCacheKeyThatNamesIt() {
        putIntegration(Map.of("integration.request.path.id", "method.request.path.id"),
                List.of("integration.request.path.id", "method.request.path.id"));

        UpdateIntegrationResponse updated = updateIntegration(
                patch(Op.REMOVE, "/requestParameters/integration.request.path.id", null));

        assertEquals(Map.of(), updated.requestParameters());
        assertEquals(List.of("method.request.path.id"), updated.cacheKeyParameters());
        assertEquals(List.of("method.request.path.id"), getIntegration().cacheKeyParameters());
    }

    @Test
    void updateIntegrationAnswersAMappingOrKeyThatIsNotThereAsNotFound() {
        putIntegration(Map.of(), List.of());

        for (PatchOperation operation : List.of(
                patch(Op.REPLACE, "/requestParameters/integration.request.header.x", "method.request.path.id"),
                patch(Op.REMOVE, "/requestParameters/integration.request.header.x", null),
                patch(Op.REMOVE, "/cacheKeyParameters/method.request.path.id", null))) {
            NotFoundException error = assertThrows(NotFoundException.class, () -> updateIntegration(operation),
                    operation.toString());
            assertEquals("Invalid parameter name specified", error.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void updateIntegrationChecksWhatItsPatchLeavesAndAppliesNothingItRefuses() {
        putIntegration(Map.of("integration.request.path.id", "method.request.path.id"), List.of());

        assertRefused(MAPPING_ERROR + "Invalid mapping expression parameter specified: method.request.header.x-trace]",
                patch(Op.ADD, "/requestParameters/integration.request.header.x", "method.request.path.id"),
                patch(Op.ADD, "/requestParameters/integration.request.header.y", "method.request.header.x-trace"));
        assertRefused(MAPPING_ERROR + "Mapping expression missing source or destination]",
                patch(Op.ADD, "/requestParameters/integration.request.header.x", null));
        assertRefused("Invalid cache key parameter specified",
                patch(Op.ADD, "/cacheKeyParameters/method.request.header.Undeclared", ""));
        assertRefused("Invalid cache key parameter specified",
                patch(Op.REPLACE, "/cacheKeyParameters/method.request.path.id", ""));

        GetIntegrationResponse unchanged = getIntegration();
        assertEquals(Map.of("integration.request.path.id", "method.request.path.id"), unchanged.requestParameters());
        assertEquals(List.of(), unchanged.cacheKeyParameters());
    }

    @Test
    void removingADeclarationDropsEveryListingOfItsCacheKey() {
        putIntegration(Map.of(), List.of("method.request.querystring.q"));
        updateIntegration(patch(Op.ADD, "/cacheKeyParameters/method.request.querystring.q", null));
        assertEquals(List.of("method.request.querystring.q", "method.request.querystring.q"),
                getIntegration().cacheKeyParameters());

        apigw.updateMethod(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET").patchOperations(
                patch(Op.REMOVE, "/requestParameters/method.request.querystring.q", null)));

        assertEquals(List.of(), getIntegration().cacheKeyParameters());
        updateIntegration(patch(Op.REPLACE, "/timeoutInMillis", "5000"));
    }

    @Test
    void aMethodParameterRemovedUnderAMappingFailsEveryLaterUpdateAndLeavesNoCacheKey() {
        putIntegration(Map.of("integration.request.header.x", "method.request.header.X-Trace"),
                List.of("method.request.querystring.q"));

        apigw.updateMethod(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET").patchOperations(
                patch(Op.REMOVE, "/requestParameters/method.request.header.X-Trace", null),
                patch(Op.REMOVE, "/requestParameters/method.request.querystring.q", null)));

        // AWS keeps the mapping that reads the removed parameter and drops the removed cache key.
        GetIntegrationResponse integration = getIntegration();
        assertEquals(Map.of("integration.request.header.x", "method.request.header.X-Trace"),
                integration.requestParameters());
        assertEquals(List.of(), integration.cacheKeyParameters());
        // It then checks that mapping on any update, even one that does not touch it.
        assertRefused(MAPPING_ERROR + "Invalid mapping expression parameter specified: method.request.header.X-Trace]",
                patch(Op.REPLACE, "/timeoutInMillis", "5000"));
        updateIntegration(patch(Op.REMOVE, "/requestParameters/integration.request.header.x", null),
                patch(Op.REPLACE, "/timeoutInMillis", "5000"));
    }

    private void assertRefused(String message, PatchOperation... operations) {
        BadRequestException error = assertThrows(BadRequestException.class, () -> updateIntegration(operations));
        assertEquals(message, error.awsErrorDetails().errorMessage());
    }

    private UpdateIntegrationResponse updateIntegration(PatchOperation... operations) {
        return apigw.updateIntegration(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET")
                .patchOperations(operations));
    }

    private GetIntegrationResponse getIntegration() {
        return apigw.getIntegration(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET"));
    }

    private static PatchOperation patch(Op op, String path, String value) {
        return PatchOperation.builder().op(op).path(path).value(value).build();
    }

    private void putIntegration(Map<String, String> requestParameters, List<String> cacheKeyParameters) {
        apigw.putIntegration(b -> b.restApiId(apiId).resourceId(resourceId).httpMethod("GET")
                .type(IntegrationType.HTTP).integrationHttpMethod("GET").uri("http://example.com/{id}")
                .requestParameters(requestParameters).cacheKeyParameters(cacheKeyParameters));
    }

    private void importDefinition(String sharedSource, String cacheKey) {
        apigw.putRestApi(b -> b.restApiId(apiId).mode(PutMode.OVERWRITE)
                .body(SdkBytes.fromUtf8String(IMPORT_DEFINITION.formatted(sharedSource, cacheKey))));
    }

    private String importedResourceId() {
        return apigw.getResources(b -> b.restApiId(apiId)).items().stream()
                .filter(resource -> "/items/{id}".equals(resource.path()))
                .map(Resource::id)
                .findFirst()
                .orElseThrow();
    }
}
