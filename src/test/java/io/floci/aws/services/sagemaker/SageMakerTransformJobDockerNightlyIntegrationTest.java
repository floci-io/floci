package io.floci.aws.services.sagemaker;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.DockerAvailability;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestImages;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPOutputStream;

import static io.floci.aws.testing.SageMakerRequests.post;
import static io.floci.aws.testing.TarFixtures.file;
import static io.floci.aws.testing.TarFixtures.tar;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(value = 3, unit = TimeUnit.MINUTES)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class SageMakerTransformJobDockerNightlyIntegrationTest {

    private static final String BATCH_SERVER = """
            trap 'exit 0' TERM
            cat > /server.py <<'PY'
            import json, os
            from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
            from pathlib import Path
            prefix = Path('/opt/ml/model/prefix.txt').read_text().strip()
            tag = os.environ.get('JOB_TAG', '')
            class H(BaseHTTPRequestHandler):
             def do_GET(self):
              if self.path == '/ping':
               self.send_response(200); self.end_headers()
              elif self.path == '/execution-parameters':
               body = json.dumps({'MaxConcurrentTransforms': 2, 'BatchStrategy': 'SINGLE_RECORD', 'MaxPayloadInMB': 1}).encode()
               self.send_response(200); self.send_header('Content-Type', 'application/json'); self.send_header('Content-Length', str(len(body))); self.end_headers(); self.wfile.write(body)
              else:
               self.send_response(404); self.end_headers()
             def do_POST(self):
              n = int(self.headers.get('content-length', '0'))
              b = self.rfile.read(n).decode()
              out = (prefix + tag + ':' + b.strip().upper()).encode()
              self.send_response(200); self.send_header('Content-Type', 'text/plain'); self.send_header('Content-Length', str(len(out))); self.end_headers(); self.wfile.write(out)
            ThreadingHTTPServer(('0.0.0.0', 8080), H).serve_forever()
            PY
            python /server.py & wait $!
            """;

    private static final String SLOW_SERVER = """
            trap 'exit 0' TERM
            cat > /server.py <<'PY'
            import time
            from http.server import BaseHTTPRequestHandler, HTTPServer
            class H(BaseHTTPRequestHandler):
             def do_GET(self):
              self.send_response(200 if self.path == '/ping' else 404); self.end_headers()
             def do_POST(self):
              n = int(self.headers.get('content-length', '0'))
              self.rfile.read(n)
              time.sleep(60)
              self.send_response(200); self.end_headers()
            HTTPServer(('0.0.0.0', 8080), H).serve_forever()
            PY
            python /server.py & wait $!
            """;

    @Inject DockerClient dockerClient;
    @Inject S3Service s3Service;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void requireDocker() {
        Assumptions.assumeTrue(DockerAvailability.answers(dockerClient),
                "Docker daemon must be available for transform jobs");
    }

    @Test
    void aTransformJobRunsModelContainerSplitsLinesAndWritesOutFiles() throws IOException {
        String name = "sm-xfm-" + Long.toString(System.nanoTime(), 36);
        s3Service.createBucket(name, "us-east-1");
        s3Service.putObject(name, "model/model.tar.gz", gzip(tar(file("prefix.txt", "M"))), null, Map.of());
        s3Service.putObject(name, "in/", new byte[0], null, Map.of());
        s3Service.putObject(name, "in/sub/data.txt", "one\ntwo\n".getBytes(StandardCharsets.UTF_8), null, Map.of());

        post("CreateModel", """
                {"ModelName":"%1$s","ExecutionRoleArn":"arn:aws:iam::000000000000:role/transform",
                 "PrimaryContainer":{"Image":"%2$s","ModelDataUrl":"s3://%1$s/model/model.tar.gz",
                  "ContainerEntrypoint":["/bin/sh","-c"],"ContainerArguments":[%3$s]}}
                """.formatted(name, TestImages.PYTHON_ALPINE, jsonString(BATCH_SERVER))).then().statusCode(200);

        post("CreateTransformJob", """
                {"TransformJobName":"%1$s","ModelName":"%1$s","Environment":{"JOB_TAG":"-J"},
                 "TransformInput":{"SplitType":"Line","ContentType":"text/plain",
                  "DataSource":{"S3DataSource":{"S3DataType":"S3Prefix","S3Uri":"s3://%1$s/in/"}}},
                 "TransformOutput":{"S3OutputPath":"s3://%1$s/out","Accept":"text/plain","AssembleWith":"Line"},
                 "TransformResources":{"InstanceType":"ml.m5.large","InstanceCount":1}}
                """.formatted(name)).then().statusCode(200);

        JsonPath job = ended(name);
        assertEquals("Completed", job.getString("TransformJobStatus"), job.prettify());
        assertEquals("M-J:ONE\nM-J:TWO\n", object(name, "out/sub/data.txt.out"));
        assertEquals(0, containers(name));
    }

    @Test
    void aStoppedTransformJobEndsStoppedUploadsNothingAndRemovesContainer() {
        String name = "sm-xfm-stop-" + Long.toString(System.nanoTime(), 36);
        s3Service.createBucket(name, "us-east-1");
        s3Service.putObject(name, "in/data.txt", "hello".getBytes(StandardCharsets.UTF_8), null, Map.of());

        post("CreateModel", """
                {"ModelName":"%1$s","ExecutionRoleArn":"arn:aws:iam::000000000000:role/transform",
                 "PrimaryContainer":{"Image":"%2$s",
                  "ContainerEntrypoint":["/bin/sh","-c"],"ContainerArguments":[%3$s]}}
                """.formatted(name, TestImages.PYTHON_ALPINE, jsonString(SLOW_SERVER))).then().statusCode(200);

        post("CreateTransformJob", """
                {"TransformJobName":"%1$s","ModelName":"%1$s",
                 "TransformInput":{"DataSource":{"S3DataSource":{"S3DataType":"S3Prefix","S3Uri":"s3://%1$s/in/"}}},
                 "TransformOutput":{"S3OutputPath":"s3://%1$s/out"},
                 "TransformResources":{"InstanceType":"ml.m5.large","InstanceCount":1}}
                """.formatted(name)).then().statusCode(200);

        await().atMost(Duration.ofSeconds(60)).pollInterval(Duration.ofMillis(100))
                .until(() -> describe(name).get("TransformStartTime") != null);

        post("StopTransformJob", "{\"TransformJobName\":\"%s\"}".formatted(name)).then().statusCode(200);
        JsonPath job = ended(name);

        assertEquals("Stopped", job.getString("TransformJobStatus"), job.prettify());
        assertNull(job.getString("FailureReason"));
        assertTrue(s3Service.listObjects(name, "out/", null, 10).isEmpty());
        assertEquals(0, containers(name));
    }

    private JsonPath ended(String name) {
        return await().atMost(Duration.ofSeconds(150)).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(100))
                .until(() -> describe(name), job -> job.get("TransformEndTime") != null);
    }

    private static JsonPath describe(String name) {
        return post("DescribeTransformJob", "{\"TransformJobName\":\"%s\"}".formatted(name))
                .then().statusCode(200).extract().jsonPath();
    }

    private String object(String bucket, String key) {
        return new String(s3Service.getObject(bucket, key).getData(), StandardCharsets.UTF_8);
    }

    private int containers(String name) {
        return dockerClient.listContainersCmd().withShowAll(true)
                .withLabelFilter(Map.of(ContainerStorageHelper.RESOURCE_ID_LABEL, name)).exec().size();
    }

    private static byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
