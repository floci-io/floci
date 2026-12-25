package io.floci.aws.services.emr;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EmrRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.emr.HueRequests.hue;
import static io.floci.aws.testing.EmrRequests.awaitStep;
import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Hue on an EMR cluster through Floci's Docker runner for real, with {@code floci.services.emr.hue.enabled} and {@code
 * floci.services.emr.livy.enabled} on: an emr-7.5.0 cluster whose {@code Applications} name Hadoop, Spark, Livy and Hue
 * runs the Hue project's image of its release's Hue, 4.11.0, beside its primary node, at the port its {@code hue-ini}
 * names. A browser outside the cluster signs in through Floci on the cluster's own host, the first sign-in making Hue's
 * superuser as on EMR, and finds a step's Spark application in Hue's job browser, which reads the cluster's YARN; a
 * client signs in for a token, with which Hue's file browser reads a file a step put in the cluster's HDFS, through
 * WebHDFS as the user signed in, and Hue's Spark notebook runs a PySpark statement in a session on the cluster's Livy.
 *
 * <p>A nightly check: the release's Spark and Hive images, Hue's of about 600 MB, Livy's download, the cluster's HDFS
 * and YARN, and YARN applications take minutes and gigabytes.
 */
@QuarkusTest
@TestProfile(EmrHueNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the cluster's start of up to ten minutes, with Livy's download, its primary node's images, HDFS and
// YARN and Hue's image and start, ten, the two steps', five each, Livy's server, five, the notebook's session, three,
// as Hue waits about two for it, its statement, five, and two more for the requests between them; the Nightly checks
// job's timeout counts the 45.
@Timeout(value = 45, unit = TimeUnit.MINUTES)
class EmrHueNightlyIntegrationTest {

    /** Clusters run in containers, and run Floci's Hue and Livy. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci.services.emr.runner-mode", "docker",
                    "floci.services.emr.hue.enabled", "true",
                    "floci.services.emr.livy.enabled", "true");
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
    // The id of the notebook's snippet, which its history keeps it under.
    private static final String SNIPPET = "pyspark";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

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
                + "\"Applications\":[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"},{\"Name\":\"Livy\"},"
                + "{\"Name\":\"Hue\"}],"
                + "\"Configurations\":[{\"Classification\":\"hue-ini\",\"Configurations\":[{\"Classification\":"
                + "\"desktop\",\"Properties\":{\"http_port\":\"8889\"}}]}],"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":[{\"Name\":\"primary\","
                + "\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1}]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        cleanup.register(() -> terminateClusterAndAwaitCleanup(clusterId, emrService));
        String state = await("cluster " + clusterId + " to be WAITING").atMost(Duration.ofMinutes(10))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}").jsonPath()
                        .getString("Cluster.Status.State"), found -> found.equals("WAITING")
                        || found.startsWith("TERMINATED"));
        assertEquals("WAITING", state);
        String host = HueRequests.host(clusterId);
        HueRequests.awaitHue(host, Duration.ofMinutes(10));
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

        // A browser, whose first sign-in makes Hue's superuser; Hue's job browser, on the cluster's YARN.
        JsonPath jobs = HueRequests.jobs(host, HueRequests.signIn(host, USER, PASSWORD), "jobs", "[]");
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

        // Hue's Spark notebook: a PySpark session on the cluster's Livy, once its server answers, which Hue waits for,
        // then a statement in it, which runs on the cluster's YARN, and its output, each request carrying the session
        // as Hue's editor does.
        String livy = clusterId.toLowerCase(Locale.ROOT) + "." + EmrLivy.HOST_LABEL + ".localhost:" + RestAssured.port;
        await("the Livy server of " + clusterId + " to answer").atMost(Duration.ofMinutes(5))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> given().header("Host", livy).get("/sessions").statusCode(), status -> status == 200);
        JsonPath created = hue(host).header("Authorization", "Bearer " + access)
                .contentType("application/x-www-form-urlencoded").formParam("session", "{\"type\":\"pyspark\"}")
                .post("/api/editor/create_session").then().statusCode(200).extract().jsonPath();
        assertEquals(0, created.getInt("status"), created.prettify());
        ObjectNode notebook = JSON.createObjectNode().put("type", "query-pyspark").put("name", "")
                .put("isSaved", false);
        notebook.putArray("snippets").addObject().put("id", SNIPPET).put("type", "pyspark").put("status", "")
                .putObject("properties");
        notebook.putArray("sessions").add(JSON.valueToTree(created.getMap("session")));
        ObjectNode snippet = JSON.createObjectNode().put("id", SNIPPET).put("type", "pyspark")
                .put("statement", "print(spark.range(7).count())").put("status", "running");
        snippet.putObject("properties");
        snippet.putObject("result");
        JsonPath executed = notebook(host, access, "/api/editor/execute/pyspark", notebook, snippet);
        notebook.put("uuid", executed.getString("history_uuid"));
        snippet.putObject("result").set("handle", JSON.valueToTree(executed.getMap("handle")));
        String status = await("the statement of " + clusterId + "'s notebook to end").atMost(Duration.ofMinutes(5))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> notebook(host, access, "/api/editor/check_status", notebook, snippet)
                        .getString("query_status.status"), found -> !found.equals("waiting")
                        && !found.equals("running"));
        assertEquals("available", status);
        JsonPath fetched = notebook(host, access, "/api/editor/fetch_result_data", notebook, snippet);
        assertEquals("7", fetched.getString("result.data[0][0]"), fetched.prettify());
    }

    // A request of Hue's editor, with the notebook and snippet it names, which succeeds.
    private static JsonPath notebook(String host, String access, String path, ObjectNode notebook,
                                     ObjectNode snippet) {
        JsonPath answered = hue(host).header("Authorization", "Bearer " + access)
                .contentType("application/x-www-form-urlencoded").formParam("notebook", notebook.toString())
                .formParam("snippet", snippet.toString()).formParam("rows", "100").formParam("startOver", "true")
                .post(path).then().statusCode(200).extract().jsonPath();
        assertEquals(0, answered.getInt("status"), answered.prettify());
        return answered;
    }
}
