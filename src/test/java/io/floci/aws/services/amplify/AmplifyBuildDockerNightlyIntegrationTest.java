package io.floci.aws.services.amplify;

import com.github.dockerjava.api.DockerClient;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.SimpleFileServer;
import io.floci.aws.testing.DockerAvailability;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.config.EncoderConfig;
import io.restassured.config.RestAssuredConfig;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Builds a repository, served over HTTP by the test, in a container of the default build image, and serves it. */
@QuarkusTest
@Timeout(value = 15, unit = TimeUnit.MINUTES)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class AmplifyBuildDockerNightlyIntegrationTest {

    private static final String BUILD_SPEC = """
            version: 1
            frontend:
              phases:
                preBuild:
                  commands:
                    - cd site
                    - node --version && npm --version && curl --version && ssh -V
                build:
                  commands:
                    - mkdir -p dist ../kept && echo built >> ../kept/count
                    - node -e 'require("fs").writeFileSync("dist/index.html", process.env.GREETING)'
                    - '[ -z "$SLOW" ] || sleep 600'
                    - '[ -z "$SERVER" ] || cp -R ../server/. dist/'
              artifacts:
                baseDirectory: site/dist
                files: ['**/*']
              cache:
                paths: ['kept/**/*']
            test:
              phases:
                test:
                  commands:
                    - cat kept/count || true
                    - mkdir -p shots && cp site/dist/index.html shots/page.html
              artifacts:
                baseDirectory: shots
                files: ['*.html']
            """;
    private static final String MANIFEST = """
            {"version": 1, "framework": {"name": "none", "version": "1"},
             "computeResources": [{"name": "default", "runtime": "nodejs22.x", "entrypoint": "server.js"}],
             "routes": [
              {"path": "/*.*", "target": {"kind": "Static"}, "fallback": {"kind": "Compute", "src": "default"}},
              {"path": "/*", "target": {"kind": "Compute", "src": "default"}}]}
            """;
    private static final String SERVER = """
            require('node:http').createServer((request, response) => {
              if (request.url === '/crash') process.exit(1);
              console.log('asked for ' + request.url);
              let body = '';
              request.on('data', part => body += part).on('end', () => response.end([request.method, request.url,
                request.headers.host, process.env.GREETING, body].join(' ')));
            }).listen(3000);
            """;

    @TempDir
    Path folder;

    @Inject
    DockerClient dockerClient;

    private HttpServer repositories;
    private String appId;

    @BeforeEach
    void serveARepository() throws Exception {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient), "Docker daemon must be available");
        Path work = Files.createDirectories(folder.resolve("work/site"));
        Files.writeString(work.resolve("README"), "site");
        Files.writeString(folder.resolve("work/amplify.yml"), BUILD_SPEC);
        Path server = Files.createDirectories(folder.resolve("work/server/compute/default"));
        Files.writeString(server.resolve("server.js"), SERVER);
        Files.writeString(folder.resolve("work/server/deploy-manifest.json"), MANIFEST);
        Files.writeString(Files.createDirectories(folder.resolve("work/server/static")).resolve("robots.txt"),
                "User-agent: *");
        git("init", "--quiet", "--initial-branch=main", "work");
        git("-C", "work", "add", "--all");
        git("-C", "work", "-c", "user.name=t", "-c", "user.email=t@example.com", "-c", "commit.gpgsign=false",
                "commit", "--quiet", "--message=Add the page");
        git("clone", "--quiet", "--bare", "work", "www/site.git");
        // What a client of a plain file server reads in place of asking Git.
        git("-C", "www/site.git", "update-server-info");
        repositories = SimpleFileServer.createFileServer(new InetSocketAddress(0), folder.resolve("www").toRealPath(),
                SimpleFileServer.OutputLevel.NONE);
        repositories.start();
        appId = amplify().body("""
                {"name":"built","repository":"http://host.docker.internal:%d/site.git",
                 "environmentVariables":{"GREETING":"hello"}}""".formatted(repositories.getAddress().getPort()))
                .when().post("/apps").then().statusCode(200).extract().path("app.appId");
    }

    @AfterEach
    void removeWhatTheTestMade() {
        try {
            if (appId != null) {
                amplify().when().delete("/apps/" + appId).then().statusCode(200);
            }
        } finally {
            if (repositories != null) {
                repositories.stop(0);
            }
        }
    }

    @Test
    void repositoryIsClonedBuiltAndServed() {
        branch("main", "{}");
        ValidatableResponse job = finished("main", start("main"));
        job.body("job.summary.status", equalTo("SUCCEED"))
                .body("job.summary.commitMessage", equalTo("Add the page"))
                .body("job.summary.commitId", notNullValue())
                .body("job.steps.stepName", equalTo(List.of("BUILD", "TEST", "DEPLOY", "VERIFY")))
                .body("job.steps[1].testArtifactsUrl", notNullValue());
        amplify().when().get("/apps/" + appId + "/branches/main/jobs/1/artifacts").then().statusCode(200)
                .body("artifacts.artifactFileName", equalTo(List.of("page.html")));

        URI testLog = URI.create(finished("main", start("main")).extract().path("job.steps[1].logUrl"));
        given().urlEncodingEnabled(false).header("Host", testLog.getRawAuthority()).when()
                .get(testLog.getRawPath() + "?" + testLog.getRawQuery()).then().statusCode(200)
                .body(containsString("built\nbuilt\n"));

        given().header("Host", "main." + appId + ".amplifyapp.com").when().get("/").then().statusCode(200)
                .body(containsString("hello"));
    }

    @Test
    void serverSideRenderedAppIsServedByItsServer() {
        amplify().body("{\"platform\":\"WEB_COMPUTE\"}").when().post("/apps/" + appId).then().statusCode(200);
        branch("main", "{\"SERVER\":\"1\"}");
        finished("main", start("main")).body("job.summary.status", equalTo("SUCCEED"));
        String host = "main." + appId + ".amplifyapp.com";

        // The app's variables are for its build, not for its server.
        given().header("Host", host).when().get("/blog/1?a=b").then().statusCode(200)
                .body(equalTo("GET /blog/1?a=b " + host + "  "));
        given().header("Host", host).contentType(ContentType.JSON).body("{\"a\":1}").when().post("/api").then()
                .statusCode(200).body(equalTo("POST /api " + host + "  {\"a\":1}"));
        given().header("Host", host).contentType(ContentType.TEXT).body("asked").when().get("/search").then()
                .statusCode(200).body(equalTo("GET /search " + host + "  asked"));
        given().header("Host", host).when().get("/robots.txt").then().statusCode(200).body(equalTo("User-agent: *"));
        given().header("Host", host).when().get("/feed.xml").then().statusCode(200)
                .body(equalTo("GET /feed.xml " + host + "  "));

        given().header("Host", host).when().get("/crash").then().statusCode(500);
        given().header("Host", host).when().get("/after").then().statusCode(200);
        await("the server's log").atMost(Duration.ofMinutes(1)).untilAsserted(() -> given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20261227/us-east-1/logs/aws4_request")
                .header("X-Amz-Target", "Logs_20140328.FilterLogEvents")
                .config(RestAssuredConfig.config().encoderConfig(EncoderConfig.encoderConfig()
                        .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.TEXT)))
                .contentType("application/x-amz-json-1.1")
                .body("{\"logGroupName\":\"/aws/amplify/" + appId + "\"}")
                .when().post("/").then().statusCode(200)
                .body(containsString("asked for /blog/1?a=b")).body(containsString("asked for /after")));

        assertEquals(1, containers(AmplifyCompute.RUN_LABEL));
        amplify().when().delete("/apps/" + appId + "/branches/main").then().statusCode(200);
        await("no server").atMost(Duration.ofMinutes(1)).until(() -> containers(AmplifyCompute.RUN_LABEL) == 0);
    }

    @Test
    void stoppedBuildLeavesNoContainer() {
        branch("main", "{\"SLOW\":\"1\"}");
        String jobId = start("main");
        await("the build's container").atMost(Duration.ofMinutes(10))
                .until(() -> containers(BuildContainers.RUN_LABEL) == 1);

        amplify().when().delete("/apps/" + appId + "/branches/main/jobs/" + jobId + "/stop").then().statusCode(200)
                .body("jobSummary.status", equalTo("CANCELLED"));
        await("no container").atMost(Duration.ofMinutes(1)).until(() -> containers(BuildContainers.RUN_LABEL) == 0);
        assertEquals("CANCELLED", finished("main", jobId).extract().path("job.summary.status"));
    }

    private void branch(String name, String variables) {
        amplify().body("{\"branchName\":\"" + name + "\",\"environmentVariables\":" + variables + "}")
                .when().post("/apps/" + appId + "/branches").then().statusCode(200);
    }

    private String start(String branch) {
        return amplify().body("{\"jobType\":\"RELEASE\"}").when()
                .post("/apps/" + appId + "/branches/" + branch + "/jobs").then().statusCode(200)
                .body("jobSummary.jobType", equalTo("RELEASE"))
                .extract().path("jobSummary.jobId");
    }

    private ValidatableResponse finished(String branch, String jobId) {
        String path = "/apps/" + appId + "/branches/" + branch + "/jobs/" + jobId;
        await("job " + jobId).atMost(Duration.ofMinutes(12)).pollInterval(Duration.ofSeconds(1))
                .until(() -> amplify().when().get(path).then().extract().path("job.summary.endTime") != null);
        return amplify().when().get(path).then().statusCode(200);
    }

    private long containers(String label) {
        return dockerClient.listContainersCmd().exec().stream()
                .filter(container -> container.getLabels().containsKey(label)).count();
    }

    private void git(String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git"));
        command.addAll(List.of(arguments));
        Path log = folder.resolve("git.log");
        Process process = new ProcessBuilder(command).directory(folder.toFile()).redirectErrorStream(true)
                .redirectOutput(log.toFile()).start();
        assertTrue(process.waitFor(1, TimeUnit.MINUTES));
        assertEquals(0, process.exitValue(), Files.readString(log));
    }

    private static RequestSpecification amplify() {
        return given().contentType(ContentType.JSON).header("Authorization",
                "AWS4-HMAC-SHA256 Credential=test/20261227/us-east-1/amplify/aws4_request");
    }
}
