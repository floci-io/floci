package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.time.Duration;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.aMapWithSize;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasEntry;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Provisions {@code AWS::MWAA::Environment} through a stack and reads the environment back through Amazon MWAA:
 * {@code Ref} and {@code Fn::GetAtt} name it, an update changes it in place, a later resource's failure and a version
 * change Amazon MWAA does not support put it back, a new {@code Name} replaces it, and deleting the stack deletes
 * it.
 */
@QuarkusTest
class MwaaEnvironmentCfnIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("mwaa-cfn-it");

    @Test
    void createUpdateRollBackReplaceAndDeleteAnEnvironment() {
        String name = stack.name();

        Stack created = stack.create(template(name, 5, "v1", "2.10.3", false));

        assertEquals(name, output(created, "Ref"));
        getEnvironment(name).statusCode(200)
            .body("Environment.Arn", equalTo(output(created, "Arn")))
            .body("Environment.WebserverUrl", equalTo(output(created, "WebserverUrl")))
            .body("Environment.LoggingConfiguration.TaskLogs.CloudWatchLogGroupArn",
                equalTo(output(created, "TaskLogGroup")))
            .body("Environment.Status", equalTo("AVAILABLE"))
            .body("Environment.DagS3Path", equalTo("dags"))
            .body("Environment.KmsKey", equalTo(output(created, "Key")))
            .body("Environment.AirflowVersion", equalTo("2.10.3"))
            .body("Environment.ExecutionRoleArn", equalTo("arn:aws:iam::000000000000:role/airflow"))
            .body("Environment.NetworkConfiguration.SubnetIds", contains("subnet-1", "subnet-2"))
            .body("Environment.AirflowConfigurationOptions", hasEntry("core.parallelism", "16"));
        assertThat(output(created, "TaskLogGroup"), endsWith(":log-group:airflow-" + name + "-Task:*"));
        assertEnvironment(name, 5, "v1");

        stack.update(template(name, 8, "v2", "2.10.3", false), "UPDATE_COMPLETE");
        assertEnvironment(name, 8, "v2");

        stack.update(template(name, 9, "v3", "2.10.3", true), "UPDATE_ROLLBACK_COMPLETE");
        assertEnvironment(name, 8, "v2");

        stack.update(template(name, 9, "v3", "3.0.6", false), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name), containsString("does not support updates"));
        assertEnvironment(name, 8, "v2");

        stack.update(template(name, 8, "v2", "2.10.1", true), "UPDATE_ROLLBACK_COMPLETE");
        getEnvironment(name).statusCode(200).body("Environment.AirflowVersion", equalTo("2.10.3"));
        stack.update(template(name, 8, "v2", "2.10.1", false), "UPDATE_COMPLETE");
        getEnvironment(name).statusCode(200).body("Environment.AirflowVersion", equalTo("2.10.1"));

        String renamed = name + "-b";
        Stack replaced = stack.update(template(renamed, 8, "v2", "2.10.3", false), "UPDATE_COMPLETE");
        assertEquals(renamed, output(replaced, "Ref"));
        assertEnvironment(renamed, 8, "v2");
        getEnvironment(name).statusCode(404);

        CfnStackWaits.deleteStack(name);
        getEnvironment(renamed).statusCode(404);
    }

    @Test
    void aStackCreatesTheEndpointsItsEnvironmentWaitsFor() {
        String name = stack.name();

        Stack created = stack.create("""
            {
              "Resources": {
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.42.0.0/16"}},
                "SubnetA": {"Type": "AWS::EC2::Subnet",
                  "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.42.1.0/24"}},
                "SubnetB": {"Type": "AWS::EC2::Subnet",
                  "Properties": {"VpcId": {"Ref": "Vpc"}, "CidrBlock": "10.42.2.0/24"}},
                "Airflow": {
                  "Type": "AWS::MWAA::Environment",
                  "Properties": {
                    "Name": "%s",
                    "EndpointManagement": "CUSTOMER",
                    "DagS3Path": "dags",
                    "SourceBucketArn": "arn:aws:s3:::mwaa-cfn-it",
                    "ExecutionRoleArn": {"Fn::Sub": "arn:aws:iam::${AWS::AccountId}:role/airflow"},
                    "NetworkConfiguration": {"SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}],
                      "SecurityGroupIds": ["sg-1"]}
                  }
                },
                "DatabaseEndpoint": {
                  "Type": "AWS::EC2::VPCEndpoint",
                  "Properties": {
                    "VpcId": {"Ref": "Vpc"},
                    "VpcEndpointType": "Interface",
                    "ServiceName": {"Fn::GetAtt": ["Airflow", "DatabaseVpcEndpointService"]},
                    "SubnetIds": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]
                  }
                }
              },
              "Outputs": {"WebserverUrl": {"Value": {"Fn::GetAtt": ["Airflow", "WebserverUrl"]}}}
            }
            """.formatted(name));

        Awaitility.await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
            getEnvironment(name).statusCode(200).body("Environment.Status", equalTo("AVAILABLE"))
                .body("Environment.WebserverUrl", equalTo(output(created, "WebserverUrl"))));
    }

    private static void assertEnvironment(String name, int maxWorkers, String stage) {
        getEnvironment(name).statusCode(200)
            .body("Environment.MaxWorkers", equalTo(maxWorkers))
            .body("Environment.Tags", aMapWithSize(1))
            .body("Environment.Tags.stage", equalTo(stage));
    }

    private static ValidatableResponse getEnvironment(String name) {
        return given().contentType("application/json").when().get("/environments/" + name).then();
    }

    private static String template(String name, int maxWorkers, String stage, String version, boolean laterFails) {
        return """
            {
              "Resources": {
                "Key": {"Type": "AWS::KMS::Key", "Properties": {}},
                "Airflow": {
                  "Type": "AWS::MWAA::Environment",
                  "Properties": {
                    "Name": "%s",
                    "AirflowVersion": "%s",
                    "KmsKey": {"Fn::GetAtt": ["Key", "Arn"]},
                    "DagS3Path": "dags",
                    "SourceBucketArn": "arn:aws:s3:::mwaa-cfn-it",
                    "ExecutionRoleArn": {"Fn::Sub": "arn:aws:iam::${AWS::AccountId}:role/airflow"},
                    "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]},
                    "AirflowConfigurationOptions": {"core.parallelism": 16},
                    "LoggingConfiguration": {"TaskLogs": {"Enabled": true, "LogLevel": "INFO"}},
                    "MaxWorkers": %d,
                    "Tags": {"stage": "%s"}
                  }
                }%s
              },
              "Outputs": {
                "Ref": {"Value": {"Ref": "Airflow"}},
                "Key": {"Value": {"Fn::GetAtt": ["Key", "Arn"]}},
                "Arn": {"Value": {"Fn::GetAtt": ["Airflow", "Arn"]}},
                "WebserverUrl": {"Value": {"Fn::GetAtt": ["Airflow", "WebserverUrl"]}},
                "TaskLogGroup": {"Value": {"Fn::GetAtt":
                    ["Airflow", "LoggingConfiguration.TaskLogs.CloudWatchLogGroupArn"]}}
              }
            }
            """.formatted(name, version, maxWorkers, stage,
                laterFails ? CfnStackWaits.failingResourceAfter("Airflow") : "");
    }
}
