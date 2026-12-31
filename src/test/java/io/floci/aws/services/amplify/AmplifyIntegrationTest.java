package io.floci.aws.services.amplify;

import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.config.ProxyPeerConnections;
import io.floci.aws.testing.ZipFixtures;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.WafV2Requests.waf;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.anEmptyMap;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.instanceOf;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class AmplifyIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI baseUri;

    @Inject
    ProxyPeerAddresses peers;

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

    /** The web ACL is made and associated in us-east-1, as CloudFront's are, whichever Region the app is in. */
    @Test
    void webAclOfAnAppIsReportedUntilItIsDisassociated() {
        JsonPath created = amplify("eu-west-1").body("{\"name\":\"site\"}").when().post("/apps")
                .then().statusCode(200).extract().jsonPath();
        String app = "/apps/" + created.getString("app.appId");
        String resource = "\"ResourceArn\":\"" + created.getString("app.appArn") + "\"";
        String global = "\"Name\":\"amplify-" + UUID.randomUUID() + "\",\"Scope\":\"CLOUDFRONT\"";
        String deleteAcl = null;
        try {
            JsonPath acl = waf("CreateWebACL", "us-east-1", "{" + global + ",\"DefaultAction\":{\"Allow\":{}},"
                    + "\"VisibilityConfig\":{\"SampledRequestsEnabled\":true,\"CloudWatchMetricsEnabled\":true,"
                    + "\"MetricName\":\"amplify\"}}").statusCode(200).extract().jsonPath();
            String aclArn = acl.getString("Summary.ARN");
            deleteAcl = "{" + global + ",\"Id\":\"" + acl.getString("Summary.Id") + "\",\"LockToken\":\""
                    + acl.getString("Summary.LockToken") + "\"}";
            String associate = "{\"WebACLArn\":\"" + aclArn + "\"," + resource + "}";

            waf("AssociateWebACL", "us-east-1", associate).statusCode(200);
            amplify("eu-west-1").when().get(app).then().statusCode(200)
                    .body("app.wafConfiguration.webAclArn", equalTo(aclArn))
                    .body("app.wafConfiguration.wafStatus", equalTo("ASSOCIATION_SUCCESS"));
            waf("GetWebACLForResource", "us-east-1", "{" + resource + "}").statusCode(200)
                    .body("WebACL.ARN", equalTo(aclArn));

            waf("DisassociateWebACL", "us-east-1", "{" + resource + "}").statusCode(200);
            amplify("eu-west-1").when().get(app).then().statusCode(200).body("app.wafConfiguration", nullValue());

            waf("AssociateWebACL", "us-east-1", associate).statusCode(200);
            waf("DeleteWebACL", "us-east-1", deleteAcl).statusCode(400)
                    .body("__type", equalTo("WAFAssociatedItemException"));
            amplify("eu-west-1").when().delete(app).then().statusCode(200)
                    .body("app.wafConfiguration.webAclArn", equalTo(aclArn));
            waf("DeleteWebACL", "us-east-1", deleteAcl).statusCode(200);
        } finally {
            // Both are gone already when nothing above failed.
            amplify("eu-west-1").when().delete(app);
            if (deleteAcl != null) {
                waf("DeleteWebACL", "us-east-1", deleteAcl);
            }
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
            String url = amplify().when().get("/webhooks/" + webhookId).then().extract().path("webhook.webhookUrl");
            // Its app has no repository, which only a call that was let in gets to hear.
            for (String host : List.of(URI.create(url).getHost(), "webhooks.amplify.us-east-1.localhost.floci.io")) {
                given().header("Host", host).when().post(pathOf(url)).then().statusCode(400)
                        .body("message", startsWith("Operation not supported for app"));
                given().header("Host", host).when().post(pathOf(url.replace("&token=", "&token=0"))).then()
                        .statusCode(403);
            }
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

    @Test
    void uploadedZipIsDeployed() {
        String branch = "/apps/" + appWithBranch() + "/branches/main";
        try {
            amplify().body("{\"jobType\":\"RELEASE\"}").when().post(branch + "/jobs").then().statusCode(400)
                    .body("message", startsWith("Operation not supported for app that was not connected"));
            String url = amplify().body("{}").when().post(branch + "/deployments")
                    .then().statusCode(200)
                    .body("jobId", equalTo("1"))
                    .body("fileUploadUrls", nullValue())
                    .extract().path("zipUploadUrl");
            assertTrue(url.contains("/main/0000000001/DEPLOY/artifacts.zip?"), url);
            amplify().body("{\"jobId\":\"1\"}").when().post(branch + "/deployments/start")
                    .then().statusCode(400).body("message", startsWith("Deployment file has not been uploaded"));

            presigned(url).body(ZipFixtures.zipOf("index.html", "<html></html>")).when().put(pathOf(url))
                    .then().statusCode(200);
            Map<String, Object> started = amplify().body("{\"jobId\":\"1\"}").when()
                    .post(branch + "/deployments/start")
                    .then().statusCode(200).extract().jsonPath().getMap("jobSummary");
            assertTrue(((String) started.remove("jobArn")).endsWith("/branches/main/jobs/0000000001"));
            assertEquals(json("""
                    {"commitId":null,"commitMessage":null,"commitTime":null,"endTime":null,"jobId":"1","jobType":null,
                     "sourceUrl":null,"sourceUrlType":null,"startTime":null,"status":"PENDING"}"""), started);

            JsonPath job = finished(branch, "1");
            assertEquals("SUCCEED", job.getString("job.summary.status"));
            assertEquals(List.of("DEPLOY", "VERIFY"), job.getList("job.steps.stepName"));
            String logUrl = job.getString("job.steps[0].logUrl");
            presigned(logUrl).when().get(pathOf(logUrl))
                    .then().statusCode(200).body(containsString("Deployed 1 files"));
            String artifactsUrl = job.getString("job.steps[0].artifactsUrl");
            presigned(artifactsUrl).when().get(pathOf(artifactsUrl)).then().statusCode(200);
            amplify().when().get(branch).then().statusCode(200)
                    .body("branch.activeJobId", equalTo("0000000001"))
                    .body("branch.totalNumberOfJobs", equalTo("0"))
                    .body("branch.lastJobNumber", nullValue());
            amplify().when().get(branch + "/jobs/1/artifacts").then().statusCode(200).body("artifacts", empty());
            amplify().when().get("/artifacts/none")
                    .then().statusCode(404).body("message", equalTo("Artifact none not found."));
            amplify().when().delete(branch + "/jobs/1").then().statusCode(200);
            amplify().when().get(branch + "/jobs/1")
                    .then().statusCode(404).body("message", equalTo("Job 1 not found."));
        } finally {
            amplify().when().delete(branch.substring(0, branch.indexOf("/branches"))).then().statusCode(200);
        }
    }

    @Test
    void deployedSiteIsServedAtItsHost() throws IOException {
        String appId = appWithBranch();
        String branch = "/apps/" + appId + "/branches/main";
        String host = "main." + appId + ".amplifyapp.com";
        s3().when().put("/amplify-site-source").then().statusCode(200);
        try {
            s3().body("<html>home</html>").when().put("/amplify-site-source/index.html").then().statusCode(200);
            s3().body("body{}").when().put("/amplify-site-source/styles/main.css").then().statusCode(200);
            visitor(host).when().get("/").then().statusCode(404);
            amplify().body(source("s3://amplify-site-source/", "BUCKET_PREFIX"))
                    .when().post(branch + "/deployments/start").then().statusCode(200);
            assertEquals("SUCCEED", finished(branch, "1").getString("job.summary.status"));

            String etag = visitor(host).when().get("/").then().statusCode(200)
                    .contentType(startsWith("text/html")).body(equalTo("<html>home</html>")).extract().header("ETag");
            visitor(host).header("If-None-Match", etag).when().get("/").then().statusCode(304);
            visitor("main." + appId + ".amplifyapp.localhost.floci.io:4566").when().head("/index.html")
                    .then().statusCode(200).header("Content-Length", "17");
            visitor(host).when().get("/legacy.css").then().statusCode(404);
            visitor("other." + appId + ".amplifyapp.com").when().get("/").then().statusCode(404);
            s3().when().put("/pages.amplifyapp.com").then().statusCode(200);
            s3().header("Host", "pages.amplifyapp.com.s3.localhost.floci.io").body("bucket").when().put("/a.txt")
                    .then().statusCode(200);
            s3().when().get("/pages.amplifyapp.com/a.txt").then().statusCode(200).body(equalTo("bucket"));
            given().when().get("/_amplify-site").then().statusCode(404);

            amplify().body("""
                    {"customRules":[{"source":"/legacy.css","target":"/styles/main.css","status":"301"},
                                    {"source":"/assets/<*>","target":"/styles/<*>","status":"200"}],
                     "customHeaders":"[{\\"pattern\\":\\"**/*\\",\
                     \\"headers\\":[{\\"key\\":\\"X-Probe\\",\\"value\\":\\"on\\"}]}]"}""")
                    .when().post("/apps/" + appId).then().statusCode(200);
            assertLogged(appId, host);
            assertLoggedThroughTheTlsProxy(appId, host);
            visitor(host).when().get("/legacy.css").then().statusCode(301).header("Location", "/styles/main.css");
            visitor(host).when().get("/assets/main.css").then().statusCode(200)
                    .contentType(startsWith("text/css")).header("X-Probe", "on").body(equalTo("body{}"));

            amplify().body("{\"enableBasicAuth\":true,\"basicAuthCredentials\":\"dXNlcjpwYXNz\"}")
                    .when().post(branch).then().statusCode(200);
            visitor(host).when().get("/").then().statusCode(401).header("WWW-Authenticate", startsWith("Basic"));
            visitor(host).header("Authorization", "Basic dXNlcjpwYXNz").when().get("/").then().statusCode(200);
            visitor(host).header("Authorization", "Basic dXNlcjp3cm9uZw==").when().get("/").then().statusCode(401);
        } finally {
            amplify().when().delete("/apps/" + appId).then().statusCode(200);
            s3().when().delete("/pages.amplifyapp.com/a.txt");
            s3().when().delete("/pages.amplifyapp.com");
            s3().when().delete("/amplify-site-source/index.html").then().statusCode(204);
            s3().when().delete("/amplify-site-source/styles/main.css").then().statusCode(204);
            s3().when().delete("/amplify-site-source").then().statusCode(204);
        }
    }

    @Test
    void customDomainLeadsToItsBranch() {
        String appId = appWithBranch();
        String domains = "/apps/" + appId + "/domains";
        String zoneId = route53().body("""
                <CreateHostedZoneRequest xmlns="https://route53.amazonaws.com/doc/2013-04-01/">
                  <Name>amplify-custom.test</Name><CallerReference>%s</CallerReference>
                </CreateHostedZoneRequest>""".formatted(appId)).when().post("/2013-04-01/hostedzone")
                .then().statusCode(201).extract().xmlPath().getString("CreateHostedZoneResponse.HostedZone.Id");
        try {
            amplify().body("""
                    {"domainName":"amplify-custom.test",
                     "subDomainSettings":[{"prefix":"www","branchName":"main"}]}""").when().post(domains)
                    .then().statusCode(200).body("domainAssociation.domainStatus", equalTo("CREATING"));
            amplify().when().get(domains + "/amplify-custom.test").then().statusCode(200)
                    .body("domainAssociation.domainStatus", equalTo("AVAILABLE"))
                    .body("domainAssociation.subDomains[0].dnsRecord", startsWith("www CNAME d"));
            amplify().when().get(domains).then().statusCode(200)
                    .body("domainAssociations.domainName", equalTo(List.of("amplify-custom.test")));
            amplify().when().get("/apps/" + appId + "/branches/main").then().statusCode(200)
                    .body("branch.customDomains", equalTo(List.of("www.amplify-custom.test")));
            route53().when().get("/2013-04-01" + zoneId + "/rrset").then().statusCode(200)
                    .body(containsString("<Name>www.amplify-custom.test.</Name>"));

            // Reached, though nothing was deployed: the password is asked for.
            amplify().body("{\"enableBasicAuth\":true,\"basicAuthCredentials\":\"dXNlcjpwYXNz\"}")
                    .when().post("/apps/" + appId + "/branches/main").then().statusCode(200);
            visitor("www.amplify-custom.test").when().get("/").then().statusCode(401);

            amplify().body("{\"subDomainSettings\":[]}").when().post(domains + "/amplify-custom.test")
                    .then().statusCode(200).body("domainAssociation.updateStatus", equalTo("PENDING_DEPLOYMENT"));
            amplify().when().delete(domains + "/amplify-custom.test").then().statusCode(200);
            amplify().when().get(domains + "/amplify-custom.test").then().statusCode(404);
        } finally {
            amplify().when().delete("/apps/" + appId).then().statusCode(200);
            route53().when().delete("/2013-04-01" + zoneId).then().statusCode(200);
        }
    }

    @Test
    void filesOfAFileMapAreUploadedOneByOne() {
        String branch = "/apps/" + appWithBranch() + "/branches/main";
        try {
            Map<String, String> urls = amplify()
                    .body("{\"fileMap\":{\"index.html\":\"4d2b6c1f0e9a8b7c6d5e4f3a2b1c0d9e\"}}")
                    .when().post(branch + "/deployments")
                    .then().statusCode(200)
                    .body("zipUploadUrl", nullValue())
                    .extract().path("fileUploadUrls");
            String url = urls.get("index.html");
            presigned(url).body("<html></html>".getBytes(StandardCharsets.UTF_8)).when().put(pathOf(url))
                    .then().statusCode(200);
            amplify().body("{\"jobId\":\"1\"}").when().post(branch + "/deployments/start").then().statusCode(200);

            assertEquals("SUCCEED", finished(branch, "1").getString("job.summary.status"));
        } finally {
            amplify().when().delete(branch.substring(0, branch.indexOf("/branches"))).then().statusCode(200);
        }
    }

    @Test
    void deploymentFromS3IsRefusedAsRecordedUntilItsSourceIsRight() {
        String branch = "/apps/" + appWithBranch() + "/branches/main";
        s3().when().put("/amplify-source").then().statusCode(200);
        try {
            s3().body("<html></html>").when().put("/amplify-source/src/index.html").then().statusCode(200);
            assertSourceRefused(branch, "s3://amplify-source/src/", "bucket_prefix", "1 validation error detected: "
                    + "Value 'bucket_prefix' at 'sourceUrlType' failed to satisfy constraint: Member must satisfy enum "
                    + "value set: [ZIP, BUCKET_PREFIX]");
            assertSourceRefused(branch, "s3://amplify-source/", "BUCKET_PREFIX",
                    "The bucket must have an index.html file at the path provided in the sourceUrl");
            assertSourceRefused(branch, "s3://amplify-source/src", "BUCKET_PREFIX",
                    "The s3 sourceUrl must end with '/'");
            assertSourceRefused(branch, "s3://amplify-source/src/index.zip", "ZIP", "The provided S3 source URL is not "
                    + "valid, please make sure the specified bucket and object exists.");

            amplify().body(source("s3://amplify-source/src/", "BUCKET_PREFIX"))
                    .when().post(branch + "/deployments/start")
                    .then().statusCode(200)
                    .body("jobSummary.jobId", equalTo("1"))
                    .body("jobSummary.sourceUrlType", equalTo("BUCKET_PREFIX"));
            assertEquals("SUCCEED", finished(branch, "1").getString("job.summary.status"));
        } finally {
            amplify().when().delete(branch.substring(0, branch.indexOf("/branches"))).then().statusCode(200);
            s3().when().delete("/amplify-source/src/index.html").then().statusCode(204);
            s3().when().delete("/amplify-source").then().statusCode(204);
        }
    }

    private static void assertSourceRefused(String branch, String url, String type, String message) {
        amplify().body(source(url, type)).when().post(branch + "/deployments/start")
                .then().statusCode(400).body("message", equalTo(message));
    }

    private static String source(String url, String type) {
        return "{\"sourceUrl\":\"" + url + "\",\"sourceUrlType\":\"" + type + "\"}";
    }

    private static String appWithBranch() {
        String appId = amplify().body("{\"name\":\"site\"}").when().post("/apps")
                .then().statusCode(200).extract().path("app.appId");
        amplify().body("{\"branchName\":\"main\"}").when().post("/apps/" + appId + "/branches")
                .then().statusCode(200);
        return appId;
    }

    private static JsonPath finished(String branch, String jobId) {
        return await().atMost(Duration.ofSeconds(30)).until(
                () -> amplify().when().get(branch + "/jobs/" + jobId).then().statusCode(200).extract().jsonPath(),
                job -> job.get("job.summary.endTime") != null);
    }

    /** A presigned URL's path and query, for the port the test's server listens on. */
    /** The signature covers the URL's host, which is not the port the tests listen on. */
    private static RequestSpecification presigned(String url) {
        return given().urlEncodingEnabled(false).header("Host", URI.create(url).getRawAuthority())
                .contentType("application/octet-stream");
    }

    private static void assertLogged(String appId, String host) {
        visitor(host).header("User-Agent", "probe, \"1\"").when().get("/logged.css?a=1").then().statusCode(404);
        visitor(host).when().get("/styles/main.css").then().statusCode(200).body(equalTo("body{}"));
        // A visit is recorded once its answer is sent, which its visitor can be a moment ahead of.
        String csv = await("the visit's log").until(() -> accessLog(appId),
                log -> log.contains("/logged.css") && log.contains("/styles/main.css"));
        assertTrue(csv.startsWith("date,time,x-edge-location,sc-bytes,"), csv);
        assertTrue(csv.contains(",GET," + host + ",/logged.css,404,-,\"probe, \"\"1\"\"\",a=1,-,Error,"), csv);
        assertTrue(csv.contains(",6,127.0.0.1,GET," + host + ",/styles/main.css,200,"), csv);
        assertTrue(csv.contains(",GET," + host + ",/,200,"), csv);
        assertTrue(csv.contains(",HEAD,main." + appId + ".amplifyapp.localhost.floci.io,/index.html,200,"), csv);
        amplify().body("{\"domainName\":\"example.com\"}").when().post("/apps/" + appId + "/accesslogs")
                .then().statusCode(404);
    }

    /** A visit as Floci's TLS proxy carries it to Quarkus, from a visitor with a documentation address (RFC 5737). */
    private void assertLoggedThroughTheTlsProxy(String appId, String host) throws IOException {
        try (ProxyPeerConnections.Connection connection = ProxyPeerConnections.connect(peers, baseUri.getPort(),
                "198.51.100.7"); Socket socket = connection.socket()) {
            socket.getOutputStream().write(("GET /proxied.css HTTP/1.0\r\nHost: " + host + "\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII));
            String answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertTrue(answer.contains(" 404 "), answer);
        }
        String line = await("the visit's log").until(() -> accessLog(appId), log -> log.contains("/proxied.css"))
                .lines().filter(visit -> visit.contains("/proxied.css")).findFirst().orElseThrow();
        assertTrue(line.contains(",198.51.100.7,GET," + host + ",/proxied.css,404,"), line);
        assertTrue(line.contains(",HTTP/1.0,"), line);
        assertTrue(line.contains("," + ProxyPeerConnections.CLIENT_PORT + ","), line);
    }

    private static String accessLog(String appId) {
        String url = amplify().body("{\"domainName\":\"" + appId + ".amplifyapp.com\"}")
                .when().post("/apps/" + appId + "/accesslogs").then().statusCode(200).extract().path("logUrl");
        return presigned(url).when().get(pathOf(url)).then().statusCode(200)
                .contentType(startsWith("text/csv")).extract().asString();
    }

    private static RequestSpecification visitor(String host) {
        return given().redirects().follow(false).header("Host", host);
    }

    private static String pathOf(String url) {
        URI presigned = URI.create(url);
        return presigned.getRawPath() + "?" + presigned.getRawQuery();
    }

    private static Map<String, Object> json(String text) {
        return new JsonPath(text).getMap("$");
    }

    private static RequestSpecification amplify() {
        return amplify("us-east-1");
    }

    private static RequestSpecification amplify(String region) {
        return given().header("Authorization", auth(ACCOUNT, region, "amplify")).contentType("application/json");
    }

    private static RequestSpecification route53() {
        return given().header("Authorization", auth(ACCOUNT, "route53")).contentType("application/xml");
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", auth(ACCOUNT, "s3")).contentType("text/plain");
    }
}
