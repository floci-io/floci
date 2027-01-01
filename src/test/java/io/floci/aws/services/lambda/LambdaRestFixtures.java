package io.floci.aws.services.lambda;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.is;

/** The Lambda REST calls integration tests set functions up with, each signed for an account. */
public final class LambdaRestFixtures {

    private static final String REGION = "us-east-1";

    private LambdaRestFixtures() {
    }

    /** A Lambda REST request signed with {@code accessKeyId}, an account id or an IAM user's access key. */
    public static RequestSpecification lambda(String accessKeyId) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, "lambda"))
                .contentType("application/json");
    }

    /** Creates the function {@code name} of {@code account}, registering its deletion with {@code cleanup}; its ARN. */
    static String createFunction(PartitionCleanup cleanup, String account, String name) {
        String functionArn = createFunction(account, name);
        // 404 where the test deleted it itself.
        cleanup.register(() -> lambda(account).delete("/2015-03-31/functions/{name}", name)
                .then().statusCode(anyOf(is(204), is(404))));
        return functionArn;
    }

    /** Creates the function {@code name} of {@code account}, which the caller deletes; its ARN. */
    public static String createFunction(String account, String name) {
        lambda(account)
                .body("""
                        {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler",
                         "Role":"arn:aws:iam::%s:role/lambda-role"}""".formatted(name, account))
        .when()
                .post("/2015-03-31/functions")
        .then()
                .statusCode(201);
        return "arn:aws:lambda:" + REGION + ":" + account + ":function:" + name;
    }

    /** Every function ListFunctions lists, page by page. */
    static List<Map<String, Object>> listEveryFunction(String functionVersion) {
        List<Map<String, Object>> functions = new ArrayList<>();
        String marker = null;
        do {
            RequestSpecification request = given();
            if (functionVersion != null) {
                request.queryParam("FunctionVersion", functionVersion);
            }
            if (marker != null) {
                request.queryParam("Marker", marker);
            }
            JsonPath page = request.get("/2015-03-31/functions").then().statusCode(200).extract().jsonPath();
            functions.addAll(page.getList("Functions"));
            marker = page.getString("NextMarker");
        } while (marker != null);
        return functions;
    }

    /** Publishes version 1 of the function {@code name} of {@code account} and points the alias {@code alias} at it. */
    public static void publishVersionAndAlias(String account, String name, String alias) {
        lambda(account).body("{}").post("/2015-03-31/functions/{name}/versions", name).then().statusCode(201);
        lambda(account)
                .body("{\"Name\":\"" + alias + "\",\"FunctionVersion\":\"1\"}")
                .post("/2015-03-31/functions/{name}/aliases", name)
        .then()
                .statusCode(201);
    }

    /** Puts {@code zip} at that bucket and key of {@code account}, registering the bucket's removal. */
    static void putCode(PartitionCleanup cleanup, String account, String bucket, String key, byte[] zip) {
        String authorization = EnforcementFixtures.auth(account, "s3");
        int port = RestAssured.port;
        given().header("Authorization", authorization).put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(port, authorization, bucket));
        given().header("Authorization", authorization).body(zip).put("/" + bucket + "/" + key).then().statusCode(200);
    }

    /** UpdateFunctionCode from that bucket and key. */
    static Response updateCodeFromS3(String accessKeyId, String functionArn, String bucket, String key,
                                     boolean dryRun) {
        return lambda(accessKeyId)
                .body(Map.of("S3Bucket", bucket, "S3Key", key, "DryRun", dryRun))
                .put("/2015-03-31/functions/{name}/code", functionArn);
    }

    /** The {@code CodeSha256} the function's own account reads of it. */
    static String codeSha256(String account, String functionArn) {
        return lambda(account).get("/2015-03-31/functions/{name}/configuration", functionArn)
                .then().statusCode(200).extract().path("CodeSha256");
    }

    /** Adds a statement granting {@code lambda:InvokeFunction} unless {@code grant} names another action. */
    public static void addPermission(String account, String functionArn, String qualifier, Map<String, Object> grant) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("StatementId", "s-" + UUID.randomUUID());
        request.put("Action", "lambda:InvokeFunction");
        request.putAll(grant);
        RequestSpecification spec = lambda(account).body(request);
        if (qualifier != null) {
            spec.queryParam("Qualifier", qualifier);
        }
        spec.post("/2015-03-31/functions/{name}/policy", functionArn).then().statusCode(201);
    }
}
