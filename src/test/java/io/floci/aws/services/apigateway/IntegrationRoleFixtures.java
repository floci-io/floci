package io.floci.aws.services.apigateway;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;

/** Roles an API Gateway integration names as its credentials. */
public final class IntegrationRoleFixtures {

    private static final String REGION = "us-east-1";

    private IntegrationRoleFixtures() {
    }

    /** Creates a role {@code service} may assume and returns its ARN. */
    public static String createRole(String account, String service, String sourceArn) {
        String name = "integration-" + UUID.randomUUID().toString().substring(0, 8);
        String condition = sourceArn == null ? ""
                : ",\"Condition\":{\"ArnLike\":{\"aws:SourceArn\":\"" + sourceArn + "\"}}";
        iam(account, Map.of("Action", "CreateRole", "RoleName", name, "AssumeRolePolicyDocument",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\""
                        + service + "\"},\"Action\":\"sts:AssumeRole\"" + condition + "}]}"));
        return "arn:aws:iam::" + account + ":role/" + name;
    }

    /** Adds an inline policy allowing {@code action} on {@code resource}. */
    public static void allow(String roleArn, String action, String resource) {
        allow(roleArn, action, resource, null);
    }

    /**
     * Adds an inline policy allowing {@code action} on {@code resource} under {@code condition}, a policy
     * {@code Condition} object as JSON, or null for none.
     */
    public static void allow(String roleArn, String action, String resource, String condition) {
        String conditionMember = condition == null ? "" : ",\"Condition\":" + condition;
        iam(roleArn.split(":")[4], Map.of("Action", "PutRolePolicy", "RoleName", roleName(roleArn),
                "PolicyName", "allow", "PolicyDocument",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"" + action
                        + "\",\"Resource\":\"" + resource + "\"" + conditionMember + "}]}"));
    }

    public static void deleteRole(String roleArn) {
        String account = roleArn.split(":")[4];
        given().header("Authorization", auth(account)).contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "DeleteRolePolicy", "RoleName", roleName(roleArn), "PolicyName", "allow"))
                .when().post("/");
        iam(account, Map.of("Action", "DeleteRole", "RoleName", roleName(roleArn)));
    }

    private static String roleName(String roleArn) {
        return roleArn.substring(roleArn.lastIndexOf('/') + 1);
    }

    private static void iam(String account, Map<String, String> params) {
        given().header("Authorization", auth(account)).contentType("application/x-www-form-urlencoded")
                .formParams(new HashMap<>(params))
                .when().post("/")
                .then().statusCode(200);
    }

    private static String auth(String account) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20260101/" + REGION
                + "/iam/aws4_request, SignedHeaders=host, Signature=test";
    }
}
