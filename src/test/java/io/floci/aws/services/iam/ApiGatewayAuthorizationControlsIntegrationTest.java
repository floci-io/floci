package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * API Gateway checks some management calls for more than the action of their HTTP method. A resource policy a call sets
 * needs {@code apigateway:UpdateRestApiPolicy}, whether the request gives it as a member, a patch of {@code /policy},
 * or the {@code x-amazon-apigateway-policy} of the OpenAPI definition it imports; a domain's mutual TLS needs
 * {@code apigateway:AddCertificateToDomain}, and removing it {@code apigateway:RemoveCertificateFromDomain}; tags
 * {@code apigateway:PATCH} on the resource they go on; and a v1 create's tags {@code apigateway:PUT} where v1's
 * {@code TagResource} checks it, on {@code /tags/} and the ARN of what it makes, URL-encoded. The generated companions
 * and tag-on-create tables give each, from the Service Reference's operations joined to botocore and the Service
 * Authorization Reference's descriptions.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayAuthorizationControlsIntegrationTest {

    private static final String ADMIN = "test";
    private static final String POLICY = "{\\\"Version\\\":\\\"2012-10-17\\\",\\\"Statement\\\":[]}";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Each user's access key ID, by user name. */
    private final Map<String, String> keys = new HashMap<>();

    @Test
    void aPolicyPatchNeedsUpdateRestApiPolicyOnTheApi() {
        String apiId = createRestApi();
        String user = user("apigw-policy-patch");

        policy(user, allow("apigateway:PATCH", "*"));
        refused("apigateway:UpdateRestApiPolicy", send(user, "PATCH", "/restapis/" + apiId,
                patch("replace", "/policy", POLICY)));
        send(user, "PATCH", "/restapis/" + apiId, patch("replace", "/description", "d")).statusCode(200);

        policy(user, allow("apigateway:PATCH", "*") + ","
                + allow("apigateway:UpdateRestApiPolicy", "arn:aws:apigateway:*::/restapis/" + apiId));
        send(user, "PATCH", "/restapis/" + apiId, patch("replace", "/policy", POLICY)).statusCode(200);
    }

    /** The reference gives UpdateRestApiPolicy the RestApis type, which a create is checked on. */
    @Test
    void anApiCreatedWithAPolicyNeedsUpdateRestApiPolicyWhereTheCreateIsChecked() {
        String user = user("apigw-policy-create");
        String withPolicy = "{\"name\":\"apigw-controls-" + suffix() + "\",\"policy\":\"" + POLICY + "\"}";

        policy(user, allow("apigateway:POST", "*"));
        refused("apigateway:UpdateRestApiPolicy", send(user, "POST", "/restapis", withPolicy));
        created(send(user, "POST", "/restapis", "{\"name\":\"apigw-controls-" + suffix() + "\"}"), "/restapis/");

        policy(user, allow("apigateway:POST", "*") + ","
                + allow("apigateway:UpdateRestApiPolicy", "arn:aws:apigateway:*::/restapis/*"));
        refused("apigateway:UpdateRestApiPolicy", send(user, "POST", "/restapis", withPolicy));

        policy(user, allow("apigateway:POST", "*") + ","
                + allow("apigateway:UpdateRestApiPolicy", "arn:aws:apigateway:*::/restapis"));
        created(send(user, "POST", "/restapis", withPolicy), "/restapis/");
    }

    @Test
    void anImportedDefinitionGivingAPolicyNeedsUpdateRestApiPolicy() {
        String user = user("apigw-policy-import");
        String json = "{\"openapi\":\"3.0.1\",\"info\":{\"title\":\"apigw-controls-" + suffix()
                + "\",\"version\":\"1\"},\"paths\":{},\"x-amazon-apigateway-policy\":"
                + "{\"Version\":\"2012-10-17\",\"Statement\":[]}}";
        String yaml = "openapi: 3.0.1\ninfo:\n  title: apigw-controls-" + suffix() + "\n  version: '1'\npaths: {}\n"
                + "x-amazon-apigateway-policy:\n  Version: '2012-10-17'\n  Statement: []\n";
        String without = "{\"openapi\":\"3.0.1\",\"info\":{\"title\":\"apigw-controls-" + suffix()
                + "\",\"version\":\"1\"},\"paths\":{}}";

        policy(user, allow("apigateway:POST", "*"));
        refused("apigateway:UpdateRestApiPolicy", send(user, "POST", "/restapis?mode=import", json));
        refused("apigateway:UpdateRestApiPolicy", send(user, "POST", "/restapis?mode=import", yaml));
        created(send(user, "POST", "/restapis?mode=import", without), "/restapis/");

        policy(user, allow("apigateway:POST", "*") + "," + allow("apigateway:UpdateRestApiPolicy", "*"));
        created(send(user, "POST", "/restapis?mode=import", json), "/restapis/");
    }

    /**
     * Tags need {@code apigateway:PATCH} on the resource they go on, named in the path, or, on the bare {@code /tags}
     * Floci also serves as v1's {@code TagResource} and {@code UntagResource}, in the body or the query.
     */
    @Test
    void tagsNeedPatchOnTheResourceTheyGoOn() {
        String apiId = createRestApi();
        String arn = "arn:aws:apigateway:us-east-1::/restapis/" + apiId;
        String tags = "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
        String bare = "{\"resourceArn\":\"" + arn + "\",\"tags\":{\"team\":\"blue\"}}";
        String bareUntag = "/tags?resourceArn=" + URLEncoder.encode(arn, StandardCharsets.UTF_8) + "&tagKeys=team";
        String user = user("apigw-tags-patch");

        policy(user, allow("apigateway:PUT", "*") + "," + allow("apigateway:POST", "*") + ","
                + allow("apigateway:DELETE", "*"));
        refused("apigateway:PATCH", send(user, "PUT", tags, "{\"tags\":{\"team\":\"blue\"}}"));
        refused("apigateway:PATCH", send(user, "DELETE", tags + "?tagKeys=team", ""));
        refused("apigateway:PATCH", send(user, "POST", "/tags", bare));
        refused("apigateway:PATCH", send(user, "DELETE", bareUntag, ""));

        policy(user, allow("apigateway:PUT", "*") + "," + allow("apigateway:POST", "*") + ","
                + allow("apigateway:DELETE", "*") + ","
                + allow("apigateway:PATCH", "arn:aws:apigateway:*::/restapis/" + apiId));
        send(user, "PUT", tags, "{\"tags\":{\"team\":\"blue\"}}").statusCode(not(403));
        send(user, "DELETE", tags + "?tagKeys=team", "").statusCode(not(403));
        send(user, "POST", "/tags", bare).statusCode(200);
        send(user, "DELETE", bareUntag, "").statusCode(not(403));
    }

    @Test
    void aV1CreateCarryingTagsNeedsPutOnTheTagsOfWhatItMakes() {
        String user = user("apigw-tags-create");
        String domain = "controls-" + suffix() + ".example.com";
        String body = "{\"domainName\":\"" + domain + "\",\"regionalCertificateArn\":"
                + "\"arn:aws:acm:us-east-1:000000000000:certificate/controls\","
                + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]},\"tags\":{\"team\":\"blue\"}}";
        String tagsOfDomain = "arn:aws:apigateway:*::/tags/"
                + URLEncoder.encode("arn:aws:apigateway:us-east-1::/domainnames/" + domain, StandardCharsets.UTF_8);

        policy(user, allow("apigateway:POST", "*"));
        refused("apigateway:PUT", send(user, "POST", "/domainnames", body));

        policy(user, allow("apigateway:POST", "*") + ","
                + allow("apigateway:PUT", "arn:aws:apigateway:*::/domainnames/*"));
        refused("apigateway:PUT", send(user, "POST", "/domainnames", body));

        policy(user, allow("apigateway:POST", "*") + "," + allow("apigateway:PUT", "arn:aws:apigateway:*::/tags/*")
                + "," + deny("apigateway:PUT", tagsOfDomain));
        refused("apigateway:PUT", send(user, "POST", "/domainnames", body));

        policy(user, allow("apigateway:POST", "*") + "," + allow("apigateway:PUT", tagsOfDomain));
        send(user, "POST", "/domainnames", body).statusCode(201);
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/domainnames/" + domain));
    }

    @Test
    void aV2CreateCarryingTagsNeedsNoMoreThanItsOwnPost() {
        String user = user("apigw-tags-v2");

        policy(user, allow("apigateway:POST", "*"));
        String apiId = send(user, "POST", "/v2/apis", "{\"name\":\"apigw-controls-" + suffix()
                + "\",\"protocolType\":\"HTTP\",\"tags\":{\"team\":\"blue\"}}").statusCode(201).extract().path("apiId");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/v2/apis/" + apiId));
    }

    /**
     * Floci also serves API Gateway v2 as JSON 1.1, by an {@code AmazonApiGatewayV2.} target, whose request names no
     * API version: it is v2's all the same, served by v2, and its tags need no {@code apigateway:PUT}.
     */
    @Test
    void aV2CreateCarryingTagsOverJsonNeedsNoPut() {
        String user = user("apigw-tags-v2-json");
        policy(user, allow("apigateway:*", "*"));
        String apiId = send(user, "POST", "/v2/apis", "{\"name\":\"apigw-controls-" + suffix()
                + "\",\"protocolType\":\"HTTP\"}").statusCode(201).extract().path("apiId");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/v2/apis/" + apiId));

        policy(user, allow("apigateway:*", "*") + "," + deny("apigateway:PUT", "*"));
        given().header("Authorization", auth(keys.get(user), "apigateway"))
                .header("X-Amz-Target", "AmazonApiGatewayV2.CreateStage")
                .contentType("application/x-amz-json-1.1")
                .body(("{\"ApiId\":\"" + apiId + "\",\"StageName\":\"dev\",\"Tags\":{\"team\":\"blue\"}}")
                        .getBytes(StandardCharsets.UTF_8))
                .post("/").then().statusCode(201);
    }

    /** v2's tags sent as JSON name the resource in the body's {@code ResourceArn}, and need PATCH on it as well. */
    @Test
    void aV2TagSentAsJsonNeedsPatchOnTheResource() {
        String user = user("apigw-tags-v2-json-patch");
        policy(user, allow("apigateway:*", "*"));
        String apiId = send(user, "POST", "/v2/apis", "{\"name\":\"apigw-controls-" + suffix()
                + "\",\"protocolType\":\"HTTP\"}").statusCode(201).extract().path("apiId");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/v2/apis/" + apiId));
        String arn = "arn:aws:apigateway:us-east-1::/apis/" + apiId;

        policy(user, allow("apigateway:*", "*") + "," + deny("apigateway:PATCH", arn));
        refusedJson("apigateway:PATCH", json(user, "TagResource",
                "{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"team\":\"blue\"}}"));
        refusedJson("apigateway:PATCH", json(user, "UntagResource",
                "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"team\"]}"));

        policy(user, allow("apigateway:*", "*"));
        json(user, "TagResource", "{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"team\":\"blue\"}}")
                .statusCode(not(403));
        json(user, "UntagResource", "{\"ResourceArn\":\"" + arn + "\",\"TagKeys\":[\"team\"]}")
                .statusCode(not(403));
    }

    @Test
    void aDomainWithMutualTlsNeedsAddCertificateToDomain() {
        String user = user("apigw-mtls");
        String domain = "controls-" + suffix() + ".example.com";
        String body = "{\"domainName\":\"" + domain + "\",\"regionalCertificateArn\":"
                + "\"arn:aws:acm:us-east-1:000000000000:certificate/controls\","
                + "\"endpointConfiguration\":{\"types\":[\"REGIONAL\"]},"
                + "\"mutualTlsAuthentication\":{\"truststoreUri\":\"s3://controls/truststore.pem\"}}";

        policy(user, allow("apigateway:POST", "*"));
        refused("apigateway:AddCertificateToDomain", send(user, "POST", "/domainnames", body));

        policy(user, allow("apigateway:POST", "*") + ","
                + allow("apigateway:AddCertificateToDomain", "arn:aws:apigateway:*::/domainnames"));
        send(user, "POST", "/domainnames", body).statusCode(201);
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway"))
                .delete("/domainnames/" + domain));

        policy(user, allow("apigateway:PATCH", "*"));
        refused("apigateway:RemoveCertificateFromDomain", send(user, "PATCH", "/domainnames/" + domain,
                patch("remove", "/mutualTlsAuthentication", "")));
        send(user, "PATCH", "/domainnames/" + domain, patch("replace", "/securityPolicy", "TLS_1_2"))
                .statusCode(not(403));
    }

    private String createRestApi() {
        return created(given()
                .header("Authorization", auth(ADMIN, "apigateway"))
                .contentType("application/json")
                .body("{\"name\":\"apigw-controls-" + suffix() + "\"}")
                .when().post("/restapis")
                .then(), "/restapis/");
    }

    /** The id of what a request created, deleted by the admin once the test ends. */
    private String created(ValidatableResponse response, String path) {
        String id = response.statusCode(201).extract().path("id");
        cleanup.register(() -> given().header("Authorization", auth(ADMIN, "apigateway")).delete(path + id));
        return id;
    }

    private ValidatableResponse send(String user, String method, String path, String body) {
        return given().urlEncodingEnabled(false)
                .header("Authorization", auth(keys.get(user), "apigateway"))
                .contentType("application/json").body(body)
                .request(method, path).then();
    }

    private static String patch(String op, String path, String value) {
        return "{\"patchOperations\":[{\"op\":\"" + op + "\",\"path\":\"" + path + "\""
                + (value.isEmpty() ? "" : ",\"value\":\"" + value + "\"") + "}]}";
    }

    /** A v2 operation the user sends as JSON 1.1, as Floci also serves v2. */
    private ValidatableResponse json(String user, String operation, String body) {
        return given().header("Authorization", auth(keys.get(user), "apigateway"))
                .header("X-Amz-Target", "AmazonApiGatewayV2." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body.getBytes(StandardCharsets.UTF_8))
                .post("/").then();
    }

    private static void refused(String action, ValidatableResponse response) {
        response.statusCode(403)
                .body(containsString("AccessDeniedException"))
                .body(containsString(action));
    }

    /** A refusal sent as JSON 1.1, whose protocol answers an {@code AccessDeniedException} with a 400. */
    private static void refusedJson(String action, ValidatableResponse response) {
        response.statusCode(400)
                .body(containsString("AccessDeniedException"))
                .body(containsString("not authorized to perform: " + action));
    }

    private static String allow(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String deny(String action, String resource) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    /** Replaces the user's one inline policy. */
    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ADMIN, "iam"), user, "p",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    private String user(String name) {
        String userName = name + "-" + suffix();
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"), userName)
                .accessKeyId();
        keys.put(userName, accessKeyId);
        return userName;
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }
}
