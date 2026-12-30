package io.floci.aws.services.dynamodb;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.DynamoDbRequests.ddb;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

/** DescribeTableReplicaAutoScaling and UpdateTableReplicaAutoScaling, read and written through Application Auto Scaling. */
@QuarkusTest
class DynamoDbReplicaAutoScalingIntegrationTest {

    private static final String SERVICE_LINKED_ROLE = "/aws-service-role/dynamodb.application-autoscaling.amazonaws.com/"
            + "AWSServiceRoleForApplicationAutoScaling_DynamoDBTable";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void writeSettingsReachEveryReplicaAndReadSettingsStayOnTheirOwn() {
        String table = globalTable("ras-split", "us-east-2");

        ValidatableResponse updated = ddb("UpdateTableReplicaAutoScaling", """
                {
                  "TableName": "%s",
                  "ProvisionedWriteCapacityAutoScalingUpdate": {
                    "MinimumUnits": 10, "MaximumUnits": 100,
                    "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 80}}
                  },
                  "GlobalSecondaryIndexUpdates": [
                    {"IndexName": "byV", "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 2, "MaximumUnits": 20,
                      "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50}}}}
                  ],
                  "ReplicaUpdates": [{
                    "RegionName": "us-east-2",
                    "ReplicaProvisionedReadCapacityAutoScalingUpdate": {
                      "MinimumUnits": 5, "MaximumUnits": 40,
                      "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70, "ScaleInCooldown": 60}}
                    }
                  }]
                }""".formatted(table)).statusCode(200);
        String describeBody = "{\"TableName\": \"" + table + "\"}";
        for (ValidatableResponse response : new ValidatableResponse[] {updated,
                ddb("DescribeTableReplicaAutoScaling", describeBody).statusCode(200)}) {
            response
                .body("TableAutoScalingDescription.TableName", equalTo(table))
                .body("TableAutoScalingDescription.TableStatus", equalTo("ACTIVE"))
                .body("TableAutoScalingDescription.Replicas.RegionName", contains("us-east-1", "us-east-2"))
                .body("TableAutoScalingDescription.Replicas.ReplicaStatus", contains("ACTIVE", "ACTIVE"))
                .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".MinimumUnits", contains(10, 10))
                .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".MaximumUnits", contains(100, 100))
                .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".AutoScalingRoleArn", endsWith(SERVICE_LINKED_ROLE))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].PolicyName",
                        equalTo("DynamoDBWriteCapacityUtilization:table/" + table))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.TargetValue", equalTo(80.0f))
                // Read settings were given for us-east-2 alone.
                .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedReadCapacityAutoScalingSettings",
                        nullValue())
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedReadCapacityAutoScalingSettings"
                        + ".MinimumUnits", equalTo(5))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedReadCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].PolicyName", equalTo("DynamoDBReadCapacityUtilization:table/" + table))
                .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedReadCapacityAutoScalingSettings"
                        + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.ScaleInCooldown", equalTo(60))
                .body("TableAutoScalingDescription.Replicas.GlobalSecondaryIndexes.IndexName",
                        contains(contains("byV"), contains("byV")))
                .body("TableAutoScalingDescription.Replicas[1].GlobalSecondaryIndexes[0].IndexStatus", equalTo("ACTIVE"))
                .body("TableAutoScalingDescription.Replicas[1].GlobalSecondaryIndexes[0]"
                        + ".ProvisionedWriteCapacityAutoScalingSettings.MinimumUnits", equalTo(2))
                .body("TableAutoScalingDescription.Replicas[1].GlobalSecondaryIndexes[0]"
                        + ".ProvisionedWriteCapacityAutoScalingSettings.ScalingPolicies[0].PolicyName",
                        equalTo("DynamoDBWriteCapacityUtilization:table/" + table + "/index/byV"));
        }

        // Application Auto Scaling, asked in the replica's own region, holds what the update made.
        autoScaling("us-east-2", "DescribeScalableTargets",
                "{\"ServiceNamespace\": \"dynamodb\", \"ResourceIds\": [\"table/" + table + "\"]}")
            .body("ScalableTargets.ScalableDimension",
                    contains("dynamodb:table:ReadCapacityUnits", "dynamodb:table:WriteCapacityUnits"))
            .body("ScalableTargets.MinCapacity", contains(5, 10));
        autoScaling("us-east-2", "DescribeScalingPolicies",
                "{\"ServiceNamespace\": \"dynamodb\", \"ResourceId\": \"table/" + table + "\","
                        + " \"ScalableDimension\": \"dynamodb:table:WriteCapacityUnits\"}")
            .body("ScalingPolicies[0].PolicyType", equalTo("TargetTrackingScaling"))
            .body("ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.PredefinedMetricSpecification"
                    + ".PredefinedMetricType", equalTo("DynamoDBWriteCapacityUtilization"));
    }

    @Test
    void disablingAutoScalingSuspendsTheTargetsDynamicScaling() {
        String table = globalTable("ras-off", "eu-west-1");
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 1, "MaximumUnits": 5,
                 "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50}}}}
                """.formatted(table)).statusCode(200)
            .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", nullValue());

        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"AutoScalingDisabled": true}}
                """.formatted(table)).statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", contains(true, true))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".MaximumUnits", contains(5, 5));
        autoScaling("eu-west-1", "DescribeScalableTargets",
                "{\"ServiceNamespace\": \"dynamodb\", \"ResourceIds\": [\"table/" + table + "\"]}")
            .body("ScalableTargets[0].SuspendedState.DynamicScalingInSuspended", equalTo(true))
            .body("ScalableTargets[0].SuspendedState.DynamicScalingOutSuspended", equalTo(true))
            .body("ScalableTargets[0].SuspendedState.ScheduledScalingSuspended", equalTo(false));

        // The request check lets a boolean through as the quoted word in any case, and it means the same.
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"AutoScalingDisabled": "FALSE",
                 "MinimumUnits": 1, "MaximumUnits": 5,
                 "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50, "DisableScaleIn": "True"}}}}
                """.formatted(table)).statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".AutoScalingDisabled", contains(nullValue(), nullValue()))
            .body("TableAutoScalingDescription.Replicas[0].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.DisableScaleIn", equalTo(true));
    }

    @Test
    void disablingAutoScalingWithoutATargetRegistersNone() {
        String table = globalTable("ras-none", "eu-west-1");
        ddb("UpdateTableReplicaAutoScaling", """
                {
                  "TableName": "%s",
                  "ProvisionedWriteCapacityAutoScalingUpdate": {"AutoScalingDisabled": true},
                  "GlobalSecondaryIndexUpdates": [
                    {"IndexName": "byV", "ProvisionedWriteCapacityAutoScalingUpdate": {"AutoScalingDisabled": true}}
                  ],
                  "ReplicaUpdates": [{
                    "RegionName": "eu-west-1",
                    "ReplicaProvisionedReadCapacityAutoScalingUpdate": {"AutoScalingDisabled": true},
                    "ReplicaGlobalSecondaryIndexUpdates": [
                      {"IndexName": "byV", "ProvisionedReadCapacityAutoScalingUpdate": {"AutoScalingDisabled": true}}
                    ]
                  }]
                }
                """.formatted(table)).statusCode(200)
            .body("TableAutoScalingDescription.Replicas.RegionName", contains("eu-west-1", "us-east-1"))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings",
                    contains(nullValue(), nullValue()));
        for (String region : new String[] {"us-east-1", "eu-west-1"}) {
            autoScaling(region, "DescribeScalableTargets",
                    "{\"ServiceNamespace\": \"dynamodb\", \"ResourceIds\": [\"table/" + table + "\", \"table/"
                            + table + "/index/byV\"]}")
                .body("ScalableTargets", empty());
        }
    }

    @Test
    void aTableWithoutReplicasIsNoGlobalTable() {
        String table = name("ras-plain");
        createTable(table);
        for (String name : new String[] {table, "ras-missing-table"}) {
            for (String action : new String[] {"DescribeTableReplicaAutoScaling", "UpdateTableReplicaAutoScaling"}) {
                ddb(action, """
                        {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"AutoScalingDisabled": true}}
                        """.formatted(name))
                    .statusCode(400)
                    .body("__type", endsWith("ResourceNotFoundException"))
                    .body("message", equalTo("Global table with name: '" + name + "' does not exist."));
            }
        }
    }

    @Test
    void aRefusedUpdateChangesNoReplica() {
        String table = globalTable("ras-refused", "us-west-2");
        String policy = "\"ScalingPolicyUpdate\": {\"TargetTrackingScalingPolicyConfiguration\": {\"TargetValue\": 50}}";
        String validWrite = "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": 3, \"MaximumUnits\": 9, "
                + policy + "}";

        ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\", " + validWrite + ", "
                + "\"ReplicaUpdates\": [{\"RegionName\": \"eu-west-3\", "
                + "\"ReplicaProvisionedReadCapacityAutoScalingUpdate\": {\"MinimumUnits\": 1, \"MaximumUnits\": 2, " + policy + "}}]}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Replica specified in the Replica Update or Replica Delete action of the "
                    + "request was not found."));
        ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\", " + validWrite + ", "
                + "\"GlobalSecondaryIndexUpdates\": [{\"IndexName\": \"noSuchIndex\", "
                + "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": 1, \"MaximumUnits\": 2, " + policy + "}}]}")
            .statusCode(400)
            .body("__type", endsWith("ResourceNotFoundException"));
        ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\", "
                + "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"MinimumUnits\": 3}}")
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("Failed to update settings for global table with name: ‘" + table + "’: Parameters "
                    + "'MaximumUnits', 'ScalingPolicyUpdate' are required unless auto scaling is being disabled."));

        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas.RegionName", contains("us-east-1", "us-west-2"))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings",
                    contains(nullValue(), nullValue()));
    }

    @Test
    void aRefusedPolicyNameLeavesEveryTargetUnchanged() {
        String table = globalTable("ras-policy", "eu-west-1");
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s", "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 3, "MaximumUnits": 9,
                 "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 70}}}}
                """.formatted(table)).statusCode(200);

        // The model's pattern lets a blank name through, but Application Auto Scaling refuses it.
        ddb("UpdateTableReplicaAutoScaling", """
                {"TableName": "%s",
                 "ProvisionedWriteCapacityAutoScalingUpdate": {"MinimumUnits": 4, "MaximumUnits": 12,
                   "ScalingPolicyUpdate": {"PolicyName": " ", "TargetTrackingScalingPolicyConfiguration": {"TargetValue": 60}}},
                 "ReplicaUpdates": [{"RegionName": "eu-west-1",
                   "ReplicaProvisionedReadCapacityAutoScalingUpdate": {"MinimumUnits": 1, "MaximumUnits": 2,
                     "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {"TargetValue": 50}}}}]}
                """.formatted(table))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", equalTo("PolicyName is required."));

        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".MinimumUnits", contains(3, 3))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".MaximumUnits", contains(9, 9))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".ScalingPolicies", contains(hasSize(1), hasSize(1)))
            .body("TableAutoScalingDescription.Replicas[1].ReplicaProvisionedWriteCapacityAutoScalingSettings"
                    + ".ScalingPolicies[0].TargetTrackingScalingPolicyConfiguration.TargetValue", equalTo(70.0f))
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedReadCapacityAutoScalingSettings",
                    contains(nullValue(), nullValue()));
    }

    @Test
    void anotherAccountsTableArnIsRefused() {
        String table = globalTable("ras-account", "us-east-2");
        String foreignArn = "arn:aws:dynamodb:us-east-1:111122223333:table/" + table;
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + foreignArn + "\"}")
            .statusCode(400)
            .body("__type", endsWith("AccessDeniedException"));
        ddb("UpdateTableReplicaAutoScaling", "{\"TableName\": \"" + foreignArn + "\", "
                + "\"ProvisionedWriteCapacityAutoScalingUpdate\": {\"AutoScalingDisabled\": true}}")
            .statusCode(400)
            .body("__type", endsWith("AccessDeniedException"));

        // The caller's own table of that name is untouched.
        ddb("DescribeTableReplicaAutoScaling", "{\"TableName\": \"" + table + "\"}").statusCode(200)
            .body("TableAutoScalingDescription.Replicas.ReplicaProvisionedWriteCapacityAutoScalingSettings",
                    contains(nullValue(), nullValue()));
    }

    @Test
    void theModelsConstraintsAreReportedTogether() {
        String table = globalTable("ras-model", "us-east-2");
        ddb("UpdateTableReplicaAutoScaling", """
                {
                  "TableName": "%s",
                  "ProvisionedWriteCapacityAutoScalingUpdate": {
                    "MinimumUnits": 0, "MaximumUnits": 5,
                    "ScalingPolicyUpdate": {"TargetTrackingScalingPolicyConfiguration": {}}
                  },
                  "ReplicaUpdates": [{}]
                }""".formatted(table))
            .statusCode(400)
            .body("__type", endsWith("ValidationException"))
            .body("message", containsString("3 validation errors detected"))
            .body("message", containsString("Value '0' at 'provisionedWriteCapacityAutoScalingUpdate.minimumUnits'"
                    + " failed to satisfy constraint: Member must have value greater than or equal to 1"))
            .body("message", containsString("'provisionedWriteCapacityAutoScalingUpdate.scalingPolicyUpdate"
                    + ".targetTrackingScalingPolicyConfiguration.targetValue' failed to satisfy constraint:"
                    + " Member must not be null"))
            .body("message", containsString("'replicaUpdates.1.member.regionName' failed to satisfy constraint:"
                    + " Member must not be null"));
    }

    @Test
    void theTableNameIsRequired() {
        ddb("DescribeTableReplicaAutoScaling", "{}")
            .statusCode(400)
            .body("message", equalTo("The parameter 'TableName' is required but was not present in the request"));
    }

    /** A provisioned table with a global secondary index, made a global table with one more replica. */
    private static String globalTable(String prefix, String replicaRegion) {
        String table = name(prefix);
        createTable(table);
        ddb("UpdateTable", """
                {"TableName": "%s", "ReplicaUpdates": [{"Create": {"RegionName": "%s"}}]}
                """.formatted(table, replicaRegion)).statusCode(200);
        return table;
    }

    private static void createTable(String table) {
        ddb("CreateTable", """
                {
                  "TableName": "%s",
                  "AttributeDefinitions": [{"AttributeName": "pk", "AttributeType": "S"},
                                           {"AttributeName": "v", "AttributeType": "S"}],
                  "KeySchema": [{"AttributeName": "pk", "KeyType": "HASH"}],
                  "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5},
                  "StreamSpecification": {"StreamEnabled": true, "StreamViewType": "NEW_AND_OLD_IMAGES"},
                  "GlobalSecondaryIndexes": [{
                    "IndexName": "byV",
                    "KeySchema": [{"AttributeName": "v", "KeyType": "HASH"}],
                    "Projection": {"ProjectionType": "ALL"},
                    "ProvisionedThroughput": {"ReadCapacityUnits": 5, "WriteCapacityUnits": 5}
                  }]
                }""".formatted(table)).statusCode(200);
    }

    private static String name(String prefix) {
        return prefix + "-" + Long.toString(System.nanoTime(), 36);
    }

    private static ValidatableResponse autoScaling(String region, String action, String body) {
        return given()
                .contentType("application/x-amz-json-1.1")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260101/" + region
                        + "/application-autoscaling/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", "AnyScaleFrontendService." + action)
                .body(body)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }
}
