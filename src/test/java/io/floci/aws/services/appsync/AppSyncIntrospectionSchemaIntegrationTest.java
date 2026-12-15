package io.floci.aws.services.appsync;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.testing.EnforcementFixtures;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.AppSyncRequests.signed;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Seeds the schema store directly, so the response shape of GetIntrospectionSchema is covered
 * without the GraphQL sidecar that StartSchemaCreation needs.
 */
@QuarkusTest
class AppSyncIntrospectionSchemaIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Inject
    AccountAwareStorageBackend<String> schemaStore;

    @Test
    void sdlFormatReturnsTheSchemaAsTheRawBody() {
        String sdl = "# grüße\ntype Query { hello: String }\n";
        String apiId = signed(ACCOUNT, REGION)
                .body("{\"name\":\"introspection-sdl\",\"authenticationType\":\"API_KEY\"}")
        .when()
                .post("/v1/apis")
        .then()
                .statusCode(200)
                .extract().path("graphqlApi.apiId");
        schemaStore.putForAccount(ACCOUNT, apiId, sdl);

        byte[] body = given()
                .header("Authorization", EnforcementFixtures.auth(ACCOUNT, REGION, "appsync"))
                .queryParam("format", "SDL")
        .when()
                .get("/v1/apis/" + apiId + "/schema")
        .then()
                .statusCode(200)
                .contentType("application/octet-stream")
                .extract().asByteArray();

        assertArrayEquals(sdl.getBytes(StandardCharsets.UTF_8), body);
        signed(ACCOUNT, REGION).delete("/v1/apis/" + apiId).then().statusCode(204);
    }
}
