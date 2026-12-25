package io.floci.aws.services.emr;

import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EmrRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EmrRequests.awaitStep;
import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hue on an EMR cluster through Floci's Docker runner for real, with {@code floci.services.emr.hue.enabled} on: an
 * emr-7.5.0 cluster whose {@code Applications} name Hadoop, Spark and Hue runs the Hue project's image of its release's
 * Hue, 4.11.0, beside its primary node, at the port its {@code hue-ini} names. A browser outside the cluster signs in
 * through Floci on the cluster's own host, the first sign-in making Hue's superuser as on EMR, and finds a step's Spark
 * application in Hue's job browser, which reads the cluster's YARN; a client signs in for a token, with which Hue's
 * file browser reads a file a step put in the cluster's HDFS, through WebHDFS as the user signed in.
 *
 * <p>A nightly check: the release's Spark and Hive images, Hue's of about 600 MB, the cluster's HDFS and YARN, and a
 * YARN application take minutes and gigabytes.
 */
@QuarkusTest
@TestProfile(EmrHueNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the cluster's start of up to five minutes, its primary node's images, HDFS and YARN and Hue's image
// and start, ten, the two steps', five each, and two more for the requests between them; the Nightly checks job's
// timeout counts the 27.
@Timeout(value = 27, unit = TimeUnit.MINUTES)
class EmrHueNightlyIntegrationTest {

    /** Clusters run in containers, and run Floci's Hue. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci.services.emr.runner-mode", "docker",
                    "floci.services.emr.hue.enabled", "true");
        }
    }

    // The folder and file a step puts in the cluster's HDFS, which Hue's file browser reads.
    private static final String FOLDER = "/user/hadoop/floci-hue";
    private static final String FILE = FOLDER + "/hello.txt";
    // The step's Spark application, as YARN and Hue's job browser name it.
    private static final String APPLICATION = "floci-pi";
    // Hue's first user, whom its first sign-in makes, as on EMR.
    private static final String USER = "floci";
    private static final String PASSWORD = "Floci-Hue-Check-1";
    // The form token Django puts in Hue's sign-in page, in single quotes on Hue 4.11.0's, in either.
    private static final Pattern FORM_TOKEN =
            Pattern.compile("name=['\"]csrfmiddlewaretoken['\"] value=['\"]([^'\"]+)['\"]");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EmrService emrService;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aBrowserAndAClientSignInToHueThroughTheClustersHostAndReadItsYarnAndHdfs() throws Exception {
        // Enabled, the check needs Docker: without a daemon it fails rather than pass having run nothing.
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        // Hue at a port of the cluster's hue-ini, which the host reaches, as EMR's users reach it on the primary node.
        String clusterId = emr("RunJobFlow", "{\"Name\":\"hue\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"Applications\":[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"},{\"Name\":\"Hue\"}],"
                + "\"Configurations\":[{\"Classification\":\"hue-ini\",\"Configurations\":[{\"Classification\":"
                + "\"desktop\",\"Properties\":{\"http_port\":\"8889\"}}]}],"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":[{\"Name\":\"primary\","
                + "\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1}]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        cleanup.register(() -> terminateClusterAndAwaitCleanup(clusterId, emrService));
        String state = await("cluster " + clusterId + " to be WAITING").atMost(Duration.ofMinutes(5))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}").jsonPath()
                        .getString("Cluster.Status.State"), found -> found.equals("WAITING")
                        || found.startsWith("TERMINATED"));
        assertEquals("WAITING", state);
        String host = clusterId.toLowerCase(Locale.ROOT) + "." + EmrHue.HOST_LABEL + ".localhost:"
                + RestAssured.port;
        // The host answers with a 503 until Hue's container runs, and Hue answers once it has made its database.
        await("the Hue of " + clusterId + " to answer").atMost(Duration.ofMinutes(10))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> hue(host).get("/hue/accounts/login/").statusCode(), status -> status == 200);
        // A file in the cluster's HDFS, and a Spark application on its YARN.
        String put = EmrRequests.addStep(clusterId, "file", "command-runner.jar", "bash", "-c",
                "set -e; hadoop fs -mkdir -p " + FOLDER + "; echo floci=ok | hadoop fs -put -f - " + FILE);
        assertEquals("COMPLETED", awaitStep(clusterId, put).jsonPath().getString("Step.Status.State"));
        // Named so, as YARN registers a cluster-mode application under spark-submit's name, its class by default,
        // before its driver names it.
        String pi = EmrRequests.addStep(clusterId, "pi", "command-runner.jar", "spark-submit", "--deploy-mode",
                "cluster", "--name", APPLICATION, "--driver-memory", "512m", "--executor-memory", "512m",
                "--num-executors", "1", "--class", "org.apache.spark.examples.SparkPi",
                "/usr/lib/spark/examples/jars/spark-examples.jar", "10");
        assertEquals("COMPLETED", awaitStep(clusterId, pi).jsonPath().getString("Step.Status.State"));

        // A browser: the sign-in page's form token and cookie, then the form, which makes the first user and gives a
        // session, and a new form token for the requests that change something.
        Response page = hue(host).get("/hue/accounts/login/").then().statusCode(200).extract().response();
        Matcher token = FORM_TOKEN.matcher(page.asString());
        assertTrue(token.find(), page.asString());
        Response signedIn = hue(host).cookies(page.cookies()).redirects().follow(false)
                .contentType("application/x-www-form-urlencoded")
                .formParam("csrfmiddlewaretoken", token.group(1)).formParam("username", USER)
                .formParam("password", PASSWORD).post("/hue/accounts/login/");
        assertEquals(302, signedIn.statusCode(), signedIn.asString());
        Map<String, String> session = new HashMap<>(page.cookies());
        session.putAll(signedIn.cookies());
        // Hue's job browser, on the cluster's YARN.
        JsonPath jobs = hue(host).cookies(session).header("X-CSRFToken", session.get("csrftoken"))
                .contentType("application/x-www-form-urlencoded").formParam("interface", "\"jobs\"")
                .formParam("filters", "[]").post("/jobbrowser/api/jobs/jobs").then().statusCode(200).extract()
                .jsonPath();
        assertEquals(0, jobs.getInt("status"), jobs.prettify());
        List<String> names = jobs.getList("apps.name");
        assertNotNull(names, jobs.prettify());
        assertTrue(names.contains(APPLICATION), jobs.prettify());
        assertTrue(jobs.getString("apps.find { it.name == '" + APPLICATION + "' }.id").startsWith("application_"),
                jobs.prettify());
        assertEquals("SUCCEEDED", jobs.getString("apps.find { it.name == '" + APPLICATION + "' }.status"),
                jobs.prettify());

        // A client: a token for the same user, and Hue's file browser on the cluster's HDFS.
        String access = hue(host).contentType("application/x-www-form-urlencoded").formParam("username", USER)
                .formParam("password", PASSWORD).post("/api/token/auth").then().statusCode(200).extract().jsonPath()
                .getString("access");
        JsonPath folder = hue(host).header("Authorization", "Bearer " + access).get("/api/storage/view=" + FOLDER)
                .then().statusCode(200).extract().jsonPath();
        // Hue answers a folder it cannot read with its error alone.
        List<String> files = folder.getList("files.name");
        assertNotNull(files, folder.prettify());
        assertTrue(files.contains("hello.txt"), folder.prettify());
        JsonPath file = hue(host).header("Authorization", "Bearer " + access).get("/api/storage/view=" + FILE)
                .then().statusCode(200).extract().jsonPath();
        assertEquals("floci=ok\n", file.getString("view.contents"), file.prettify());
    }

    private static RequestSpecification hue(String host) {
        return given().header("Host", host);
    }
}
