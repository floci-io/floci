package io.floci.aws.services.appsync;

import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.services.appsync.graphql.AppSyncExecutionController;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.floci.aws.testutil.AppSyncRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runs against the real GraphQL sidecar image, started by {@link GraphqlSidecarManager}. */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
class AppSyncAuthIntegrationTest {

    private static final String MGMT_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/appsync/aws4_request";

    @Inject
    ResolvedServiceCatalog catalog;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    static void configureRestAssured() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.appsync.graphql-image");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void catalogRegistersExecutionController() {
        assertTrue(catalog.byResourceClass(AppSyncExecutionController.class).isPresent());
    }

    @Test
    void unsignedApiKeyPostReturnsAppSyncJsonNotS3Xml() {
        String apiId = createApi("auth-" + UUID.randomUUID().toString().substring(0, 8));
        startSchema(apiId, "type Query { hello: String }");
        awaitSchemaSuccess(apiId);
        String apiKey = createApiKey(apiId);

        given()
            .contentType("application/graphql")
            .header("x-api-key", apiKey)
            .body("{\"query\":\"{ hello }\"}")
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(200)
            .contentType(containsString("application/json"))
            .body(not(containsString("<Error>")))
            .body(not(containsString("NoSuchBucket")))
            .body("data.hello", nullValue());
    }

    @Test
    void missingCredentialsReturns401UnauthorizedException() {
        String apiId = createApi("unauth-" + UUID.randomUUID().toString().substring(0, 8));
        startSchema(apiId, "type Query { hello: String }");
        awaitSchemaSuccess(apiId);

        given()
            .contentType("application/json")
            .body("{\"query\":\"{ hello }\"}")
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(401)
            .header("x-amzn-errortype", containsString("UnauthorizedException"))
            .header("x-amz-request-id", not(nullValue()))
            .body("errors[0].errorType", equalTo("UnauthorizedException"))
            .body("errors[0].message", equalTo("Missing authorization header"))
            .body("data", nullValue())
            .body("__type", nullValue());
    }

    @Test
    void invalidApiKeyReturns401() {
        String apiId = createApi("badkey-" + UUID.randomUUID().toString().substring(0, 8));
        startSchema(apiId, "type Query { hello: String }");
        awaitSchemaSuccess(apiId);

        given()
            .contentType("application/json")
            .header("x-api-key", "da2-does-not-exist")
            .body("{\"query\":\"{ hello }\"}")
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(401)
            .header("x-amzn-errortype", containsString("UnauthorizedException"))
            .body("errors[0].message", equalTo("You are not authorized to make this call."));
    }

    @Test
    void dummySigV4OnApiKeyApiReturns401() {
        String apiId = createApi("sigv4-" + UUID.randomUUID().toString().substring(0, 8));
        startSchema(apiId, "type Query { hello: String }");
        awaitSchemaSuccess(apiId);

        given()
            .contentType("application/json")
            .header("Authorization", MGMT_AUTH)
            .body("{\"query\":\"{ hello }\"}")
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(401)
            .header("x-amzn-errortype", containsString("UnauthorizedException"));
    }

    @Test
    void sigV4PlusValidApiKeyDoesNotFallBackToApiKey() {
        String apiId = createApi("nofallback-" + UUID.randomUUID().toString().substring(0, 8));
        startSchema(apiId, "type Query { hello: String }");
        awaitSchemaSuccess(apiId);
        String apiKey = createApiKey(apiId);

        given()
            .contentType("application/json")
            .header("x-api-key", apiKey)
            .header("Authorization", MGMT_AUTH)
            .body("{\"query\":\"{ hello }\"}")
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(401)
            .header("x-amzn-errortype", containsString("UnauthorizedException"));
    }

    @Test
    void unknownApiReturns404BeforeAuth() {
        given()
            .contentType("application/json")
            .header("x-api-key", "da2-looks-valid")
            .body("{\"query\":\"{ hello }\"}")
        .when()
            .post("/v1/apis/does-not-exist-xyz/graphql")
        .then()
            .statusCode(404)
            .header("x-amzn-errortype", containsString("NotFoundException"));
    }

    @Test
    void missingCredentialsOnApiWithoutSchemaReturns401Not502() {
        String bareApiId = createApi("bare-auth-" + UUID.randomUUID().toString().substring(0, 8));

        given()
            .contentType("application/json")
            .body("{\"query\":\"{ hello }\"}")
        .when()
            .post("/v1/apis/" + bareApiId + "/graphql")
        .then()
            .statusCode(401)
            .header("x-amzn-errortype", containsString("UnauthorizedException"))
            .body("errors[0].message", equalTo("Missing authorization header"));
    }

    @Test
    void iamCallerOnApiKeyFieldReturns200WithUnauthorizedError() throws Exception {
        String apiId = given()
            .header("Authorization", MGMT_AUTH)
            .contentType("application/json")
            .body("""
                {
                  "name": "multi-%s",
                  "authenticationType": "AWS_IAM",
                  "additionalAuthenticationProviders": [
                    {"authenticationType": "API_KEY"}
                  ]
                }
                """.formatted(UUID.randomUUID().toString().substring(0, 8)))
        .when()
            .post("/v1/apis")
        .then()
            .statusCode(200)
            .extract().path("graphqlApi.apiId");

        startSchema(apiId, "type Query { hello: String @aws_api_key }");
        awaitSchemaSuccess(apiId);

        String body = "{\"query\":\"{ hello }\"}";
        given()
            .contentType("application/json")
            .headers(iamSignedHeaders(apiId, body))
            .body(body)
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(200)
            .header("x-amzn-errortype", nullValue())
            .body("data.hello", nullValue())
            .body("errors[0].errorType", equalTo("Unauthorized"))
            .body("errors[0].message", equalTo("Not Authorized to access hello on type Query"))
            .body("errors[0].path", equalTo(List.of("hello")));
    }

    @Test
    void longTermKeyWithASessionTokenIsRefused() throws Exception {
        String apiId = given()
            .header("Authorization", MGMT_AUTH)
            .contentType("application/json")
            .body("""
                {"name": "token-%s", "authenticationType": "AWS_IAM"}
                """.formatted(UUID.randomUUID().toString().substring(0, 8)))
        .when()
            .post("/v1/apis")
        .then()
            .statusCode(200)
            .extract().path("graphqlApi.apiId");
        startSchema(apiId, "type Query { hello: String }");
        awaitSchemaSuccess(apiId);
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                EnforcementFixtures.auth("test", "iam"), "appsync-token-user");

        String body = "{\"query\":\"{ hello }\"}";
        Map<String, String> headers = new LinkedHashMap<>(AppSyncRequestSigner.signedHeaders(apiId,
                "localhost:" + RestAssured.port, body, user.accessKeyId(), user.secretAccessKey(), "us-east-1",
                Instant.now()));
        headers.put("X-Amz-Security-Token", "bogus");
        given()
            .contentType("application/json")
            .headers(headers)
            .body(body)
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(403)
            .header("x-amzn-errortype", equalTo("UnrecognizedClientException"))
            .body("errors[0].errorType", equalTo("UnrecognizedClientException"))
            .body("errors[0].message", equalTo("The security token included in the request is invalid"));
    }

    /**
     * The developer guide's policy "to restrict access to just certain GraphQL operations" names root fields. A field
     * it does not name is null with an error beside the others' data, and a query of none it names is refused.
     */
    @Test
    void aPolicyNamingARootFieldAllowsThatFieldAndNoOther() throws Exception {
        String admin = EnforcementFixtures.auth("test", "iam");
        String apiArn = given()
            .header("Authorization", MGMT_AUTH)
            .contentType("application/json")
            .body("""
                {"name": "%s", "authenticationType": "AWS_IAM"}
                """.formatted(EnforcementFixtures.uniqueName("fields")))
        .when()
            .post("/v1/apis")
        .then()
            .statusCode(200)
            .extract().path("graphqlApi.arn");
        String apiId = apiArn.substring(apiArn.lastIndexOf('/') + 1);
        startSchema(apiId, "type Query { posts: String secret: String }");
        awaitSchemaSuccess(apiId);
        String userName = EnforcementFixtures.uniqueName("appsync-fields");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), admin, userName);
        String allowed = EnforcementFixtures.statement("Allow", "appsync:GraphQL", apiArn + "/types/Query/fields/posts");
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), admin, userName, "fields",
                EnforcementFixtures.policyOf(allowed));

        query(apiId, user, "{ posts secret }")
            .statusCode(200)
            .body("data.posts", nullValue())
            .body("data.secret", nullValue())
            .body("errors.size()", equalTo(1))
            .body("errors[0].errorType", equalTo("Unauthorized"))
            .body("errors[0].message", equalTo("Not Authorized to access secret on type Query"));
        query(apiId, user, "{ secret }")
            .statusCode(401)
            .header("x-amzn-errortype", containsString("UnauthorizedException"))
            .body("errors[0].message", equalTo("Permission denied"));

        EnforcementFixtures.putUserPolicy(baseUri.getPort(), admin, userName, "fields",
                EnforcementFixtures.policyOf(allowed + ","
                        + "{\"Effect\":\"Deny\",\"Action\":\"appsync:GraphQL\",\"Resource\":\"*\",\"Condition\":"
                        + "{\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.1/32\",\"::1/128\"]}}}"));
        query(apiId, user, "{ posts }").statusCode(401);
    }

    private static ValidatableResponse query(String apiId, UserCredentials user, String query) throws Exception {
        String body = "{\"query\":\"" + query + "\"}";
        return given()
            .contentType("application/json")
            .headers(AppSyncRequestSigner.signedHeaders(apiId, "localhost:" + RestAssured.port, body,
                    user.accessKeyId(), user.secretAccessKey(), "us-east-1", Instant.now()))
            .body(body)
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then();
    }

    @Test
    void additionalModeIamCanIntrospect() throws Exception {
        String apiId = given()
            .header("Authorization", MGMT_AUTH)
            .contentType("application/json")
            .body("""
                {
                  "name": "intro-%s",
                  "authenticationType": "API_KEY",
                  "additionalAuthenticationProviders": [
                    {"authenticationType": "AWS_IAM"}
                  ]
                }
                """.formatted(UUID.randomUUID().toString().substring(0, 8)))
        .when()
            .post("/v1/apis")
        .then()
            .statusCode(200)
            .extract().path("graphqlApi.apiId");

        startSchema(apiId, "type Query { hello: String }");
        awaitSchemaSuccess(apiId);

        String body = "{\"query\":\"{ __schema { types { name } } }\"}";
        given()
            .contentType("application/json")
            .headers(iamSignedHeaders(apiId, body))
            .body(body)
        .when()
            .post("/v1/apis/" + apiId + "/graphql")
        .then()
            .statusCode(200)
            .body("data.__schema.types", not(nullValue()))
            .body("errors", nullValue());
    }

    @Test
    void cognitoDirectiveDoesNotRequireGroupsInSchema() {
        String apiId = createApi("cognito-sdl-" + UUID.randomUUID().toString().substring(0, 8));
        startSchema(apiId, """
                type Todo @aws_cognito_user_pools { title: String }
                type Query {
                  todo: Todo @aws_cognito_user_pools
                  secret: String @aws_cognito_user_pools(cognito_groups: ["Admins"])
                }
                """);
        awaitSchemaSuccess(apiId);
    }

    @Test
    void awsAuthOnFieldDefinitionSchemaSucceeds() {
        String apiId = createApi("aws-auth-" + UUID.randomUUID().toString().substring(0, 8));
        startSchema(apiId, "type Query { secret: String @aws_auth(cognito_groups: [\"Admins\"]) }");
        awaitSchemaSuccess(apiId);
    }

    /**
     * Data-plane requests in {@code AWS_IAM} mode must carry a real SigV4 signature; the bare
     * {@code Credential=} header that is enough for the management plane is rejected there.
     */
    private static Map<String, String> iamSignedHeaders(String apiId, String body) throws Exception {
        return AppSyncRequestSigner.signedHeaders(apiId, "localhost:" + RestAssured.port, body,
                "test", "test", "us-east-1", Instant.now());
    }

    private static String createApi(String name) {
        return given()
            .header("Authorization", MGMT_AUTH)
            .contentType("application/json")
            .body("""
                {"name": "%s", "authenticationType": "API_KEY"}
                """.formatted(name))
        .when()
            .post("/v1/apis")
        .then()
            .statusCode(200)
            .extract().path("graphqlApi.apiId");
    }

    private static String createApiKey(String apiId) {
        return given()
            .header("Authorization", MGMT_AUTH)
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/v1/apis/" + apiId + "/apikeys")
        .then()
            .statusCode(200)
            .extract().path("apiKey.id");
    }

    private static void startSchema(String apiId, String definition) {
        String escaped = definition.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
        given()
            .header("Authorization", MGMT_AUTH)
            .contentType("application/json")
            .body("{\"definition\": \"" + escaped + "\"}")
        .when()
            .post("/v1/apis/" + apiId + "/schemacreation")
        .then()
            .statusCode(200);
    }

    private static void awaitSchemaSuccess(String apiId) {
        await().atMost(Duration.ofSeconds(10))
                .pollInterval(Duration.ofMillis(25))
                .until(() -> {
                    String status = given()
                        .header("Authorization", MGMT_AUTH)
                    .when()
                        .get("/v1/apis/" + apiId + "/schemacreation")
                    .then()
                        .statusCode(200)
                        .extract().path("status");
                    return "SUCCESS".equals(status);
                });
    }
}
