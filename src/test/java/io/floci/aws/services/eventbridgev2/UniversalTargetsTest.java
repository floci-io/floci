package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class UniversalTargetsTest {

    private static final String NOT_SUPPORTED = "InvokeConfiguration.TargetArn: TargetArn is not a supported "
            + "subscriber target";
    private static final String NOT_VALID = "InvokeConfiguration.TargetArn: TargetArn is not a valid ARN";
    private static final String BATCH_OF_ONE = "{\"QueueUrl\":\"u\",\"MessageBody\":\"b\"}";

    private static String targetError(String arn) {
        return assertThrows(AwsException.class, () -> UniversalTargets.requireAction(AwsArnUtils.parse(arn)))
                .getMessage();
    }

    private static String inputError(String service, String action, String input) {
        AwsException e = assertThrows(AwsException.class,
                () -> UniversalTargets.requireInput(new UniversalTargets.Action(service, action), input));
        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        return e.getMessage();
    }

    private static JsonNode json(String value) {
        return JacksonConfig.jsonMapper().readTree(value);
    }

    @Test
    void requireAction_aValidTarget_namesTheServiceAndTheAction() {
        UniversalTargets.Action action = UniversalTargets.requireAction(
                AwsArnUtils.parse("arn:aws:events:::aws-sdk:sqs:sendMessage"));

        assertEquals(new UniversalTargets.Action("sqs", "sendMessage"), action);
        assertEquals("aws-sdk:sqs:sendMessage", action.toString());
    }

    @ParameterizedTest
    @CsvSource({
            "arn:aws:events:us-east-1::aws-sdk:sqs:sendMessage",
            "arn:aws:events::000000000000:aws-sdk:sqs:sendMessage",
            "arn:aws:events:::aws-sdk:sqs",
            "arn:aws:events:::aws-sdk:sqs:",
            "arn:aws:events:::aws-sdk::",
            "arn:aws:events:::aws-sdk:",
            "arn:aws:events:::aws-sdkx:sqs:sendMessage",
            "arn:aws:events:::aws-sdk"})
    void requireAction_aMalformedUniversalTarget_isNotASupportedSubscriberTarget(String arn) {
        assertEquals(NOT_SUPPORTED, targetError(arn));
    }

    @Test
    void requireAction_anEmptyService_isNotAValidArn() {
        assertEquals(NOT_VALID, targetError("arn:aws:events:::aws-sdk::sendMessage"));
    }

    @Test
    void requireAction_aServiceOutsideTheAlphabet_namesIt() {
        assertEquals("USI TargetArn service component must be lowercase alphanumeric with hyphens, got: SQS",
                targetError("arn:aws:events:::aws-sdk:SQS:sendMessage"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sendMessage:x", "send-message", "send_message", "1sendMessage"})
    void requireAction_anActionOutsideCamelCase_namesIt(String action) {
        assertEquals("USI TargetArn apiAction component must be alphanumeric camelCase, got: " + action,
                targetError("arn:aws:events:::aws-sdk:sqs:" + action));
    }

    @ParameterizedTest
    @ValueSource(strings = {"SendMessage", "sendmessage"})
    void requireAction_anActionOfAnyCase_passesTheShapeCheck(String action) {
        assertEquals(action, UniversalTargets.requireAction(
                AwsArnUtils.parse("arn:aws:events:::aws-sdk:sqs:" + action)).name());
    }

    @Test
    void isUniversal_needsTheAwsSdkPrefixAndAColon() {
        assertTrue(UniversalTargets.isUniversal(AwsArnUtils.parse("arn:aws:events:::aws-sdk:sqs:sendMessage")));
        assertFalse(UniversalTargets.isUniversal(AwsArnUtils.parse("arn:aws:events:::aws-sdkx:sqs:sendMessage")));
        assertFalse(UniversalTargets.isUniversal(AwsArnUtils.parse("arn:aws:events:::aws-sdk")));
        assertTrue(UniversalTargets.isCandidate(AwsArnUtils.parse("arn:aws:events:::aws-sdk")));
        assertFalse(UniversalTargets.isCandidate(AwsArnUtils.parse("arn:aws:sqs:us-east-1:000000000000:aws-sdk")));
        assertFalse(UniversalTargets.isCandidate(AwsArnUtils.parse(
                "arn:aws:events:us-east-1:000000000000:event-busv2/a/b")));
    }

    @Test
    void requireInputShape_aMissingOrEmptyOrLongInput_isAModelViolationWithoutTheValue() {
        String prefix = "1 validation error detected: Value at "
                + "'invokeConfiguration.universalTargetParameters.input' failed to satisfy constraint: ";

        assertEquals(prefix + "Member must not be null", assertThrows(AwsException.class,
                () -> UniversalTargets.requireInputShape(null)).getMessage());
        assertEquals(prefix + "Member must have length greater than or equal to 1", assertThrows(AwsException.class,
                () -> UniversalTargets.requireInputShape("")).getMessage());
        assertEquals(prefix + "Member must have length less than or equal to 262144", assertThrows(AwsException.class,
                () -> UniversalTargets.requireInputShape("a".repeat(262145))).getMessage());
        UniversalTargets.requireInputShape("a".repeat(262144));
    }

    @Test
    void requireInput_anUnknownAction_namesTheApiAndTheService() {
        assertEquals("The api frobnicate is not valid for the service dynamodb",
                inputError("dynamodb", "frobnicate", "{}"));
        assertEquals("The api putItem is not valid for the service frob", inputError("frob", "putItem", "{}"));
        assertEquals("The api PutItem is not valid for the service dynamodb",
                inputError("dynamodb", "PutItem", "{}"));
    }

    @Test
    void requireInput_aJsonInput_mustBeExactlyOneValueRead_strictly() {
        String message = "UniversalTargetParameters.Input must be valid JSON when no JSONata expressions are present";

        assertEquals(message, inputError("sqs", "sendMessage", "{\"QueueUrl\":\"a\",\"QueueUrl\":\"b\"}"));
        assertEquals(message, inputError("sqs", "sendMessage", BATCH_OF_ONE + " x"));
        assertEquals(message, inputError("sqs", "sendMessage", BATCH_OF_ONE + BATCH_OF_ONE));
        assertEquals(message, inputError("sqs", "sendMessage", "a {% {} %}"));
        assertEquals(message, inputError("sqs", "sendMessage", "{% {} %} b"));
        assertEquals(message, inputError("sqs", "sendMessage", "{\"QueueUrl\": {% 1 %}}"));
        assertEquals(message, inputError("sqs", "sendMessage", "   "));
        UniversalTargets.requireInput(new UniversalTargets.Action("sqs", "sendMessage"),
                "  \n" + BATCH_OF_ONE + "\t ");
    }

    @Test
    void requireInput_anExpression_isCheckedForSpacesThenSyntax() {
        assertEquals("Expression must start with '{%' with no leading spaces",
                inputError("sqs", "sendMessage", " {% {} %}"));
        assertEquals("Expression must end with '%}' with no trailing spaces",
                inputError("sqs", "sendMessage", "{% {} %} "));
        assertEquals("Expression must start with '{%' and end with '%}' with no leading or trailing spaces",
                inputError("sqs", "sendMessage", " {% {} %} "));
        assertTrue(inputError("sqs", "sendMessage", "{% 1 + %}").startsWith("Invalid JSONata syntax: "));
        UniversalTargets.requireInput(new UniversalTargets.Action("sqs", "sendMessage"), "{% {} %}");
    }

    @Test
    void requireInput_anExpression_isNotCheckedForRequiredMembers() {
        UniversalTargets.requireInput(new UniversalTargets.Action("dynamodb", "putItem"), "{% {} %}");
    }

    @Test
    void requireInput_missingMembers_areListedInTheOrderOfAHashSet() {
        assertEquals("UniversalTargetParameters.Input is missing required field(s): Item, TableName",
                inputError("dynamodb", "putItem", "{}"));
        assertEquals("UniversalTargetParameters.Input is missing required field(s): MessageBody, QueueUrl",
                inputError("sqs", "sendMessage", "[]"));
        assertEquals("UniversalTargetParameters.Input is missing required field(s): TableName, Key",
                inputError("dynamodb", "deleteItem", "\"x\""));
    }

    @Test
    void missingMembers_theSixMeasuredLists() {
        assertEquals(List.of("Item", "TableName"), UniversalTargets.missingMembers(
                List.of("TableName", "Item"), json("{}")));
        assertEquals(List.of("TableName", "Key"), UniversalTargets.missingMembers(
                List.of("TableName", "Key"), json("{}")));
        assertEquals(List.of("MessageBody", "QueueUrl"), UniversalTargets.missingMembers(
                List.of("QueueUrl", "MessageBody"), json("{}")));
        assertEquals(List.of("Value", "Name"), UniversalTargets.missingMembers(
                List.of("Name", "Value"), json("{}")));
        assertEquals(List.of("LogStreamName", "LogGroupName", "LogEvents"), UniversalTargets.missingMembers(
                List.of("LogGroupName", "LogStreamName", "LogEvents"), json("{}")));
        assertEquals(List.of("ScheduleExpression", "Target", "FlexibleTimeWindow", "Name"),
                UniversalTargets.missingMembers(List.of("Name", "ScheduleExpression", "Target",
                        "FlexibleTimeWindow"), json("{}")));
    }

    @Test
    void missingMembers_anEmptyStringAndAnExpressionStringCountAsPresent_aNullDoesNot() {
        assertEquals(List.of(), UniversalTargets.missingMembers(List.of("QueueUrl", "MessageBody"),
                json("{\"QueueUrl\":\"\",\"MessageBody\":\"{% 1 %}\"}")));
        assertEquals(List.of("MessageBody"), UniversalTargets.missingMembers(List.of("QueueUrl", "MessageBody"),
                json("{\"QueueUrl\":\"\",\"MessageBody\":null}")));
        assertEquals(List.of("MessageBody", "QueueUrl"), UniversalTargets.missingMembers(
                List.of("QueueUrl", "MessageBody"), json("[{\"QueueUrl\":\"u\",\"MessageBody\":\"b\"}]")));
    }

    @Test
    void requireInput_blockedActions_areRefusedAfterTheRequiredMembers() {
        assertEquals("aws-sdk:eventbridge:putEvents API is not supported",
                inputError("eventbridge", "putEvents", "{\"Entries\":[]}"));
        assertEquals("aws-sdk:eventbridge:putPartnerEvents API is not supported",
                inputError("eventbridge", "putPartnerEvents", "{\"Entries\":[]}"));
        assertEquals("The api eventbridgev2:putEvents is not yet available as a USI target",
                inputError("eventbridgev2", "putEvents", "{\"EventBusArn\":\"a\",\"Entries\":[]}"));
        assertEquals("The api eventbridgev2:putRawEvents is not yet available as a USI target",
                inputError("eventbridgev2", "putRawEvents", "{\"EventBusArn\":\"a\",\"Entries\":[]}"));
        assertEquals("The api eventbridgev2:deleteEventBus is not yet available as a USI target",
                inputError("eventbridgev2", "deleteEventBus", "{\"EventBusArn\":\"a\"}"));
        assertEquals("getItem API is not supported",
                inputError("dynamodb", "getItem", "{\"TableName\":\"t\",\"Key\":{}}"));
        assertEquals("UniversalTargetParameters.Input is missing required field(s): TableName, Key",
                inputError("dynamodb", "getItem", "{}"));
    }

    @ParameterizedTest
    @CsvSource({"dynamodb,query", "dynamodb,scan", "dynamodb,batchGetItem", "dynamodb,transactGetItems",
            "sqs,receiveMessage", "cloudtrail,lookupEvents", "cloudformation,validateTemplate",
            "servicecatalog,searchProducts", "bedrockruntime,invokeModel", "sqs,listQueues", "ssm,describeParameters",
            "athena,batchGetNamedQuery", "ecr,batchGetImage", "sfn,testState"})
    void requireInput_aReadAction_isRefusedWithItsName(String service, String action) {
        assertEquals(action + " API is not supported", inputError(service, action, "{% {} %}"));
    }

    @Test
    void requireInput_anActionTheIndexKnows_isAccepted() {
        UniversalTargets.requireInput(new UniversalTargets.Action("sqs", "sendMessage"), BATCH_OF_ONE);
        UniversalTargets.requireInput(new UniversalTargets.Action("dynamodb", "putItem"),
                "{\"TableName\":\"t\",\"Item\":{}}");
        assertNotNull(UniversalTargets.readJson(BATCH_OF_ONE));
        assertNull(UniversalTargets.readJson(BATCH_OF_ONE + "}"));
    }
}
