package com.floci.test;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.retries.api.BackoffStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectRequest;
import software.amazon.awssdk.services.sagemaker.SageMakerClient;
import software.amazon.awssdk.services.sagemaker.model.AssemblyType;
import software.amazon.awssdk.services.sagemaker.model.BatchStrategy;
import software.amazon.awssdk.services.sagemaker.model.CreateEndpointConfigResponse;
import software.amazon.awssdk.services.sagemaker.model.CreateModelResponse;
import software.amazon.awssdk.services.sagemaker.model.CreateTrainingJobResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeModelResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeProcessingJobResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeTrainingJobResponse;
import software.amazon.awssdk.services.sagemaker.model.DescribeTransformJobResponse;
import software.amazon.awssdk.services.sagemaker.model.ListEndpointConfigsResponse;
import software.amazon.awssdk.services.sagemaker.model.ProcessingJobStatus;
import software.amazon.awssdk.services.sagemaker.model.S3DataType;
import software.amazon.awssdk.services.sagemaker.model.SplitType;
import software.amazon.awssdk.services.sagemaker.model.TrainingJobStatus;
import software.amazon.awssdk.services.sagemaker.model.TransformInstanceType;
import software.amazon.awssdk.services.sagemaker.model.TransformJobStatus;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SageMakerTest {

    private static final String TRAINING_IMAGE = "busybox:stable";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/sdk-test-role";

    static SageMakerClient sagemaker;
    static S3Client s3;
    static String modelName;
    static String endpointConfigName;
    static String bucket;
    static String trainingJobName;

    @BeforeAll
    static void setup() {
        sagemaker = TestFixtures.sageMakerClient();
        s3 = TestFixtures.s3Client();
        modelName = "sdk-test-model";
        endpointConfigName = "sdk-test-endpoint-config";
        bucket = "sdk-test-sagemaker";
        trainingJobName = "sdk-test-training-job";
    }

    @AfterAll
    static void teardown() {
        sagemaker.close();
        s3.close();
    }

    @Test
    @Order(1)
    void createModel() {
        CreateModelResponse resp = sagemaker.createModel(r -> r
                .modelName(modelName)
                .primaryContainer(c -> c.image(TRAINING_IMAGE))
                .executionRoleArn(ROLE_ARN));

        assertThat(resp.modelArn()).contains(":model/" + modelName);
    }

    @Test
    @Order(2)
    void describeModel() {
        DescribeModelResponse resp = sagemaker.describeModel(r -> r.modelName(modelName));

        assertThat(resp.modelName()).isEqualTo(modelName);
    }

    @Test
    @Order(3)
    void createEndpointConfig() {
        CreateEndpointConfigResponse resp = sagemaker.createEndpointConfig(r -> r
                .endpointConfigName(endpointConfigName)
                .productionVariants(v -> v
                        .variantName("AllTraffic")
                        .modelName(modelName)
                        .initialInstanceCount(1)
                        .instanceType("ml.t2.medium")));

        assertThat(resp.endpointConfigArn()).contains(":endpoint-config/" + endpointConfigName);
    }

    @Test
    @Order(4)
    void listEndpointConfigs() {
        ListEndpointConfigsResponse resp = sagemaker.listEndpointConfigs(r -> r.build());

        assertThat(resp.endpointConfigs())
                .anyMatch(cfg -> cfg.endpointConfigName().equals(endpointConfigName));
    }

    @Test
    @Order(5)
    void createTrainingJob_runsToCompletion() throws InterruptedException {
        s3.createBucket(r -> r.bucket(bucket));
        s3.putObject(r -> r.bucket(bucket).key("input/data.txt"), RequestBody.fromString("hello"));

        CreateTrainingJobResponse created = sagemaker.createTrainingJob(r -> r
                .trainingJobName(trainingJobName)
                .roleArn(ROLE_ARN)
                .algorithmSpecification(a -> a
                        .trainingImage(TRAINING_IMAGE)
                        .trainingInputMode("File")
                        .containerEntrypoint("/bin/sh", "-c")
                        .containerArguments("test \"$MODE\" = dev && mkdir -p /opt/ml/model && echo ok > /opt/ml/model/model.txt"))
                .inputDataConfig(c -> c
                        .channelName("train")
                        .dataSource(d -> d.s3DataSource(s -> s
                                .s3DataType("S3Prefix")
                                .s3Uri("s3://" + bucket + "/input"))))
                .outputDataConfig(o -> o.s3OutputPath("s3://" + bucket + "/output"))
                .resourceConfig(c -> c
                        .instanceType("ml.m5.large")
                        .instanceCount(1)
                        .volumeSizeInGB(1))
                .stoppingCondition(c -> c.maxRuntimeInSeconds(60))
                .environment(Map.of("MODE", "dev")));

        assertThat(created.trainingJobArn()).contains(":training-job/" + trainingJobName);

        DescribeTrainingJobResponse job = awaitTrainingJobEnd(trainingJobName);

        assertThat(job.trainingJobStatus()).isEqualTo(TrainingJobStatus.COMPLETED);
        assertThat(job.environment()).containsExactly(Map.entry("MODE", "dev"));

        String artifact = job.modelArtifacts().s3ModelArtifacts();
        String key = artifact.substring(("s3://" + bucket + "/").length());
        byte[] data = s3.getObjectAsBytes(GetObjectRequest.builder().bucket(bucket).key(key).build()).asByteArray();
        assertThat(data).isNotEmpty();
    }

    @Test
    @Order(6)
    void deleteEndpointConfig() {
        sagemaker.deleteEndpointConfig(r -> r.endpointConfigName(endpointConfigName));

        ListEndpointConfigsResponse after = sagemaker.listEndpointConfigs(r -> r.build());
        assertThat(after.endpointConfigs())
                .noneMatch(cfg -> cfg.endpointConfigName().equals(endpointConfigName));
    }

    @Test
    @Order(7)
    void deleteModel() {
        sagemaker.deleteModel(r -> r.modelName(modelName));
    }

    @Test
    @Order(8)
    void failedTrainingJob_reportsItsFailureFile() throws InterruptedException {
        String name = trainingJobName + "-failed";
        sagemaker.createTrainingJob(r -> r
                .trainingJobName(name)
                .roleArn(ROLE_ARN)
                .algorithmSpecification(a -> a
                        .trainingImage(TRAINING_IMAGE)
                        .trainingInputMode("File")
                        .containerEntrypoint("/bin/sh", "-c")
                        .containerArguments("mkdir -p /opt/ml/output; echo column y is missing > /opt/ml/output/failure; "
                                + "echo some warning >&2; exit 1"))
                .outputDataConfig(o -> o.s3OutputPath("s3://" + bucket + "/output"))
                .resourceConfig(c -> c
                        .instanceType("ml.m5.large")
                        .instanceCount(1)
                        .volumeSizeInGB(1))
                .stoppingCondition(c -> c.maxRuntimeInSeconds(60)));

        DescribeTrainingJobResponse job = awaitTrainingJobEnd(name);

        assertThat(job.trainingJobStatus()).isEqualTo(TrainingJobStatus.FAILED);
        assertThat(job.failureReason()).isEqualTo("column y is missing");
    }

    /** Waits until the job has completed or failed, and describes it. */
    private static DescribeTrainingJobResponse awaitTrainingJobEnd(String name) throws InterruptedException {
        TestFixtures.await(() -> {
            TrainingJobStatus status = sagemaker.describeTrainingJob(r -> r.trainingJobName(name)).trainingJobStatus();
            return status == TrainingJobStatus.COMPLETED || status == TrainingJobStatus.FAILED;
        }, name, "Completed or Failed", Duration.ofMinutes(2).toNanos(), TestFixtures.isRealAws() ? 2_000 : 250);
        return sagemaker.describeTrainingJob(r -> r.trainingJobName(name));
    }

    @Test
    @Order(9)
    void createProcessingJob_runsToCompletion() {
        String name = "sdk-test-processing-job-" + Long.toString(System.nanoTime(), 36);
        s3.createBucket(r -> r.bucket(name));
        s3.putObject(r -> r.bucket(name).key("input/data.txt"), RequestBody.fromString("hello"));

        String arn = sagemaker.createProcessingJob(r -> r
                .processingJobName(name)
                .roleArn(ROLE_ARN)
                .appSpecification(a -> a
                        .imageUri(TRAINING_IMAGE)
                        .containerEntrypoint("/bin/sh", "-c")
                        .containerArguments("tr a-z A-Z < /opt/ml/processing/input/data.txt"
                                + " > /opt/ml/processing/output/data.txt"))
                .processingInputs(i -> i.inputName("in").s3Input(s -> s
                        .s3Uri("s3://" + name + "/input/")
                        .localPath("/opt/ml/processing/input")
                        .s3DataType("S3Prefix")
                        .s3InputMode("File")))
                .processingOutputConfig(c -> c.outputs(o -> o.outputName("out").s3Output(s -> s
                        .s3Uri("s3://" + name + "/output")
                        .localPath("/opt/ml/processing/output")
                        .s3UploadMode("EndOfJob"))))
                .processingResources(p -> p.clusterConfig(c -> c
                        .instanceType("ml.m5.large")
                        .instanceCount(1)
                        .volumeSizeInGB(1)))
                .stoppingCondition(c -> c.maxRuntimeInSeconds(60))).processingJobArn();
        assertThat(arn).contains(":processing-job/" + name);

        DescribeProcessingJobResponse job = sagemaker.waiter().waitUntilProcessingJobCompletedOrStopped(
                r -> r.processingJobName(name),
                o -> o.waitTimeout(Duration.ofMinutes(2)).backoffStrategyV2(
                        BackoffStrategy.fixedDelay(Duration.ofSeconds(1)))).matched().response().orElseThrow();

        assertThat(job.processingJobStatus()).isEqualTo(ProcessingJobStatus.COMPLETED);
        assertThat(s3.getObjectAsBytes(GetObjectRequest.builder().bucket(name).key("output/data.txt").build())
                .asUtf8String()).isEqualTo("HELLO");
        assertThat(sagemaker.listProcessingJobs(r -> r.nameContains(name)).processingJobSummaries())
                .singleElement().satisfies(summary -> assertThat(summary.processingJobArn()).isEqualTo(arn));
    }

    @Test
    @Order(10)
    void createTransformJob_runsToCompletion() throws Exception {
        String name = "sdk-test-transform-job-" + Long.toString(System.nanoTime(), 36);
        String serverScript = """
                from http.server import BaseHTTPRequestHandler, HTTPServer
                class H(BaseHTTPRequestHandler):
                 def do_GET(self):
                  self.send_response(200 if self.path == '/ping' else 404); self.end_headers()
                 def do_POST(self):
                  n = int(self.headers.get('content-length', '0'))
                  b = self.rfile.read(n).upper()
                  self.send_response(200); self.send_header('Content-Type', 'text/plain'); self.send_header('Content-Length', str(len(b))); self.end_headers(); self.wfile.write(b)
                HTTPServer(('0.0.0.0', 8080), H).serve_forever()
                """;
        s3.createBucket(r -> r.bucket(name));
        s3.putObject(r -> r.bucket(name).key("input/data.txt"), RequestBody.fromString("alpha\nbeta\n"));

        createModelWithEntrypoint(name, "python:3.12-alpine", List.of("python", "-c"), List.of(serverScript));

        String arn = sagemaker.createTransformJob(r -> r
                .transformJobName(name)
                .modelName(name)
                .batchStrategy(BatchStrategy.SINGLE_RECORD)
                .transformInput(i -> i
                        .contentType("text/plain")
                        .splitType(SplitType.LINE)
                        .dataSource(d -> d.s3DataSource(s -> s
                                .s3DataType(S3DataType.S3_PREFIX)
                                .s3Uri("s3://" + name + "/input/"))))
                .transformOutput(o -> o
                        .s3OutputPath("s3://" + name + "/output")
                        .accept("text/plain")
                        .assembleWith(AssemblyType.LINE))
                .transformResources(res -> res
                        .instanceType(TransformInstanceType.ML_M5_LARGE)
                        .instanceCount(1))).transformJobArn();
        assertThat(arn).contains(":transform-job/" + name);

        DescribeTransformJobResponse job = sagemaker.waiter().waitUntilTransformJobCompletedOrStopped(
                r -> r.transformJobName(name),
                o -> o.waitTimeout(Duration.ofMinutes(2)).backoffStrategyV2(
                        BackoffStrategy.fixedDelay(Duration.ofSeconds(1)))).matched().response().orElseThrow();

        assertThat(job.transformJobStatus()).isEqualTo(TransformJobStatus.COMPLETED);
        assertThat(s3.getObjectAsBytes(GetObjectRequest.builder().bucket(name).key("output/data.txt.out").build())
                .asUtf8String()).isEqualTo("ALPHA\nBETA\n");
        assertThat(sagemaker.listTransformJobs(r -> r.nameContains(name)).transformJobSummaries())
                .singleElement().satisfies(summary -> assertThat(summary.transformJobArn()).isEqualTo(arn));
        sagemaker.deleteModel(r -> r.modelName(name));
    }

    /** The SDK has no member for the entrypoint of a model's container, which Floci reads for images without a server. */
    private static void createModelWithEntrypoint(String name, String image, List<String> entrypoint,
                                                  List<String> arguments) throws Exception {
        String body = new ObjectMapper().writeValueAsString(Map.of(
                "ModelName", name,
                "ExecutionRoleArn", ROLE_ARN,
                "PrimaryContainer", Map.of("Image", image,
                        "ContainerEntrypoint", entrypoint, "ContainerArguments", arguments)));
        HttpResponse<String> response = TestFixtures.emulatorHttpClient().send(
                HttpRequest.newBuilder(TestFixtures.endpoint())
                        .header("Authorization", "AWS4-HMAC-SHA256 Credential=test/20260205/"
                                + TestFixtures.region().id() + "/sagemaker/aws4_request")
                        .header("Content-Type", "application/x-amz-json-1.1")
                        .header("X-Amz-Target", "SageMaker.CreateModel")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
    }
}
