package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static io.floci.aws.testing.StepFunctionsExecutions.runInRegion;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The {@code sagemaker:} optimized integrations against Floci's SageMaker, from a state machine in a Region other than
 * the default, so every call has to reach the resources of the state machine's own. A completed training job is in
 * {@code SageMakerDockerNightlyIntegrationTest}.
 */
@QuarkusTest
class StepFunctionsSageMakerIntegrationTest {

    private static final String REGION = "eu-west-3";
    private static final String ARN = "arn:aws:sagemaker:eu-west-3:000000000000:";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aModelAndItsEndpointConfigurationAreCreatedInTheStateMachinesRegion() throws Exception {
        String name = "sfn-" + Long.toString(System.nanoTime(), 36);
        String definition = """
                {"StartAt": "Model", "States": {
                  "Model": {"Type": "Task", "Resource": "arn:aws:states:::sagemaker:createModel",
                            "Parameters": {"ModelName": "%1$s",
                                           "ExecutionRoleArn": "arn:aws:iam::000000000000:role/sagemaker",
                                           "PrimaryContainer": {"Image": "busybox:stable"}},
                            "ResultPath": "$.model", "Next": "Config"},
                  "Config": {"Type": "Task", "Resource": "arn:aws:states:::sagemaker:createEndpointConfig",
                             "Parameters": {"EndpointConfigName": "%1$s", "ProductionVariants": [
                               {"VariantName": "AllTraffic", "ModelName": "%1$s", "InitialInstanceCount": 1,
                                "InstanceType": "ml.t2.medium"}]},
                             "ResultPath": "$.config", "End": true}}}
                """.formatted(name);
        try {
            JsonNode output = MAPPER.readTree(succeeded(runInRegion(REGION, definition)));

            assertEquals(ARN + "model/" + name, output.path("model").path("ModelArn").asString());
            assertEquals(ARN + "endpoint-config/" + name,
                    output.path("config").path("EndpointConfigArn").asString());
            sageMaker("DescribeModel", "{\"ModelName\":\"" + name + "\"}").statusCode(200)
                    .body("PrimaryContainer.Image", equalTo("busybox:stable"));

            Response again = runInRegion(REGION, definition);
            assertEquals("SageMaker.AmazonSageMakerException", again.jsonPath().getString("error"));
            assertEquals("Cannot create already existing model \"" + name + "\".", again.jsonPath().getString("cause"));
        } finally {
            sageMaker("DeleteEndpointConfig", "{\"EndpointConfigName\":\"" + name + "\"}");
            sageMaker("DeleteModel", "{\"ModelName\":\"" + name + "\"}");
        }
    }

    /** The image can never be pulled, with or without a Docker daemon, so the job fails while the task waits. */
    @Test
    void aTrainingJobThatFailsFailsTheTaskWaitingOnIt() throws Exception {
        String name = "sfn-train-" + Long.toString(System.nanoTime(), 36);

        Response execution = runInRegion(REGION, """
                {"StartAt": "Train", "States": {"Train": {"Type": "Task", "End": true,
                  "Resource": "arn:aws:states:::sagemaker:createTrainingJob.sync",
                  "Parameters": {"TrainingJobName": "%s",
                    "AlgorithmSpecification": {"TrainingImage": "localhost:1/no/image:1", "TrainingInputMode": "File"},
                    "OutputDataConfig": {"S3OutputPath": "s3://sfn-train/output"},
                    "ResourceConfig": {"InstanceType": "ml.m5.large", "InstanceCount": 1, "VolumeSizeInGB": 1},
                    "StoppingCondition": {"MaxRuntimeInSeconds": 60}}}}}
                """.formatted(name));

        assertEquals("States.TaskFailed", execution.jsonPath().getString("error"), execution.asString());
        JsonNode job = MAPPER.readTree(execution.jsonPath().getString("cause"));
        assertEquals(ARN + "training-job/" + name, job.path("TrainingJobArn").asString());
        assertEquals("Failed", job.path("TrainingJobStatus").asString());
        sageMaker("DescribeTrainingJob", "{\"TrainingJobName\":\"" + name + "\"}").statusCode(200)
                .body("TrainingJobStatus", equalTo("Failed"));
    }

    private static String succeeded(Response execution) {
        assertEquals("SUCCEEDED", execution.jsonPath().getString("status"), execution.asString());
        return execution.jsonPath().getString("output");
    }

    private static ValidatableResponse sageMaker(String action, String body) {
        return given()
                .header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=test/20260205/" + REGION + "/sagemaker/aws4_request")
                .header("X-Amz-Target", "SageMaker." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when().post("/")
                .then();
    }
}
