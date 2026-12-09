package io.floci.aws.services.lambda;

import io.floci.aws.testing.LambdaCodeFixtures;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * UpdateFunctionCode with {@code DryRun} changes nothing and publishes no version. As on AWS (measured in
 * us-east-1), the function is looked up first, and a DryRun that isn't a boolean is refused before the lookup.
 */
@QuarkusTest
class LambdaUpdateFunctionCodeDryRunIntegrationTest {

    private static final AtomicInteger FUNCTIONS = new AtomicInteger();
    private static final String ROLE = "arn:aws:iam::000000000000:role/lambda-role";

    /** A function name of this test's own, so a failed run leaves nothing for the next. */
    private final String fn = "update-code-dry-run-" + FUNCTIONS.incrementAndGet();

    /** Code that differs by {@code marker}, so each update changes the function's code. */
    private static String code(String marker) {
        return LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => '" + marker + "';\n");
    }

    private void createFunction() {
        given()
            .contentType("application/json")
            .body("""
                {
                    "FunctionName": "%s",
                    "Runtime": "nodejs20.x",
                    "Role": "%s",
                    "Handler": "index.handler",
                    "Code": { "ZipFile": "%s" }
                }
                """.formatted(fn, ROLE, code("v1")))
        .when()
            .post("/2015-03-31/functions")
        .then()
            .statusCode(201);
    }

    private void deleteFunction() {
        given().when().delete("/2015-03-31/functions/" + fn);
    }

    @Test
    void aDryRunChangesNothingAndPublishesNoVersion() {
        createFunction();
        try {
            dryRunChangesNothing();
        } finally {
            deleteFunction();
        }
    }

    private void dryRunChangesNothing() {
        JsonPath before = configuration();

        given()
            .contentType("application/json")
            .body("{\"ZipFile\": \"" + code("v2") + "\", \"Architectures\": [\"arm64\"],"
                    + " \"Publish\": true, \"DryRun\": true}")
        .when()
            .put("/2015-03-31/functions/" + fn + "/code")
        .then()
            .statusCode(200)
            .body("FunctionName", equalTo(fn))
            .body("Version", equalTo("$LATEST"))
            .body("CodeSha256", equalTo(before.getString("CodeSha256")))
            .body("RevisionId", equalTo(before.getString("RevisionId")));

        JsonPath after = configuration();
        assertEquals(before.getString("CodeSha256"), after.getString("CodeSha256"));
        assertEquals(before.getString("RevisionId"), after.getString("RevisionId"));
        assertEquals(before.getString("LastModified"), after.getString("LastModified"));
        assertEquals(before.getList("Architectures"), after.getList("Architectures"));
        assertEquals(List.of("$LATEST"), given().when().get("/2015-03-31/functions/" + fn + "/versions")
                .then().statusCode(200).extract().jsonPath().getList("Versions.Version"));
    }

    /** Measured on AWS: the strings "true" and "false" are read as booleans. */
    @Test
    void aDryRunGivenAsTheStringTrueIsAnswered() {
        createFunction();
        try {
            stringTrueIsAnswered();
        } finally {
            deleteFunction();
        }
    }

    private void stringTrueIsAnswered() {
        String revision = configuration().getString("RevisionId");
        given()
            .contentType("application/json")
            .body("{\"ZipFile\": \"" + code("v3") + "\", \"DryRun\": \"true\"}")
        .when()
            .put("/2015-03-31/functions/" + fn + "/code")
        .then()
            .statusCode(200)
            .body("RevisionId", equalTo(revision));
        assertEquals(revision, configuration().getString("RevisionId"));
    }

    /** Measured on AWS: the string "false" is read as false, so the update is made. */
    @Test
    void theStringFalseIsARealUpdate() {
        createFunction();
        try {
            stringFalseUpdates();
        } finally {
            deleteFunction();
        }
    }

    private void stringFalseUpdates() {
        JsonPath before = configuration();
        given()
            .contentType("application/json")
            .body("{\"ZipFile\": \"" + code("v4") + "\", \"DryRun\": \"false\"}")
        .when()
            .put("/2015-03-31/functions/" + fn + "/code")
        .then()
            .statusCode(200);
        JsonPath after = configuration();
        assertNotEquals(before.getString("CodeSha256"), after.getString("CodeSha256"));
        assertNotEquals(before.getString("RevisionId"), after.getString("RevisionId"));
    }

    /**
     * A dry run keeps the real call's checks: an unknown function, an architecture, a stale revision, an S3 object
     * that can't be read, and a hot-reload path that can't be mounted.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "SELF|{\"S3Bucket\": \"no-such-dry-run-bucket\", \"S3Key\": \"code.zip\", \"DryRun\": true}"
                    + "|400|InvalidParameterValueException",
            "SELF|{\"S3Bucket\": \"hot-reload\", \"S3Key\": \"relative/code\", \"DryRun\": true}"
                    + "|400|InvalidParameterValueException",
            "no-such-dry-run-fn|{\"ZipFile\": \"UEsFBgAAAAAAAAAAAAAAAAAAAAAAAA==\", \"DryRun\": true}"
                    + "|404|ResourceNotFoundException",
            "SELF|{\"ZipFile\": \"UEsFBgAAAAAAAAAAAAAAAAAAAAAAAA==\", \"Architectures\": [\"sparc\"], \"DryRun\": true}"
                    + "|400|InvalidParameterValueException",
            "SELF|{\"ZipFile\": \"UEsFBgAAAAAAAAAAAAAAAAAAAAAAAA==\", \"RevisionId\": \"stale\", \"DryRun\": true}"
                    + "|412|PreconditionFailedException"
    })
    void aDryRunKeepsTheRealCallsChecks(String function, String body, int status, String type) {
        createFunction();
        try {
            given()
                .contentType("application/json")
                .body(body)
            .when()
                .put("/2015-03-31/functions/" + ("SELF".equals(function) ? fn : function) + "/code")
            .then()
                .statusCode(status)
                .body("__type", equalTo(type));
        } finally {
            deleteFunction();
        }
    }

    /** Measured on AWS: a DryRun that isn't a boolean is refused before the function is looked up. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"maybe\"|STRING_VALUE can not be converted to an Boolean",
            "1|NUMBER_VALUE can not be converted to a Boolean"
    })
    void aDryRunThatIsNotABooleanIsRefusedBeforeTheLookup(String value, String message) {
        given()
            .contentType("application/json")
            .body("{\"ZipFile\": \"UEsFBgAAAAAAAAAAAAAAAAAAAAAAAA==\", \"DryRun\": " + value + "}")
        .when()
            .put("/2015-03-31/functions/no-such-dry-run-fn/code")
        .then()
            .statusCode(400)
            .body("__type", equalTo("SerializationException"))
            .body("message", equalTo(message));
    }

    private JsonPath configuration() {
        return given().when().get("/2015-03-31/functions/" + fn + "/configuration")
                .then().statusCode(200).extract().jsonPath();
    }
}
