package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EmrRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3TestClients;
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
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.services.emr.HueRequests.hue;
import static io.floci.aws.testing.EmrRequests.awaitStep;
import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Hue on an EMR cluster through Floci's Docker runner for real, with {@code floci.services.emr.hue.enabled} and {@code
 * floci.services.emr.livy.enabled} on: an emr-7.5.0 cluster whose {@code Applications} name Hadoop, Spark, Livy, Hive
 * and Hue runs the Hue project's image of its release's Hue, 4.11.0, beside its primary node, at the port its {@code
 * hue-ini} names. A browser outside the cluster signs in through Floci on the cluster's own host, the first sign-in
 * making Hue's superuser as on EMR, and finds a step's Spark application in Hue's job browser, which reads the
 * cluster's YARN; a client signs in for a token, with which Hue's file browser reads a file a step put in the cluster's
 * HDFS, through WebHDFS as the user signed in, and lists and reads an object in Floci's S3, which Hue reaches with the
 * cluster's credentials, Hue's Spark notebook runs a PySpark statement in a session on the cluster's Livy, and Hue's
 * Hive editor runs a query on the cluster's HiveServer2, which runs it with Tez on the cluster's YARN as that user.
 *
 * <p>A nightly check: the release's Spark and Hive images, Hue's of about 600 MB, Livy's download, the cluster's HDFS
 * and YARN, and YARN applications take minutes and gigabytes.
 */
