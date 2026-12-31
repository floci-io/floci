package io.floci.aws.services.lambda;

import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Hot-reload enabled with no allow-list, as in the test configuration: every hot-reload path is
 * refused over the wire, ordinary code directories and Docker socket directories alike, on
 * {@code CreateFunction}, {@code UpdateFunctionCode} and its {@code DryRun}, with an error that
 * names the setting to add.
 */
@QuarkusTest
class LambdaHotReloadWithoutAllowListIntegrationTest {

    private static final AtomicInteger FUNCTIONS = new AtomicInteger();
    private static final String ROLE = "arn:aws:iam::000000000000:role/r";
    private static final String ALLOW_LIST_VARIABLE = "FLOCI_SERVICES_LAMBDA_HOT_RELOAD_ALLOWED_PATHS";

    private static ValidatableResponse createFunction(String name, String code) {
        return given()
                .contentType("application/json")
                .body("""
                        {
                            "FunctionName": "%s",
                            "Runtime": "nodejs20.x",
                            "Role": "%s",
                            "Handler": "index.handler",
                            "Code": %s
                        }
                        """.formatted(name, ROLE, code))
                .when()
                .post("/2015-03-31/functions")
                .then();
    }

    private static String hotReloadCode(String s3Key) {
        return "{\"S3Bucket\": \"hot-reload\", \"S3Key\": \"" + s3Key + "\"}";
    }

    @ParameterizedTest
    @ValueSource(strings = {"/tmp/floci-hot-reload", "/home/ci/code", "/etc", "/", "/var/run/docker.sock"})
    void createFunctionRefusesEveryPathWithoutAnAllowList(String s3Key) {
        String name = "hot-reload-no-allow-list-" + FUNCTIONS.incrementAndGet();

        createFunction(name, hotReloadCode(s3Key))
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"))
                .body("message", containsString(ALLOW_LIST_VARIABLE));

        given().when().get("/2015-03-31/functions/" + name).then().statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void updateFunctionCodeRefusesEveryPathWithoutAnAllowList(boolean dryRun) {
        String name = "hot-reload-no-allow-list-update-" + FUNCTIONS.incrementAndGet();
        String zip = LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => 'zip';\n");
        createFunction(name, "{\"ZipFile\": \"" + zip + "\"}").statusCode(201);
        try {
            given()
                    .contentType("application/json")
                    .body("{\"S3Bucket\": \"hot-reload\", \"S3Key\": \"/tmp/floci-hot-reload\", \"DryRun\": "
                            + dryRun + "}")
                    .when()
                    .put("/2015-03-31/functions/" + name + "/code")
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("InvalidParameterValueException"))
                    .body("message", containsString(ALLOW_LIST_VARIABLE));
        } finally {
            given().when().delete("/2015-03-31/functions/" + name).then().statusCode(204);
        }
    }

    @Test
    void theShapeOfAPathIsStillCheckedFirst() {
        createFunction("hot-reload-no-allow-list-relative", hotReloadCode("relative/code"))
                .statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"))
                .body("message", containsString("absolute path"));
    }
}
