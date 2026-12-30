package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.LambdaException;

import java.util.Arrays;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class LambdaInvokeHeaderValidationIntegrationTest {

    private static final String MISSING = "header-check-missing-function";
    private static final String INVOKE = "/2015-03-31/functions/" + MISSING + "/invocations";
    private static final String INVOCATION_TYPE = "Value 'Nope' at 'invocationType' failed to satisfy constraint: "
            + "Member must satisfy enum value set: [DryRun, RequestResponse, Event]";
    private static final String LOG_TYPE = "Value 'Nope' at 'logType' failed to satisfy constraint: "
            + "Member must satisfy enum value set: [Tail, None]";

    @Test
    void anUnknownInvocationTypeIsRefusedBeforeTheFunctionIsLookedUp() {
        given().header("X-Amz-Invocation-Type", "Nope").body("{}")
        .when().post(INVOKE)
        .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: " + INVOCATION_TYPE));
    }

    @ParameterizedTest
    @ValueSource(strings = {"RequestResponse", "Event", "DryRun"})
    void anUnknownLogTypeIsRefusedForEveryInvocationType(String invocationType) {
        given().header("X-Amz-Invocation-Type", invocationType).header("X-Amz-Log-Type", "Nope").body("{}")
        .when().post(INVOKE)
        .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: " + LOG_TYPE));
    }

    @Test
    void theHeadersAndTheQualifierAreReportedTogether() {
        given().header("X-Amz-Invocation-Type", "Nope").header("X-Amz-Log-Type", "Nope").body("{}")
        .when().post(INVOKE + "?Qualifier=a b")
        .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("3 validation errors detected: " + LOG_TYPE + "; " + INVOCATION_TYPE + "; "
                        + "Value 'a b' at 'qualifier' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: "
                        + "\\$(LATEST(\\.PUBLISHED)?)|[a-zA-Z0-9-_$]+"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Amz-Invocation-Type", "X-Amz-Log-Type"})
    void anUnknownValueIsReportedBeforeThePayloadSize(String header) {
        byte[] oversized = new byte[6 * 1024 * 1024 + 1];
        Arrays.fill(oversized, (byte) 'x');

        given().header(header, "Nope").body(oversized)
        .when().post(INVOKE)
        .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"None", "Tail", ""})
    void aKnownOrEmptyLogTypeReachesTheLookup(String logType) {
        given().header("X-Amz-Log-Type", logType).body("{}")
        .when().post(INVOKE)
        .then()
                .statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void sdkInvokeWithAnUnknownInvocationTypeIsRefused() {
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "000000000000", Region.US_EAST_1)) {
            LambdaException error = assertThrows(LambdaException.class,
                    () -> lambda.invoke(request -> request.functionName(MISSING).invocationType("Nope")));

            assertEquals(400, error.statusCode());
            assertEquals("ValidationException", error.awsErrorDetails().errorCode());
            assertEquals("1 validation error detected: " + INVOCATION_TYPE, error.awsErrorDetails().errorMessage());
        }
    }
}
