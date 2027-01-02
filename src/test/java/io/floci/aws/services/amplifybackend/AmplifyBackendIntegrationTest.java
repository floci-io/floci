package io.floci.aws.services.amplifybackend;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class AmplifyBackendIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String USE_STUDIO = "Operation not supported through SDK/AWS CLI. Please use Amplify Studio";

    @Test
    void environmentsAreThoseOfAmplifyHosting() {
        String appId = createApp();
        String app = "/backend/" + appId;
        try {
            String job = backend().body("{\"appId\":\"" + appId + "\",\"appName\":\"shop\","
                            + "\"backendEnvironmentName\":\"dev\"}")
                    .when().post("/backend")
                    .then().statusCode(200)
                    .contentType("application/json;charset=utf-8")
                    .header("ETag", startsWith("W/"))
                    .body("status", equalTo("COMPLETED"))
                    .extract().path("jobId");
            backend().when().get(app + "/job/dev/" + job).then().statusCode(200)
                    .body("operation", equalTo("CREATE_BACKEND"));
            hosting().when().get("/apps/" + appId + "/backendenvironments").then().statusCode(200)
                    .body("backendEnvironments.environmentName", contains("dev"));
            backend().body("{}").when().post(app + "/job/dev").then().statusCode(200)
                    .body("jobs.jobId", contains(job));

            refused(backend().body("{\"targetEnvironmentName\":\"prod\"}").when()
                            .post(app + "/environments/dev/clone").then(), 400, "ValidationException",
                    "Operation not supported through SDK/AWS CLI. Please use \"amplify pull --appId <appId> --envName "
                            + "staging && amplify add env && amplify push\" from Amplify CLI");

            backend().when().post(app + "/environments/dev/remove").then().statusCode(200);
            refused(backend().when().post(app + "/environments/dev/remove").then(), 404, "NotFoundException",
                    "BackendEnvironment dev does not exist.");
            backend().body("{}").when().post(app + "/details").then().statusCode(200)
                    .body("backendEnvironmentList", empty());
        } finally {
            hosting().when().delete("/apps/" + appId);
        }
        refused(backend().body("{}").when().post(app + "/details").then(), 400, "ValidationException",
                "Invalid appId passed.");
    }

    @Test
    void loginCodeLifecycle() {
        String appId = createApp();
        try {
            String challenge = "/backend/" + appId + "/challenge";
            String session = backend().when().post(challenge).then().statusCode(200)
                    .body("challengeCode", notNullValue()).extract().path("sessionId");
            backend().when().get(challenge + "/" + session).then().statusCode(200).body("ttl", equalTo(""));
            backend().when().post(challenge + "/" + session + "/remove").then().statusCode(200)
                    .body("isSuccess", equalTo(true));
            refused(backend().when().get(challenge + "/" + session).then(), 404, "ResourceNotFoundException",
                    "Login code not found");
        } finally {
            hosting().when().delete("/apps/" + appId);
        }
    }

    /** AWS refuses these before it looks at the app or the request. */
    @ParameterizedTest
    @ValueSource(strings = {"auth", "auth/dev", "auth/dev/remove", "auth/dev/import", "storage", "storage/dev",
            "storage/dev/remove", "storage/dev/import", "api", "api/dev", "api/dev/remove"})
    void resourcesAreMadeInAmplifyStudio(String path) {
        refused(backend().body("{}").when().post("/backend/dunknown/" + path).then(), 400, "ValidationException",
                USE_STUDIO);
    }

    @Test
    void modelsAreMadeByTheAmplifyCli() {
        refused(backend().body("{}").when().post("/backend/dunknown/api/dev/generateModels").then(), 400,
                "ValidationException", "Operation not supported through SDK/AWS CLI. "
                        + "Please use \"amplify codegen models\" from Amplify CLI");
    }

    @Test
    void bucketsAreThoseOfTheAccount() {
        String bucket = "amplify-backend-" + UUID.randomUUID();
        given().when().put("/" + bucket).then().statusCode(200);
        try {
            backend().body("{}").when().post("/s3Buckets").then().statusCode(200)
                    .body("buckets.name", hasItem(bucket));
        } finally {
            given().when().delete("/" + bucket);
        }
    }

    /** The service's paths are still the names of buckets for a request signed for S3. */
    @Test
    void bucketCanBeNamedBackend() {
        try {
            given().header("Authorization", auth(ACCOUNT, "s3")).when().put("/backend").then().statusCode(200);
        } finally {
            given().header("Authorization", auth(ACCOUNT, "s3")).when().delete("/backend").then().statusCode(204);
        }
    }

    private static String createApp() {
        return hosting().body("{\"name\":\"shop\"}").when().post("/apps").then().statusCode(200)
                .extract().path("app.appId");
    }

    private static void refused(ValidatableResponse answer, int status, String code, String message) {
        answer.statusCode(status)
                .body("code", equalTo(code))
                .body("message", equalTo("An error occurred while processing your request: " + message));
    }

    private static RequestSpecification backend() {
        return signed("amplifybackend");
    }

    private static RequestSpecification hosting() {
        return signed("amplify");
    }

    private static RequestSpecification signed(String service) {
        return given().header("Authorization", auth(ACCOUNT, service)).contentType("application/json");
    }
}
