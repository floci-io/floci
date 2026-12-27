package io.floci.aws.services.emr;

import io.floci.aws.config.EmulatorConfig;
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
import io.restassured.response.Response;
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
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.EmrRequests.awaitStep;
import static io.floci.aws.testing.EmrRequests.emr;
import static io.floci.aws.testing.EmrRequests.terminateClusterAndAwaitCleanup;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * JupyterHub on an EMR cluster through Floci's Docker runner for real, with {@code
 * floci.services.emr.jupyterhub.enabled} and {@code floci.services.emr.livy.enabled} on: an emr-7.5.0 cluster whose
 * {@code Applications} name JupyterHub alone runs, beside its primary node, Floci's image of the Jupyter project's
 * image of its release's JupyterHub, 1.5.0, with Sparkmagic, and Spark and Livy, which EMR installs with JupyterHub. A
 * client outside the cluster reaches JupyterHub's HTTPS through Floci on the cluster's own host: a browser signs in as
 * its administrator with EMR's password, a client gets a token with it and starts the administrator's notebook server,
 * which lists Sparkmagic's kernels, and a PySpark kernel runs a statement in a session on the cluster's Livy, which
 * runs it on the cluster's YARN, waiting for the session as long as the cluster's {@code jupyter-sparkmagic-conf}
 * says. Its notebooks are in Floci's S3, as the cluster's {@code jupyter-s3-conf} says: the notebook server lists one
 * already in the bucket's folder of its user, as a cluster with the same configuration saved it, and saves another
 * there. A new container of JupyterHub's, after its own stops, keeps the token working.
 *
 * <p>A nightly check: the release's Spark and Hive images, the Jupyter project's of about 890 MB and Sparkmagic's
 * install, Livy's download, the cluster's HDFS and YARN, and a YARN application take minutes and gigabytes.
 */
