package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Answers of DynamoDB in us-east-1. */
class DynamoDbReplicaAutoScalingChecksTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String POLICY = "\"ScalingPolicyUpdate\":{\"TargetTrackingScalingPolicyConfiguration\":{\"TargetValue\":70}}";
    private static final String OK = "{\"MinimumUnits\":1,\"MaximumUnits\":2," + POLICY + "}";

    // W, G, R, READ, RG and IR stand for the update members, MIN, MAX, OK and POLICY for settings.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {}                                                  | FAILED because at least one update parameter must be specified.
            {W:null,G:null,R:null}                              | FAILED because at least one update parameter must be specified.
            {G:[{IDX}]}                                         | FAILED because at least one update parameter must be specified for global secondary index with name: ‘idx’.
            {G:[{IDX,W:OK},{"IndexName":"idx2"}]}               | FAILED because at least one update parameter must be specified for global secondary index with name: ‘idx2’.
            {G:[{IDX}],R:[{EAST,READ:OK}]}                      | FAILED because at least one update parameter must be specified for global secondary index with name: ‘idx’.
            {R:[{EAST}]}                                        | FAILED because at least one update parameter must be specified for region: ‘us-east-1’.
            {R:[{EAST,RG:[]}]}                                  | FAILED because at least one update parameter must be specified for region: ‘us-east-1’.
            {R:[{"RegionName":"us-east-2",READ:OK},{EAST}]}     | FAILED because at least one update parameter must be specified for region: ‘us-east-1’.
            {R:[{EAST,READ:OK,RG:[{IDX}]}]}                     | FAILED because at least one update parameter must be specified for global secondary index with name: ‘idx’ in region: ‘us-east-1’.
            {W:{}}                                              | FAILED: Parameters 'MaximumUnits', 'ScalingPolicyUpdate', 'MinimumUnits' are required unless auto scaling is being disabled.
            {W:{"AutoScalingDisabled":false}}                   | FAILED: Parameters 'MaximumUnits', 'ScalingPolicyUpdate', 'MinimumUnits' are required unless auto scaling is being disabled.
            {W:{MIN}}                                           | FAILED: Parameters 'MaximumUnits', 'ScalingPolicyUpdate' are required unless auto scaling is being disabled.
            {W:{POLICY}}                                        | FAILED: Parameters 'MaximumUnits', 'MinimumUnits' are required unless auto scaling is being disabled.
            {W:{"AutoScalingDisabled":true,MIN,MAX,POLICY}}     | DISABLED: Parameters 'MaximumUnits', 'ScalingPolicyUpdate', 'MinimumUnits' must be left blank when disabling auto scaling.
            {W:{"AutoScalingDisabled":"TRUE",MIN}}              | DISABLED: Parameters 'MinimumUnits' must be left blank when disabling auto scaling.
            {W:{"AutoScalingDisabled":true,"MaximumUnits":2147483648}} | DISABLED: Parameters 'MaximumUnits' must be left blank when disabling auto scaling.
            {W:{MIN,"MaximumUnits":2147483648}}                 | FAILED: Parameters 'MinimumUnits' and 'MaximumUnits' must not exceed 2147483647.
            `{W:{MAX,"ScalingPolicyUpdate":{"PolicyName":"a|","TargetTrackingScalingPolicyConfiguration":{"TargetValue":0}}}}` | `FAILED: Parameter 'PolicyName' must not contain '|'.`
            {W:{MAX,"ScalingPolicyUpdate":{"TargetTrackingScalingPolicyConfiguration":{"TargetValue":0}}}}      | FAILED: Parameter 'TargetValue' must be greater than 0.
            {W:{MAX,"ScalingPolicyUpdate":{"TargetTrackingScalingPolicyConfiguration":{"TargetValue":9.99}}}}   | FAILED: Parameter 'TargetValue' must be between 10.0 and 90.0.
            {W:{MAX,"ScalingPolicyUpdate":{"TargetTrackingScalingPolicyConfiguration":{"TargetValue":90.001}}}} | FAILED: Parameter 'TargetValue' must be between 10.0 and 90.0.
            {W:{MIN},G:[{IDX,W:{MAX}}]}                         | FAILED: Parameters 'ScalingPolicyUpdate', 'MinimumUnits' are required unless auto scaling is being disabled.
            {W:{MIN},R:[{EAST,READ:{MAX}}]}                     | FAILED: Parameters 'MaximumUnits', 'ScalingPolicyUpdate' are required unless auto scaling is being disabled.
            {R:[{EAST,READ:{MIN},RG:[{IDX,IR:{MAX}}]}]}         | FAILED: Parameters 'MaximumUnits', 'ScalingPolicyUpdate' are required unless auto scaling is being disabled.
            {G:[{IDX}],R:[{EAST,READ:{MIN}}]}                   | FAILED: Parameters 'MaximumUnits', 'ScalingPolicyUpdate' are required unless auto scaling is being disabled.
            {W:{MIN},G:[null]}                                  | FAILED: Parameter 'GlobalSecondaryIndexUpdates' must not contain null entries.
            {R:[null]}                                          | FAILED: Parameter 'ReplicaUpdates' must not contain null entries.
            {R:[{EAST,RG:[null]}]}                              | FAILED: Parameter 'ReplicaGlobalSecondaryIndexUpdates' must not contain null entries.
            {G:[{W:{MIN}}]}                                     | FAILED: Parameter 'IndexName' is required for every entry in GlobalSecondaryIndexUpdates.
            {R:[{EAST,READ:OK,RG:[{}]}]}                        | FAILED: Parameter 'IndexName' is required for every entry in ReplicaGlobalSecondaryIndexUpdates.
            {G:[{IDX}],R:[{"RegionName":"",READ:OK}]}           | FAILED: Parameter 'RegionName' is required for each entry in 'ReplicaUpdates'.
            {G:[],R:[],W:{"MinimumUnits":0}}                    | 3 validation errors detected: Value '[]' at 'globalSecondaryIndexUpdates' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '[]' at 'replicaUpdates' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '0' at 'provisionedWriteCapacityAutoScalingUpdate.minimumUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {W:{"MinimumUnits":0},G:[null]}                     | 1 validation error detected: Value '0' at 'provisionedWriteCapacityAutoScalingUpdate.minimumUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {R:[{READ:{"MinimumUnits":0},RG:[{"IndexName":"ab",IR:{"MinimumUnits":0}}]}]} | 4 validation errors detected: Value '0' at 'replicaUpdates.1.member.replicaGlobalSecondaryIndexUpdates.1.member.provisionedReadCapacityAutoScalingUpdate.minimumUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value 'ab' at 'replicaUpdates.1.member.replicaGlobalSecondaryIndexUpdates.1.member.indexName' failed to satisfy constraint: Member must have length greater than or equal to 3; Value null at 'replicaUpdates.1.member.regionName' failed to satisfy constraint: Member must not be null; Value '0' at 'replicaUpdates.1.member.replicaProvisionedReadCapacityAutoScalingUpdate.minimumUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            {W:{"AutoScalingRoleArn":"","MinimumUnits":0,"MaximumUnits":0,"ScalingPolicyUpdate":{"PolicyName":"é","TargetTrackingScalingPolicyConfiguration":{}}}} | 5 validation errors detected: Value null at 'provisionedWriteCapacityAutoScalingUpdate.scalingPolicyUpdate.targetTrackingScalingPolicyConfiguration.targetValue' failed to satisfy constraint: Member must not be null; Value 'é' at 'provisionedWriteCapacityAutoScalingUpdate.scalingPolicyUpdate.policyName' failed to satisfy constraint: Member must satisfy regular expression pattern: \\p{Print}+; Value '' at 'provisionedWriteCapacityAutoScalingUpdate.autoScalingRoleArn' failed to satisfy constraint: Member must have length greater than or equal to 1; Value '0' at 'provisionedWriteCapacityAutoScalingUpdate.minimumUnits' failed to satisfy constraint: Member must have value greater than or equal to 1; Value '0' at 'provisionedWriteCapacityAutoScalingUpdate.maximumUnits' failed to satisfy constraint: Member must have value greater than or equal to 1
            """)
    void aRefusedUpdateNamesItsFirstFault(String request, String message) {
        String failed = "Failed to update settings for global table with name";
        assertEquals(message.replaceFirst("^FAILED", failed + ": ‘Orders’").replaceFirst("^DISABLED", failed + " ‘Orders’"),
                refusal(request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{W:OK}", "{W:OK,G:[{IDX}],R:[{EAST}]}", "{G:[{IDX,W:OK}],R:[{EAST,READ:OK,RG:[{IDX}]}]}",
            "{G:[{IDX,W:OK},{IDX,W:OK}]}", "{R:[{\"RegionName\":\"nowhere\",READ:OK,RG:[]}]}",
            "{W:{\"AutoScalingDisabled\":true}}", "{W:{\"MinimumUnits\":5,MAX,POLICY,\"AutoScalingRoleArn\":\"😀\\t\"}}"})
    void anUpdateReachesTheTable(String request) {
        assertDoesNotThrow(() -> DynamoDbReplicaAutoScalingChecks.requireValid("Orders", json(request)));
    }

    @ParameterizedTest
    @CsvSource({"12, 0, 10, minimumUnits", "7, 1, 10, indexName", "8, 1, 11, indexName", "9, 1, 10, minimumUnits"})
    void theListEndsWithTheMemberOfTheTenthFault(int oneFault, int threeFaults, int listed, String lastMember) {
        String request = "{G:[" + "{IDX,W:{\"MinimumUnits\":0}},".repeat(oneFault)
                + "{\"IndexName\":\"a!\",W:{\"MinimumUnits\":0}},".repeat(threeFaults)
                + "{IDX,W:{\"MinimumUnits\":0}}]}";
        String message = refusal(request);

        String[] violations = message.split("; ");
        assertEquals(listed, violations.length);
        assertTrue(message.startsWith(listed + " validation errors detected: "), message);
        assertTrue(violations[listed - 1].contains("." + lastMember + "' failed"), violations[listed - 1]);
    }

    @Test
    void aRoleArnHoldsNoControlCharacter() {
        assertEquals("1 validation error detected: Value '\u0001' at 'provisionedWriteCapacityAutoScalingUpdate"
                + ".autoScalingRoleArn' failed to satisfy constraint: Member must satisfy regular expression pattern: "
                + "[\\u0020-\\uD7FF\\uE000-\\uFFFD\\uD800\\uDC00-\\uDBFF\\uDFFF\\r\\n\\t]*",
                refusal("{W:{\"AutoScalingRoleArn\":\"\\u0001\"}}"));
    }

    @Test
    void aTargetHasToBeANumber() {
        JsonNode request = json("{W:OK}");
        ((ObjectNode) request.at("/ProvisionedWriteCapacityAutoScalingUpdate/ScalingPolicyUpdate"
                + "/TargetTrackingScalingPolicyConfiguration")).put("TargetValue", Double.NaN);

        assertEquals("Failed to update settings for global table with name: ‘Orders’: Parameter 'TargetValue' must be "
                + "between 10.0 and 90.0.", refusal(request));
    }

    private static String refusal(String request) {
        return refusal(json(request));
    }

    private static String refusal(JsonNode request) {
        AwsException refused = assertThrows(AwsException.class,
                () -> DynamoDbReplicaAutoScalingChecks.requireValid("Orders", request));
        assertEquals("ValidationException", refused.getErrorCode());
        return refused.getMessage();
    }

    private static JsonNode json(String request) {
        return MAPPER.readTree(request
                .replaceAll("\\bIDX\\b", "\"IndexName\":\"idx\"").replaceAll("\\bEAST\\b", "\"RegionName\":\"us-east-1\"")
                .replaceAll("\\bMIN\\b", "\"MinimumUnits\":1").replaceAll("\\bMAX\\b", "\"MaximumUnits\":2")
                .replaceAll("\\bPOLICY\\b", POLICY).replaceAll("\\bOK\\b", OK)
                .replaceAll("\\bREAD:", "\"ReplicaProvisionedReadCapacityAutoScalingUpdate\":")
                .replaceAll("\\bIR:", "\"ProvisionedReadCapacityAutoScalingUpdate\":")
                .replaceAll("\\bRG:", "\"ReplicaGlobalSecondaryIndexUpdates\":")
                .replaceAll("\\bW:", "\"ProvisionedWriteCapacityAutoScalingUpdate\":")
                .replaceAll("\\bG:", "\"GlobalSecondaryIndexUpdates\":")
                .replaceAll("\\bR:", "\"ReplicaUpdates\":"));
    }
}
