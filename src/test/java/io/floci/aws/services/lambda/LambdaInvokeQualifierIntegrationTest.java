package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.lambda.model.InvocationType;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Invoke ignored the {@code Qualifier} query parameter, so {@code ?Qualifier=} ran {@code $LATEST}
 * and an alias's asynchronous invocation settings were never applied.
 */
@QuarkusTest
class LambdaInvokeQualifierIntegrationTest {

    private static String zipB64(String body) throws Exception {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            zos.putNextEntry(new ZipEntry("handler.py"));
            zos.write(("def handler(e, c):\n    return {'body': '" + body + "'}\n")
                    .getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        return Base64.getEncoder().encodeToString(baos.toByteArray());
    }

    private static Matcher<Integer> anyOf200Or201() {
        return anyOf(equalTo(200), equalTo(201));
    }

    private static String createFunction(String body) throws Exception {
        String name = "inv-qual-" + Long.toString(System.nanoTime(), 36);
        given()
            .contentType("application/json")
            .body("""
                {"FunctionName": "%s", "Runtime": "python3.12",
                 "Role": "arn:aws:iam::000000000000:role/r", "Handler": "handler.handler",
                 "Code": {"ZipFile": "%s"}}
                """.formatted(name, zipB64(body)))
        .when()
            .post("/2015-03-31/functions")
        .then()
            .statusCode(anyOf200Or201());
        return name;
    }

    private static void publishVersion(String fn, String expectedVersion) {
        given().contentType("application/json").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/versions")
        .then().statusCode(201).body("Version", equalTo(expectedVersion));
    }

    @Test
    void functionPrefixWithoutAccountSelectsTheNamedFunctionAndItsAlias() throws Exception {
        try (LambdaClient client = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1)) {
            String name = createFunction("v1");
            try {
                publishVersion(name, "1");
                client.createAlias(r -> r.functionName(name).name("live").functionVersion("1"));
                String reference = "function:" + name;
                assertTarget(client, reference, null, name, "$LATEST");
                assertTarget(client, reference, "live", name, "1");
                assertTarget(client, reference + ":live", null, name, "1");
            } finally {
                client.deleteFunction(r -> r.functionName(name));
            }
        }
    }

    private static void assertTarget(LambdaClient client, String reference, String qualifier,
                                     String name, String version) {
        assertEquals(version, client.invoke(r -> r.functionName(reference).qualifier(qualifier)
                .invocationType(InvocationType.DRY_RUN)).executedVersion());
        FunctionConfiguration config = client.getFunction(r -> r.functionName(reference)
                .qualifier(qualifier)).configuration();
        assertEquals(name, config.functionName());
        assertEquals(version, config.version());
    }

    @Test
    void aQualifierQueryParameterSelectsThePublishedVersion() throws Exception {
        String fn = createFunction("v1");
        publishVersion(fn, "1");

        given()
            .contentType("application/json")
            .body("{\"ZipFile\": \"%s\"}".formatted(zipB64("v2")))
        .when()
            .put("/2015-03-31/functions/" + fn + "/code")
        .then()
            .statusCode(200);

        given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations?Qualifier=1")
        .then().statusCode(204).header("X-Amz-Executed-Version", "1");

        given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations")
        .then().statusCode(204).header("X-Amz-Executed-Version", "$LATEST");
    }

    @Test
    void aQualifierQueryParameterResolvesAnAlias() throws Exception {
        String fn = createFunction("v1");
        publishVersion(fn, "1");

        given()
            .contentType("application/json")
            .body("{\"Name\": \"live\", \"FunctionVersion\": \"1\"}")
        .when()
            .post("/2015-03-31/functions/" + fn + "/aliases")
        .then()
            .statusCode(201);

        given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations?Qualifier=live")
        .then().statusCode(204).header("X-Amz-Executed-Version", "1");
    }

    @Test
    void aQualifierQueryParameterThatDisagreesWithTheNameIsRejected() throws Exception {
        String fn = createFunction("v1");
        publishVersion(fn, "1");

        given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/" + fn + ":1/invocations?Qualifier=2")
        .then().statusCode(400).body("__type", equalTo("InvalidParameterValueException"));

        given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/" + fn + ":1/invocations?Qualifier=1")
        .then().statusCode(204).header("X-Amz-Executed-Version", "1");
    }

    @Test
    void aQualifierQueryParameterThatDoesNotResolveIsNotFound() throws Exception {
        String fn = createFunction("v1");

        given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations?Qualifier=99")
        .then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aQualifierQueryParameterAppliesToAnUnqualifiedFunctionArn() throws Exception {
        String fn = createFunction("v1");
        publishVersion(fn, "1");
        String functionArn = given()
        .when().get("/2015-03-31/functions/" + fn + "/configuration")
        .then().statusCode(200).extract().path("FunctionArn");

        given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/{functionArn}/invocations?Qualifier=1", functionArn)
        .then().statusCode(204).header("X-Amz-Executed-Version", "1");
    }

    @Test
    void aZeroReservationThrottlesQualifiedSyncInvokesAndAcceptsQualifiedEvents() throws Exception {
        String fn = createFunction("v1");
        publishVersion(fn, "1");
        given()
            .contentType("application/json")
            .body("{\"Name\": \"live\", \"FunctionVersion\": \"1\"}")
        .when()
            .post("/2015-03-31/functions/" + fn + "/aliases")
        .then()
            .statusCode(201);
        given()
            .contentType("application/json")
            .body("{\"ReservedConcurrentExecutions\": 0}")
        .when()
            .put("/2017-10-31/functions/" + fn + "/concurrency")
        .then()
            .statusCode(200);

        for (String target : new String[] {fn + "/invocations?Qualifier=1", fn + "/invocations?Qualifier=live",
                fn + ":1/invocations", fn + ":live/invocations"}) {
            given().header("X-Amz-Invocation-Type", "RequestResponse").body("{}")
            .when().post("/2015-03-31/functions/" + target)
            .then().statusCode(429).body("__type", equalTo("TooManyRequestsException"));
            given().header("X-Amz-Invocation-Type", "Event").body("{}")
            .when().post("/2015-03-31/functions/" + target)
            .then().statusCode(202);
        }
    }

    @Test
    void anEmptyQualifierQueryParameterIsRejected() throws Exception {
        String fn = createFunction("v1");

        given().header("X-Amz-Invocation-Type", "DryRun").queryParam("Qualifier", "").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations")
        .then().statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void aQualifierQueryParameterLongerThan128CharactersIsRejected() throws Exception {
        String fn = createFunction("v1");

        given().header("X-Amz-Invocation-Type", "DryRun").queryParam("Qualifier", "a".repeat(129)).body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations")
        .then().statusCode(400).body("__type", equalTo("ValidationException"));

        given().header("X-Amz-Invocation-Type", "DryRun").queryParam("Qualifier", "a".repeat(128)).body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations")
        .then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aQualifierQueryParameterWithAnInvalidCharacterIsRejected() throws Exception {
        String fn = createFunction("v1");

        given().header("X-Amz-Invocation-Type", "DryRun").queryParam("Qualifier", " ").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations")
        .then().statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void anInvokeAnswersWithTheInvocationRequestIdInEveryHeader() throws Exception {
        // Invoke sets X-Amz-Request-Id; the SDKs read x-amzn-RequestId first
        String fn = createFunction("v1");

        Response response = given().header("X-Amz-Invocation-Type", "DryRun").body("{}")
        .when().post("/2015-03-31/functions/" + fn + "/invocations");

        response.then().statusCode(204);
        assertEquals(response.header("x-amz-request-id"), response.header("x-amzn-RequestId"));
    }
}