@QuarkusTest
@TestProfile(EmrJupyterHubNightlyIntegrationTest.Profile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// Bounded waits: the cluster's start of up to ten minutes, with Livy's download, its primary node's images, HDFS and
// YARN, JupyterHub's image, its install and its start, fifteen, the notebook server's start, three, Livy's server,
// five, the kernel's session and statement, ten, the step that starts JupyterHub again, two, its start, three, and
// two more for the requests between them; the Nightly checks job's timeout counts the 50.
@Timeout(value = 50, unit = TimeUnit.MINUTES)
class EmrJupyterHubNightlyIntegrationTest {

    /** Clusters run in containers, and run Floci's JupyterHub and Livy. */
    public static final class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci.services.emr.runner-mode", "docker",
                    "floci.services.emr.jupyterhub.enabled", "true",
                    "floci.services.emr.livy.enabled", "true");
        }
    }

    // The kernels the notebook server lists: Jupyter's own and Sparkmagic's, as on EMR.
    private static final Set<String> KERNELS = Set.of("python3", "pysparkkernel", "sparkkernel", "sparkrkernel");
    // How long Sparkmagic waits for a session on Livy, as the cluster's jupyter-sparkmagic-conf sets it, past the
    // minute it waits by default, which a session's YARN application on a cluster in containers can take.
    private static final int SESSION_STARTUP_SECONDS = 600;
    // A notebook of one cell, as the notebook server saves one; its minor version the last without cell ids.
    private static final String NOTEBOOK = "{\"cells\":[{\"cell_type\":\"code\",\"execution_count\":null,"
            + "\"metadata\":{},\"outputs\":[],\"source\":\"print('floci')\"}],\"metadata\":{},\"nbformat\":4,"
            + "\"nbformat_minor\":4}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    EmrService emrService;

    @Inject
    Vertx vertx;

    @Inject
    ContainerLifecycleManager lifecycle;

    @Inject
    EmulatorConfig config;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aPySparkKernelOfTheClustersJupyterHubRunsAStatementOnItsLivyThroughTheClustersHost() throws Exception {
        // Enabled, the check needs Docker: without a daemon it fails rather than pass having run nothing.
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        // The bucket of its notebooks, which "must already exist", with one in its administrator's folder.
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), "000000000000", Region.US_EAST_1);
        String bucket = "emr-jupyterhub-" + UUID.randomUUID().toString().substring(0, 8);
        s3.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> S3TestClients.deleteBucket(s3, bucket));
        String folder = "jupyter/" + EmrJupyterHub.ADMIN + "/";
        s3.putObject(request -> request.bucket(bucket).key(folder + "saved.ipynb"), RequestBody.fromString(NOTEBOOK));
        String clusterId = emr("RunJobFlow", "{\"Name\":\"jupyterhub\",\"ReleaseLabel\":\"emr-7.5.0\","
                + "\"Applications\":[{\"Name\":\"JupyterHub\"}],"
                + "\"Configurations\":[{\"Classification\":\"" + EmrJupyterHub.SPARKMAGIC_CLASSIFICATION + "\","
                + "\"Properties\":{\"livy_session_startup_timeout_seconds\":\"" + SESSION_STARTUP_SECONDS + "\"}},"
                + "{\"Classification\":\"" + EmrJupyterHub.S3_CLASSIFICATION + "\",\"Properties\":{\""
                + EmrJupyterHub.S3_ENABLED + "\":\"true\",\"" + EmrJupyterHub.S3_BUCKET + "\":\"" + bucket + "\"}}],"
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
        String host = clusterId.toLowerCase(Locale.ROOT) + "." + EmrJupyterHub.HOST_LABEL + ".localhost:"
                + RestAssured.port;
        // The host answers with a 503 until JupyterHub's container runs, its image made first, and JupyterHub answers
        // once it has started its proxy.
        await("the JupyterHub of " + clusterId + " to answer").atMost(Duration.ofMinutes(15))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> hub(host).get("/hub/login").statusCode(), status -> status == 200);

        // A browser: a wrong password shows the sign-in page again, and EMR's signs the administrator in.
        Response refused = signIn(host, "not-" + EmrJupyterHub.ADMIN_PASSWORD);
        assertEquals(200, refused.statusCode(), refused.asString());
        assertFalse(refused.cookies().containsKey("jupyterhub-hub-login"), refused.headers().toString());
        Response signedIn = signIn(host, EmrJupyterHub.ADMIN_PASSWORD);
        assertEquals(302, signedIn.statusCode(), signedIn.asString());
        assertTrue(signedIn.cookies().containsKey("jupyterhub-hub-login"), signedIn.headers().toString());

        // A client: a token of the administrator's, with which it starts their notebook server.
        String token = hub(host).contentType("application/json").body("{\"username\":\"" + EmrJupyterHub.ADMIN
                        + "\",\"password\":\"" + EmrJupyterHub.ADMIN_PASSWORD + "\"}")
                .post("/hub/api/authorizations/token").then().statusCode(200).extract().jsonPath().getString("token");
        assertNotNull(token);
        int spawned = hub(host, token).post("/hub/api/users/" + EmrJupyterHub.ADMIN + "/server").statusCode();
        assertTrue(spawned == 201 || spawned == 202, "the server's start answered " + spawned);
        String server = await("the notebook server of " + EmrJupyterHub.ADMIN + " to start")
                .atMost(Duration.ofMinutes(3)).pollInterval(Duration.ofSeconds(2))
                .until(() -> hub(host, token).get("/hub/api/users/" + EmrJupyterHub.ADMIN).then().statusCode(200)
                        .extract().jsonPath().getString("server"), Objects::nonNull);
        assertEquals("/user/" + EmrJupyterHub.ADMIN + "/", server);
        JsonPath kernelSpecs = hub(host, token).get(server + "api/kernelspecs").then().statusCode(200).extract()
                .jsonPath();
        assertTrue(kernelSpecs.getMap("kernelspecs").keySet().containsAll(KERNELS), kernelSpecs.prettify());

        // Its notebooks, in the bucket's folder of its user: the one saved there before, and one it saves.
        assertTrue(contents(host, token, server).contains("saved.ipynb"));
        int saved = hub(host, token).contentType("application/json")
                .body("{\"type\":\"notebook\",\"content\":" + NOTEBOOK + "}").put(server + "api/contents/floci.ipynb")
                .statusCode();
        assertTrue(saved == 200 || saved == 201, "the notebook's save answered " + saved);
        assertTrue(contents(host, token, server).contains("floci.ipynb"));
        assertTrue(s3.getObjectAsBytes(request -> request.bucket(bucket).key(folder + "floci.ipynb")).asUtf8String()
                .contains("print('floci')"));

        // A PySpark kernel, whose first statement opens a session on the cluster's Livy, once its server answers.
        String livy = clusterId.toLowerCase(Locale.ROOT) + "." + EmrLivy.HOST_LABEL + ".localhost:" + RestAssured.port;
        await("the Livy server of " + clusterId + " to answer").atMost(Duration.ofMinutes(5))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> given().header("Host", livy).get("/sessions").statusCode(), status -> status == 200);
        String kernelId = hub(host, token).contentType("application/json").body("{\"name\":\"pysparkkernel\"}")
                .post(server + "api/kernels").then().statusCode(201).extract().jsonPath().getString("id");
        String output = execute(host, token, server, kernelId,
                "print(spark.range(1000).selectExpr('sum(id)').first()[0])");
        assertTrue(output.contains("499500"), output);
        // The session the kernel opened, on the cluster's Livy, which ran it on YARN.
        JsonPath sessions = given().header("Host", livy).get("/sessions").then().statusCode(200).extract().jsonPath();
        assertEquals("pyspark", sessions.getString("sessions[0].kind"), sessions.prettify());
        assertTrue(sessions.getString("sessions[0].appId").startsWith("application_"), sessions.prettify());

        // Its users and their tokens stay while the cluster does: its container stopped, the cluster's next step starts
        // another on the cluster's volume, where the token still serves.
        String hubContainer = ContainerStorageHelper.dockerName(config, "emr-" + clusterId + "-jupyterhub");
        String stopped = lifecycle.getDockerClient().inspectContainerCmd(hubContainer).exec().getId();
        lifecycle.getDockerClient().stopContainerCmd(hubContainer).exec();
        String again = EmrRequests.addStep(clusterId, "again", "command-runner.jar", "true");
        assertEquals("COMPLETED", awaitStep(clusterId, again).jsonPath().getString("Step.Status.State"));
        assertNotEquals(stopped, lifecycle.getDockerClient().inspectContainerCmd(hubContainer).exec().getId());
        await("the JupyterHub of " + clusterId + " to answer again").atMost(Duration.ofMinutes(3))
                .pollInterval(Duration.ofSeconds(2))
                .until(() -> hub(host).get("/hub/login").statusCode(), status -> status == 200);
        assertEquals(EmrJupyterHub.ADMIN, hub(host, token).get("/hub/api/user").then().statusCode(200).extract()
                .jsonPath().getString("name"));
    }

    // The names in the top folder of the notebook server at server, as its file browser lists them.
    private static List<String> contents(String host, String token, String server) {
        return hub(host, token).get(server + "api/contents").then().statusCode(200).extract().jsonPath()
                .getList("content.name");
    }

    // Runs code in the kernel of that id through its WebSocket on the cluster's host, as JupyterLab's page does, and
    // gives what it printed and its result, once it has answered the request and gone idle: Sparkmagic's kernel prints
    // a statement's output, and a failure, with its traceback, as the check's message.
    private String execute(String host, String token, String server, String kernelId, String code) throws Exception {
        String session = UUID.randomUUID().toString();
        String request = UUID.randomUUID().toString();
        StringBuffer output = new StringBuffer();
        CompletableFuture<Void> replied = new CompletableFuture<>();
        CompletableFuture<Void> idle = new CompletableFuture<>();
        // Held until the end: Vert.x closes a client, and its connections, once nothing holds it.
        WebSocketClient webSockets = vertx.createWebSocketClient();
        try {
            // No Origin, as a script's: the notebook server checks one against the Host. The wait outlasts Floci's on
            // the handshake, a minute, so a handshake that fails ends with Floci's answer as the check's message.
            WebSocket socket = webSockets.connect(new WebSocketConnectOptions().setHost("localhost")
                    .setPort(RestAssured.port).setURI(server + "api/kernels/" + kernelId + "/channels?session_id="
                            + session).addHeader("Host", host).addHeader("Authorization", "token " + token)
                    .setAllowOriginHeader(false)).toCompletionStage().toCompletableFuture().get(90, TimeUnit.SECONDS);
            socket.textMessageHandler(text -> {
                JsonPath message = JsonPath.from(text);
                if (!request.equals(message.getString("parent_header.msg_id"))) {
                    return;
                }
                switch (message.getString("header.msg_type")) {
                    case "stream" -> output.append(message.getString("content.text"));
                    case "execute_result" -> output.append(message.getString("content.data.'text/plain'"));
                    case "error" -> output.append(message.getString("content.ename")).append(": ")
                            .append(message.getString("content.evalue")).append('\n')
                            .append(String.join("\n", message.<String>getList("content.traceback")));
                    case "execute_reply" -> replied.complete(null);
                    case "status" -> {
                        if ("idle".equals(message.getString("content.execution_state"))) {
                            idle.complete(null);
                        }
                    }
                    default -> {
                        // Displays, the session's table among them, and the kernel's other messages.
                    }
                }
            });
            socket.writeTextMessage("{\"header\":{\"msg_id\":\"" + request + "\",\"username\":\""
                    + EmrJupyterHub.ADMIN + "\",\"session\":\"" + session + "\",\"msg_type\":\"execute_request\","
                    + "\"version\":\"5.3\"},\"parent_header\":{},\"metadata\":{},\"channel\":\"shell\","
                    + "\"content\":{\"code\":\"" + code.replace("\"", "\\\"") + "\",\"silent\":false,"
                    + "\"store_history\":true,\"user_expressions\":{},\"allow_stdin\":false,\"stop_on_error\":true}}");
            CompletableFuture.allOf(replied, idle).get(10, TimeUnit.MINUTES);
        } finally {
            webSockets.close();
        }
        return output.toString();
    }

    // The administrator's sign-in form with that password, its answer not followed.
    private static Response signIn(String host, String password) {
        return hub(host).redirects().follow(false).contentType("application/x-www-form-urlencoded")
                .formParam("username", EmrJupyterHub.ADMIN).formParam("password", password).post("/hub/login");
    }

    private static RequestSpecification hub(String host, String token) {
        return hub(host).header("Authorization", "token " + token);
    }

    private static RequestSpecification hub(String host) {
        return given().header("Host", host);
    }
}
