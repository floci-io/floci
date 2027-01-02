package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.Event;
import com.github.dockerjava.api.model.EventType;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.S3Uri;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.TrainingJobResource;
import io.floci.aws.testing.EventRuleQueue;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsExecutions;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
// Real containers may take up to awaitTerminalStatus's 150 s, past the suite's 2-minute default.
@Timeout(value = 3, unit = TimeUnit.MINUTES)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class SageMakerDockerNightlyIntegrationTest {
    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=%s/20260205/us-east-1/sagemaker/aws4_request";

    /** Answers an invocation with the model's prefix.txt followed by the request body upper-cased. */
    private static final String UPPERCASING_SERVER = "trap 'exit 0' TERM; cat > /server.py <<'PY'\nfrom http.server import BaseHTTPRequestHandler,HTTPServer\nfrom pathlib import Path\nmodel=Path('/opt/ml/model/prefix.txt').read_bytes()\nclass H(BaseHTTPRequestHandler):\n def do_GET(self):\n  self.send_response(200 if self.path == '/ping' else 404); self.end_headers()\n def do_POST(self):\n  n=int(self.headers.get('content-length','0')); b=self.rfile.read(n); self.send_response(200); self.send_header('Content-Type','text/plain'); self.end_headers(); self.wfile.write(model+b.upper())\nHTTPServer(('0.0.0.0',8080),H).serve_forever()\nPY\npython /server.py & wait $!";

    /** Trains until SIGTERM and only then writes its model. */
    private static final String SAVE_MODEL_ON_SIGTERM =
            "trap 'echo best > /opt/ml/model/weights; exit 143' TERM; mkfifo /tmp/hold; cat /tmp/hold & wait";

    @Inject DockerClient dockerClient;
    @Inject S3Service s3Service;
    @Inject SageMakerService sageMakerService;
    @Inject EmulatorConfig config;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(isDockerAvailable(), "Docker daemon must be available for SageMaker Docker tests");
    }

    @Test
    void trainingJobRunsRealContainerAndUploadsModelArtifacts() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "sm-train-" + suffix;
        s3Service.createBucket(bucket, "us-east-1");
        s3Service.putObject(bucket, "input/data.txt", "hello".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        String job = "sm-train-" + suffix;
        String pattern = """
                {"source":["aws.sagemaker"],"detail-type":["SageMaker Training Job State Change"],
                 "detail":{"TrainingJobName":["%s"],"SecondaryStatus":["Uploading","Completed"]}}
                """.formatted(job);
        try (EventRuleQueue queue = EventRuleQueue.route("test", "us-east-1", job, pattern)) {
            String arn = post("SageMaker.CreateTrainingJob", """
                    {
                      "TrainingJobName":"%s",
                      "AlgorithmSpecification":{
                        "TrainingImage":"%s",
                        "ContainerEntrypoint":["/bin/sh","-c"],
                        "ContainerArguments":["test \\"$MODE\\" = dev && echo ok > /opt/ml/output/status && cp /opt/ml/input/data/train/data.txt /opt/ml/model/model.txt"]
                      },
                      "InputDataConfig":[{"ChannelName":"train","DataSource":{"S3DataSource":{"S3Uri":"s3://%s/input"}},"ContentType":"text/plain","TrainingInputMode":"File"}],
                      "OutputDataConfig":{"S3OutputPath":"s3://%s/output"},
                      "ResourceConfig":{"InstanceType":"ml.m5.large","InstanceCount":1,"VolumeSizeInGB":1},
                      "StoppingCondition":{"MaxRuntimeInSeconds":60},
                      "Environment":{"MODE":"dev"}
                    }
                    """.formatted(job, TestImages.BUSYBOX, bucket, bucket)).then().statusCode(200)
                    .body("TrainingJobArn", notNullValue()).extract().path("TrainingJobArn");

            waitForTraining(job, "Completed");
            String artifact = post("SageMaker.DescribeTrainingJob", "{\"TrainingJobName\":\"%s\"}".formatted(job))
                    .then().statusCode(200).body("TrainingJobStatus", equalTo("Completed"))
                    .body("Environment", equalTo(Map.of("MODE", "dev")))
                    .extract().path("ModelArtifacts.S3ModelArtifacts");
            S3Uri uri = S3Uri.parse(artifact);
            assertNotNull(s3Service.getObject(uri.bucket(), uri.key()).getData());

            Map<String, JsonNode> states = new HashMap<>();
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
                for (JsonNode event : queue.drain()) {
                    states.put(event.at("/detail/SecondaryStatus").asString(), event);
                }
                assertEquals(Set.of("Uploading", "Completed"), states.keySet());
            });
            JsonNode uploading = states.get("Uploading");
            JsonNode completed = states.get("Completed");
            assertEquals(arn, uploading.at("/resources/0").asString());
            assertEquals("InProgress", uploading.at("/detail/TrainingJobStatus").asString());
            assertTrue(uploading.at("/detail/ModelArtifacts").isMissingNode());
            assertEquals(arn, completed.at("/resources/0").asString());
            assertEquals(artifact, completed.at("/detail/ModelArtifacts/S3ModelArtifacts").asString());
        }
    }

    @Test
    void endpointHostsRealContainerAndRuntimeProxiesInvocations() throws Exception {
        String prefix = "sm-ep-" + Long.toUnsignedString(System.nanoTime(), 36);
        String pattern = """
                {"source":["aws.sagemaker"],"detail-type":["SageMaker Endpoint State Change"],
                 "detail":{"EndpointName":[{"prefix":"%s-endpoint-"}],"EndpointStatus":["IN_SERVICE"]}}
                """.formatted(prefix);
        try (EventRuleQueue queue = EventRuleQueue.route("test", "us-east-1", prefix, pattern)) {
            String endpoint = createUppercasingEndpoint(prefix);
            try {
                waitForEndpoint(endpoint, "InService");
                invoke(endpoint).then().statusCode(200).body(equalTo("MODEL:HELLO"));

                JsonNode ready = await().atMost(Duration.ofSeconds(10))
                        .until(() -> queue.drain().stream().findFirst().orElse(null), Objects::nonNull);
                assertEquals(endpoint, ready.path("detail").path("EndpointName").asString());
                assertEquals("IN_SERVICE", ready.path("detail").path("EndpointStatus").asString());

                // Python's HTTP server writes request lines to stderr, including the invocation.
                // Query the CloudWatch Logs API rather than inspecting the Docker daemon's log.
                await().atMost(Duration.ofSeconds(20)).until(() -> {
                    Response logs = given()
                            .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/logs/aws4_request")
                            .header("X-Amz-Target", "Logs_20140328.FilterLogEvents")
                            .contentType("application/x-amz-json-1.1")
                            .body("{\"logGroupName\":\"/aws/sagemaker/Endpoints/%s\"}".formatted(endpoint))
                            .when().post("/");
                    return logs.statusCode() == 200 && logs.jsonPath().<Map<String, Object>>getList("events").stream()
                            .anyMatch(event -> String.valueOf(event.get("message")).contains("POST /invocations")
                                    && String.valueOf(event.get("logStreamName")).startsWith("AllTraffic/"));
                });
            } finally {
                post("SageMaker.DeleteEndpoint", "{\"EndpointName\":\"%s\"}".formatted(endpoint)).then().statusCode(200);
            }
        }
    }

    /**
     * The Step Functions guide's train and deploy workflow: a state machine trains a job, makes a model of the
     * artifacts in its result and deploys it, and another invokes the endpoint.
     */
    @Test
    void aStateMachineTrainsDeploysAndInvokesAModel() throws Exception {
        String name = "sm-sfn-" + Long.toString(System.nanoTime(), 36);
        s3Service.createBucket(name, "us-east-1");
        try {
            Response deployed = StepFunctionsExecutions.runInRegion("us-east-1", """
                    {"StartAt": "Train", "States": {
                      "Train": {"Type": "Task", "Resource": "arn:aws:states:::sagemaker:createTrainingJob.sync",
                        "Parameters": {"TrainingJobName": "%1$s",
                          "AlgorithmSpecification": {"TrainingImage": "%2$s", "ContainerEntrypoint": ["/bin/sh", "-c"],
                            "ContainerArguments": ["mkdir -p /opt/ml/model && printf MODEL: > /opt/ml/model/prefix.txt"]},
                          "OutputDataConfig": {"S3OutputPath": "s3://%1$s/output"},
                          "ResourceConfig": {"InstanceType": "ml.m5.large", "InstanceCount": 1, "VolumeSizeInGB": 1},
                          "StoppingCondition": {"MaxRuntimeInSeconds": 60}}, "Next": "Model"},
                      "Model": {"Type": "Task", "Resource": "arn:aws:states:::sagemaker:createModel",
                        "Parameters": {"ModelName.$": "$.TrainingJobName", "PrimaryContainer": {"Image": "%3$s",
                          "ModelDataUrl.$": "$.ModelArtifacts.S3ModelArtifacts",
                          "ContainerEntrypoint": ["/bin/sh", "-c"], "ContainerArguments": [%4$s]}}, "Next": "Config"},
                      "Config": {"Type": "Task", "Resource": "arn:aws:states:::sagemaker:createEndpointConfig",
                        "Parameters": {"EndpointConfigName": "%1$s", "ProductionVariants": [{"VariantName": "AllTraffic",
                          "ModelName": "%1$s", "InitialInstanceCount": 1, "InstanceType": "ml.t2.medium"}]},
                        "Next": "Endpoint"},
                      "Endpoint": {"Type": "Task", "Resource": "arn:aws:states:::sagemaker:createEndpoint",
                        "Parameters": {"EndpointName": "%1$s", "EndpointConfigName": "%1$s"}, "End": true}}}
                    """.formatted(name, TestImages.BUSYBOX, TestImages.PYTHON_ALPINE, json(UPPERCASING_SERVER)),
                    Duration.ofSeconds(60));
            assertEquals("SUCCEEDED", deployed.jsonPath().getString("status"), deployed.asString());
            waitForEndpoint(name, "InService");

            Response invoked = StepFunctionsExecutions.runInRegion("us-east-1", """
                    {"StartAt": "Invoke", "States": {"Invoke": {"Type": "Task", "End": true,
                      "Resource": "arn:aws:states:::aws-sdk:sagemakerruntime:invokeEndpoint",
                      "Parameters": {"EndpointName": "%s", "ContentType": "text/plain", "Body": "hello"}}}}
                    """.formatted(name));

            JsonPath answer = JsonPath.from(invoked.jsonPath().getString("output"));
            assertEquals("MODEL:HELLO", answer.getString("Body"));
            assertEquals("AllTraffic", answer.getString("InvokedProductionVariant"));
        } finally {
            post("SageMaker.DeleteEndpoint", "{\"EndpointName\":\"%s\"}".formatted(name));
            post("SageMaker.DeleteEndpointConfig", "{\"EndpointConfigName\":\"%s\"}".formatted(name));
            post("SageMaker.DeleteModel", "{\"ModelName\":\"%s\"}".formatted(name));
        }
    }

    /**
     * #5664: Floci's shutdown removes every endpoint container, and the stored endpoint still says InService. The
     * startup restore starts it again from its model, model data included, so InvokeEndpoint answers again. Removing
     * the container stands in for the shutdown, and the restore is what startup calls.
     */
    @Test
    void anEndpointWhoseContainerIsGoneServesAgainOnceRestored() throws Exception {
        String endpoint = createUppercasingEndpoint("sm-restore");
        waitForEndpoint(endpoint, "InService");
        try {
            for (Container container : dockerClient.listContainersCmd().withShowAll(true)
                    .withNameFilter(List.of(containerName(endpoint))).exec()) {
                dockerClient.removeContainerCmd(container.getId()).withForce(true).exec();
            }
            invoke(endpoint).then().statusCode(424).body("__type", equalTo("ModelError"));

            sageMakerService.restorePersistedRuntime();

            waitForEndpoint(endpoint, "InService");
            invoke(endpoint).then().statusCode(200).body(equalTo("MODEL:HELLO"));
        } finally {
            post("SageMaker.DeleteEndpoint", "{\"EndpointName\":\"%s\"}".formatted(endpoint));
        }
    }

    /**
     * Creates an endpoint whose model answers an invocation with its model data, {@code MODEL:}, followed by the
     * request body upper-cased, and returns its name. The model data is copied in from S3 as the endpoint starts.
     */
    private String createUppercasingEndpoint(String prefix) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = prefix + "-" + suffix;
        s3Service.createBucket(bucket, "us-east-1");
        s3Service.putObject(bucket, "prefix.txt", "MODEL:".getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
        String model = prefix + "-model-" + suffix;
        String cfg = prefix + "-cfg-" + suffix;
        String endpoint = prefix + "-endpoint-" + suffix;
        post("SageMaker.CreateModel", """
                {"ModelName":"%s","PrimaryContainer":{"Image":"%s","ModelDataUrl":"s3://%s/prefix.txt","ContainerEntrypoint":["/bin/sh","-c"],"ContainerArguments":[%s]}}
                """.formatted(model, TestImages.PYTHON_ALPINE, bucket, json(UPPERCASING_SERVER))).then().statusCode(200);
        post("SageMaker.CreateEndpointConfig", """
                {"EndpointConfigName":"%s","ProductionVariants":[{"VariantName":"AllTraffic","ModelName":"%s","InitialInstanceCount":1,"InstanceType":"ml.t2.medium","InitialVariantWeight":1.0}]}
                """.formatted(cfg, model)).then().statusCode(200);
        post("SageMaker.CreateEndpoint", "{\"EndpointName\":\"%s\",\"EndpointConfigName\":\"%s\"}".formatted(endpoint, cfg))
                .then().statusCode(200);
        return endpoint;
    }

    /** The container of an endpoint of the default account in us-east-1, named as production names it. */
    private String containerName(String endpoint) {
        return SageMakerEndpointManager.containerName(config, "000000000000", "us-east-1", endpoint);
    }

    private Response invoke(String endpoint) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/runtime.sagemaker/aws4_request")
                .contentType("text/plain").body("hello")
                .when().post("/endpoints/%s/invocations".formatted(endpoint));
    }

    @Test
    void stoppingATrainingJobKeepsItsModel() throws Exception {
        String job = createTrainingJob("sm-stop", SAVE_MODEL_ON_SIGTERM, 300);
        // Wait for the container to actually be running, blocked on an empty pipe, so the stop
        // reaches a real running container rather than one still being staged.
        awaitTrainingContainerRunning("000000000000", job);
        post("SageMaker.StopTrainingJob", "{\"TrainingJobName\":\"%s\"}".formatted(job)).then().statusCode(200);
        assertStoppedWithModel(job, "Stopped");
    }

    @Test
    void aTrainingJobPastItsTimeLimitKeepsItsModel() throws Exception {
        assertStoppedWithModel(createTrainingJob("sm-limit", SAVE_MODEL_ON_SIGTERM, 5), "MaxRuntimeExceeded");
    }

    /**
     * #13299: two accounts each have a bucket and a job of the same names, and both jobs run at once. Each job
     * trains on its own account's input and leaves its model in that account's bucket.
     */
    @Test
    void jobsOfTheSameNameInTwoAccountsRunSideBySide() throws Exception {
        List<String> accounts = List.of("111111111111", "222222222222");
        String job = "sm-accounts-" + Long.toString(System.nanoTime(), 36);
        for (String account : accounts) {
            RequestScopes.runAs(account, "us-east-1", () -> {
                s3Service.createBucket(job, "us-east-1");
                s3Service.putObject(job, "input/data.txt", account.getBytes(StandardCharsets.UTF_8), "text/plain", Map.of());
            });
            createTrainingJob(account, job, "train", "trap 'cp /opt/ml/input/data/train/data.txt /opt/ml/model/; exit 143' TERM; "
                    + "mkfifo /tmp/hold; cat /tmp/hold & wait", 300);
            awaitTrainingContainerRunning(account, job);
        }
        String name = "{\"TrainingJobName\":\"%s\"}".formatted(job);
        for (String account : accounts) {
            post(account, "SageMaker.StopTrainingJob", name).then().statusCode(200);
        }
        for (String account : accounts) {
            assertEquals("Stopped", awaitTerminalStatus("Stopped", () -> post(account, "SageMaker.DescribeTrainingJob", name)
                    .then().statusCode(200).extract().path("TrainingJobStatus")));
            byte[] model = RequestScopes.callAs(account, "us-east-1",
                    () -> s3Service.getObject(job, "output/" + job + "/output/model.tar.gz")).getData();
            try (TarArchiveInputStream tar = new TarArchiveInputStream(new GZIPInputStream(
                    new ByteArrayInputStream(model)))) {
                assertEquals("data.txt", tar.getNextEntry().getName());
                assertEquals(account, new String(tar.readAllBytes(), StandardCharsets.UTF_8));
            }
        }
    }

    private void assertStoppedWithModel(String job, String secondaryStatus) throws IOException {
        waitForTraining(job, "Stopped");
        String artifact = post("SageMaker.DescribeTrainingJob", "{\"TrainingJobName\":\"%s\"}".formatted(job))
                .then().statusCode(200).body("SecondaryStatus", equalTo(secondaryStatus))
                .extract().path("ModelArtifacts.S3ModelArtifacts");
        S3Uri uri = S3Uri.parse(artifact);
        try (TarArchiveInputStream tar = new TarArchiveInputStream(new GZIPInputStream(
                new ByteArrayInputStream(s3Service.getObject(uri.bucket(), uri.key()).getData())))) {
            assertEquals("weights", tar.getNextEntry().getName());
        }
    }

    @Test
    void failedTrainingJobReportsItsFailureFile() {
        String job = createTrainingJob("sm-fail",
                "mkdir -p /opt/ml/output; echo column y is missing > /opt/ml/output/failure; "
                        + "echo some warning >&2; exit 1", 60);

        waitForTraining(job, "Failed");
        post("SageMaker.DescribeTrainingJob", "{\"TrainingJobName\":\"%s\"}".formatted(job))
                .then().statusCode(200).body("FailureReason", equalTo("column y is missing"));
    }

    /** Creates a training job without input that runs {@code command} in a shell, and returns its name. */
    private String createTrainingJob(String prefix, String command, int maxRuntimeInSeconds) {
        String job = prefix + "-" + Long.toString(System.nanoTime(), 36);
        s3Service.createBucket(job, "us-east-1");
        createTrainingJob("test", job, null, command, maxRuntimeInSeconds);
        return job;
    }

    /** Creates a training job that reads {@code inputChannel}, unless null, from input/ of the bucket named after it. */
    private void createTrainingJob(String accessKeyId, String job, String inputChannel, String command,
                                   int maxRuntimeInSeconds) {
        String input = inputChannel == null ? "" : """
                "InputDataConfig":[{"ChannelName":"%s","DataSource":{"S3DataSource":{"S3Uri":"s3://%s/input"}}}],
                """.formatted(inputChannel, job);
        post(accessKeyId, "SageMaker.CreateTrainingJob", """
                {
                  "TrainingJobName":"%s",
                  "AlgorithmSpecification":{
                    "TrainingImage":"%s",
                    "ContainerEntrypoint":["/bin/sh","-c"],
                    "ContainerArguments":[%s]
                  },
                  %s"OutputDataConfig":{"S3OutputPath":"s3://%s/output"},
                  "ResourceConfig":{"InstanceType":"ml.m5.large","InstanceCount":1,"VolumeSizeInGB":1},
                  "StoppingCondition":{"MaxRuntimeInSeconds":%d}
                }
                """.formatted(job, TestImages.BUSYBOX, json(command), input, job, maxRuntimeInSeconds)).then().statusCode(200);
    }

    @Test
    void deletingAnEndpointDuringStartupDoesNotResurrectIt() throws Exception {
        String suffix = Long.toString(System.nanoTime(), 36);
        String model = "sm-del-model-" + suffix;
        String cfg = "sm-del-cfg-" + suffix;
        String endpoint = "sm-del-endpoint-" + suffix;
        // DeleteEndpoint returns while CreateEndpoint's async start is still bringing the container
        // up, well before /ping can succeed, so the start it races is always still in flight.
        String script = "trap 'exit 0' TERM; cat > /server.py <<'PY'\nfrom http.server import BaseHTTPRequestHandler,HTTPServer\nclass H(BaseHTTPRequestHandler):\n def do_GET(self):\n  self.send_response(200); self.end_headers()\nHTTPServer(('0.0.0.0',8080),H).serve_forever()\nPY\npython /server.py & wait $!";
        post("SageMaker.CreateModel", """
                {"ModelName":"%s","PrimaryContainer":{"Image":"%s","ContainerEntrypoint":["/bin/sh","-c"],"ContainerArguments":[%s]}}
                """.formatted(model, TestImages.PYTHON_ALPINE, json(script))).then().statusCode(200);
        post("SageMaker.CreateEndpointConfig", """
                {"EndpointConfigName":"%s","ProductionVariants":[{"VariantName":"AllTraffic","ModelName":"%s","InitialInstanceCount":1,"InstanceType":"ml.t2.medium","InitialVariantWeight":1.0}]}
                """.formatted(cfg, model)).then().statusCode(200);
        // A superseded start tears down the container it brought up, so that container being
        // destroyed marks the point where the worker has decided. Watching Docker's event stream
        // rather than polling for the container means a container that is created and discarded
        // between two polls is still seen: events are queued and replayed from the watch's start.
        try (ContainerDestroyWatch discarded =
                new ContainerDestroyWatch(dockerClient, containerName(endpoint))) {
            post("SageMaker.CreateEndpoint", "{\"EndpointName\":\"%s\",\"EndpointConfigName\":\"%s\"}".formatted(endpoint, cfg))
                    .then().statusCode(200);
            post("SageMaker.DeleteEndpoint", "{\"EndpointName\":\"%s\"}".formatted(endpoint)).then().statusCode(200);
            // Let the superseded start worker finish (it should discard its result, not persist it).
            assertTrue(discarded.await(Duration.ofSeconds(30)),
                    "the superseded start should have discarded the container it brought up");
        }
        post("SageMaker.DescribeEndpoint", "{\"EndpointName\":\"%s\"}".formatted(endpoint)).then().statusCode(400);
    }

    /**
     * Watches Docker's event stream for the destruction of a container whose name contains the
     * given fragment. The stream is opened before the container exists and replays from that
     * moment, so unlike polling for the container this cannot miss one that came and went inside
     * a single poll interval.
     */
    private static final class ContainerDestroyWatch implements AutoCloseable {
        private final CountDownLatch destroyed = new CountDownLatch(1);
        private final ResultCallback.Adapter<Event> events;

        ContainerDestroyWatch(DockerClient dockerClient, String nameFragment) {
            events = dockerClient.eventsCmd()
                    .withEventTypeFilter(EventType.CONTAINER)
                    .withEventFilter("destroy")
                    .withSince(String.valueOf(Instant.now().getEpochSecond()))
                    .exec(new ResultCallback.Adapter<Event>() {
                        @Override
                        public void onNext(Event event) {
                            String name = event.getActor() == null
                                    ? null : event.getActor().getAttributes().get("name");
                            if (name != null && name.contains(nameFragment)) {
                                destroyed.countDown();
                            }
                        }
                    });
        }

        boolean await(Duration timeout) throws InterruptedException {
            return destroyed.await(timeout.toMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public void close() throws IOException {
            events.close();
        }
    }

    private void awaitTrainingContainerRunning(String account, String job) {
        TrainingJobResource resource = new TrainingJobResource();
        resource.accountId = account;
        resource.region = "us-east-1";
        resource.trainingJobName = job;
        awaitContainerRunning(SageMakerTrainingRunner.containerName(config, resource));
    }

    private void awaitContainerRunning(String nameFragment) {
        await().atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(100)).until(() ->
                !dockerClient.listContainersCmd().withNameFilter(List.of(nameFragment)).exec().isEmpty());
    }

    private void waitForTraining(String job, String status) {
        String current = awaitTerminalStatus(status, () -> post("SageMaker.DescribeTrainingJob",
                "{\"TrainingJobName\":\"%s\"}".formatted(job)).then().statusCode(200).extract().path("TrainingJobStatus"));
        if ("Failed".equals(current) && !status.equals(current)) {
            throw new AssertionError("Training failed");
        }
    }

    private void waitForEndpoint(String endpoint, String status) {
        String current = awaitTerminalStatus(status, () -> post("SageMaker.DescribeEndpoint",
                "{\"EndpointName\":\"%s\"}".formatted(endpoint)).then().statusCode(200).extract().path("EndpointStatus"));
        if ("Failed".equals(current) && !status.equals(current)) {
            throw new AssertionError("Endpoint failed");
        }
    }

    /** Polls until the resource reaches the wanted status, or Failed, and returns the status it reached. */
    private static String awaitTerminalStatus(String wanted, Callable<String> currentStatus) {
        return await().atMost(Duration.ofSeconds(150)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(100))
                .until(currentStatus, current -> wanted.equals(current) || "Failed".equals(current));
    }

    private Response post(String target, String body) {
        return post("test", target, body);
    }

    private Response post(String accessKeyId, String target, String body) {
        return given().header("Authorization", AUTH.formatted(accessKeyId)).header("X-Amz-Target", target)
                .contentType("application/x-amz-json-1.1").body(body).when().post("/");
    }

    private boolean isDockerAvailable() {
        try { dockerClient.pingCmd().exec(); return true; } catch (Exception e) { return false; }
    }

    private String json(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
