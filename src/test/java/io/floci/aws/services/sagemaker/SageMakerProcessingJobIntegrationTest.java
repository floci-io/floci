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
class SageMakerProcessingJobIntegrationTest {

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void unknownProcessingJobsAreAnsweredInTheJsonErrorShape() {
        post("DescribeProcessingJob", "{\"ProcessingJobName\":\"no-such-job\"}").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Could not find requested job with name: no-such-job"));
        post("StopProcessingJob", "{\"ProcessingJobName\":\"no-such-job\"}").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("Could not find job to update with name: no-such-job"));
        post("ListTags", "{\"ResourceArn\":\"arn:aws:sagemaker:us-east-1:000000000000:processing-job/no-such-job\"}")
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
        post("ListProcessingJobs", "{\"NameContains\":\"no-such-job\"}").then().statusCode(200)
                .body("ProcessingJobSummaries", empty());
    }

    @Test
    void createProcessingJob_reportsEveryConstraintTheRequestBreaks() {
        post("CreateProcessingJob", "{\"ProcessingJobName\":\"-\",\"AppSpecification\":{}}").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", startsWith("4 validation errors detected: "))
                .body("message", containsString("at 'processingResources' failed to satisfy constraint"))
                .body("message", containsString("at 'processingJobName' failed to satisfy constraint"))
                .body("message", containsString("at 'appSpecification.imageUri' failed to satisfy constraint"))
                .body("message", containsString("at 'roleArn' failed to satisfy constraint"));
    }

    @Test
    void createProcessingJob_refusesAnInputThatHoldsNoObjects() {
        post("CreateProcessingJob", """
                {"ProcessingJobName":"empty-input","RoleArn":"arn:aws:iam::000000000000:role/processing",
                 "AppSpecification":{"ImageUri":"busybox:stable"},
                 "ProcessingResources":{"ClusterConfig":{"InstanceType":"ml.m5.large","InstanceCount":1,"VolumeSizeInGB":1}},
                 "ProcessingInputs":[{"InputName":"in","S3Input":{"S3Uri":"s3://no-such-processing-bucket/in",
                  "LocalPath":"/opt/ml/processing/in","S3DataType":"S3Prefix"}}]}
                """).then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("No S3 objects found under S3 URL "
                        + "\"s3://no-such-processing-bucket/in\" given in input data source. Please ensure that the "
                        + "bucket exists in the selected region (us-east-1), that objects exist under that S3 prefix, "
                        + "and that the role \"arn:aws:iam::000000000000:role/processing\" has \"s3:ListBucket\" "
                        + "permissions on bucket \"no-such-processing-bucket\"."));
        post("DescribeProcessingJob", "{\"ProcessingJobName\":\"empty-input\"}").then().statusCode(400);
    }
}
