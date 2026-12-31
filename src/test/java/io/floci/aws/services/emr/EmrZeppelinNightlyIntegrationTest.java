package io.floci.aws.services.emr;

import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import io.vertx.core.Vertx;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketConnectOptions;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Zeppelin on an EMR cluster through Floci's Docker runner for real, with {@code floci.services.emr.zeppelin.enabled}
 * on: an emr-7.5.0 cluster whose {@code Applications} name Hadoop, Spark and Zeppelin has its image take Apache's
 * Zeppelin, and starts Zeppelin's server as it becomes ready. A client outside the cluster reaches the server through
 * Floci on the cluster's own host: a note's {@code %spark}, {@code %pyspark} and {@code %sql} paragraphs run as one
 * Spark application on the cluster's YARN, PySpark on the image's Python 3, and the web UI's WebSocket lists the note.
 *
 * <p>A nightly check: the release's Spark and Hive images, Zeppelin's 585 MB download, the cluster's HDFS and YARN, and
 * a Spark application take minutes and gigabytes.
 */
@QuarkusTest
@TestProfile(EmrZeppelinNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the cluster's image of up to twenty minutes with Zeppelin's download, its HDFS and YARN, and the Spark
// interpreter's application; the Nightly checks job's timeout counts the 30.
@Timeout(value = 30, unit = TimeUnit.MINUTES)
class EmrZeppelinNightlyIntegrationTest {

    /** Clusters run in containers, and run Floci's Zeppelin. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci.services.emr.runner-mode", "docker",
                    "floci.services.emr.zeppelin.enabled", "true");
        }
    }

    // A paragraph's run that has ended, as Zeppelin's job status names it.
    private static final Set<String> ENDED = Set.of("FINISHED", "ERROR", "ABORT");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EmrService emrService;

    @Inject
    Vertx vertx;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aNotesParagraphsRunOnTheClustersYarnAndItsUisWebSocketListsTheNote() throws Exception {
        // Enabled, the check needs Docker: without a daemon it fails rather than pass having run nothing.
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        String clusterId = emr("RunJobFlow", "{\"Name\":\"zeppelin\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"Applications\":[{\"Name\":\"Hadoop\"},{\"Name\":\"Spark\"},{\"Name\":\"Zeppelin\"}],"
                + "\"Instances\":{\"KeepJobFlowAliveWhenNoSteps\":true,\"InstanceGroups\":[{\"Name\":\"primary\","
                + "\"InstanceRole\":\"MASTER\",\"InstanceType\":\"m5.xlarge\",\"InstanceCount\":1}]}}")
                .then().statusCode(200).extract().jsonPath().getString("JobFlowId");
        cleanup.register(() -> terminateClusterAndAwaitCleanup(clusterId, emrService));
        String state = await("cluster " + clusterId + " to be WAITING").atMost(Duration.ofMinutes(20))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> emr("DescribeCluster", "{\"ClusterId\":\"" + clusterId + "\"}").jsonPath()
                        .getString("Cluster.Status.State"), found -> found.equals("WAITING")
                        || found.startsWith("TERMINATED"));
        assertEquals("WAITING", state);
        String host = clusterId.toLowerCase(Locale.ROOT) + "." + EmrZeppelin.HOST_LABEL + ".localhost:"
                + RestAssured.port;
        // The host answers with a 503 until the server does.
        await("the Zeppelin server of " + clusterId + " to answer").atMost(Duration.ofMinutes(5))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> zeppelin(host).get("/api/version").statusCode(), status -> status != 503);
        zeppelin(host).get("/api/version").then().statusCode(200);

        String noteId = zeppelin(host).body("{\"name\":\"floci\",\"paragraphs\":["
                + "{\"text\":\"%spark\\nprintln(s\\\"master ${sc.master} ${sc.applicationId}\\\")\\n"
                + "spark.range(1000).selectExpr(\\\"sum(id)\\\").collect()(0)\"},"
                + "{\"text\":\"%pyspark\\nimport sys\\nprint(sys.version_info[0], spark.range(1000).count())\"},"
                + "{\"text\":\"%sql\\nselect count(*) as n from range(42)\"}]}")
                .post("/api/notebook").then().statusCode(200).extract().jsonPath().getString("body");
        List<String> paragraphs = zeppelin(host).get("/api/notebook/" + noteId).then().statusCode(200).extract()
                .jsonPath().getList("body.paragraphs.id");

        String spark = run(host, noteId, paragraphs.get(0));
        assertTrue(spark.contains("master yarn application_"), spark);
        assertTrue(spark.contains("499500"), spark);
        String pyspark = run(host, noteId, paragraphs.get(1));
        assertTrue(pyspark.contains("3 1000"), pyspark);
        String sql = run(host, noteId, paragraphs.get(2));
        assertTrue(sql.contains("n\n42"), sql);

        // The web UI's WebSocket, through Floci: its list of notes names the note.
        CompletableFuture<String> notes = new CompletableFuture<>();
        // Held until the end: Vert.x closes a client, and its connections, once nothing holds it.
        WebSocketClient webSockets = vertx.createWebSocketClient();
        try {
            WebSocket socket = webSockets.connect(new WebSocketConnectOptions().setHost("localhost")
                    .setPort(RestAssured.port).setURI("/ws").addHeader("Host", host).setAllowOriginHeader(false)
                    .addHeader("Origin", "http://" + host)).toCompletionStage().toCompletableFuture()
                    .get(30, TimeUnit.SECONDS);
            // Zeppelin sends its messages as indented JSON.
            socket.textMessageHandler(text -> {
                if ("NOTES_INFO".equals(JsonPath.from(text).getString("op"))) {
                    notes.complete(text);
                }
            });
            socket.writeTextMessage("{\"op\":\"LIST_NOTES\",\"data\":{},\"principal\":\"anonymous\","
                    + "\"ticket\":\"anonymous\",\"roles\":\"[]\"}");
            String listed = notes.get(30, TimeUnit.SECONDS);
            assertTrue(JsonPath.from(listed).getList("data.notes.id").contains(noteId), listed);
        } finally {
            webSockets.close();
        }
    }

    // Runs a note's paragraph, as Zeppelin runs one in the background, and gives the text of its result once it has
    // finished; a paragraph that fails fails the check with its result.
    private static String run(String host, String noteId, String paragraphId) {
        String job = "/api/notebook/job/" + noteId + "/" + paragraphId;
        zeppelin(host).post(job).then().statusCode(200);
        String status = await("paragraph " + paragraphId + " to end").atMost(Duration.ofMinutes(10))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> zeppelin(host).get(job).then().statusCode(200).extract().jsonPath()
                        .getString("body.status"), ENDED::contains);
        JsonPath paragraph = zeppelin(host).get("/api/notebook/" + noteId + "/paragraph/" + paragraphId).then()
                .statusCode(200).extract().jsonPath();
        assertEquals("FINISHED", status, paragraph.prettify());
        return String.join("", paragraph.<String>getList("body.results.msg.data"));
    }

    private static RequestSpecification zeppelin(String host) {
        return given().header("Host", host).contentType("application/json");
    }
}
