package io.floci.aws.services.sagemaker;

import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.notNullValue;

@QuarkusTest
class SageMakerAsyncInferenceIntegrationTest {
    private static final String REGION = "us-east-1";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=AKID/20261227/us-east-1/%s/aws4_request, "
            + "SignedHeaders=host, Signature=abc";

    @InjectMock
    SageMakerEndpointManager endpointManager;

    @Inject
    SageMakerService service;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anInvocationIsAnsweredFirstAndStoredLater() throws IOException {
        String name = "async-" + UUID.randomUUID();
        try (FakeSageMakerContainer container = FakeSageMakerContainer.start()) {
            container.responseType("text/csv");
            container.respond("0.7");
            signed("s3").put("/" + name).then().statusCode(200);
            call("CreateModel", "{\"ModelName\":\"" + name + "\",\"PrimaryContainer\":{\"Image\":\"model\"}}")
                    .statusCode(200);
            call("CreateEndpointConfig", config(name, "s3://" + name + "/out")).statusCode(200);
            call("DescribeEndpointConfig", "{\"EndpointConfigName\":\"" + name + "\"}").statusCode(200)
                    .body("AsyncInferenceConfig.OutputConfig.S3OutputPath", equalTo("s3://" + name + "/out"))
                    .body("AsyncInferenceConfig.ClientConfig.MaxConcurrentInvocationsPerInstance", equalTo(2));
            call("CreateEndpoint", "{\"EndpointName\":\"" + name + "\",\"EndpointConfigName\":\"" + name + "\"}")
                    .statusCode(200);
            serve(name, container);
            String path = "/endpoints/" + name + "/async-invocations";

            signed("sagemaker").header("X-Amzn-SageMaker-Content-Type", "text/csv")
                    .header("X-Amzn-SageMaker-Inference-Id", "id-1").header("X-Amzn-SageMaker-Filename", "a-b_c.out")
                    .body("1,2").post(path).then().statusCode(202).body("InferenceId", equalTo("id-1"))
                    .header("X-Amzn-SageMaker-OutputLocation", equalTo("s3://" + name + "/out/a-b_c.out"))
                    .header("X-Amzn-SageMaker-FailureLocation", equalTo("s3://" + name + "/errors/id-1-error.out"));
            Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> signed("s3")
                    .get("/" + name + "/out/a-b_c.out").then().statusCode(200).body(equalTo("0.7")));

            signed("sagemaker").header("X-Amzn-SageMaker-RequestTTLSeconds", "59").body("1").post(path)
                    .then().statusCode(400).body("__type", equalTo("ValidationError")).body("message", notNullValue());
            signed("sagemaker").header("X-Amzn-SageMaker-InvocationTimeoutSeconds", "soon").body("1").post(path)
                    .then().statusCode(400).body("__type", equalTo("ValidationError"));
            signed("sagemaker").body("1").post("/endpoints/" + name + "/invocations")
                    .then().statusCode(400).body("__type", equalTo("ValidationError"));
        } finally {
            call("DeleteEndpoint", "{\"EndpointName\":\"" + name + "\"}");
            call("DeleteEndpointConfig", "{\"EndpointConfigName\":\"" + name + "\"}");
            call("DeleteModel", "{\"ModelName\":\"" + name + "\"}");
            signed("s3").delete("/" + name + "/out/a-b_c.out");
            signed("s3").delete("/" + name);
        }
    }

    @Test
    void aConfigurationWithoutAnOutputConfigIsRefused() {
        String name = "async-" + UUID.randomUUID();
        call("CreateModel", "{\"ModelName\":\"" + name + "\",\"PrimaryContainer\":{\"Image\":\"model\"}}")
                .statusCode(200);
        try {
            call("CreateEndpointConfig", "{\"EndpointConfigName\":\"" + name + "\",\"ProductionVariants\":["
                    + "{\"VariantName\":\"v\",\"ModelName\":\"" + name + "\"}],\"AsyncInferenceConfig\":{}}")
                    .statusCode(400).body("__type", equalTo("ValidationException"));
        } finally {
            call("DeleteModel", "{\"ModelName\":\"" + name + "\"}");
        }
    }

    private void serve(String name, FakeSageMakerContainer container) {
        EndpointResource run = service.endpoint(REGION, name).orElseThrow();
        EndpointResource served = container.endpoint(name);
        run.endpointStatus = served.endpointStatus;
        run.invokeHost = served.invokeHost;
        run.invokePort = served.invokePort;
        service.finalizeEndpointStart(run);
    }

    private static String config(String name, String output) {
        return """
                {"EndpointConfigName": "%1$s", "ProductionVariants": [{"VariantName": "v", "ModelName": "%1$s"}],
                 "AsyncInferenceConfig": {
                   "OutputConfig": {"S3OutputPath": "%2$s", "S3FailurePath": "s3://%1$s/errors"},
                   "ClientConfig": {"MaxConcurrentInvocationsPerInstance": 2}}}
                """.formatted(name, output);
    }

    private static RequestSpecification signed(String scope) {
        return given().header("Authorization", AUTH.formatted(scope));
    }

    private static ValidatableResponse call(String operation, String body) {
        return signed("sagemaker").header("X-Amz-Target", "SageMaker." + operation)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }
}
