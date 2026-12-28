package io.floci.aws.services.amplifygen3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class AmplifyGen3IntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/site";

    @Test
    void appHasItsOwnEnvironmentsVariablesAndTags() {
        String name = "gen3-" + UUID.randomUUID().toString().substring(0, 8);
        String app = "/apps/" + name;
        String arn = create(name).statusCode(200).extract().path("AppArn");
        try {
            refused(create(name), 409, "ConflictException", "App with name '" + name + "' already exists");
            gen3().when().get(app).then().statusCode(200).body("AppArn", equalTo(arn))
                    .body("UpdatedAt", notNullValue()).body("Web", nullValue());
            gen3().when().get("/apps").then().statusCode(200).body("Apps.AppName", hasItem(name));
            given().header("Authorization", auth(ACCOUNT, "amplify")).when().get("/apps").then().statusCode(200)
                    .body("apps.name", not(hasItem(name)));

            gen3().when().get(app + "/environments").then().statusCode(200)
                    .body("Environments.EnvironmentName", contains("preview", "production"));
            gen3().when().get(app + "/environments/production").then().statusCode(200)
                    .body("Type", equalTo("PRODUCTION"))
                    .body("NetworkConfig", anEmptyMap())
                    .body("Web.AccessLogConfig.CloudWatchLogsConfig.SamplingRate", equalTo(5));
            given().header("Authorization", auth(ACCOUNT, "logs")).contentType("application/x-amz-json-1.1")
                    .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
                    .body("{\"logGroupNamePrefix\":\"/aws/amplifygen3/" + name + "/\"}").when().post("/")
                    .then().statusCode(200)
                    .body("logGroups.logGroupName", contains("/aws/amplifygen3/" + name + "/production/access-logs"))
                    .body("logGroups.retentionInDays", contains(7));
            gen3().body("{\"EnvironmentRolePermissionMode\":\"FULL\"}").when().patch(app + "/environments/preview")
                    .then().statusCode(200).body("EnvironmentRolePermissionMode", equalTo("FULL"))
                    .body("EnvironmentName", equalTo("preview"));

            String variables = app + "/environments/preview/environment-variables";
            gen3().body("{\"EnvironmentVariables\":[{\"Key\":\"A\",\"Value\":\"1\",\"Type\":\"PLAINTEXT\"},"
                            + "{\"Key\":\"B\",\"Value\":\"2\",\"Type\":\"SENSITIVE\"}]}")
                    .when().put(variables).then().statusCode(200);
            gen3().when().get(variables).then().statusCode(200)
                    .body("EnvironmentVariables.Key", contains("A", "B"))
                    .body("EnvironmentVariables[0].Value", equalTo("1"))
                    .body("EnvironmentVariables[1].Value", nullValue());
            gen3().queryParam("keys", "A", "B").when().delete(variables).then().statusCode(200);
            gen3().when().get(variables).then().statusCode(200).body("EnvironmentVariables", empty());

            gen3().body("{\"Tags\":{\"stage\":\"blue\"}}").when().post("/tags/{arn}", arn).then().statusCode(200);
            gen3().when().get("/tags/{arn}", arn).then().statusCode(200).body("Tags.stage", equalTo("blue"));
            gen3().queryParam("tagKeys", "stage").when().delete("/tags/{arn}", arn).then().statusCode(200);
            gen3().when().get("/tags/{arn}", arn).then().statusCode(200).body("Tags", anEmptyMap());
        } finally {
            gen3().when().delete(app);
        }
        refused(gen3().when().get(app).then(), 404, "ResourceNotFoundException",
                "App with name '" + name + "' not found");
        refused(gen3().when().get("/tags/{arn}", arn).then(), 404, "ResourceNotFoundException",
                "Resource was not found");
    }

    @Test
    void planViolationsNeedAPlan() {
        refused(gen3().when().get("/violations").then(), 400, "ValidationException",
                "1 validation error detected: Value null at 'targetPlan' failed to satisfy constraint: "
                        + "Member must not be null");
        gen3().queryParam("targetPlan", "PRO").when().get("/violations").then().statusCode(200)
                .body("Violations", notNullValue());
    }

    private static ValidatableResponse create(String name) {
        String environment = "{\"EnvironmentType\":\"%s\",\"EnvironmentPermissionsConfig\":{\"ExecutionRoleArn\":\""
                + ROLE + "\"}}";
        return gen3().body("{\"AppName\":\"" + name + "\",\"DefaultEnvironmentsConfiguration\":["
                        + environment.formatted("PRODUCTION") + "," + environment.formatted("PREVIEW") + "]}")
                .when().post("/apps").then();
    }

    private static void refused(ValidatableResponse answer, int status, String type, String message) {
        answer.statusCode(status).header("x-amzn-errortype", equalTo(type)).body("message", equalTo(message));
    }

    private static RequestSpecification gen3() {
        return given().header("Authorization", auth(ACCOUNT, "amplifygen3")).contentType("application/json");
    }
}
