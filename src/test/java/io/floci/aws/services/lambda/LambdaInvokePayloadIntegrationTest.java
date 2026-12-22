package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.InvalidRequestContentException;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class LambdaInvokePayloadIntegrationTest {

    private static final String MISSING = "payload-check-missing-function";
    private static final String INVOKE = "/2015-03-31/functions/" + MISSING + "/invocations";
    private static final String STREAM = "/2021-11-15/functions/" + MISSING + "/response-streaming-invocations";
    private static final String PREFIX = "Could not parse request body into json: Could not parse payload into json: ";
    private static final String NOT_JSON = PREFIX + "Unrecognized token 'x': was expecting (JSON String, Number, "
            + "Array, Object or token 'null', 'true' or 'false')\n at [Source: REDACTED "
            + "(`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 1]";

    @ParameterizedTest
    @ValueSource(strings = {"RequestResponse", "Event", "DryRun"})
    void aPayloadThatIsNotJsonIsRefusedBeforeTheFunctionIsLookedUp(String invocationType) {
        given().header("X-Amz-Invocation-Type", invocationType).body("x")
        .when().post(INVOKE)
        .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidRequestContentException"))
                .body("message", equalTo(NOT_JSON));
    }

    @ParameterizedTest
    @ValueSource(strings = {INVOKE, STREAM})
    void aPayloadOfOnlyWhiteSpaceHasNoContent(String path) {
        given().body("   ")
        .when().post(path)
        .then()
                .statusCode(400)
                .body("__type", equalTo("InvalidRequestContentException"))
                .body("message", equalTo(PREFIX + "No payload content found"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "{} x", "{\"a\":1}{\"b\":2}"})
    void anEmptyPayloadOrTextAfterTheFirstValueReachesTheLookup(String payload) {
        for (String path : new String[]{INVOKE, STREAM}) {
            given().body(payload)
            .when().post(path)
            .then()
                    .statusCode(404)
                    .body("__type", equalTo("ResourceNotFoundException"));
        }
    }

    @Test
    void anInvalidQualifierIsReportedBeforeThePayload() {
        given().body("x")
        .when().post(INVOKE + "?Qualifier=")
        .then()
                .statusCode(400)
                .body("__type", equalTo("ValidationException"));
    }

    @Test
    void theClientContextIsReadAfterThePayload() {
        given().header("X-Amz-Client-Context", "!!!").body("x")
        .when().post(INVOKE)
        .then()
                .statusCode(400)
                .body("message", equalTo(NOT_JSON));
    }

    @Test
    void sdkInvokeOfAPayloadThatIsNotJsonIsRefused() {
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "000000000000", Region.US_EAST_1)) {
            InvalidRequestContentException error = assertThrows(InvalidRequestContentException.class,
                    () -> lambda.invoke(request -> request.functionName(MISSING).payload(SdkBytes.fromUtf8String("x"))));

            assertEquals(NOT_JSON, error.awsErrorDetails().errorMessage());
        }
    }
}
