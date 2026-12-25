package io.floci.aws.services.lambda;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.restassured.specification.RequestSpecification;

import java.util.LinkedHashMap;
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

    /** Publishes version 1 of the function {@code name} of {@code account} and points the alias {@code alias} at it. */
    public static void publishVersionAndAlias(String account, String name, String alias) {
        lambda(account).body("{}").post("/2015-03-31/functions/{name}/versions", name).then().statusCode(201);
        lambda(account)
                .body("{\"Name\":\"" + alias + "\",\"FunctionVersion\":\"1\"}")
                .post("/2015-03-31/functions/{name}/aliases", name)
        .then()
                .statusCode(201);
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
