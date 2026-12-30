package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The refusals are the ones AWS's evaluation suite records ({@code behavioral/cloudcontrol}). */
class CloudControlPatchTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String QUEUE = "AWS::SQS::Queue";
    private static final String QUEUE_STATE = """
            {"QueueName":"q","DelaySeconds":5,"Tags":[{"Key":"a","Value":"1"},{"Key":"b","Value":"2"}],
             "RedrivePolicy":{"a/b":1,"c~d":2}}""";
    private static final String QUEUE_MODEL = """
            {"QueueName":"q","DelaySeconds":5,"Arn":"arn:q","QueueUrl":"http://q","Id":"http://q"}""";

    private static ObjectNode object(String json) {
        return (ObjectNode) MAPPER.readTree(json);
    }

    private static ObjectNode patched(String type, String state, String model, String patch) {
        return CloudControlPatch.parse(patch).desiredState(type, object(state), object(model));
    }

    private static ObjectNode patchedQueue(String patch) {
        return patched(QUEUE, QUEUE_STATE, QUEUE_MODEL, patch);
    }

    private static void assertRefused(String code, String message, String type, String state, String patch) {
        AwsException refused = assertThrows(AwsException.class, () -> patched(type, state, state, patch));
        assertEquals(message, refused.getMessage());
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', value = {
            "[{'op':'replace','path':'/DelaySeconds','value':9}];/DelaySeconds;9",
            "[{'op':'replace','path':'DelaySeconds','value':9}];/DelaySeconds;9",
            "[{'op':'add','path':'/VisibilityTimeout','value':60}];/VisibilityTimeout;60",
            "[{'op':'add','path':'/Tags/-','value':3}];/Tags/2;3",
            "[{'op':'add','path':'/Tags/0','value':3}];/Tags/0;3",
            "[{'op':'replace','path':'/Tags/1/Value','value':'9'}];/Tags/1/Value;'9'",
            "[{'op':'remove','path':'/Tags/0'}];/Tags/0/Key;'b'",
            "[{'op':'replace','path':'/RedrivePolicy/a~1b','value':7}];/RedrivePolicy/a~1b;7",
            "[{'op':'replace','path':'/RedrivePolicy/c~0d','value':7}];/RedrivePolicy/c~0d;7",
            "[{'op':'copy','from':'/DelaySeconds','path':'/VisibilityTimeout'}];/VisibilityTimeout;5",
            "[{'op':'move','from':'/DelaySeconds','path':'/VisibilityTimeout'}];/VisibilityTimeout;5",
            "[{'op':'move','from':'/Tags/0','path':'/Tags/0'}];/Tags/1/Key;'b'",
            "[{'op':'test','path':'/DelaySeconds','value':5.0}];/DelaySeconds;5",
            "[{'op':'test','path':'/Arn','value':'arn:q'}];/DelaySeconds;5",
            "[{'op':'add','path':'/DelaySeconds','value':6},{'op':'test','path':'/DelaySeconds','value':6}];/DelaySeconds;6",
            "[{'op':'remove','path':'/KmsMasterKeyId'}];/DelaySeconds;5",
            "[];/DelaySeconds;5"})
    void eachOperationAppliesToWhatTheOneBeforeLeft(String patch, String pointer, String expected) {
        assertEquals(MAPPER.readTree(expected.replace('\'', '"')), patchedQueue(patch.replace('\'', '"')).at(pointer));
    }

    @Test
    void theDesiredStateTakesOnNothingTheModelAloneReports() {
        assertEquals(object(QUEUE_STATE), patchedQueue("[]"));
        ObjectNode moved = patchedQueue("""
                [{"op":"move","from":"/DelaySeconds","path":"/VisibilityTimeout"}]""");
        assertTrue(moved.path("DelaySeconds").isMissingNode());
        assertTrue(moved.path("Arn").isMissingNode());
    }

    @Test
    void theStateAPatchIsAppliedToStaysAsItIs() {
        ObjectNode state = object(QUEUE_STATE);
        CloudControlPatch patch = CloudControlPatch.parse("""
                [{"op":"replace","path":"/Tags/0/Value","value":"9"},{"op":"test","path":"/DelaySeconds","value":1}]""");

        assertThrows(AwsException.class, () -> patch.desiredState(QUEUE, state, state));

        assertEquals(object(QUEUE_STATE), state);
    }

    @Test
    void anOperationThatDoesNotApplyIsRefused() {
        assertRefused("ValidationException", "[TEST Operation] value mismatch", QUEUE, QUEUE_STATE, """
                [{"op":"test","path":"/DelaySeconds","value":"5"}]""");
        assertRefused("ValidationException",
                "[REPLACE Operation] noSuchPath in source, path provided : //VisibilityTimeout", QUEUE, QUEUE_STATE, """
                [{"op":"replace","path":"/VisibilityTimeout","value":5}]""");
        assertRefused("ValidationException",
                "[ADD Operation] noSuchPath in source, path provided : //RedriveAllowPolicy/x", QUEUE, QUEUE_STATE, """
                [{"op":"add","path":"/RedriveAllowPolicy/x","value":5}]""");
        assertRefused("ValidationException",
                "[REMOVE Operation] noSuchPath in source, path provided : //Tags/2", QUEUE, QUEUE_STATE, """
                [{"op":"remove","path":"/Tags/2"}]""");
    }

    @Test
    void whatIsNotAListOfOperationsIsRefused() {
        assertRefused("ValidationException", "Invalid PatchDocument: A JSONArray text must start with '[' at 1 "
                + "[character 2 line 1]", QUEUE, QUEUE_STATE, """
                {"op":"add"}""");
        assertRefused("ValidationException", "Invalid PatchDocument: A JSONArray text must start with '[' at 4 "
                + "[character 3 line 2]", QUEUE, QUEUE_STATE, " \n {}");
        String notAnOperation =
                "Invalid PatchDocument: the document carries an operation that is not a JSON Patch operation";
        for (String document : new String[]{"[", "[1]", "[{\"op\":\"merge\",\"path\":\"/a\"}]",
                "[{\"op\":\"add\",\"path\":\"/a\"}]", "[{\"op\":\"copy\",\"path\":\"/a\"}]"}) {
            assertRefused("ValidationException", notAnOperation, QUEUE, QUEUE_STATE, document);
        }
    }

    @Test
    void aPropertyAnUpdateCannotChangeIsRefusedByNameOrByValue() {
        String createOnly = "Invalid patch update: createOnlyProperties [/properties/Name] cannot be updated";
        String parameter = "{\"Name\":\"p\",\"Type\":\"String\",\"Value\":\"v\"}";
        assertRefused("NotUpdatableException", createOnly, "AWS::SSM::Parameter", parameter, """
                [{"op":"add","path":"/Name","value":"p"}]""");
        assertRefused("NotUpdatableException", createOnly, "AWS::SSM::Parameter", parameter, """
                [{"op":"replace","path":"","value":{"Name":"other","Type":"String","Value":"v"}}]""");
        assertRefused("ValidationException",
                "Invalid patch update: readOnlyProperties [/properties/Arn] cannot be updated", "AWS::SSM::Parameter",
                parameter, """
                [{"op":"add","path":"/Arn","value":"a"}]""");
        assertRefused("ValidationException", "Invalid patch update: writeOnlyProperties [/Description] can only be "
                + "updated using 'add' operation", "AWS::SSM::Parameter", parameter, """
                [{"op":"replace","path":"/Description","value":"d"}]""");
        assertEquals("d", patched("AWS::SSM::Parameter", parameter, parameter, """
                [{"op":"add","path":"/Description","value":"d"}]""").path("Description").asString());
    }

    @Test
    void aReadOnlyValueIsRefusedInsideAWholeReplacementAndMayBeLeftOut() {
        String parameter = "{\"Name\":\"p\",\"Type\":\"String\",\"Value\":\"v\"}";
        assertEquals("w", patched("AWS::SSM::Parameter", parameter, "{\"Arn\":\"a\"}", """
                [{"op":"replace","path":"","value":{"Name":"p","Type":"String","Value":"w"}}]""")
                .path("Value").asString());
        String instance = "{\"DBInstanceIdentifier\":\"db\",\"MasterUserSecret\":{\"SecretArn\":\"a\",\"KmsKeyId\":\"k\"}}";
        assertRefused("ValidationException", "Invalid patch update: readOnlyProperties "
                + "[/properties/MasterUserSecret/SecretArn] cannot be updated", "AWS::RDS::DBInstance", instance, """
                [{"op":"replace","path":"/MasterUserSecret","value":{"SecretArn":"b","KmsKeyId":"k"}}]""");
        assertEquals("a", patched("AWS::RDS::DBInstance", instance, instance, """
                [{"op":"replace","path":"/MasterUserSecret","value":{"SecretArn":"a","KmsKeyId":"l"}}]""")
                .at("/MasterUserSecret/SecretArn").asString());
    }

    @Test
    void aStateTheSchemaDoesNotAllowIsRefused() {
        assertRefused("ValidationException", "Model validation failed (#: required key [Value] not found)",
                "AWS::SSM::Parameter", "{\"Name\":\"p\",\"Type\":\"String\",\"Value\":\"v\"}", """
                [{"op":"remove","path":"/Value"}]""");
        AwsException wrongType = assertThrows(AwsException.class, () -> patchedQueue("""
                [{"op":"replace","path":"/DelaySeconds","value":"9"}]"""));
        assertTrue(wrongType.getMessage().startsWith(
                "Model validation failed (#/DelaySeconds: expected type: Integer, found: String."),
                wrongType.getMessage());
        assertRefused("ValidationException",
                "Model validation failed (#/KmsMasterKeyId: expected type: String, found: Null)", QUEUE, QUEUE_STATE, """
                [{"op":"copy","from":"/VisibilityTimeout","path":"/KmsMasterKeyId"}]""");
    }

    @Test
    void aPatchThatDoublesTheModelOverAndOverIsRefused() {
        StringBuilder patch = new StringBuilder("[");
        for (int i = 0; i < 40; i++) {
            patch.append(i == 0 ? "" : ",").append("{\"op\":\"copy\",\"from\":\"/RedrivePolicy\","
                    + "\"path\":\"/RedrivePolicy/x").append(i).append("\"}");
        }
        AwsException refused = assertThrows(AwsException.class, () -> patchedQueue(patch.append("]").toString()));
        assertEquals("InvalidRequestException", refused.getErrorCode());
    }
}
