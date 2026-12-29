package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.ConflictException;
import software.amazon.awssdk.services.apigateway.model.CreateDocumentationVersionResponse;
import software.amazon.awssdk.services.apigateway.model.DocumentationPartType;
import software.amazon.awssdk.services.apigateway.model.DocumentationVersion;
import software.amazon.awssdk.services.apigateway.model.GetDocumentationVersionResponse;
import software.amazon.awssdk.services.apigateway.model.GetDocumentationVersionsResponse;
import software.amazon.awssdk.services.apigateway.model.IntegrationType;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;
import software.amazon.awssdk.services.apigateway.model.Op;
import software.amazon.awssdk.services.apigateway.model.PatchOperation;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Snapshots of an API's documentation, and the export of the stage one is published to. */
@QuarkusTest
class ApiGatewayDocumentationVersionIntegrationTest {

    private static final String UNKNOWN = "Invalid Documentation version specified";
    private static final String EXTENSION = "'x-amazon-apigateway-documentation'";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private ApiGatewayClient client;
    private String apiId;
    private String partId;

    @BeforeEach
    void createADocumentedApi() {
        client = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder());
        cleanup.register(client::close);
        apiId = client.createRestApi(r -> r.name("documentation-versions")).id();
        cleanup.register(() -> client.deleteRestApi(r -> r.restApiId(apiId)));
        String root = client.getResources(r -> r.restApiId(apiId)).items().getFirst().id();
        client.putMethod(r -> r.restApiId(apiId).resourceId(root).httpMethod("GET").authorizationType("NONE"));
        client.putIntegration(r -> r.restApiId(apiId).resourceId(root).httpMethod("GET").type(IntegrationType.MOCK));
        client.createDeployment(r -> r.restApiId(apiId).stageName("dev"));
        partId = client.createDocumentationPart(r -> r.restApiId(apiId)
                .location(location -> location.type(DocumentationPartType.API))
                .properties("{\"info\":{\"description\":\"first\"}}")).id();
    }

    @Test
    void aVersionIsASnapshotAStageExports() {
        CreateDocumentationVersionResponse created = client.createDocumentationVersion(r -> r.restApiId(apiId)
                .documentationVersion("1.0").stageName("dev").description("released"));
        assertEquals("1.0", created.version());
        assertEquals("1.0", stageVersion());
        client.updateDocumentationPart(r -> r.restApiId(apiId).documentationPartId(partId)
                .patchOperations(replace("/properties", "{\"info\":{\"description\":\"second\"}}")));

        for (String type : List.of("oas30", "swagger")) {
            export(type, null).body(EXTENSION + ".version", equalTo("1.0"))
                    .body(EXTENSION + ".createdDate", equalTo(created.createdDate().toString()))
                    .body(EXTENSION + ".documentationParts", hasSize(1))
                    .body(EXTENSION + ".documentationParts[0].location.type", equalTo("API"))
                    .body(EXTENSION + ".documentationParts[0].properties.info.description", equalTo("first"));
        }
        export("oas30", "documentation").body("$", hasKey("x-amazon-apigateway-documentation"));
        export("oas30", "integrations").body("$", not(hasKey("x-amazon-apigateway-documentation")));

        client.createDocumentationVersion(r -> r.restApiId(apiId).documentationVersion("2.0"));
        client.updateStage(r -> r.restApiId(apiId).stageName("dev")
                .patchOperations(replace("/documentationVersion", "2.0")));
        export("oas30", null)
                .body(EXTENSION + ".documentationParts[0].properties.info.description", equalTo("second"));

        client.updateStage(r -> r.restApiId(apiId).stageName("dev")
                .patchOperations(replace("/documentationVersion", "")));
        assertNull(stageVersion());
        export("oas30", null).body("$", not(hasKey("x-amazon-apigateway-documentation")));
    }

    @Test
    void versionsAreListedInTheOrderTheyWereCreated() {
        for (String version : List.of("v2", "v1", "v10")) {
            given().contentType("application/json").body("{\"documentationVersion\":\"" + version + "\"}")
                    .post("/restapis/" + apiId + "/documentation/versions").then().statusCode(201)
                    .body("version", equalTo(version)).body("$", not(hasKey("description")));
        }
        GetDocumentationVersionsResponse first =
                client.getDocumentationVersions(r -> r.restApiId(apiId).limit(2));
        assertEquals(List.of("v2", "v1"), first.items().stream().map(DocumentationVersion::version).toList());
        GetDocumentationVersionsResponse last =
                client.getDocumentationVersions(r -> r.restApiId(apiId).limit(2).position(first.position()));
        assertEquals(List.of("v10"), last.items().stream().map(DocumentationVersion::version).toList());
        assertNull(last.position());
        given().queryParam("limit", "ten").get("/restapis/" + apiId + "/documentation/versions").then()
                .statusCode(400);
    }

    @Test
    void aVersionsDescriptionChangesAndItIsDeleted() {
        client.createDocumentationVersion(r -> r.restApiId(apiId).documentationVersion("1.0").description("a"));
        assertEquals("b", client.updateDocumentationVersion(r -> r.restApiId(apiId).documentationVersion("1.0")
                .patchOperations(replace("/description", "b"))).description());
        assertMessage("Invalid patch path  '/version' specified for op 'replace'. Must be one of: [/description]",
                AwsServiceException.class, () -> client.updateDocumentationVersion(r -> r.restApiId(apiId)
                        .documentationVersion("1.0").patchOperations(replace("/version", "2.0"))));
        assertEquals("b", version("1.0").description());

        given().delete("/restapis/" + apiId + "/documentation/versions/1.0").then().statusCode(202);
        assertMessage(UNKNOWN, NotFoundException.class, () -> version("1.0"));
        assertMessage(UNKNOWN, NotFoundException.class, () -> client.deleteDocumentationVersion(r ->
                r.restApiId(apiId).documentationVersion("1.0")));
        assertMessage(UNKNOWN, NotFoundException.class, () -> client.updateDocumentationVersion(r ->
                r.restApiId(apiId).documentationVersion("1.0").patchOperations(replace("/description", "c"))));
    }

    @Test
    void aVersionIsRefusedWithoutAnApiAStageOrAnUnusedName() {
        client.createDocumentationVersion(r -> r.restApiId(apiId).documentationVersion("1.0"));
        assertMessage("Documentation version 1.0 already exists.", ConflictException.class, () ->
                client.createDocumentationVersion(r -> r.restApiId(apiId).documentationVersion("1.0").stageName("dev")));
        assertMessage("Invalid stage identifier specified", AwsServiceException.class, () ->
                client.createDocumentationVersion(r -> r.restApiId(apiId).documentationVersion("2.0").stageName("no")));
        assertMessage(UNKNOWN, AwsServiceException.class, () -> client.updateStage(r -> r.restApiId(apiId)
                .stageName("dev").patchOperations(replace("/documentationVersion", "2.0"))));
        assertThrows(NotFoundException.class, () ->
                client.createDocumentationVersion(r -> r.restApiId("missing").documentationVersion("1.0")));
        assertThrows(NotFoundException.class, () -> client.getDocumentationVersions(r -> r.restApiId("missing")));
        given().contentType("application/json").body("{}").post("/restapis/" + apiId + "/documentation/versions")
                .then().statusCode(400);

        assertNull(stageVersion());
        assertEquals(List.of("1.0"), client.getDocumentationVersions(r -> r.restApiId(apiId)).items().stream()
                .map(DocumentationVersion::version).toList());
    }

    private String stageVersion() {
        return client.getStage(r -> r.restApiId(apiId).stageName("dev")).documentationVersion();
    }

    private GetDocumentationVersionResponse version(String version) {
        return client.getDocumentationVersion(r -> r.restApiId(apiId).documentationVersion(version));
    }

    private ValidatableResponse export(String type, String extensions) {
        return given().queryParam("extensions", extensions == null ? "" : extensions)
                .get("/restapis/" + apiId + "/stages/dev/exports/" + type).then().statusCode(200);
    }

    private static PatchOperation replace(String path, String value) {
        return PatchOperation.builder().op(Op.REPLACE).path(path).value(value).build();
    }

    private static void assertMessage(String message, Class<? extends AwsServiceException> type, Runnable call) {
        assertEquals(message, assertThrows(type, call::run).awsErrorDetails().errorMessage());
    }
}
