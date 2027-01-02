package io.floci.aws.services.codedeploy;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.RestAssuredJsonUtils.awsAction;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
class CodeDeployRevisionIntegrationTest {

    private static final String GITHUB =
            "{'revisionType':'GitHub','gitHubLocation':{'repository':'acme/site','commitId':'abc123'}}";
    private static final String APP_SPEC =
            "{'revisionType':'AppSpecContent','appSpecContent':{'content':'version: 0.0'}}";

    private static final List<String> APPLICATIONS = new ArrayList<>();

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void deleteApplications() {
        APPLICATIONS.forEach(name -> call("DeleteApplication", "{'applicationName':'" + name + "'}"));
        APPLICATIONS.clear();
    }

    @Test
    void aRegisteredRevisionIsReadByItsLocation() {
        String app = application();
        register(app, s3("builds", "web.zip", ",'eTag':'e1'"), "first").then().statusCode(200);

        get(app, s3("builds", "web.zip", ",'eTag':'e1'")).then().statusCode(200)
                .body("applicationName", equalTo(app))
                .body("revision.s3Location.key", equalTo("web.zip"))
                .body("revisionInfo.description", equalTo("first"))
                .body("revisionInfo.registerTime", notNullValue())
                .body("revisionInfo.firstUsedTime", nullValue())
                .body("revisionInfo.deploymentGroups", empty());
        rejected(get(app, s3("builds", "web.zip", "")), "RevisionDoesNotExistException",
                "The named revision does not exist with the user or AWS account.");

        register(app, s3("builds", "web.zip", ",'eTag':'e1'"), "second").then().statusCode(200);
        get(app, s3("builds", "web.zip", ",'eTag':'e1'")).then()
                .body("revisionInfo.description", equalTo("second"));
        list(app, "").body("revisions", hasSize(1));
    }

    @Test
    void aRevisionThatNamesNoLocationIsRefused() {
        String app = application();
        rejected(call("RegisterApplicationRevision", "{'applicationName':'" + app + "'}"), "RevisionRequiredException",
                "The revision ID was not specified.");
        for (String malformed : List.of("{}", "{'revisionType':'S3'}", "{'revisionType':'Zip'}",
                "{'revisionType':'S3','s3Location':{'bucket':'b'}}",
                "{'revisionType':'S3','s3Location':{'bucket':'b','key':'k','bundleType':'rar'}}",
                "{'revisionType':'GitHub','gitHubLocation':{'repository':'acme/site'}}")) {
            rejected(register(app, malformed, "x"), "InvalidRevisionException",
                "The revision was specified in an invalid format.");
        }
        String absent = "absent-" + UUID.randomUUID();
        rejected(register(absent, GITHUB, "x"), "ApplicationDoesNotExistException",
                "No application found for name: " + absent);
    }

    @Test
    void aDeploymentRegistersItsRevisionAndTargetsItsGroup() {
        String app = application();
        group(app, "prod");
        String deploymentId = deploy(app, "prod", APP_SPEC);

        get(app, APP_SPEC).then().statusCode(200)
                .body("revision.appSpecContent.content", equalTo("version: 0.0"))
                .body("revision.appSpecContent.sha256", notNullValue())
                .body("revisionInfo.description",
                        equalTo("Application revision registered by Deployment ID: " + deploymentId))
                .body("revisionInfo.firstUsedTime", notNullValue())
                .body("revisionInfo.deploymentGroups", contains("prod"));
        call("GetDeploymentGroup", "{'applicationName':'" + app + "','deploymentGroupName':'prod'}").then()
                .body("deploymentGroupInfo.targetRevision.revisionType", equalTo("AppSpecContent"));

        deploy(app, "prod", GITHUB);
        get(app, APP_SPEC).then().body("revisionInfo.deploymentGroups", empty());
        list(app, ",'deployed':'include'").body("revisions.revisionType", contains("GitHub"));
        list(app, ",'deployed':'exclude'").body("revisions.revisionType", contains("AppSpecContent"));
    }

    @Test
    void revisionsAreListedByBucketPrefixTimeAndPage() {
        String app = application();
        register(app, GITHUB, "x").then().statusCode(200);
        for (int i = 0; i < 101; i++) {
            register(app, s3(i == 0 ? "other" : "builds", "web/" + i, ""), "x").then().statusCode(200);
        }

        list(app, ",'s3Bucket':'other'").body("revisions.s3Location.key", contains("web/0"));
        list(app, ",'s3Bucket':'builds','s3KeyPrefix':'web/9'").body("revisions", hasSize(11));
        list(app, ",'sortBy':'registerTime','sortOrder':'ascending'").body("revisions", hasSize(100));
        String token = list(app, ",'sortBy':'registerTime','sortOrder':'descending'")
                .body("revisions", hasSize(100)).extract().path("nextToken");
        list(app, ",'sortBy':'registerTime','sortOrder':'descending','nextToken':'" + token + "'")
                .body("revisions", hasSize(2)).body("nextToken", nullValue());

        rejected(listing(app, ",'nextToken':'" + token + "'"), "InvalidNextTokenException",
                "Invalid nextToken.");
        rejected(listing(app, ",'sortBy':'name'"), "InvalidSortByException",
                "The column name to sort by is either not present or was specified in an invalid format.");
        rejected(listing(app, ",'sortOrder':'up'"), "InvalidSortOrderException",
                "The sort order was specified in an invalid format.");
        rejected(listing(app, ",'deployed':'maybe'"), "InvalidDeployedStateFilterException",
                "The deployed state filter was specified in an invalid format.");
        rejected(listing(app, ",'s3KeyPrefix':'web'"), "BucketNameFilterRequiredException",
                "A bucket name is required, but was not provided.");
    }

