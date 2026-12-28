package io.floci.aws.services.amplifyuibuilder;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class AmplifyUiBuilderIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ENVIRONMENT = "/app/duibuilderit/environment/staging";

    @Test
    void themeLifecycle() {
        String id = uiBuilder().body("""
                        {"name":"Dark","values":[{"key":"font","value":{"value":"Inter"}}]}""")
                .when().post(ENVIRONMENT + "/themes")
                .then().statusCode(200)
                .contentType("application/json;charset=utf-8")
                .header("ETag", notNullValue())
                .body("name", equalTo("Dark"))
                .body("tags", anEmptyMap())
                .extract().path("id");
        String theme = ENVIRONMENT + "/themes/" + id;
        uiBuilder().when().get(ENVIRONMENT + "/themes").then().statusCode(200).body("entities", hasSize(1));
        uiBuilder().when().get("/export" + ENVIRONMENT + "/themes").then().statusCode(200)
                .body("entities[0].values[0].key", equalTo("font"));
        uiBuilder().body("{\"values\":[]}").when().patch(theme).then().statusCode(200).body("values", hasSize(0));

        String tags = "/tags/" + URLEncoder.encode("arn:aws:amplifyuibuilder:us-east-1:" + ACCOUNT + ":"
                + theme.substring(1), StandardCharsets.UTF_8);
        uiBuilder().body("{\"tags\":{\"team\":\"web\"}}").when().post(tags)
                .then().statusCode(204).body(emptyString());
        uiBuilder().when().get(tags).then().statusCode(200).body("tags.team", equalTo("web"));
        uiBuilder().queryParam("tagKeys", "team").when().delete(tags).then().statusCode(204);

        uiBuilder().when().delete(theme).then().statusCode(200).body("id", equalTo(id));
        refused(uiBuilder().when().get(theme).then(), 404, "The item specified was not found");
    }

    @Test
    void invalidMemberIsAnsweredWithoutAMessageOfItsOwn() {
        uiBuilder().body("""
                        {"name":"Contact","dataType":{"dataSourceType":"DataStore","dataTypeName":"Post"},
                         "formActionType":"replace","fields":{},"style":{},"sectionalElements":{},
                         "schemaVersion":"1.0"}""")
                .when().post(ENVIRONMENT + "/forms")
                .then().statusCode(400)
                .body("message", nullValue())
                .body("errors.fields.'formToCreate.formActionType'.value", equalTo("replace"));
    }

    @Test
    void flagIsWrittenWithoutABody() {
        uiBuilder().body("{\"newValue\":\"false\"}")
                .when().put(ENVIRONMENT + "/metadata/features/isGraphQLEnabled")
                .then().statusCode(204).body(emptyString());
        uiBuilder().when().get(ENVIRONMENT + "/metadata")
                .then().statusCode(200)
                .body("features.isGraphQLEnabled", equalTo("false"))
                .body("features.autoGenerateForms", equalTo("true"));
    }

    @Test
    void codegenJobOfAnotherDataSourceIsRefusedAsAWhole() {
        String jobs = "/app/duibuildercodegen/environment/staging/codegen-jobs";
        uiBuilder().body("""
                        {"renderConfig":{"react":{}},"genericDataSchema":{"dataSourceType":"Relational","models":{},
                         "enums":{},"nonModels":{}}}""")
                .when().post(jobs)
                .then().statusCode(400)
                .body("message", nullValue())
                .body("errors.fields.codegenJobToCreate.message",
                        containsString("Could not match the intersection against every type."))
                .body("errors.fields.codegenJobToCreate.value.genericDataSchema.dataSourceType",
                        equalTo("Relational"));
        uiBuilder().when().get(jobs).then().statusCode(200).body("entities", hasSize(0));
        refused(uiBuilder().when().get(jobs + "/unknown").then(), 404, "The item specified was not found");
    }

    @Test
    void codeIsExchangedForTokensThatRefresh() {
        String refreshToken = uiBuilder().body("""
                        {"code":"abc","redirectUri":"https://studio.example.com/figma"}""")
                .when().post("/tokens/figma")
                .then().statusCode(200)
                .body("accessToken", notNullValue())
                .extract().path("refreshToken");
        uiBuilder().body("{\"token\":\"" + refreshToken + "\"}").when().post("/tokens/figma/refresh")
                .then().statusCode(200)
                .body("accessToken", notNullValue())
                .body("refreshToken", nullValue());
        refused(uiBuilder().body("{\"token\":\"unknown\"}").when().post("/tokens/figma/refresh").then(), 400,
                "The refresh token is not valid.");
    }

    /** The service's paths are still those of a bucket and its objects for a request signed for S3. */
    @ParameterizedTest
    @ValueSource(strings = {"/export", "/tokens"})
    void bucketNamedLikeAPathStaysInS3(String bucket) {
        s3().when().put(bucket).then().statusCode(200);
        s3().body("in S3").when().put(bucket + "/figma").then().statusCode(200);
        s3().when().get(bucket + "/figma").then().statusCode(200).body(equalTo("in S3"));
        s3().when().get(bucket).then().statusCode(200).body(containsString("ListBucketResult"));
        s3().when().delete(bucket + "/figma").then().statusCode(204);
        s3().when().delete(bucket).then().statusCode(204);
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", auth(ACCOUNT, "s3"));
    }

    private static void refused(ValidatableResponse response, int status, String message) {
        response.statusCode(status).header("x-amzn-errortype", nullValue()).body("message", equalTo(message));
    }

    private static RequestSpecification uiBuilder() {
        return given().urlEncodingEnabled(false).header("Authorization", auth(ACCOUNT, "amplifyuibuilder"))
                .contentType("application/json");
    }
}
