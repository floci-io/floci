package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.SageMakerRequests.post;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(value = 3, unit = TimeUnit.MINUTES)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class SageMakerProcessingJobDockerNightlyIntegrationTest {

    @Inject DockerClient dockerClient;
    @Inject S3Service s3Service;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for processing jobs");
    }

    @Test
    void aProcessingJobReadsItsInputAndUploadsItsOutputAsAnyUser() {
        String name = "sm-proc-" + Long.toString(System.nanoTime(), 36);
        s3Service.createBucket(name, "us-east-1");
        s3Service.putObject(name, "in/", new byte[0], null, Map.of());
        s3Service.putObject(name, "in/numbers.txt", "1\n2\n3\n".getBytes(StandardCharsets.UTF_8), null, Map.of());

        s3Service.putObject(name, "in/count.sh", """
                set -e
                cd /opt/ml/processing
                mkdir output/$FOLDER
                wc -l < input/numbers.txt > output/$FOLDER/count.txt
                ln output/$FOLDER/count.txt output/again.txt
                ln -s again.txt output/link.txt
                grep -q '.algo-1.' /opt/ml/config/resourceconfig.json
                grep -q ProcessingJobArn /opt/ml/config/processingjobconfig.json
                printf counted > /opt/ml/output/message
                """.getBytes(StandardCharsets.UTF_8), null, Map.of());

        create(name, "\"su nobody -s /bin/sh /opt/ml/processing/input/count.sh\"").then().statusCode(200);
        JsonPath job = ended(name);

        assertEquals("Completed", job.getString("ProcessingJobStatus"), job.prettify());
        assertEquals("counted", job.getString("ExitMessage"));
        assertEquals("3", object(name, "out/rows/count.txt"));
        assertEquals("3", object(name, "out/again.txt"));
        assertEquals(2, s3Service.listObjects(name, "out/", null, 10).size());
        assertEquals(0, containers(name));
    }

    @Test
    void aStoppedProcessingJobEndsStoppedAndUploadsNothing() {
        String name = "sm-proc-stop-" + Long.toString(System.nanoTime(), 36);
        s3Service.createBucket(name, "us-east-1");
        s3Service.putObject(name, "in/numbers.txt", new byte[]{1}, null, Map.of());
        create(name, """
                "trap 'printf stopped > /opt/ml/output/message; exit 0' TERM; mkfifo /tmp/hold; \
                echo part > /opt/ml/processing/output/part.txt; cat /tmp/hold & wait"
                """.strip()).then().statusCode(200);
        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100))
                .until(() -> describe(name).get("ProcessingStartTime") != null);

        post("StopProcessingJob", "{\"ProcessingJobName\":\"%s\"}".formatted(name)).then().statusCode(200);
        JsonPath job = ended(name);

        assertEquals("Stopped", job.getString("ProcessingJobStatus"), job.prettify());
        assertNull(job.getString("FailureReason"));
        assertTrue(s3Service.listObjects(name, "out/", null, 10).isEmpty());
        assertEquals(0, containers(name));
    }

    private Response create(String name, String script) {
        return post("CreateProcessingJob", """
                {"ProcessingJobName":"%1$s","RoleArn":"arn:aws:iam::000000000000:role/processing",
                 "AppSpecification":{"ImageUri":"%2$s","ContainerEntrypoint":["/bin/sh","-c"],"ContainerArguments":[%3$s]},
                 "Environment":{"FOLDER":"rows"},
                 "ProcessingResources":{"ClusterConfig":{"InstanceType":"ml.m5.large","InstanceCount":1,"VolumeSizeInGB":1}},
                 "StoppingCondition":{"MaxRuntimeInSeconds":120},
                 "ProcessingInputs":[{"InputName":"in","S3Input":{"S3Uri":"s3://%1$s/in/",
                  "LocalPath":"/opt/ml/processing/input","S3DataType":"S3Prefix","S3InputMode":"File"}}],
                 "ProcessingOutputConfig":{"Outputs":[{"OutputName":"out","S3Output":{"S3Uri":"s3://%1$s/out",
                  "LocalPath":"/opt/ml/processing/output","S3UploadMode":"EndOfJob"}}]}}
                """.formatted(name, TestImages.BUSYBOX, script));
    }

    private JsonPath ended(String name) {
        return await().atMost(Duration.ofSeconds(150)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(100))
                .until(() -> describe(name), job -> job.get("ProcessingEndTime") != null);
    }

    private static JsonPath describe(String name) {
        return post("DescribeProcessingJob", "{\"ProcessingJobName\":\"%s\"}".formatted(name))
                .then().statusCode(200).extract().jsonPath();
    }

    private String object(String bucket, String key) {
        return new String(s3Service.getObject(bucket, key).getData(), StandardCharsets.UTF_8).strip();
    }

    private int containers(String name) {
        return dockerClient.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, name)).exec().size();
    }
}
