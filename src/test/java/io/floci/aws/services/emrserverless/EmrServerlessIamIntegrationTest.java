package io.floci.aws.services.emrserverless;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EmrServerlessRequests.tagsPath;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * EMR Serverless requests are checked against the caller's policies through its generated routes, at the model's
 * paths, although its route filter moves them onto an internal prefix: as the action of the operation each route
 * names, on the application its path names ({@code arn:aws:emr-serverless:<region>:<account>:/applications/<id>}). A
 * request sent to the prefix itself is checked as the same route.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class EmrServerlessIamIntegrationTest {

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "emr-serverless");

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void callerWithoutPermissionsIsRefusedBeforeAnApplicationIsCreated() throws Exception {
        String name = "iam-none-" + UUID.randomUUID().toString().substring(0, 8);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-")) {
            denied(send(user.signer("emr-serverless"), "POST", "/applications", application(name)),
                    "emr-serverless:CreateApplication");
            denied(send(user.signer("emr-serverless"), "GET", "/applications", null),
                    "emr-serverless:ListApplications");
        }
        send(admin, "GET", "/applications", null).then().statusCode(200).body(not(containsString(name)));
    }

    @Test
    void anApplicationScopedAllowReadsThatApplicationAndRefusesAnother() throws Exception {
        String allowed = createApplication();
        String other = createApplication();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "access",
                allow("\"emr-serverless:GetApplication\"", applicationArn(allowed)))) {
            send(user.signer("emr-serverless"), "GET", "/applications/" + allowed, null).then().statusCode(200)
                    .body("application.applicationId", equalTo(allowed));
            denied(send(user.signer("emr-serverless"), "GET", "/applications/" + other, null),
                    "emr-serverless:GetApplication");
            denied(send(user.signer("emr-serverless"), "DELETE", "/applications/" + allowed, null),
                    "emr-serverless:DeleteApplication");
            send(user.signer("emr-serverless"), "GET", "/_emrserverless/applications/" + allowed, null).then()
                    .statusCode(200).body("application.applicationId", equalTo(allowed));
            denied(send(user.signer("emr-serverless"), "GET", "/_emrserverless/applications/" + other, null),
                    "emr-serverless:GetApplication");
        } finally {
            send(admin, "DELETE", "/applications/" + allowed, null).then().statusCode(200);
            send(admin, "DELETE", "/applications/" + other, null).then().statusCode(200);
        }
    }

    /** Tags a create sends are checked as {@code emr-serverless:TagResource} too, as AWS checks them. */
    @Test
    void tagsOnACreateNeedTagResourceToo() throws Exception {
        String name = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String tagged = application(name).replace("\"type\":\"SPARK\"", "\"type\":\"SPARK\",\"tags\":{\"team\":\"data\"}");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "create", allow(
                "\"emr-serverless:CreateApplication\"", "*"))) {
            denied(send(user.signer("emr-serverless"), "POST", "/applications", tagged), "emr-serverless:TagResource");
        }
        send(admin, "GET", "/applications", null).then().statusCode(200).body(not(containsString(name)));
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "create", allow(
                "[\"emr-serverless:CreateApplication\",\"emr-serverless:TagResource\"]", "*"))) {
            String id = send(user.signer("emr-serverless"), "POST", "/applications", tagged).then().statusCode(200)
                    .extract().path("applicationId");
            send(admin, "DELETE", "/applications/" + id, null).then().statusCode(200);
        }
    }

    /** A job run's execution role is checked as {@code iam:PassRole} before the run starts. */
    @Test
    void aJobRunsExecutionRoleNeedsPassRole() throws Exception {
        String application = createApplication();
        String role = "arn:aws:iam::000000000000:role/emrs-job-" + UUID.randomUUID().toString().substring(0, 8);
        String run = "{\"clientToken\":\"" + UUID.randomUUID() + "\",\"executionRoleArn\":\"" + role
                + "\",\"jobDriver\":{\"sparkSubmit\":{\"entryPoint\":\"s3://bucket/job.py\"}}}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "run", allow(
                "\"emr-serverless:StartJobRun\"", applicationArn(application)))) {
            denied(send(user.signer("emr-serverless"), "POST", "/applications/" + application + "/jobruns", run),
                    "iam:PassRole");
        } finally {
            send(admin, "DELETE", "/applications/" + application, null).then().statusCode(200);
        }
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags EMR Serverless holds on the application a request names, as
     * TagResource leaves them, so an allow on one team's tag lets the caller read that team's application and not
     * another's.
     */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheApplication() throws Exception {
        String tagged = createApplication();
        String other = createApplication();
        send(admin, "POST", tagsPath(applicationArn(tagged)), "{\"tags\":{\"team\":\"data\"}}").then()
                .statusCode(200);
        send(admin, "POST", tagsPath(applicationArn(other)), "{\"tags\":{\"team\":\"web\"}}").then()
                .statusCode(200);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "access",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Action\":\"emr-serverless:GetApplication\",\"Resource\":\"*\","
                        + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}]}")) {
            send(user.signer("emr-serverless"), "GET", "/applications/" + tagged, null).then().statusCode(200);
            denied(send(user.signer("emr-serverless"), "GET", "/applications/" + other, null),
                    "emr-serverless:GetApplication");
        } finally {
            send(admin, "DELETE", "/applications/" + tagged, null).then().statusCode(200);
            send(admin, "DELETE", "/applications/" + other, null).then().statusCode(200);
        }
    }

    /**
     * A GetDashboardForJobRun setting {@code accessSystemProfileLogs} needs emr-serverless:AccessSystemProfileLogs on
     * the job run beside its own action, as the Service Reference lists the action for the operation and botocore names
     * the query's flag after it; one leaving it unset needs only its own. The checks run before the run is looked up,
     * so a caller they allow is told the run does not exist.
     */
    @Test
    void aDashboardWithSystemProfileLogsNeedsAccessSystemProfileLogs() throws Exception {
        String application = createApplication();
        String dashboard = "/applications/" + application + "/jobruns/00missing/dashboard";
        String profile = dashboard + "?accessSystemProfileLogs=true";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "dashboard",
                allow("\"emr-serverless:GetDashboardForJobRun\"", "*"));
             SignedIamUsers.User profiled = SignedIamUsers.createUser(endpoint, "emrs-iam-", "dashboard",
                allow("[\"emr-serverless:GetDashboardForJobRun\",\"emr-serverless:AccessSystemProfileLogs\"]",
                        applicationArn(application) + "/jobruns/*"))) {
            denied(send(user.signer("emr-serverless"), "GET", profile, null),
                    "emr-serverless:AccessSystemProfileLogs");
            send(user.signer("emr-serverless"), "GET", dashboard, null).then().statusCode(404)
                    .body(containsString("ResourceNotFoundException"));
            send(profiled.signer("emr-serverless"), "GET", profile, null).then().statusCode(404)
                    .body(containsString("ResourceNotFoundException"));
        } finally {
            send(admin, "DELETE", "/applications/" + application, null).then().statusCode(200);
        }
    }

    private String createApplication() throws Exception {
        String name = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        return send(admin, "POST", "/applications", application(name)).then().statusCode(200)
                .extract().path("applicationId");
    }

    private static String application(String name) {
        return "{\"name\":\"" + name + "\",\"releaseLabel\":\"emr-6.6.0\",\"type\":\"SPARK\",\"clientToken\":\""
                + UUID.randomUUID() + "\"}";
    }

    private static String applicationArn(String id) {
        return "arn:aws:emr-serverless:us-east-1:000000000000:/applications/" + id;
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }
}