@QuarkusTest
@TestProfile(EmrHueNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the cluster's start of up to ten minutes, with Livy's download, its primary node's images, HDFS and
// YARN and Hue's image and start, ten, the two steps', five each, Livy's server, five, the notebook's session, three,
// as Hue waits about two for it, its statement, five, the Hive query, five, the step that starts Hue again, two, and
// Hue's start, three, and two more for the requests between them; the Nightly checks job's timeout counts the 55.
@Timeout(value = 55, unit = TimeUnit.MINUTES)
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
    // The object in Floci's S3 that Hue's file browser reads, under a folder of its bucket.
    private static final String KEY = "hue/hello.txt";
    // The step's Spark application, as YARN and Hue's job browser name it.
    private static final String APPLICATION = "floci-pi";
    // Hue's first user, whom its first sign-in makes, as on EMR.
    private static final String USER = "floci";
    private static final String PASSWORD = "Floci-Hue-Check-1";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EmrService emrService;

    @Inject
    ContainerLifecycleManager lifecycle;

    @Inject
    EmulatorConfig config;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aBrowserAndAClientSignInToHueThroughTheClustersHostAndReadItsYarnAndHdfs() throws Exception {
        // Enabled, the check needs Docker: without a daemon it fails rather than pass having run nothing.
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        // An object in Floci's S3, in the cluster's account.
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "000000000000", Region.US_EAST_1);
        cleanup.register(s3::close);
        String bucket = "emr-hue-" + UUID.randomUUID().toString().substring(0, 8);
        s3.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> S3TestClients.deleteBucket(s3, bucket));
        s3.putObject(request -> request.bucket(bucket).key(KEY), RequestBody.fromString("floci=s3\n"));
        // Hue at a port of the cluster's hue-ini, which the host reaches, as EMR's users reach it on the primary node.
        String clusterId = emr("RunJobFlow", "{\"Name\":\"hue\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"Applications\":[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"},{\"Name\":\"Livy\"},"
                + "{\"Name\":\"Hive\"},{\"Name\":\"Hue\"}],"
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
        Map<String, String> session = HueRequests.signIn(host, USER, PASSWORD);
        JsonPath jobs = HueRequests.jobs(host, session, "jobs", "[]");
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
        assertListed(view(host, access, FOLDER), "hello.txt");
        assertContents(view(host, access, FILE), "floci=ok\n");
        // Its file browser on S3, Floci's, which its superuser reaches as on EMR: the buckets, the bucket's folder, the
        // object in it, whose time Hue reads from the listing, and the object's contents.
        assertListed(view(host, access, "s3a://"), bucket);
        assertListed(view(host, access, "s3a://" + bucket + "/"), "hue");
        assertListed(view(host, access, "s3a://" + bucket + "/hue/"), "hello.txt");
        assertContents(view(host, access, "s3a://" + bucket + "/" + KEY), "floci=s3\n");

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
        JsonPath counted = run(clusterId, host, access, "pyspark", created.getMap("session"),
                "print(spark.range(7).count())");
        assertEquals("7", counted.getString("result.data[0][0]"), counted.prettify());
        // Closed, as Hue's editor closes a notebook's session, which ends its YARN application and frees the node's
        // YARN for the Hive query's.
        JsonPath closed = hue(host).header("Authorization", "Bearer " + access)
                .contentType("application/x-www-form-urlencoded")
                .formParam("session", JSON.valueToTree(created.getMap("session")).toString())
                .post("/api/editor/close_session").then().statusCode(200).extract().jsonPath();
        assertEquals(0, closed.getInt("status"), closed.prettify());

        // Hue's Hive editor: a query on the cluster's HiveServer2, in a session Hue opens on it as the user signed in,
        // whom the server lets Hue act for, which its aggregate runs as a Tez job on the cluster's YARN.
        JsonPath summed = run(clusterId, host, access, "hive", null,
                "select sum(x) from (select explode(array(1, 2, 3)) as x) t");
        assertEquals("6", summed.getString("result.data[0][0]"), summed.prettify());

        // Its users and their sessions stay while the cluster does, as EMR's are in a database on the primary node: its
        // container stopped, the cluster's next step starts another on the cluster's volume, where the browser's
        // session and the client's token still serve, and its superuser is its only user, so anyone else is refused.
        String hueContainer = ContainerStorageHelper.dockerName(config, "emr-" + clusterId + "-hue");
        String stopped = lifecycle.getDockerClient().inspectContainerCmd(hueContainer).exec().getId();
        lifecycle.getDockerClient().stopContainerCmd(hueContainer).exec();
        String again = EmrRequests.addStep(clusterId, "again", "command-runner.jar", "true");
        assertEquals("COMPLETED", awaitStep(clusterId, again).jsonPath().getString("Step.Status.State"));
        assertNotEquals(stopped, lifecycle.getDockerClient().inspectContainerCmd(hueContainer).exec().getId());
        HueRequests.awaitHue(host, Duration.ofMinutes(3));
        assertTrue(HueRequests.jobs(host, session, "jobs", "[]").getList("apps.name").contains(APPLICATION));
        assertContents(view(host, access, FILE), "floci=ok\n");
        HueRequests.assertSignInRefused(host, "someone-else", "Floci-Hue-Check-2");
    }

    // What Hue's file browser shows of path, for the client with token access, the path as Hue's API takes it, not
    // encoded: encoded, s3a:// reaches Hue as s3a:///, which it refuses.
    private static JsonPath view(String host, String access, String path) {
        return hue(host).urlEncodingEnabled(false).header("Authorization", "Bearer " + access)
                .get("/api/storage/view=" + path).then().statusCode(200).extract().jsonPath();
    }

    // That the folder Hue's file browser shows holds name; Hue answers a folder it cannot read with its error alone.
    private static void assertListed(JsonPath folder, String name) {
        List<String> names = folder.getList("files.name");
        assertNotNull(names, folder.prettify());
        assertTrue(names.contains(name), folder.prettify());
    }

    // That the file Hue's file browser shows holds contents.
    private static void assertContents(JsonPath file, String contents) {
        assertEquals(contents, file.getString("view.contents"), file.prettify());
    }

    // Runs a statement in Hue's editor as a snippet of that type, which its notebook's history keeps under the type,
    // in session where there is one, else in one Hue opens: it executes it, asks for its status until it ends, as
    // Hue's editor does, each request carrying the notebook and the snippet's handle, and fetches its result. One that
    // fails fails the check with the statement's log, which Hue's editor shows its user.
    private static JsonPath run(String clusterId, String host, String access, String type, Map<String, Object> session,
                                String statement) {
        ObjectNode notebook = JSON.createObjectNode().put("type", "query-" + type).put("name", "")
                .put("isSaved", false);
        notebook.putArray("snippets").addObject().put("id", type).put("type", type).put("status", "")
                .putObject("properties");
        ArrayNode sessions = notebook.putArray("sessions");
        if (session != null) {
            sessions.add(JSON.valueToTree(session));
        }
        ObjectNode snippet = JSON.createObjectNode().put("id", type).put("type", type).put("statement", statement)
                .put("status", "running");
        snippet.putObject("properties");
        snippet.putObject("result");
        JsonPath executed = notebook(host, access, "/api/editor/execute/" + type, notebook, snippet);
        notebook.put("uuid", executed.getString("history_uuid"));
        snippet.putObject("result").set("handle", JSON.valueToTree(executed.getMap("handle")));
        JsonPath ended = await("the " + type + " statement of " + clusterId + "'s notebook to end")
                .atMost(Duration.ofMinutes(5)).pollInterval(Duration.ofSeconds(2))
                .until(() -> answer(host, access, "/api/editor/check_status", notebook, snippet),
                        found -> found.getInt("status") != 0
                                || !List.of("waiting", "running").contains(found.getString("query_status.status")));
        if (ended.getInt("status") != 0 || !"available".equals(ended.getString("query_status.status"))) {
            fail(ended.prettify() + "\n" + answer(host, access, "/api/editor/get_logs", notebook, snippet)
                    .getString("logs"));
        }
        return notebook(host, access, "/api/editor/fetch_result_data", notebook, snippet);
    }

    // A request of Hue's editor, with the notebook and snippet it names, which succeeds.
    private static JsonPath notebook(String host, String access, String path, ObjectNode notebook,
                                     ObjectNode snippet) {
        JsonPath answered = answer(host, access, path, notebook, snippet);
        assertEquals(0, answered.getInt("status"), answered.prettify());
        return answered;
    }

    // Hue's answer to a request of its editor, with the notebook and snippet it names.
    private static JsonPath answer(String host, String access, String path, ObjectNode notebook, ObjectNode snippet) {
        return hue(host).header("Authorization", "Bearer " + access)
                .contentType("application/x-www-form-urlencoded").formParam("notebook", notebook.toString())
                .formParam("snippet", snippet.toString()).formParam("rows", "100").formParam("startOver", "true")
                .post(path).then().statusCode(200).extract().jsonPath();
    }
}
