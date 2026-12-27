package io.floci.aws.services.amplify;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class AmplifyIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @Test
    void appBranchAndTagLifecycle() {
        String appId = amplify().body("{\"name\":\"site\",\"tags\":{\"team\":\"web\"}}")
                .when().post("/apps")
                .then().statusCode(200)
                .body("app.name", equalTo("site"))
                .body("app.createTime", instanceOf(Number.class))
                .body("app.productionBranch", nullValue())
                .extract().path("app.appId");
        try {
            String arn = amplify().when().get("/apps/" + appId)
                    .then().statusCode(200)
                    .body("app.defaultDomain", equalTo(appId + ".amplifyapp.com"))
                    .extract().path("app.appArn");
            amplify().when().get("/apps").then().statusCode(200).body("apps.appId", hasItem(appId));

            amplify().body("{\"branchName\":\"feature/login\",\"stage\":\"PRODUCTION\"}")
                    .when().post("/apps/" + appId + "/branches")
                    .then().statusCode(200)
                    .body("branch.branchArn", equalTo(arn + "/branches/feature/login"));
            amplify().urlEncodingEnabled(false).body("{\"description\":\"login\"}")
                    .when().post("/apps/" + appId + "/branches/feature%2Flogin")
                    .then().statusCode(200)
                    .body("branch.description", equalTo("login"))
                    .body("branch.stage", equalTo("PRODUCTION"));
            amplify().when().get("/apps/" + appId + "/branches")
                    .then().statusCode(200).body("branches.branchName", hasItem("feature/login"));
            amplify().when().get("/apps/" + appId)
                    .then().statusCode(200).body("app.productionBranch.branchName", equalTo("feature/login"));

            String tags = "/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8);
            amplify().urlEncodingEnabled(false).body("{\"tags\":{\"env\":\"test\"}}").when().post(tags)
                    .then().statusCode(200).body("$", anEmptyMap());
            amplify().urlEncodingEnabled(false).queryParam("tagKeys", "team").when().delete(tags)
                    .then().statusCode(204).body(emptyString());
            amplify().urlEncodingEnabled(false).when().get(tags)
                    .then().statusCode(200)
                    .body("tags.env", equalTo("test"))
                    .body("tags.team", nullValue());
            amplify().urlEncodingEnabled(false).body("{}").when().post(tags)
                    .then().statusCode(400).body("__type", equalTo("ValidationException"));

            amplify().urlEncodingEnabled(false)
                    .when().delete("/apps/" + appId + "/branches/feature%2Flogin")
                    .then().statusCode(200).body("branch.branchName", equalTo("feature/login"));
        } finally {
            amplify().when().delete("/apps/" + appId).then().statusCode(200);
        }
        amplify().when().get("/apps/" + appId)
                .then().statusCode(404).body("__type", equalTo("NotFoundException"));
    }

    /** The bodies AWS answers, as aws/aws-emulator-evaluation-suite records them in wire/amplify. */
    @Test
    void membersWithoutAValueAreAnsweredAsNull() {
        JsonPath created = amplify().body("{\"name\":\"site\"}").when().post("/apps")
                .then().statusCode(200).extract().jsonPath();
        String appId = created.getString("app.appId");
        try {
            Map<String, Object> app = new HashMap<>(created.getMap("app"));
            app.keySet().removeAll(Set.of("appArn", "appId", "createTime", "defaultDomain", "name", "updateTime"));
            assertEquals(json("""
                    {"autoBranchCreationConfig":null,"autoBranchCreationPatterns":null,"basicAuthCredentials":null,
                     "buildConfiguration":null,"buildSpec":null,"cacheConfig":{"type":"AMPLIFY_MANAGED_NO_COOKIES"},
                     "computeRoleArn":null,"connectionArn":null,"customHeaders":"","customRules":[],"description":null,
                     "enableAutoBranchCreation":false,"enableBasicAuth":false,"enableBranchAutoBuild":false,
                     "enableBranchAutoDeletion":false,"environmentVariables":null,"iamServiceRoleArn":null,
                     "jobConfig":{"buildComputeType":"STANDARD_8GB"},"platform":"WEB","productionBranch":null,
                     "repository":null,"repositoryCloneMethod":null,"tags":null,"wafConfiguration":null,
                     "webhookCreateTime":null}"""), app);
            amplify().when().get("/apps/" + appId).then().statusCode(200).body("app.tags", anEmptyMap());

            Map<String, Object> branch = new HashMap<>(amplify().body("{\"branchName\":\"main\"}")
                    .when().post("/apps/" + appId + "/branches")
                    .then().statusCode(200).extract().jsonPath().getMap("branch"));
            branch.keySet().removeAll(Set.of("branchArn", "createTime", "updateTime"));
            assertEquals(json("""
                    {"activeJobId":null,"associatedResources":null,"backend":{"stackArn":null},
                     "backendEnvironmentArn":null,"basicAuthCredentials":null,"branchName":"main","buildSpec":null,
                     "computeRoleArn":null,"customDomains":null,"description":null,"destinationBranch":null,
                     "displayName":"main","enableAutoBuild":true,"enableBasicAuth":false,"enableNotification":false,
                     "enablePerformanceMode":false,"enablePullRequestPreview":false,"enableSkewProtection":null,
                     "environmentVariables":null,"framework":null,"pullRequestEnvironmentName":null,
                     "sourceBranch":null,"stage":"NONE","tags":null,"thumbnailUrl":null,"totalNumberOfJobs":"0",
                     "ttl":"5"}"""), branch);
            Map<String, Object> page = amplify().when().get("/apps/" + appId + "/branches")
                    .then().statusCode(200).body("branches[0].tags", anEmptyMap()).extract().jsonPath().getMap("$");
            assertEquals(Set.of("branches", "nextToken"), page.keySet());
            amplify().when().delete("/apps/" + appId + "/branches/main")
                    .then().statusCode(200).body("branch.tags", nullValue());
        } finally {
            amplify().when().delete("/apps/" + appId).then().statusCode(200);
        }
    }

    @Test
    void webhookAndBackendEnvironmentLifecycle() {
        String appId = amplify().body("{\"name\":\"site\"}").when().post("/apps")
                .then().statusCode(200).extract().path("app.appId");
        try {
            amplify().body("{\"branchName\":\"main\"}").when().post("/apps/" + appId + "/branches")
                    .then().statusCode(200);
            String webhookId = amplify().body("{\"branchName\":\"main\"}")
                    .when().post("/apps/" + appId + "/webhooks")
                    .then().statusCode(200)
                    .body("webhook.appId", equalTo(appId))
                    .body("webhook.tags", nullValue())
                    .extract().path("webhook.webhookId");
            amplify().body("{\"description\":\"cms\"}").when().post("/webhooks/" + webhookId)
                    .then().statusCode(200).body("webhook.description", equalTo("cms"));
            amplify().when().get("/webhooks/" + webhookId)
                    .then().statusCode(200).body("webhook.branchName", equalTo("main"));
            amplify().when().get("/apps/" + appId + "/webhooks")
                    .then().statusCode(200).body("webhooks.webhookId", hasItem(webhookId));
            amplify().when().delete("/webhooks/" + webhookId).then().statusCode(200);
            amplify().when().get("/webhooks/" + webhookId).then().statusCode(404);

            String environments = "/apps/" + appId + "/backendenvironments";
            amplify().body("{\"environmentName\":\"dev\"}").when().post(environments)
                    .then().statusCode(200).body("backendEnvironment.environmentName", equalTo("dev"));
            amplify().queryParam("environmentName", "dev").when().get(environments)
                    .then().statusCode(200).body("backendEnvironments.environmentName", hasItem("dev"));
            amplify().when().get(environments + "/dev").then().statusCode(200);
            amplify().when().delete(environments + "/dev").then().statusCode(200);
        } finally {
            amplify().when().delete("/apps/" + appId).then().statusCode(200);
        }
    }

    @Test
    void bucketNamedWebhooksStaysWithS3() {
        s3().when().put("/webhooks").then().statusCode(200);
        try {
            s3().body("hello").when().put("/webhooks/a.txt").then().statusCode(200);
            s3().when().get("/webhooks/a.txt").then().statusCode(200).body(equalTo("hello"));
        } finally {
            s3().when().delete("/webhooks/a.txt").then().statusCode(204);
            s3().when().delete("/webhooks").then().statusCode(204);
        }
    }

    @Test
    void bucketNamedAppsStaysWithS3() {
        s3().when().put("/apps").then().statusCode(200);
        try {
            s3().body("hello").when().put("/apps/index.html").then().statusCode(200);
            s3().when().get("/apps/index.html").then().statusCode(200).body(equalTo("hello"));
            amplify().when().get("/apps").then().statusCode(200).body("apps", instanceOf(Iterable.class));
        } finally {
            s3().when().delete("/apps/index.html").then().statusCode(204);
            s3().when().delete("/apps").then().statusCode(204);
        }
    }

    private static Map<String, Object> json(String text) {
        return new JsonPath(text).getMap("$");
    }

    private static RequestSpecification amplify() {
        return given().header("Authorization", auth(ACCOUNT, "amplify")).contentType("application/json");
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", auth(ACCOUNT, "s3")).contentType("text/plain");
    }
}
