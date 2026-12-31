package io.floci.aws.core.common;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.http.SdkHttpResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import static io.floci.aws.core.common.AwsJson11Controller.CONTENT_TYPE_AWS_JSON_1_1;
import static io.floci.aws.core.common.AwsJsonController.CONTENT_TYPE_AWS_JSON_1_0;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class AwsJsonContentTypeIntegrationTest {

    @ParameterizedTest
    @ValueSource(strings = {CONTENT_TYPE_AWS_JSON_1_0, CONTENT_TYPE_AWS_JSON_1_1})
    void emptySuccessKeepsTheRequestProtocolMediaType(String type) {
        Response created = call(type, "TrentService.CreateKey", "{}");
        created.then().statusCode(200);
        String keyId = created.jsonPath().getString("KeyMetadata.KeyId");

        Response disabled = call(type, "TrentService.DisableKey", "{\"KeyId\":\"" + keyId + "\"}");

        disabled.then().statusCode(200).body(emptyString());
        assertEquals(type, disabled.header("Content-Type"));
    }

    @Test
    void sdkReadsTheProtocolHeaderOnDisableKey() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "000000000256", Region.US_EAST_1)) {
            String keyId = kms.createKey().keyMetadata().keyId();
            SdkHttpResponse response = kms.disableKey(request -> request.keyId(keyId)).sdkHttpResponse();

            assertEquals(200, response.statusCode());
            assertEquals(CONTENT_TYPE_AWS_JSON_1_1, response.firstMatchingHeader("Content-Type").orElse(""));
        }
    }

    private static Response call(String type, String target, String body) {
        // The shared test filter normalizes AWS JSON response headers for body assertions.
        return given().noFilters().contentType(type).header("X-Amz-Target", target).body(body).post("/");
    }
}
