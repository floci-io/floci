package io.floci.aws.services.emrcontainers;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.PullImageResultCallback;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CloudFormationSettingsProfile;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.EksRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * An EMR on EKS managed endpoint, run for real in the {@code docker} runner mode: it runs a Jupyter Enterprise Gateway
 * in its release's {@code notebook-spark} image from Amazon ECR Public, and a Jupyter client reaches it at its
 * {@code serverUrl} with a session token, as a browser's CORS preflight does without one. The client starts a
 * PySpark kernel there, and a session with a kernel of its own, which the kernels and sessions listings show that
 * token alone, and runs code on Floci's S3 over the PySpark kernel's WebSocket, as the guide's "Example: Deploy a
 * JupyterLab notebook" does through {@code JUPYTER_GATEWAY_URL}, then changes its Spark session's settings with
 * {@code %%configure}, as "Modifying PySpark session parameters" does, and runs code on Floci's S3 in the "Apache
 * Spark with Scala" kernel too, where Toree's {@code %AddJar} adds a jar. An endpoint whose {@code jeg-config} sets a
 * short idle timeout culls a kernel left idle, and one whose {@code jupyter-kernel-overrides} gives its kernels an
 * image runs each in a container of its own.
 *
 * <p>A nightly check: the release's notebook image is about 6 GB.
 */
