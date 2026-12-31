package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class MwaaRequestShapesTest {

    private static final JsonMapper JSON = JacksonConfig.jsonMapper();

    private static ObjectNode create() {
        return (ObjectNode) JSON.readTree("""
                {"Name": "env", "ExecutionRoleArn": "arn:aws:iam::000000000000:role/mwaa",
                 "SourceBucketArn": "arn:aws:s3:::bucket", "DagS3Path": "dags",
                 "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]}}
                """);
    }

    private static String refusal(String operation, ObjectNode request) {
        AwsException error = assertThrows(AwsException.class, () -> MwaaRequestShapes.check(operation, request));
        assertEquals("ValidationException", error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        return error.getMessage();
    }

    @Test
    void aValidCreateRequestPasses() {
        ObjectNode request = create();
        request.set("AirflowConfigurationOptions", JSON.readTree("{\"core.dags_are_paused_at_creation\": \"false\"}"));
        request.set("LoggingConfiguration", JSON.readTree("{\"TaskLogs\": {\"Enabled\": true, \"LogLevel\": \"INFO\"}}"));

        assertDoesNotThrow(() -> MwaaRequestShapes.check("CreateEnvironment", request));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws-cn", "aws-us-gov", "aws-iso-b"})
    void theArnsOfEveryPartitionPass(String partition) {
        ObjectNode request = create();
        request.put("ExecutionRoleArn", "arn:" + partition + ":iam::000000000000:role/mwaa");
        request.put("SourceBucketArn", "arn:" + partition + ":s3:::bucket");

        assertDoesNotThrow(() -> MwaaRequestShapes.check("CreateEnvironment", request));
    }

    @ParameterizedTest
    @CsvSource({"ExecutionRoleArn,executionRoleArn", "SourceBucketArn,sourceBucketArn", "DagS3Path,dagS3Path",
            "NetworkConfiguration,networkConfiguration"})
    void aRequiredMemberLeftOutIsNamed(String member, String named) {
        ObjectNode request = create();
        request.remove(member);

        assertEquals("1 validation error detected: Value at '" + named
                + "' failed to satisfy constraint: Member must not be null", refusal("CreateEnvironment", request));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Name|\"1env\"|name", "ExecutionRoleArn|\"mwaa-role\"|executionRoleArn",
            "SourceBucketArn|\"bucket\"|sourceBucketArn", "WebserverAccessMode|\"PUBLIC\"|webserverAccessMode",
            "MaxWorkers|0|maxWorkers", "MaxWorkers|\"ten\"|maxWorkers", "Schedulers|6|schedulers", "Tags|{}|tags",
            "NetworkConfiguration|{\"SubnetIds\":[\"subnet-1\"]}|networkConfiguration.subnetIds",
            "NetworkConfiguration|{\"SubnetIds\":[\"a\",\"b\"]}|networkConfiguration.subnetIds",
            "LoggingConfiguration|{\"TaskLogs\":{\"Enabled\":true}}|loggingConfiguration.taskLogs.logLevel",
            "AirflowConfigurationOptions|{\"Core.Paused\":\"x\"}|airflowConfigurationOptions.key"})
    void aMemberThatBreaksItsConstraintIsNamed(String member, String value, String named) {
        ObjectNode request = create();
        request.set(member, JSON.readTree(value));

        String message = refusal("CreateEnvironment", request);

        assertEquals("1 validation error detected: Value at '" + named + "' failed to satisfy constraint",
                message.substring(0, message.lastIndexOf(": ")).split(": Member")[0]);
    }

    @Test
    void aConfigurationOptionsValueIsCheckedButNeverQuoted() {
        ObjectNode request = create();
        request.putObject("AirflowConfigurationOptions").put("smtp.smtp_password", "secret\nvalue");
        String unprintable = refusal("CreateEnvironment", request);
        request.putObject("AirflowConfigurationOptions").put("core.some_key", "x".repeat(65537));

        assertFalse(unprintable.contains("secret"), unprintable);
        assertEquals("1 validation error detected: Value at 'airflowConfigurationOptions.core.some_key' failed to "
                + "satisfy constraint: Member must have length less than or equal to 65536",
                refusal("CreateEnvironment", request));
    }

    @Test
    void anUpdateNeedsOnlyItsSecurityGroupsInANetworkConfiguration() {
        ObjectNode request = JSON.createObjectNode().put("Name", "env");
        assertDoesNotThrow(() -> MwaaRequestShapes.check("UpdateEnvironment", request));
        request.putObject("NetworkConfiguration").putArray("SecurityGroupIds").add("sg-2");
        assertDoesNotThrow(() -> MwaaRequestShapes.check("UpdateEnvironment", request));
        request.putObject("NetworkConfiguration");

        assertEquals("1 validation error detected: Value at 'networkConfiguration.securityGroupIds' failed to satisfy "
                + "constraint: Member must not be null", refusal("UpdateEnvironment", request));
    }
}
