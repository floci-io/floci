package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;

/**
 * A request to S3 switched off is refused before S3 sees it, and still answers with a request ID in S3's shape, 16
 * uppercase letters and digits, the same in its headers and in its body.
 */
@QuarkusTest
@TestProfile(S3DisabledRequestIdIntegrationTest.S3Disabled.class)
class S3DisabledRequestIdIntegrationTest {

    private static final String S3_REQUEST_ID = "[0-9ABCDEFGHJKMNPQRSTVWXYZ]{16}";

    public static class S3Disabled implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.s3.enabled", "false");
        }
    }

    @Test
    void aRefusalOfDisabledS3AnswersOneS3RequestId() {
        Response refused = given().header("Authorization", auth("AKIAIOSFODNN7EXAMPLE", "s3"))
                .when().put("/s3-disabled-request-id");
        refused.then().statusCode(400);

        String id = refused.header("x-amz-request-id");
        assertThat(id, matchesPattern(S3_REQUEST_ID));
        assertThat(refused.header("x-amzn-RequestId"), equalTo(id));
        assertThat(XmlPath.from(refused.asString()).getString("ErrorResponse.Error.Code"),
                equalTo("ServiceNotAvailableException"));
        assertThat(XmlPath.from(refused.asString()).getString("ErrorResponse.RequestId"), equalTo(id));
    }
}