@QuarkusTest
@TestProfile(CloudFormationSettingsProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
// One instance, so that the image is pulled once for the class.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EmrContainersGatewayNightlyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/emr-job";
    private static final String RELEASE = "emr-7.5.0-latest";
    // The release's notebook image, which the gateway's default template names.
    private static final String NOTEBOOK_IMAGE = "public.ecr.aws/emr-on-eks/notebook-spark/emr-7.5.0:latest";
    // Jupyter Enterprise Gateway's Scala launcher in that image, which holds launcher.KernelProfile.
    private static final String TOREE_LAUNCHER =
            "/usr/local/bin/kernel-launchers/scala/lib/toree-launcher_2.12-1.0.jar";
    private static final Duration ACTIVE_TIMEOUT = Duration.ofMinutes(5);
    // jupyter_server holds a kernel's handshake until the kernel answers, up to its own minute, and the PySpark kernel
    // answers once its Spark session is up.
    private static final Duration HANDSHAKE_TIMEOUT = Duration.ofMinutes(2);
    private static final Duration REPLY_TIMEOUT = Duration.ofMinutes(2);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    DockerClient docker;

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    // The notebook image's pull alone may take its twenty minutes.
    @BeforeAll
    @Timeout(value = 21, unit = TimeUnit.MINUTES)
    void pullImage() throws InterruptedException {
        // Enabled, the check needs Docker: without a daemon it fails rather than pass having run nothing.
        assertTrue(DockerAvailability.isAvailable(), "the nightly check needs a Docker daemon");
        docker.pullImageCmd(NOTEBOOK_IMAGE).exec(new PullImageResultCallback()).awaitCompletion(20, TimeUnit.MINUTES);
    }

    // The endpoint's gateway answers within its five minutes, each kernel's WebSocket opens within its two, once the
    // kernel is up, and each of the seven cells answers within its two: twenty-three minutes, and one for the requests
    // between. The Nightly checks' docker-runner group counts it.
    @Test
    @Timeout(value = 24, unit = TimeUnit.MINUTES)
    void pysparkKernelOnTheEndpointsGatewayRunsCodeOnFlocisS3() throws Exception {
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        cleanup.register(s3::close);
        String bucket = "emr-eks-jeg-" + UUID.randomUUID().toString().substring(0, 8);
        s3.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> S3TestClients.deleteBucket(s3, bucket));
        s3.putObject(request -> request.bucket(bucket).key("lines.txt"), RequestBody.fromString("a\nb\nc\n"));
        String virtualClusterId = virtualCluster();
        String endpointId = endpoint(virtualClusterId, "{}");
        String gateway = gateway(virtualClusterId, endpointId);
        String token = sessionToken(virtualClusterId, endpointId);

        HttpClient http = HttpClient.newHttpClient();
        assertEquals(401, http.send(HttpRequest.newBuilder(URI.create(gateway + "/api/kernelspecs")).build(),
                HttpResponse.BodyHandlers.discarding()).statusCode(), "a request without the session token");
        // A browser's CORS preflight carries no token, and the gateway answers it.
        HttpResponse<Void> preflight = http.send(HttpRequest.newBuilder(URI.create(gateway + "/api/kernels"))
                .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
                .header("Origin", "http://notebook.test").header("Access-Control-Request-Method", "POST").build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(200, preflight.statusCode());
        assertTrue(preflight.headers().firstValue("Access-Control-Allow-Methods").orElse("").contains("POST"),
                preflight.headers().toString());
        HttpResponse<String> specs = http.send(HttpRequest.newBuilder(URI.create(gateway + "/api/kernelspecs"))
                .header("Authorization", "token " + token).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, specs.statusCode(), specs.body());
        JsonNode kernelspecs = JSON.readTree(specs.body()).path("kernelspecs");
        assertTrue(kernelspecs.has("spark-python-kubernetes"), specs.body());
        assertEquals("Apache Spark with Scala",
                kernelspecs.at("/spark-scala-kubernetes/spec/display_name").stringValue(null));
        // As a Jupyter client sends its KERNEL_ variables.
        String kernelId = startKernel(http, gateway, token, """
                {"name": "spark-python-kubernetes",
                 "env": {"KERNEL_EXTRA_SPARK_OPTS": "--conf spark.app.name=from-kernel-env"}}
                """);
        // ListKernels lists the kernels started with the same session token, through the sessions API too, and the
        // sessions listing the sessions holding them.
        HttpResponse<String> created = http.send(HttpRequest.newBuilder(URI.create(gateway + "/api/sessions"))
                .header("Authorization", "token " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"path": "nightly.ipynb", "type": "notebook", "kernel": {"name": "python3"}}
                        """)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, created.statusCode(), created.body());
        JsonNode notebook = JSON.readTree(created.body());
        assertEquals(List.of(kernelId, notebook.at("/kernel/id").stringValue(null)), ids(http, gateway + "/api/kernels",
                token));
        assertEquals(List.of(notebook.path("id").stringValue(null)), ids(http, gateway + "/api/sessions", token));
        String another = sessionToken(virtualClusterId, endpointId);
        assertEquals(List.of(), ids(http, gateway + "/api/kernels", another), "another session token of the endpoint");
        assertEquals(List.of(), ids(http, gateway + "/api/sessions", another), "another session token of the endpoint");
        delete(http, gateway + "/api/sessions/" + notebook.path("id").stringValue(null), token);

        Messages messages = new Messages();
        WebSocket socket = connect(http, gateway, token, kernelId, messages);
        String session = UUID.randomUUID().toString();
        assertEquals("3", execute(socket, messages, session,
                "spark.read.text(\"s3://" + bucket + "/lines.txt\").count()"));
        assertEquals("'from-kernel-env'", execute(socket, messages, session, "spark.conf.get(\"spark.app.name\")"));
        // The restart ends the cell and keeps the kernel's id; the next cell's session runs with its settings.
        assertEquals("ok", run(socket, messages, session, """
                %%configure -f
                {"conf": {"spark.app.name": "from-configure"}, "executorMemory": "2g"}""", "execute_reply",
                "/content/status"));
        assertEquals("('from-configure', '2g')", execute(socket, messages, session,
                "spark.conf.get(\"spark.app.name\"), spark.conf.get(\"spark.executor.memory\")"));
        assertEquals(List.of(kernelId), ids(http, gateway + "/api/kernels", token));
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
        delete(http, gateway + "/api/kernels/" + kernelId, token);

        // The Scala kernel's Toree gives its cell a Spark session on Floci's S3 too.
        String scalaId = startKernel(http, gateway, token, "{\"name\": \"spark-scala-kubernetes\"}");
        Messages scalaMessages = new Messages();
        WebSocket scala = connect(http, gateway, token, scalaId, scalaMessages);
        String count = execute(scala, scalaMessages, session,
                "spark.read.textFile(\"s3://" + bucket + "/lines.txt\").count()");
        assertTrue(count.matches("(res\\d+: Long = )?3"), count);
        // Its magics load: %AddJar puts the image's Toree launcher, which the kernel does not run, on the cell's
        // class path.
        assertEquals("ok", run(scala, scalaMessages, session, "%AddJar file:" + TOREE_LAUNCHER, "execute_reply",
                "/content/status"));
        String added = execute(scala, scalaMessages, session, "classOf[launcher.KernelProfile].getName");
        assertTrue(added.matches("(res\\d+: String = )?launcher\\.KernelProfile"), added);
        scala.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
        delete(http, gateway + "/api/kernels/" + scalaId, token);
    }

    // The endpoint's gateway answers within its five minutes, and the kernel goes within its one: six minutes, and one
    // for the requests between. The Nightly checks' docker-runner group counts it.
    @Test
    @Timeout(value = 7, unit = TimeUnit.MINUTES)
    void endpointsJegConfigCullsAKernelLeftIdle() throws Exception {
        String virtualClusterId = virtualCluster();
        // The two settings "Jupyter Enterprise Gateway (JEG) configuration options" allow-lists.
        String endpointId = endpoint(virtualClusterId, """
                {"applicationConfiguration": [{"classification": "jeg-config", "properties": {
                  "RemoteMappingKernelManager.cull_idle_timeout": "10",
                  "RemoteMappingKernelManager.cull_interval": "5"}}]}""");
        String gateway = gateway(virtualClusterId, endpointId);
        String token = sessionToken(virtualClusterId, endpointId);
        HttpClient http = HttpClient.newHttpClient();
        String kernelId = startKernel(http, gateway, token, "{\"name\": \"python3\"}");
        assertEquals(List.of(kernelId), ids(http, gateway + "/api/kernels", token));

        await("the idle kernel culled").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                .until(() -> ids(http, gateway + "/api/kernels", token).isEmpty());
    }

    // Starts a kernel as a Jupyter client does, with the request body, and answers its id.
    private static String startKernel(HttpClient http, String gateway, String token, String body) throws Exception {
        HttpResponse<String> started = http.send(HttpRequest.newBuilder(URI.create(gateway + "/api/kernels"))
                .header("Authorization", "token " + token)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(201, started.statusCode(), started.body());
        return JSON.readTree(started.body()).path("id").stringValue(null);
    }

    // Opens the kernel's channels WebSocket, its messages going to messages.
    private static WebSocket connect(HttpClient http, String gateway, String token, String kernelId,
            Messages messages) throws Exception {
        return http.newWebSocketBuilder().header("Authorization", "token " + token)
                .buildAsync(URI.create(gateway.replaceFirst("^http", "ws") + "/api/kernels/" + kernelId
                        + "/channels"), messages)
                .get(HANDSHAKE_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
    }

    private static void delete(HttpClient http, String url, String token) throws Exception {
        assertEquals(204, http.send(HttpRequest.newBuilder(URI.create(url)).header("Authorization", "token " + token)
                .DELETE().build(), HttpResponse.BodyHandlers.discarding()).statusCode(), url);
    }

    // The endpoint's gateway answers within its five minutes; each kernel's container starts, and its WebSocket
    // opens, within its two, and each of the four cells answers within its two: seventeen minutes, and one for the
    // requests between. The Nightly checks' docker-runner group counts it.
    @Test
    @Timeout(value = 18, unit = TimeUnit.MINUTES)
    void kernelsTheOverridesGiveAnImageRunInContainersOfTheirOwn() throws Exception {
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        cleanup.register(s3::close);
        String bucket = "emr-eks-kernel-" + UUID.randomUUID().toString().substring(0, 8);
        s3.createBucket(request -> request.bucket(bucket));
        cleanup.register(() -> S3TestClients.deleteBucket(s3, bucket));
        s3.putObject(request -> request.bucket(bucket).key("lines.txt"), RequestBody.fromString("a\nb\nc\n"));
        String virtualClusterId = virtualCluster();
        // As "Custom kernel image with interactive endpoint" overrides them, with the release's own image.
        String endpointId = endpoint(virtualClusterId, """
                {"applicationConfiguration": [{"classification": "jupyter-kernel-overrides", "configurations": [
                  {"classification": "python3", "properties": {"container-image": "%s"}},
                  {"classification": "spark-python-kubernetes", "properties": {"container-image": "%s"}}]}]}"""
                .formatted(NOTEBOOK_IMAGE, NOTEBOOK_IMAGE));
        String gateway = gateway(virtualClusterId, endpointId);
        String token = sessionToken(virtualClusterId, endpointId);
        HttpClient http = HttpClient.newHttpClient();
        String session = UUID.randomUUID().toString();

        String python = startKernel(http, gateway, token, "{\"name\": \"python3\"}");
        assertEquals(1, docker.listContainersCmd().withNameFilter(List.of(python)).exec().size(),
                "the kernel's own container");
        Messages pythonMessages = new Messages();
        WebSocket pythonSocket = connect(http, gateway, token, python, pythonMessages);
        // Jupyter Enterprise Gateway's launcher gives the kernel its gateway's address.
        assertEquals("True", execute(pythonSocket, pythonMessages, session,
                "import os; os.environ.get('ENDPOINT_IP') is not None"));
        pythonSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
        delete(http, gateway + "/api/kernels/" + python, token);
        await("the kernel's container gone").atMost(Duration.ofMinutes(1)).pollInterval(Duration.ofSeconds(1))
                .until(() -> docker.listContainersCmd().withNameFilter(List.of(python)).exec().isEmpty());

        String pyspark = startKernel(http, gateway, token, "{\"name\": \"spark-python-kubernetes\"}");
        Messages messages = new Messages();
        WebSocket socket = connect(http, gateway, token, pyspark, messages);
        assertEquals("3", execute(socket, messages, session,
                "spark.read.text(\"s3://" + bucket + "/lines.txt\").count()"));
        // Its %%configure restarts it in a new container, under the same id, the client staying connected.
        assertEquals("ok", run(socket, messages, session, """
                %%configure -f
                {"conf": {"spark.app.name": "from-configure"}}""", "execute_reply", "/content/status"));
        assertEquals("'from-configure'", execute(socket, messages, session, "spark.conf.get(\"spark.app.name\")"));
        assertEquals(List.of(pyspark), ids(http, gateway + "/api/kernels", token));
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(10, TimeUnit.SECONDS);
        delete(http, gateway + "/api/kernels/" + pyspark, token);
    }

    // An endpoint of the virtual cluster with configurationOverrides, once it is ACTIVE.
    private String endpoint(String virtualClusterId, String configurationOverrides) {
        String endpointId = emr().body("""
                        {"name": "nightly", "type": "JUPYTER_ENTERPRISE_GATEWAY", "releaseLabel": "%s",
                         "executionRoleArn": "%s", "clientToken": "%s", "configurationOverrides": %s}
                        """.formatted(RELEASE, ROLE, UUID.randomUUID(), configurationOverrides))
                .post("/virtualclusters/" + virtualClusterId + "/endpoints")
                .then().statusCode(200)
                .extract().path("id");
        cleanup.register(() -> emr().delete("/virtualclusters/" + virtualClusterId + "/endpoints/" + endpointId)
                .then().statusCode(200));
        // ACTIVE once its gateway answers, or ended with errors where it cannot start, which stateDetails says.
        JsonNode endpoint = await().atMost(ACTIVE_TIMEOUT).pollInterval(Duration.ofSeconds(1))
                .until(() -> JSON.readTree(emr().get("/virtualclusters/" + virtualClusterId + "/endpoints/"
                        + endpointId).then().statusCode(200).extract().asString()).path("endpoint"),
                        settled -> !"CREATING".equals(settled.path("state").stringValue(null)));
        assertEquals("ACTIVE", endpoint.path("state").stringValue(null), endpoint.toString());
        return endpointId;
    }

    // Where the test reaches the endpoint's gateway: its serverUrl's path, on the test's own port, as the profile's
    // base URL names another.
    private static String gateway(String virtualClusterId, String endpointId) {
        String serverUrl = emr().get("/virtualclusters/" + virtualClusterId + "/endpoints/" + endpointId)
                .then().extract().path("endpoint.serverUrl");
        String path = URI.create(serverUrl).getPath();
        assertEquals(EmrContainersService.GATEWAY_PATH + endpointId, path);
        return "http://localhost:" + RestAssured.port + path;
    }

    // Runs code in the kernel and answers its result's text/plain.
    private static String execute(WebSocket socket, Messages messages, String session, String code) throws Exception {
        return run(socket, messages, session, code, "execute_result", "/content/data/text~1plain");
    }

    // Runs code in the kernel, as a Jupyter client sends an execute_request, and answers the field at pointer of the
    // first message of the type that answers it.
    private static String run(WebSocket socket, Messages messages, String session, String code, String type,
            String pointer) throws Exception {
        String messageId = UUID.randomUUID().toString();
        ObjectNode request = JSON.createObjectNode();
        request.putObject("header").put("msg_id", messageId).put("username", "nightly").put("session", session)
                .put("msg_type", "execute_request").put("version", "5.3").put("date", Instant.now().toString());
        request.putObject("parent_header");
        request.putObject("metadata");
        request.putObject("content").put("code", code).put("silent", false).put("store_history", true)
                .put("allow_stdin", false).put("stop_on_error", true).putObject("user_expressions");
        request.putArray("buffers");
        request.put("channel", "shell");
        socket.sendText(JSON.writeValueAsString(request), true).get(10, TimeUnit.SECONDS);
        return await("a " + type + " for " + code).atMost(REPLY_TIMEOUT).pollInterval(Duration.ofMillis(100))
                .until(() -> answer(messages, messageId, type, pointer), Objects::nonNull);
    }

    // The field at pointer of the first message of the type answering the request messageId among the messages come
    // so far, or null until it comes.
    private static String answer(Messages messages, String messageId, String type, String pointer) throws Exception {
        for (String text = messages.received.poll(); text != null; text = messages.received.poll()) {
            JsonNode message = JSON.readTree(text);
            if (!messageId.equals(message.at("/parent_header/msg_id").stringValue(null))) {
                continue;
            }
            String kind = message.at("/header/msg_type").stringValue(null);
            if (type.equals(kind)) {
                return message.at(pointer).stringValue(null);
            }
            if ("error".equals(kind)) {
                fail("the kernel raised: " + message.path("content"));
            }
        }
        return null;
    }

    // The ids the listing at url answers a request carrying token with.
    private static List<String> ids(HttpClient http, String url, String token) throws Exception {
        HttpResponse<String> listed = http.send(HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "token " + token).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, listed.statusCode(), listed.body());
        List<String> ids = new ArrayList<>();
        JSON.readTree(listed.body()).forEach(kernel -> ids.add(kernel.path("id").stringValue(null)));
        return ids;
    }

    private static String sessionToken(String virtualClusterId, String endpointId) {
        return emr().body("""
                        {"executionRoleArn": "%s", "credentialType": "TOKEN"}
                        """.formatted(ROLE))
                .post("/virtualclusters/" + virtualClusterId + "/endpoints/" + endpointId + "/credentials")
                .then().statusCode(200)
                .extract().path("credentials.token");
    }

    private String virtualCluster() {
        String eksCluster = "emr-" + UUID.randomUUID().toString().substring(0, 8);
        EksRequests.eks(ACCOUNT, REGION)
                .body("""
                        {"name": "%s", "roleArn": "arn:aws:iam::000000000000:role/eks-role", "version": "1.29"}
                        """.formatted(eksCluster))
                .post("/clusters")
                .then().statusCode(200);
        cleanup.register(() -> EksRequests.eks(ACCOUNT, REGION).delete("/clusters/" + eksCluster)
                .then().statusCode(200));
        String id = emr().body("""
                        {"name": "nightly", "clientToken": "%s",
                         "containerProvider": {"type": "EKS", "id": "%s", "info": {"eksInfo": {"namespace": "spark"}}}}
                        """.formatted(UUID.randomUUID(), eksCluster))
                .post("/virtualclusters")
                .then().statusCode(200)
                .extract().path("id");
        cleanup.register(() -> emr().delete("/virtualclusters/" + id).then().statusCode(200));
        return id;
    }

    private static RequestSpecification emr() {
        return given().header("Authorization", EnforcementFixtures.auth(ACCOUNT, REGION, "emr-containers"))
                .contentType("application/json")
                .urlEncodingEnabled(false);
    }

    /** The kernel's messages, each whole, as its WebSocket sends them. */
    private static final class Messages implements WebSocket.Listener {
        final BlockingQueue<String> received = new LinkedBlockingQueue<>();
        private final StringBuilder partial = new StringBuilder();

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                received.add(partial.toString());
                partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }
    }
}