    @Test
    void aBatchReturnsTheRegisteredRevisions() {
        String app = application();
        register(app, GITHUB, "kept").then().statusCode(200);

        batch(app, GITHUB + "," + APP_SPEC).then().statusCode(200)
                .body("applicationName", equalTo(app))
                .body("errorMessage", equalTo(""))
                .body("revisions", hasSize(1))
                .body("revisions[0].revisionLocation.gitHubLocation.commitId", equalTo("abc123"))
                .body("revisions[0].genericRevisionInfo.description", equalTo("kept"));
        rejected(batch(app, ""), "RevisionRequiredException",
                "The revision ID was not specified.");
        rejected(batch(app, IntStream.range(0, 26).mapToObj(i -> GITHUB).collect(Collectors.joining(","))),
                "BatchLimitExceededException",
                "The maximum number of revisions allowed for this request (25) was exceeded.");
    }

    @Test
    void aRenamedApplicationKeepsItsGroupsAndRevisionsAndADeletedOneDropsThem() {
        String app = application();
        String renamed = app + "-renamed";
        APPLICATIONS.add(renamed);
        group(app, "prod");
        deploy(app, "prod", GITHUB);
        call("UpdateApplication", "{'applicationName':'" + app + "','newApplicationName':'" + renamed + "'}")
                .then().statusCode(200);

        get(renamed, GITHUB).then().statusCode(200).body("revisionInfo.deploymentGroups", contains("prod"));
        call("GetDeploymentGroup", "{'applicationName':'" + renamed + "','deploymentGroupName':'prod'}").then()
                .statusCode(200).body("deploymentGroupInfo.applicationName", equalTo(renamed));

        call("DeleteApplication", "{'applicationName':'" + renamed + "'}").then().statusCode(200);
        call("CreateApplication", "{'applicationName':'" + renamed + "'}").then().statusCode(200);
        list(renamed, "").body("revisions", empty());
    }

    @Test
    void aDeploymentTargetIsReadByItsId() {
        String app = application();
        group(app, "prod");
        String deploymentId = deploy(app, "prod", APP_SPEC);

        rejected(call("GetDeploymentTarget", "{'targetId':'t'}"), "DeploymentIdRequiredException",
                "At least one deployment ID must be specified.");
        rejected(call("GetDeploymentTarget", "{'deploymentId':'d-ABSENT000','targetId':'t'}"),
                "DeploymentDoesNotExistException",
                "The deployment d-ABSENT000 could not be found");
        rejected(call("GetDeploymentTarget", "{'deploymentId':'" + deploymentId + "'}"),
                "DeploymentTargetIdRequiredException",
                "A deployment target ID was not provided.");
        rejected(call("GetDeploymentTarget", "{'deploymentId':'" + deploymentId + "','targetId':'t'}"),
                "DeploymentTargetDoesNotExistException",
                "The provided target ID does not belong to the attempted deployment.");
    }

    @Test
    void anAccountHoldsNoGitHubConnectionAndNoExternallyLinkedResource() {
        call("ListGitHubAccountTokenNames", "{}").then().statusCode(200).body("tokenNameList", empty());
        rejected(call("DeleteGitHubAccountToken", "{}"), "GitHubAccountTokenNameRequiredException",
                "The call is missing a required GitHub account connection name.");
        rejected(call("DeleteGitHubAccountToken", "{'tokenName':'mine'}"), "GitHubAccountTokenDoesNotExistException",
                "No GitHub account connection exists with the named specified in the call.");
        call("DeleteResourcesByExternalId", "{'externalId':'stack'}").then().statusCode(200);
    }

    private static Response call(String action, String body) {
        return awsAction("CodeDeploy_20141006", action, body.replace('\'', '"'));
    }

    private static void rejected(Response response, String code, String message) {
        response.then().statusCode(400).body("__type", equalTo(code)).body("message", equalTo(message));
    }

    private static String application() {
        String name = "app-" + UUID.randomUUID();
        call("CreateApplication", "{'applicationName':'" + name + "','computePlatform':'Server'}")
                .then().statusCode(200);
        APPLICATIONS.add(name);
        return name;
    }

    private static void group(String app, String name) {
        call("CreateDeploymentGroup", "{'applicationName':'" + app + "','deploymentGroupName':'" + name
                + "','serviceRoleArn':'arn:aws:iam::000000000000:role/codedeploy'}").then().statusCode(200);
    }

    private static String deploy(String app, String group, String revision) {
        return call("CreateDeployment", "{'applicationName':'" + app + "','deploymentGroupName':'" + group
                + "','revision':" + revision + "}").then().statusCode(200).extract().path("deploymentId");
    }

    private static String s3(String bucket, String key, String more) {
        return "{'revisionType':'S3','s3Location':{'bucket':'" + bucket + "','key':'" + key
                + "','bundleType':'zip'" + more + "}}";
    }

    private static Response register(String app, String revision, String description) {
        return call("RegisterApplicationRevision", "{'applicationName':'" + app + "','description':'" + description
                + "','revision':" + revision + "}");
    }

    private static Response get(String app, String revision) {
        return call("GetApplicationRevision", "{'applicationName':'" + app + "','revision':" + revision + "}");
    }

    private static Response batch(String app, String revisions) {
        return call("BatchGetApplicationRevisions", "{'applicationName':'" + app + "','revisions':[" + revisions
                + "]}");
    }

    private static Response listing(String app, String more) {
        return call("ListApplicationRevisions", "{'applicationName':'" + app + "'" + more + "}");
    }

    private static ValidatableResponse list(String app, String more) {
        return listing(app, more).then().statusCode(200);
    }
}
