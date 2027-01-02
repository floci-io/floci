package io.floci.aws.services.sagemaker;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.SageMakerRequests.post;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;

@QuarkusTest
class SageMakerTransformJobIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void unknownTransformJobsAreAnsweredInTheJsonErrorShape() {
        post("DescribeTransformJob", "{\"TransformJobName\":\"no-such-job\"}").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Could not find requested job with name: no-such-job"));
        post("StopTransformJob", "{\"TransformJobName\":\"no-such-job\"}").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Could not find job to update with name: no-such-job"));
        post("ListTags", "{\"ResourceArn\":\"arn:aws:sagemaker:us-east-1:000000000000:transform-job/no-such-job\"}")
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
        post("ListTransformJobs", "{\"NameContains\":\"no-such-job\"}").then().statusCode(200)
                .body("TransformJobSummaries", empty());
    }

    @Test
    void createTransformJob_reportsEveryConstraintTheRequestBreaks() {
        post("CreateTransformJob", "{\"TransformJobName\":\"-\"}").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", startsWith("5 validation errors detected: "))
                .body("message", containsString("at 'transformJobName' failed to satisfy constraint"))
                .body("message", containsString("at 'modelName' failed to satisfy constraint"))
                .body("message", containsString("at 'transformInput' failed to satisfy constraint"))
                .body("message", containsString("at 'transformOutput' failed to satisfy constraint"))
                .body("message", containsString("at 'transformResources' failed to satisfy constraint"));
    }

    @Test
    void createTransformJob_refusesMissingModelAndUnsupportedFeatures() {
        post("CreateTransformJob", """
                {"TransformJobName":"missing-model","ModelName":"no-such-model",
                 "TransformInput":{"DataSource":{"S3DataSource":{"S3DataType":"S3Prefix","S3Uri":"s3://b/in/"}}},
                 "TransformOutput":{"S3OutputPath":"s3://b/out"},
                 "TransformResources":{"InstanceType":"ml.m5.large","InstanceCount":1}}
                """).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Could not find model \"no-such-model\"."));
        post("DescribeTransformJob", "{\"TransformJobName\":\"missing-model\"}").then().statusCode(400);

        post("CreateTransformJob", """
                {"TransformJobName":"bad-split","ModelName":"no-such-model",
                 "TransformInput":{"SplitType":"RecordIO",
                  "DataSource":{"S3DataSource":{"S3DataType":"S3Prefix","S3Uri":"s3://b/in/"}}},
                 "TransformOutput":{"S3OutputPath":"s3://b/out"},
                 "TransformResources":{"InstanceType":"ml.m5.large","InstanceCount":1}}
                """).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("SplitType"));
    }
}
