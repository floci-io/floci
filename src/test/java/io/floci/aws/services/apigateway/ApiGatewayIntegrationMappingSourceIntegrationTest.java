package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.GetMethodResponse;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;
import software.amazon.awssdk.services.apigateway.model.PutMode;
import software.amazon.awssdk.services.apigateway.model.Resource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * An integration maps only method request parameters its method declares, and keys its cache only
 * on them. PutIntegration and an import refuse an undeclared source, compared with its case, and an
 * unparseable one, with the messages measured against real AWS; the body, context and stage
 * variables and a static value need no declaration. An imported method may map what the import
 * declares on it: its path's variables and the path's own parameters.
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
        apigw = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1);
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
        apigw.deleteRestApi(b -> b.restApiId(apiId));
        apigw.close();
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
                "foo")) {
            BadRequestException error = assertThrows(BadRequestException.class,
                    () -> putIntegration(Map.of(), List.of(key)), key);
            assertEquals("Invalid cache key parameter specified", error.awsErrorDetails().errorMessage(), key);
        }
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
