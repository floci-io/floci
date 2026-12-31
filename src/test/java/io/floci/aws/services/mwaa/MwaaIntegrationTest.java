package io.floci.aws.services.mwaa;

import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.EventRuleQueue;
import io.floci.aws.testing.LogsRequests;
import io.floci.aws.testing.QueryRequests;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import tools.jackson.databind.JsonNode;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * MWAA REST flow against {@code floci.services.mwaa.mock=true} (see test {@code application.yml}),
 * so no Docker daemon is touched. Mirrors {@code EksNodegroupIntegrationTest}'s style: real HTTP
 * calls via RestAssured, ordered because environment state carries across tests.
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MwaaIntegrationTest {

    private static final String JSON = "application/json";
    private static final String ENV = "mwaa-it-env";

    @TestHTTPResource("/")
    URI endpoint;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static String createBody(String extraFields) {
        return "{\"ExecutionRoleArn\":\"arn:aws:iam::000000000000:role/mwaa-execution-role\","
                + "\"SourceBucketArn\":\"arn:aws:s3:::mwaa-it-bucket\","
                + "\"DagS3Path\":\"dags\","
                + "\"NetworkConfiguration\":{\"SubnetIds\":[\"subnet-1\",\"subnet-2\"],\"SecurityGroupIds\":[\"sg-1\"]}"
                + (extraFields != null ? "," + extraFields : "")
                + "}";
    }

    @Test
    @Order(1)
    void createEnvironment() {
        given().contentType(JSON)
                .body(createBody(null))
                .when().put("/environments/" + ENV)
                .then().statusCode(200)
                .body("Arn", containsString("environment/" + ENV))
                .body("Arn", containsString(":airflow:"));
    }

    @Test
    @Order(2)
    void getEnvironmentReturnsDefaultsAndAvailableStatus() {
        given().contentType(JSON)
                .when().get("/environments/" + ENV)
                .then().statusCode(200)
                .body("Environment.Name", equalTo(ENV))
                .body("Environment.Status", equalTo("AVAILABLE"))
                .body("Environment.AirflowVersion", equalTo("3.3.1"))
                .body("Environment.WebserverUrl", notNullValue())
                .body("Environment.NetworkConfiguration.SubnetIds", hasItem("subnet-1"));
    }

    @Test
    @Order(3)
    void createEnvironmentDuplicateFails() {
        given().contentType(JSON)
                .body(createBody(null))
                .when().put("/environments/" + ENV)
                .then().statusCode(400);
    }

    @Test
    @Order(4)
    void listEnvironmentsIncludesCreatedEnvironment() {
        given().contentType(JSON)
                .when().get("/environments")
                .then().statusCode(200)
                .body("Environments", hasItem(ENV));
    }

    @Test
    @Order(4)
    void listEnvironmentsTakesAPageSizeAndAToken() {
        String second = "mwaa-it-page";
        given().contentType(JSON).body(createBody(null))
                .when().put("/environments/" + second)
                .then().statusCode(200);

        String token = given().queryParam("MaxResults", 1)
                .when().get("/environments")
                .then().statusCode(200)
                .body("Environments.size()", equalTo(1))
                .body("NextToken", notNullValue())
                .extract().path("NextToken");
        given().queryParam("MaxResults", 25).queryParam("NextToken", token)
                .when().get("/environments")
                .then().statusCode(200)
                .body("Environments", hasItem(second));
        for (String size : new String[] {"0", "26", "many"}) {
            given().queryParam("MaxResults", size)
                    .when().get("/environments")
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        }

        given().when().delete("/environments/" + second).then().statusCode(200);
    }

    @Test
    @Order(4)
    void aRequestThatBreaksTheModelsConstraintsIsRefused() {
        String[] invalid = {"", "{}", "[]", createBody("\"WebserverAccessMode\":\"PUBLIC\""),
                createBody("\"MaxWorkers\":\"ten\""),
                createBody("\"LoggingConfiguration\":{\"TaskLogs\":{\"Enabled\":true,\"LogLevel\":\"WARN\"}}")};
        for (String body : invalid) {
            given().contentType(JSON).body(body)
                    .when().put("/environments/mwaa-it-invalid")
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        }
        given().contentType(JSON).body(createBody(null))
                .when().put("/environments/1-starts-with-a-digit")
                .then().statusCode(400)
                .body("message", containsString("'name'"));
        given().contentType(JSON).body("{\"Schedulers\":6}")
                .when().patch("/environments/" + ENV)
                .then().statusCode(400)
                .body("message", containsString("'schedulers'"));
        given().contentType(JSON)
                .when().get("/environments/mwaa-it-invalid")
                .then().statusCode(404);
    }

    @Test
    @Order(4)
    void webServerCountsTheMaintenanceWindowAndFileVersionsAreKeptAndUpdated() {
        String name = "mwaa-it-counts";
        given().contentType(JSON).body(createBody(
                        "\"MinWebservers\":3,\"MaxWebservers\":4,\"WeeklyMaintenanceWindowStart\":\"TUE:03:30\","
                                + "\"PluginsS3Path\":\"plugins.zip\",\"PluginsS3ObjectVersion\":\"p1\","
                                + "\"RequirementsS3ObjectVersion\":\"r1\",\"StartupScriptS3ObjectVersion\":\"s1\""))
                .when().put("/environments/" + name)
                .then().statusCode(200);
        given().when().get("/environments/" + name)
                .then().statusCode(200)
                .body("Environment.MinWebservers", equalTo(3))
                .body("Environment.MaxWebservers", equalTo(4))
                .body("Environment.WeeklyMaintenanceWindowStart", equalTo("TUE:03:30"));

        given().contentType(JSON).body("{\"PluginsS3ObjectVersion\":\"p2\",\"MaxWebservers\":5,\"WeeklyMaintenanceWindowStart\":\"SUN:22:00\"}")
                .when().patch("/environments/" + name)
                .then().statusCode(200);
        given().contentType(JSON).body("{\"WeeklyMaintenanceWindowStart\":\"SUN:22:15\"}")
                .when().patch("/environments/" + name)
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"));
        given().when().get("/environments/" + name)
                .then().statusCode(200)
                .body("Environment.MinWebservers", equalTo(3))
                .body("Environment.MaxWebservers", equalTo(5))
                .body("Environment.WeeklyMaintenanceWindowStart", equalTo("SUN:22:00"))
                .body("Environment.PluginsS3ObjectVersion", equalTo("p2"))
                .body("Environment.RequirementsS3ObjectVersion", equalTo("r1"))
                .body("Environment.StartupScriptS3ObjectVersion", equalTo("s1"));

        given().when().delete("/environments/" + name).then().statusCode(200);
    }

    @Test
    @Order(5)
    void updateEnvironmentAppliesMetadataOnlyChange() {
        given().contentType(JSON)
                .body("{\"EnvironmentClass\":\"mw1.large\"}")
                .when().patch("/environments/" + ENV)
                .then().statusCode(200)
                .body("Arn", containsString("environment/" + ENV));

        given().contentType(JSON)
                .when().get("/environments/" + ENV)
                .then().statusCode(200)
                .body("Environment.EnvironmentClass", equalTo("mw1.large"));
    }

    @Test
    @Order(6)
    void updateEnvironmentChangesTheVersionAndOptions() {
        given().contentType(JSON)
                .body("{\"AirflowVersion\":\"3.0.6\",\"AirflowConfigurationOptions\":{\"core.parallelism\":\"8\"},"
                        + "\"WorkerReplacementStrategy\":\"GRACEFUL\"}")
                .when().patch("/environments/" + ENV)
                .then().statusCode(200);

        given().contentType(JSON)
                .when().get("/environments/" + ENV)
                .then().statusCode(200)
                .body("Environment.AirflowVersion", equalTo("3.0.6"))
                .body("Environment.AirflowConfigurationOptions.'core.parallelism'", equalTo("8"))
                .body("Environment.LastUpdate.Status", equalTo("SUCCESS"))
                .body("Environment.LastUpdate.WorkerReplacementStrategy", equalTo("GRACEFUL"))
                .body("Environment.LastUpdate", not(hasKey("Error")));

        given().contentType(JSON)
                .body("{\"AirflowVersion\":\"2.9.3\"}")
                .when().patch("/environments/" + ENV)
                .then().statusCode(400)
                .body("message", equalTo("Airflow version 3.0.6 does not support updates to version 2.9.3"));

        given().contentType(JSON)
                .body("{\"WorkerReplacementStrategy\":\"SOMETIMES\"}")
                .when().patch("/environments/" + ENV)
                .then().statusCode(400)
                .body("message", containsString("enum value set: [FORCED, GRACEFUL]"));
        given().contentType(JSON)
                .when().get("/environments/" + ENV)
                .then().statusCode(200)
                .body("Environment.LastUpdate.WorkerReplacementStrategy", equalTo("GRACEFUL"));
    }

    @Test
    @Order(7)
    void tagResourceUntagResourceAndListTagsForResourceRoundTrip() {
        String arn = given().contentType(JSON)
                .when().get("/environments/" + ENV)
                .then().statusCode(200)
                .extract().path("Environment.Arn");

        given().contentType(JSON)
                .body("{\"Tags\":{\"team\":\"data\",\"env\":\"test\"}}")
                .when().post("/tags/{arn}", arn)
                .then().statusCode(204);

        given().contentType(JSON)
                .when().get("/tags/{arn}", arn)
                .then().statusCode(200)
                .body("Tags.team", equalTo("data"))
                .body("Tags.env", equalTo("test"));

        given().contentType(JSON)
                .queryParam("tagKeys", "env")
                .when().delete("/tags/{arn}", arn)
                .then().statusCode(204);

        given().contentType(JSON)
                .when().get("/tags/{arn}", arn)
                .then().statusCode(200)
                .body("Tags.team", equalTo("data"))
                .body("Tags.env", nullValue());
    }

    @Test
    @Order(8)
    void createWebLoginTokenAndCliTokenReturnOpaqueTokens() {
        given().contentType(JSON)
                .when().post("/webtoken/" + ENV)
                .then().statusCode(200)
                .body("WebToken", notNullValue())
                .body("WebServerHostname", notNullValue());

        given().contentType(JSON)
                .when().post("/clitoken/" + ENV)
                .then().statusCode(200)
                .body("CliToken", notNullValue())
                .body("WebServerHostname", notNullValue());
    }

    @Test
    @Order(7)
    void aWebLoginTokenNamesTheIdentityThatAskedForIt() throws Exception {
        assertEquals("root", iamIdentity("test"));
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "mwaa-login-")) {
            assertEquals("user/" + user.name(), iamIdentity(user.accessKeyId()));
        }

        String role = "mwaa-login-" + UUID.randomUUID().toString().substring(0, 8);
        QueryRequests.request("test", "iam", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"AWS\":\"*\"},\"Action\":\"sts:AssumeRole\"}]}")
                .when().post("/").then().statusCode(200);
        try {
            String session = QueryRequests.request("test", "sts", "AssumeRole")
                    .formParam("RoleArn", "arn:aws:iam::000000000000:role/" + role)
                    .formParam("RoleSessionName", "your-name")
                    .when().post("/").then().statusCode(200)
                    .extract().path("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId");
            assertEquals("assumed-role/" + role + "/your-name", iamIdentity(session));
        } finally {
            QueryRequests.request("test", "iam", "DeleteRole").formParam("RoleName", role)
                    .when().post("/").then().statusCode(200);
        }
    }

    private static String iamIdentity(String accessKeyId) {
        return given().contentType(JSON)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + accessKeyId
                        + "/20261022/us-east-1/airflow/aws4_request, SignedHeaders=host, Signature=abc")
                .when().post("/webtoken/" + ENV)
                .then().statusCode(200)
                .extract().path("IamIdentity");
    }

    @Test
    @Order(8)
    void invokeRestApiValidatesItsInputAndNeedsAnAirflow() {
        String valid = "{\"Path\":\"/dags\",\"Method\":\"GET\",\"QueryParameters\":{\"paused\":false}}";
        String[] invalid = {"{\"Method\":\"GET\"}", "{\"Path\":\"/dags\"}", "{\"Path\":\"\",\"Method\":\"GET\"}",
                "{\"Path\":\"/" + "d".repeat(64) + "\",\"Method\":\"GET\"}",
                "{\"Path\":\"/dags\",\"Method\":\"HEAD\"}",
                "{\"Path\":\"/dags\",\"Method\":\"GET\",\"QueryParameters\":[1]}"};
        for (String body : invalid) {
            given().contentType(JSON).body(body)
                    .when().post("/restapi/" + ENV)
                    .then().statusCode(400)
                    .body("__type", equalTo("ValidationException"));
        }

        given().contentType(JSON).body("{\"Method\":\"HEAD\"}")
                .when().post("/restapi/" + ENV)
                .then().statusCode(400)
                .body("message", equalTo("2 validation errors detected: Value null at 'path' failed to satisfy "
                        + "constraint: Member must not be null; Value 'HEAD' at 'method' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [GET, PUT, POST, PATCH, DELETE]"));

        given().contentType(JSON).body(valid)
                .when().post("/restapi/mwaa-it-missing")
                .then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));

        given().contentType(JSON).body(valid)
                .when().post("/restapi/" + ENV)
                .then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", containsString("mock mode"));
    }

    @Test
    @Order(12)
    void anEnabledLogTypeHasALogGroupThatOutlivesTheEnvironment() {
        String name = "mwaa-it-logs-" + UUID.randomUUID().toString().substring(0, 8);
        String taskGroup = "airflow-" + name + "-Task";
        given().contentType(JSON)
                .body(createBody("\"LoggingConfiguration\":{\"TaskLogs\":{\"Enabled\":true,\"LogLevel\":\"INFO\"},"
                        + "\"WorkerLogs\":{\"Enabled\":false,\"LogLevel\":\"INFO\"}}"))
                .when().put("/environments/" + name)
                .then().statusCode(200);
        try {
            given().contentType(JSON).when().get("/environments/" + name)
                    .then().statusCode(200)
                    .body("Environment.LoggingConfiguration.TaskLogs.CloudWatchLogGroupArn",
                            equalTo("arn:aws:logs:us-east-1:000000000000:log-group:" + taskGroup + ":*"))
                    .body("Environment.LoggingConfiguration.WorkerLogs.Enabled", equalTo(false))
                    .body("Environment.LoggingConfiguration.WorkerLogs.CloudWatchLogGroupArn", nullValue());
            assertEquals(List.of(taskGroup), logGroups(name));

            given().contentType(JSON)
                    .body("{\"LoggingConfiguration\":{\"SchedulerLogs\":{\"Enabled\":true,\"LogLevel\":\"ERROR\"}}}")
                    .when().patch("/environments/" + name)
                    .then().statusCode(200);
        } finally {
            given().when().delete("/environments/" + name).then().statusCode(200);
        }

        assertEquals(List.of("airflow-" + name + "-Scheduler", taskGroup), logGroups(name));
    }

    /** The key is returned as given, holds the environment's grants while there is one, and encrypts its log group. */
    @Test
    void aCustomerKeyEncryptsTheEnvironment() {
        String name = "mwaa-it-kms-" + UUID.randomUUID().toString().substring(0, 8);
        String keyArn = kms("CreateKey", "{}").getString("KeyMetadata.Arn");
        String keyId = keyArn.substring(keyArn.indexOf("key/") + "key/".length());
        String logging = "\"LoggingConfiguration\":{\"TaskLogs\":{\"Enabled\":true,\"LogLevel\":\"INFO\"}}";
        try {
            given().contentType(JSON).body(createBody("\"KmsKey\":\"" + keyId + "\"," + logging))
                    .when().put("/environments/" + name).then().statusCode(200);
            given().when().get("/environments/" + name)
                    .then().statusCode(200).body("Environment.KmsKey", equalTo(keyId));
            assertThat(grantNames(keyId), containsInAnyOrder("mwaa-grant-for-env-mgmt-role-" + name,
                    "mwaa-grant-for-lambda-exec-" + name, "mwaa-grant-for-cfn-mgmt-" + name,
                    "mwaa-fargate-access-for-" + name));
            LogsRequests.logs("DescribeLogGroups", "{\"logGroupNamePrefix\":\"airflow-" + name + "-\"}")
                    .then().statusCode(200).body("logGroups.kmsKeyId", equalTo(List.of(keyArn)));

            given().when().delete("/environments/" + name).then().statusCode(200);
            assertEquals(List.of(), grantNames(keyId));
        } finally {
            given().when().delete("/environments/" + name);
            LogsRequests.logs("DeleteLogGroup", "{\"logGroupName\":\"airflow-" + name + "-Task\"}");
            deleteKey(keyId);
        }
    }

    @Test
    void anAliasOrAMultiRegionKeyIsRefused() {
        String name = "mwaa-it-no-kms-" + UUID.randomUUID().toString().substring(0, 8);
        String alias = "alias/" + name;
        String multiRegion = kms("CreateKey", "{\"MultiRegion\":true}").getString("KeyMetadata.KeyId");
        try {
            kms("CreateAlias", "{\"AliasName\":\"" + alias + "\",\"TargetKeyId\":\"" + multiRegion + "\"}");
            for (String refused : List.of(alias, multiRegion)) {
                given().contentType(JSON).body(createBody("\"KmsKey\":\"" + refused + "\""))
                        .when().put("/environments/" + name)
                        .then().statusCode(400).body("__type", equalTo("ValidationException"));
            }
            given().when().get("/environments/" + name).then().statusCode(404);
        } finally {
            kmsResponse("DeleteAlias", "{\"AliasName\":\"" + alias + "\"}");
            deleteKey(multiRegion);
        }
    }

    private static void deleteKey(String keyId) {
        kms("ScheduleKeyDeletion", "{\"KeyId\":\"" + keyId + "\",\"PendingWindowInDays\":7}");
    }

    private static List<String> grantNames(String keyId) {
        return kms("ListGrants", "{\"KeyId\":\"" + keyId + "\"}").getList("Grants.Name");
    }

    private static JsonPath kms(String action, String body) {
        return kmsResponse(action, body).then().statusCode(200).extract().jsonPath();
    }

    private static Response kmsResponse(String action, String body) {
        return given().contentType("application/x-amz-json-1.1").header("X-Amz-Target", "TrentService." + action)
                .body(body).when().post("/");
    }

    private static List<String> logGroups(String environment) {
        return LogsRequests.logs("DescribeLogGroups", "{\"logGroupNamePrefix\":\"airflow-" + environment + "-\"}")
                .then().statusCode(200).extract().jsonPath().getList("logGroups.logGroupName");
    }

    @Test
    @Order(9)
    void deleteEnvironment() {
        given().contentType(JSON)
                .when().delete("/environments/" + ENV)
                .then().statusCode(200);

        given().contentType(JSON)
                .when().get("/environments/" + ENV)
                .then().statusCode(404);
    }

    @Test
    @Order(10)
    void everySupportedAirflowVersionRoundTrips() {
        String[] versions = {"3.3.1", "3.2.1", "3.0.6", "2.11.2", "2.11.0", "2.10.5", "2.10.3", "2.10.1",
                "2.9.3", "2.9.2", "2.8.4", "2.8.1", "2.7.2"};
        for (String version : versions) {
            String name = "mwaa-it-v" + version.replace(".", "");
            given().contentType(JSON)
                    .body(createBody("\"AirflowVersion\":\"" + version + "\""))
                    .when().put("/environments/" + name)
                    .then().statusCode(200);

            given().contentType(JSON)
                    .when().get("/environments/" + name)
                    .then().statusCode(200)
                    .body("Environment.AirflowVersion", equalTo(version));

            given().contentType(JSON)
                    .when().delete("/environments/" + name)
                    .then().statusCode(200);
        }
    }

    @Test
    @Order(11)
    void unsupportedAirflowVersionIsRejected() {
        given().contentType(JSON)
                .body(createBody("\"AirflowVersion\":\"1.10.15\""))
                .when().put("/environments/mwaa-it-bad-version")
                .then().statusCode(400);

        given().contentType(JSON)
                .when().get("/environments/mwaa-it-bad-version")
                .then().statusCode(404);
    }

    @Test
    void endpointManagementIsReturnedAndIsCustomerOrService() {
        String name = "mwaa-it-service-endpoints";
        given().contentType(JSON).body(createBody(null))
                .when().put("/environments/" + name).then().statusCode(200);
        try {
            given().when().get("/environments/" + name)
                    .then().statusCode(200).body("Environment.EndpointManagement", equalTo("SERVICE"));
        } finally {
            given().when().delete("/environments/" + name);
        }
        given().contentType(JSON).body(createBody("\"EndpointManagement\":\"OTHER\""))
                .when().put("/environments/mwaa-it-other-endpoints")
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void identityCenterConfigurationIsReturnedAndChangedButNotRemoved() {
        String name = "mwaa-it-identity-center";
        String portal = "https://example.awsapps.com/start";
        given().contentType(JSON).body(createBody("\"AirflowVersion\":\"3.3.1\",\"IdentityCenterConfiguration\":"
                        + "{\"StartUrl\":\"" + portal + "\",\"IdentityStoreId\":\"d-1234567890\"}"))
                .when().put("/environments/" + name).then().statusCode(200);
        try {
            given().contentType(JSON).body("{\"IdentityCenterConfiguration\":{\"IdentityStoreId\":\"d-0987654321\"}}")
                    .when().patch("/environments/" + name).then().statusCode(200);
            given().when().get("/environments/" + name).then().statusCode(200)
                    .body("Environment.IdentityCenterConfiguration.StartUrl", equalTo(portal))
                    .body("Environment.IdentityCenterConfiguration.IdentityStoreId", equalTo("d-0987654321"));
            given().contentType(JSON).body("{\"WebserverAccessMode\":\"PRIVATE_ONLY\"}")
                    .when().patch("/environments/" + name)
                    .then().statusCode(400).body("__type", equalTo("ValidationException"));
        } finally {
            given().when().delete("/environments/" + name);
        }
    }

    @Test
    void teamsAreReturnedAndChangedByName() {
        String name = "mwaa-it-teams";
        given().contentType(JSON).body(createBody("\"AirflowVersion\":\"3.3.1\",\"IdentityCenterConfiguration\":"
                        + "{\"StartUrl\":\"https://example.awsapps.com/start\",\"IdentityStoreId\":\"d-1234567890\"},"
                        + "\"Teams\":{\"analytics\":{\"SourceBucketArn\":\"arn:aws:s3:::team-bucket\","
                        + "\"DagS3Path\":\"analytics/\"}}"))
                .when().put("/environments/" + name).then().statusCode(200);
        try {
            given().contentType(JSON).body("{\"Teams\":{\"AddOrUpdate\":{\"ml-ops\":{\"SourceBucketArn\":"
                            + "\"arn:aws:s3:::team-bucket\",\"DagS3Path\":\"ml-ops/\"}},\"Remove\":[\"analytics\"]}}")
                    .when().patch("/environments/" + name).then().statusCode(200);
            given().when().get("/environments/" + name).then().statusCode(200)
                    .body("Environment.Teams.size()", equalTo(1))
                    .body("Environment.Teams.'ml-ops'.SourceBucketArn", equalTo("arn:aws:s3:::team-bucket"))
                    .body("Environment.Teams.'ml-ops'.DagS3Path", equalTo("ml-ops/"));
            given().contentType(JSON).body("{\"Teams\":{\"Remove\":[\"a\"]}}")
                    .when().patch("/environments/" + name)
                    .then().statusCode(400).body("__type", equalTo("ValidationException"));
        } finally {
            given().when().delete("/environments/" + name);
        }
    }

    /** As the user guide's Lambda function does it: the PENDING event names the services to create endpoints to. */
    @Test
    void anEnvironmentGoesOnOnceTheEndpointsItsPendingEventNamesAreCreated() {
        String account = "000000000000";
        String region = "ap-southeast-3";
        String name = "mwaa-it-endpoints-" + UUID.randomUUID().toString().substring(0, 8);
        String authorization = "AWS4-HMAC-SHA256 Credential=AKID/20261223/" + region
                + "/airflow/aws4_request, SignedHeaders=host, Signature=abc";
        String vpcId = Ec2Requests.ec2("CreateVpc", account, region).formParam("CidrBlock", "10.41.0.0/16")
                .when().post("/").then().statusCode(200).extract().path("CreateVpcResponse.vpc.vpcId");
        List<String> subnetIds = List.of(subnet(account, region, vpcId, "10.41.1.0/24"),
                subnet(account, region, vpcId, "10.41.2.0/24"));
        String body = createBody("\"EndpointManagement\":\"CUSTOMER\",\"WebserverAccessMode\":\"PRIVATE_ONLY\"")
                .replace("\"subnet-1\",\"subnet-2\"", "\"" + String.join("\",\"", subnetIds) + "\"");
        try (EventRuleQueue queue = EventRuleQueue.route(region, "mwaa-pending",
                "{\"source\":[\"aws.airflow\"],\"detail\":{\"status\":[\"PENDING\"]}}")) {
            given().header("Authorization", authorization).contentType(JSON).body(body)
                    .when().put("/environments/" + name).then().statusCode(200);
            List<JsonNode> events = new ArrayList<>();
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                events.addAll(queue.drain());
                return !events.isEmpty();
            });
            JsonNode detail = events.getFirst().path("detail");
            given().header("Authorization", authorization).when().get("/environments/" + name)
                    .then().statusCode(200)
                    .body("Environment.Status", equalTo("PENDING"))
                    .body("Environment.DatabaseVpcEndpointService",
                            equalTo(detail.path("databaseVpcEndpointService").asString()))
                    .body("Environment.WebserverVpcEndpointService",
                            equalTo(detail.path("webserverVpcEndpointService").asString()));

            for (String service : List.of("databaseVpcEndpointService", "webserverVpcEndpointService")) {
                Ec2Requests.ec2("CreateVpcEndpoint", account, region).formParam("VpcId", vpcId)
                        .formParam("VpcEndpointType", "Interface")
                        .formParam("ServiceName", detail.path(service).asString())
                        .formParam("SubnetId.1", subnetIds.get(0)).formParam("SubnetId.2", subnetIds.get(1))
                        .when().post("/").then().statusCode(200);
            }

            await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                    given().header("Authorization", authorization).when().get("/environments/" + name)
                            .then().statusCode(200).body("Environment.Status", equalTo("AVAILABLE"))
                            .body("Environment.EndpointManagement", equalTo("CUSTOMER")));
        } finally {
            given().header("Authorization", authorization).when().delete("/environments/" + name);
        }
    }

    private static String subnet(String account, String region, String vpcId, String cidrBlock) {
        return Ec2Requests.ec2("CreateSubnet", account, region).formParam("VpcId", vpcId)
                .formParam("CidrBlock", cidrBlock)
                .when().post("/").then().statusCode(200).extract().path("CreateSubnetResponse.subnet.subnetId");
    }

    /** In a Region no other test has an environment in, so the rule sees only this one's events. */
    @Test
    void statusChangesReachAnEventBridgeRule() throws Exception {
        String region = "eu-south-2";
        String name = "events-env";
        String authorization = "AWS4-HMAC-SHA256 Credential=AKID/20261223/" + region
                + "/airflow/aws4_request, SignedHeaders=host, Signature=abc";
        try (EventRuleQueue queue = EventRuleQueue.route(region, "mwaa-events",
                "{\"source\":[\"aws.airflow\"],\"detail-type\":[\"MWAA Environment Status Change\"]}")) {
            given().header("Authorization", authorization).contentType(JSON).body(createBody(null))
                    .when().put("/environments/" + name).then().statusCode(200);
            given().header("Authorization", authorization)
                    .when().delete("/environments/" + name).then().statusCode(200);

            List<JsonNode> events = new ArrayList<>();
            await().atMost(Duration.ofSeconds(20)).until(() -> {
                events.addAll(queue.drain());
                return events.size() >= 4;
            });

            assertThat(events.stream().map(event -> event.path("detail").path("status").asString()).toList(),
                    containsInAnyOrder("CREATING", "AVAILABLE", "DELETING", "DELETED"));
            String arn = "arn:aws:airflow:" + region + ":000000000000:environment/" + name;
            for (JsonNode event : events) {
                assertEquals(region, event.path("region").asString());
                assertEquals("000000000000", event.path("account").asString());
                assertEquals(arn, event.path("resources").path(0).asString());
                assertEquals(arn, event.path("detail").path("arn").asString());
            }
        }
    }
}
