package io.floci.aws.services.scheduler;

import io.floci.aws.services.scheduler.model.SqsParameters;
import io.floci.aws.services.scheduler.model.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.services.scheduler.TargetCheckTestSupport.assertValidationException;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class UniversalTargetInputTest {

    private static final String PREFIX = "arn:aws:scheduler:::aws-sdk:";
    private static final String SEND = "sqs:sendMessage";
    private static final String MESSAGE = "{\"QueueUrl\":\"https://q\",\"MessageBody\":\"b\"}";
    private static final String INVALID_JSON = "The request json provided is invalid.";
    private static final String BOTH_MISSING =
            "Request payload is missing the following field(s): QueueUrl, MessageBody.";

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:scheduler:us-east-1::aws-sdk:sqs:sendMessage",
            "arn:aws:scheduler::000000000000:aws-sdk:sqs:sendMessage",
            "arn:aws:scheduler:::aws-sdk:sqs",
            "arn:aws:scheduler:::aws-sdk:sqs:",
            "arn:aws:scheduler:::aws-sdk:sqs:sendMessage:x",
            "arn:aws:scheduler:::aws-sdkx:sqs:sendMessage",
            "arn:aws:scheduler:::foo"})
    void anArnThatIsNotAUniversalTargetIsNotSupported(String arn) {
        assertRefused("scheduler is not a supported service for a target.", arn, null);
    }

    @Test
    void anArnWithoutAServiceIsNotInCorrectFormat() {
        assertRefused("Parameter " + PREFIX + ":sendMessage is not valid. Reason: Provided Arn is not in correct "
                + "format.", PREFIX + ":sendMessage", MESSAGE);
    }

    @Test
    void anAbsentInputIsRefusedBeforeTheActionIsLookedUp() {
        assertReason("You must provide an input to set this target for your schedule.", "sqs:frobnicate", null);
    }

    @ParameterizedTest
    @CsvSource({"sqs,frobnicate", "nosuch,doIt", "sqs,SendMessage", "SQS,sendMessage", "logs,createLogGroup"})
    void anUnknownActionIsNamed(String service, String action) {
        assertReason("The api " + action + " is not valid for the service aws-sdk:" + service + ".",
                service + ":" + action, "x");
    }

    @ParameterizedTest
    @ValueSource(strings = {"x", "{\"QueueUrl\":\"a\"", "{'QueueUrl':'a'}", "/**/{}", "\ufeff{}",
            "{\"QueueUrl\":NaN}", "{\"QueueUrl\":<aws.scheduler.attempt-number>}",
            "{\"QueueUrl\":\"a\",\"QueueUrl\":\"b\"}",
            "{\"QueueUrl\":\"a\",\"MessageBody\":\"b\",\"MessageAttributes\":{\"a\":{},\"a\":{}}}"})
    void anInputThatIsNotJsonIsInvalid(String input) {
        assertReason(INVALID_JSON, SEND, input);
    }

    @ParameterizedTest
    @ValueSource(strings = {" ", "{}", "[1]", "\"a\"", "null", "true",
            "{\"queueUrl\":\"a\",\"messageBody\":\"b\"}"})
    void missingMembersAreListedInModelOrder(String input) {
        assertReason(BOTH_MISSING, SEND, input);
    }

    @Test
    void aNullMemberIsMissingAndAnEmptyOneIsNot() {
        assertReason("Request payload is missing the following field(s): QueueUrl.", SEND,
                "{\"QueueUrl\":null,\"MessageBody\":\"\"}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "sqs|receiveMessage|{\"QueueUrl\":\"a\"}",
            "sqs|listQueues|{}",
            "dynamodb|query|{\"TableName\":\"a\"}",
            "athena|batchGetNamedQuery|{\"NamedQueryIds\":[\"a\"]}",
            "ecr|batchGetImage|{\"RepositoryName\":\"a\",\"ImageIds\":[]}",
            "sfn|testState|{\"Definition\":\"{}\"}",
            "sfn|validateStateMachineDefinition|{\"Definition\":\"{}\"}",
            "cloudtrail|lookupEvents|{}"})
    void anActionThatOnlyReadsIsNotSupported(String service, String action, String input) {
        assertReason(action + " API is not supported.", service + ":" + action, input);
    }

    @ParameterizedTest
    @CsvSource({
            "sqs:addPermission, 'QueueUrl, Label, AwsAccountIds, Actions'",
            "ec2instanceconnect:sendSSHPublicKey, 'InstanceId, InstanceOSUser, SshPublicKey'",
            "iam:createServiceLinkedRole, AwsServiceName",
            "codeartifact:deletePackage, 'Domain, Repository, Format, PackageValue'",
            "sns:addPermission, 'TopicArn, Label, AwsAccountIds, ActionNames'",
            "s3:putObject, 'Bucket, Key, Body'",
            "s3:copyObject, 'Bucket, CopySource, Key'"})
    void aMissingMemberIsNamedAsTheSdkForJavaNamesIt(String action, String members) {
        assertReason("Request payload is missing the following field(s): " + members + ".", action, "{}");
    }

    @Test
    void aSynchronousExecutionIsNotSupportedOnceItsRequiredMembersAreThere() {
        String action = "sfn:startSyncExecution";
        assertReason("StartSyncExecution API is not supported.", action, "{\"StateMachineArn\":\"a\"}");
        assertReason("StartSyncExecution API is not supported.", action, "{\"StateMachineArn\":1}");
        assertReason("Request payload is missing the following field(s): StateMachineArn.", action, "{}");
        assertReason("The request json provided is invalid.", action, "{");
        assertReason("The api StartSyncExecution is not valid for the service aws-sdk:sfn.",
                "sfn:StartSyncExecution", "{\"StateMachineArn\":\"a\"}");
    }

    @Test
    void anActionOfSchedulerItselfIsNotSupportedOnceItsRequiredMembersAreThere() {
        String refusal = "aws-sdk:scheduler service is not supported.";
        assertReason(refusal, "scheduler:deleteSchedule", "{\"Name\":\"a\",\"X\":1}");
        assertReason(refusal, "scheduler:getSchedule", "{\"Name\":\"a\"}");
        assertReason(refusal, "scheduler:listSchedules", "{}");
        assertReason("Request payload is missing the following field(s): Name.", "scheduler:deleteSchedule", "{}");
        assertReason("The api nope is not valid for the service aws-sdk:scheduler.", "scheduler:nope", "{}");
    }

    @Test
    void aReadWithoutItsRequiredMembersIsMissingThem() {
        assertReason("Request payload is missing the following field(s): QueueUrl.", "sqs:receiveMessage", "{}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "sqs:sendMessage|{\"QueueUrl\":\"u\",\"MessageBody\":\"b\",\"Bogus\":null}|The field 'Bogus' is not supported by api 'sendMessage' for the service 'aws-sdk:sqs'",
            "sqs:sendMessage|{\"QueueUrl\":\"u\",\"MessageBody\":\"b\",\"messageGroupId\":\"g\"}|The field 'messageGroupId' is not supported by api 'sendMessage' for the service 'aws-sdk:sqs'",
            "dynamodb:putItem|{\"TableName\":\"t\",\"Item\":{\"a\":{\"X\":1}}}|The field 'X' is not supported by api 'putItem' for the service 'aws-sdk:dynamodb'",
            "dynamodb:putItem|{\"TableName\":\"t\",\"Item\":{\"a\":{\"Bs\":[null]}}}|byteBuffer must not be null.",
            "s3:putObject|{\"Bucket\":\"b\",\"Key\":\"k\",\"Body\":\"x\"}|The field 'Body' is not supported by api 'putObject' for the service 'aws-sdk:s3'",
            "lambda:tagResource|{\"Resource\":\"r\",\"Tags\":\"x\"}|The value for the field 'Tags' must be an OBJECT but was VALUE_STRING",
            "ecs:runTask|{\"TaskDefinition\":\"t\",\"Count\":\"5\"}|The value for the field 'Count' must be an INTEGER",
            "lambda:invoke|{\"FunctionName\":\"f\",\"InvocationType\":5}|The value for the field 'InvocationType' must be a STRING"})
    void anUnknownMemberOrAValueOfTheWrongTypeIsRefused(String action, String input, String reason) {
        assertReason(reason + ".", action, input);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"FunctionName\":\"f\"}", "{\"FunctionName\":\"f\",\"InvocationType\":null}",
            "{\"FunctionName\":\"f\",\"InvocationType\":\"event\"}",
            "{\"FunctionName\":\"f\",\"InvocationType\":\"RequestResponse\"}"})
    void lambdaInvokeMustBeAsynchronous(String input) {
        assertReason("Synchronous Lambda invocations are not yet supported. Please provide InvocationType parameter "
                + "with value Event to invoke Lambda asynchronously.", "lambda:invoke", input);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "sqs:sendMessage|{\"QueueUrl\":\"a\",\"MessageBody\":\"b\"} x",
            "sqs:sendMessage|{\"QueueUrl\":\"a\",\"MessageBody\":\"b\"} {\"a\":1,\"a\":2}",
            "lambda:invoke|{\"FunctionName\":\"f\",\"InvocationType\":\"Event\"}",
            "eventbridge:putEvents|{\"Entries\":[]}",
            "s3:headObject|{\"Bucket\":\"a\",\"Key\":\"b\"}",
            "ec2:allocateAddress|null",
            "ec2:allocateAddress|' '"})
    void aValidInputIsAccepted(String action, String input) {
        assertDoesNotThrow(() -> UniversalTargetInput.requireValid(new Target(PREFIX + action, null, input, null)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"sqs:sendMessage", "sqs:nope"})
    void parametersOfATemplatedTargetAreRefusedBeforeTheActionAndTheInput(String action) {
        Target target = new Target(PREFIX + action, null, null, null);
        target.setSqsParameters(new SqsParameters("g"));
        assertRefused("Parameters SqsParameters not supported for the target.", target);

        target.setArn("arn:aws:scheduler:::foo");
        assertRefused("scheduler is not a supported service for a target.", target);
    }

    private static void assertReason(String reason, String action, String input) {
        assertRefused("Invalid RequestJson provided. Reason " + reason, PREFIX + action, input);
    }

    private static void assertRefused(String message, String arn, String input) {
        assertRefused(message, new Target(arn, null, input, null));
    }

    private static void assertRefused(String message, Target target) {
        assertValidationException(message, () -> UniversalTargetInput.requireValid(target));
    }
}
