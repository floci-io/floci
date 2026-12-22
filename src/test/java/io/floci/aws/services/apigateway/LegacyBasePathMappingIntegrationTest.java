package io.floci.aws.services.apigateway;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.model.BasePathMapping;
import io.floci.aws.testing.ApiGatewayRequests;
import io.floci.core.storage.StorageBackend;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;

import java.util.Map;
import java.util.Set;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Mappings written before base paths were canonicalised on write.
 *
 * <p>Such a record sits under the key {@code ""} while reporting {@code (none)} from its own field,
 * because {@link BasePathMapping} normalises in its constructor. No endpoint can create one now, so
 * the state is seeded through the same storage backend the service uses — the factory hands out one
 * backend per file.
 */
@QuarkusTest
class LegacyBasePathMappingIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String DOMAIN = "legacy-mapping.example.com";

    @Inject
    StorageFactory storageFactory;

    @Inject
    ApiGatewayService service;

    private StorageBackend<String, BasePathMapping> mappings() {
        return storageFactory.create("apigateway", "apigateway-mappings.json",
                new TypeReference<Map<String, BasePathMapping>>() {});
    }

    private String canonicalApiId;

    private void seedLegacyState() {
        seedLegacyRoot(DOMAIN);
        // The canonical root, as writes produce it today.
        canonicalApiId = ApiGatewayRequests.createRestApi("legacy-canonical", "prod");
        service.createBasePathMapping(REGION, DOMAIN, Map.of("restApiId", canonicalApiId, "stage", "prod"));
    }

    /** A domain holding a root record the old write path left under the empty key; its field reads "(none)". */
    private void seedLegacyRoot(String domain) {
        // REGIONAL: the v2 mapping API this test reads through refuses an EDGE domain, as AWS does.
        service.createDomainName(REGION, Map.of("domainName", domain, "endpointType", "REGIONAL"));
        mappings().put(REGION + "::" + domain + "::", new BasePathMapping("", "api-legacy", "prod"));
    }

    @Test
    void aV1MoveOntoTheRootReplacesALegacyRootToo() {
        String domain = "legacy-move.example.com";
        seedLegacyRoot(domain);
        String movingApiId = ApiGatewayRequests.createRestApi("legacy-moving", "prod");
        service.createBasePathMapping(REGION, domain,
                Map.of("basePath", "named", "restApiId", movingApiId, "stage", "prod"));

        given()
            .contentType("application/json")
            .body("{\"patchOperations\":[{\"op\":\"replace\",\"path\":\"/basePath\",\"value\":\"(none)\"}]}")
        .when()
            .patch("/domainnames/" + domain + "/basepathmappings/named")
        .then()
            .statusCode(200);

        // The move replaces the root under every spelling it was stored, so only the moved mapping is left.
        Map<String, BasePathMapping> stored = service.basePathMappingsByStoredPath(REGION, domain);
        assertEquals(Set.of("(none)"), stored.keySet());
        assertEquals(movingApiId, stored.get("(none)").getRestApiId());
    }

    @Test
    void eachRecordKeepsItsOwnIdAndDeletesItself() {
        seedLegacyState();

        String canonicalId = ApiGatewayService.apiMappingId("(none)");
        String legacyId = ApiGatewayService.apiMappingId("");
        assertNotEquals(canonicalId, legacyId);

        given()
        .when()
            .get("/v2/domainnames/" + DOMAIN + "/apimappings")
        .then()
            .statusCode(200)
            .body("items.apiMappingId", hasItem(canonicalId))
            .body("items.apiMappingId", hasItem(legacyId));

        // Each id resolves to its own record rather than to whichever matched first.
        given()
        .when()
            .get("/v2/domainnames/" + DOMAIN + "/apimappings/" + legacyId)
        .then()
            .statusCode(200)
            .body("apiId", is("api-legacy"));

        given()
        .when()
            .get("/v2/domainnames/" + DOMAIN + "/apimappings/" + canonicalId)
        .then()
            .statusCode(200)
            .body("apiId", is(canonicalApiId));

        // Deleting the legacy record removes that record, not the canonical root beside it.
        given()
        .when()
            .delete("/v2/domainnames/" + DOMAIN + "/apimappings/" + legacyId)
        .then()
            .statusCode(204);

        given()
        .when()
            .get("/v2/domainnames/" + DOMAIN + "/apimappings/" + legacyId)
        .then()
            .statusCode(404);

        given()
        .when()
            .get("/v2/domainnames/" + DOMAIN + "/apimappings/" + canonicalId)
        .then()
            .statusCode(200)
            .body("apiId", is(canonicalApiId));
    }
}
