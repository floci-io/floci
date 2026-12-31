package io.floci.aws.services.cloudformation;

import static io.restassured.RestAssured.given;

/**
 * What the CloudFormation integration tests share to write an SSM parameter and read back one a stack wrote.
 */
final class SsmParameterTestSupport {

    private static final String DEFAULT_ACCOUNT = "test";
    private static final String SSM_AUTH = auth(DEFAULT_ACCOUNT);

    private SsmParameterTestSupport() {
    }

    static void putParameter(String name) {
        putParameter(name, "foreign");
    }

    static void putParameter(String name, String value) {
        putParameter(DEFAULT_ACCOUNT, name, value);
    }

    static void putParameter(String account, String name, String value) {
        given().contentType("application/x-amz-json-1.1").header("Authorization", auth(account))
                .header("X-Amz-Target", "AmazonSSM.PutParameter")
                .body("""
                        {"Name":"%s","Value":"%s","Type":"String","Overwrite":true}
                        """.formatted(name, value))
                .when().post("/").then().statusCode(200);
    }

    static String parameterValue(String name) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("Authorization", SSM_AUTH)
                .header("X-Amz-Target", "AmazonSSM.GetParameter")
                .body("{\"Name\":\"" + name + "\"}")
                .when().post("/").then().statusCode(200)
                .extract().jsonPath().getString("Parameter.Value");
    }

    private static String auth(String account) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20260205/us-east-1/ssm/aws4_request";
    }
}
