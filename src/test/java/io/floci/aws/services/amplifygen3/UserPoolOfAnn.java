package io.floci.aws.services.amplifygen3;

import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.startsWith;

/** A user pool with the user Ann, and a client that signs her in at its page. */
record UserPoolOfAnn(String id, String clientId, String clientSecret, String callback) implements AutoCloseable {

    static final String EMAIL = "ann.pool@example.com";
    private static final Pattern HIDDEN_FIELD =
            Pattern.compile("<input type=\"hidden\" name=\"([^\"]*)\" value=\"([^\"]*)\">");

    static UserPoolOfAnn create(String name, String callback) {
        String pool = cognito("CreateUserPool", "{\"PoolName\":\"" + name + "\"}").getString("UserPool.Id");
        JsonPath client = cognito("CreateUserPoolClient", "{\"UserPoolId\":\"" + pool + "\","
                + "\"ClientName\":\"site\",\"GenerateSecret\":true,\"AllowedOAuthFlowsUserPoolClient\":true,"
                + "\"AllowedOAuthFlows\":[\"code\"],\"AllowedOAuthScopes\":[\"openid\",\"email\",\"profile\"],"
                + "\"SupportedIdentityProviders\":[\"COGNITO\"],\"CallbackURLs\":[\"" + callback + "\"]}");
        cognito("AdminCreateUser", "{\"UserPoolId\":\"" + pool + "\",\"Username\":\"ann\",\"UserAttributes\":"
                + "[{\"Name\":\"email\",\"Value\":\"" + EMAIL + "\"}]}");
        cognito("AdminSetUserPassword", "{\"UserPoolId\":\"" + pool + "\",\"Username\":\"ann\","
                + "\"Password\":\"Perm1234!\",\"Permanent\":true}");
        return new UserPoolOfAnn(pool, client.getString("UserPoolClient.ClientId"),
                client.getString("UserPoolClient.ClientSecret"), callback);
    }

    /** Signs in at the page of the pool, which the location names by Floci's base URL, and gives where that leads. */
    String signIn(String location) {
        String login = given().redirects().follow(false).urlEncodingEnabled(false).when().get(pathOf(location)).then()
                .statusCode(302).extract().header("Location");
        Response page = given().urlEncodingEnabled(false).when().get(pathOf(login));
        RequestSpecification form = given().redirects().follow(false).cookies(page.getCookies());
        Matcher field = HIDDEN_FIELD.matcher(page.asString());
        while (field.find()) {
            form.formParam(field.group(1), field.group(2).replace("&amp;", "&"));
        }
        return form.formParam("username", "ann").formParam("password", "Perm1234!").when()
                .post("/cognito-idp/login").then().statusCode(302).header("Location", startsWith(callback + "?"))
                .extract().header("Location");
    }

    static String pathOf(String url) {
        return url.replaceFirst("^https?://[^/]+", "");
    }

    @Override
    public void close() {
        cognito("DeleteUserPool", "{\"UserPoolId\":\"" + id + "\"}");
    }

    private static JsonPath cognito(String action, String body) {
        String type = "application/x-amz-json-1.1";
        String answer = given().header("Authorization", auth("000000000000", "cognito-idp"))
                .header("X-Amz-Target", "AWSCognitoIdentityProviderService." + action)
                .config(RestAssuredConfig.config().encoderConfig(EncoderConfig.encoderConfig()
                        .encodeContentTypeAs(type, ContentType.TEXT))).contentType(type).body(body)
                .when().post("/").then().statusCode(200).extract().asString();
        return JsonPath.from(answer.isEmpty() ? "{}" : answer);
    }
}
