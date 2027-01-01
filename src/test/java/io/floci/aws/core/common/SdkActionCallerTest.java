package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.awscore.internal.AwsErrorCode;
import tools.jackson.databind.JsonNode;

import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SdkActionCallerTest {

    private static String sdkMessage(String service, String code, String message) {
        return new SdkActionCaller.ServiceException(service, code, message, 404, "r", "x").sdkMessage();
    }

    @Test
    void theErrorOfAService_isWordedAsTheSdkWordsIt() {
        assertEquals("No table (Service: DynamoDb, Status Code: 404, Request ID: r) (SDK Attempt Count: 1)",
                sdkMessage("dynamodb", "ResourceNotFoundException", "No table"));
        assertEquals("No stream (Service: Kinesis, Status Code: 404, Request ID: r, Extended Request ID: x) "
                + "(SDK Attempt Count: 1)", sdkMessage("kinesis", "ResourceNotFoundException", "No stream"));
        assertEquals("Service returned error code ResourceNotFound (Service: CloudWatch, Status Code: 404, "
                + "Request ID: r) (SDK Attempt Count: 1)", sdkMessage("cloudwatch", "ResourceNotFound", ""));
    }

    @ParameterizedTest
    @CsvSource({
            "kms, NotFoundException, Kms.NotFoundException", "ssm, ParameterNotFound, Ssm.ParameterNotFoundException",
            "sqs, QueueDoesNotExist, Sqs.QueueDoesNotExistException", "kms, ValidationException, Kms.KmsException",
            "dynamodb, ValidationException, DynamoDb.DynamoDbException",
            "iam, NoSuchEntity, Iam.NoSuchEntityException", "sns, NotFound, Sns.NotFoundException",
            "ec2, InvalidVpcID.NotFound, Ec2.Ec2Exception", "cloudformation, ValidationError, CloudFormation.CloudFormationException",
            "ssm, AccessDeniedException, Ssm.AccessDeniedException", "kms, AccessDeniedException, Kms.KmsException"
    })
    void anError_isNamedAsTheExceptionOfTheSdk(String service, String code, String expected) {
        assertEquals(expected,
                new SdkActionCaller.ServiceException(service, code, "m", 400, "r", null).exceptionName());
    }

    @Test
    void anErrorWithoutAnExtendedRequestId_doesNotNameOne() {
        assertEquals("m (Service: Kinesis, Status Code: 400, Request ID: r) (SDK Attempt Count: 1)",
                new SdkActionCaller.ServiceException("kinesis", "X", "m", 400, "r", null).sdkMessage());
    }

    @Test
    void anActionOfAProtocolWhoseResponsesAreRead_answers() {
        assertTrue(SdkActionCaller.answers("sqs", "listQueues"));
        assertFalse(SdkActionCaller.answers("sqs", "nope"));
        assertFalse(SdkActionCaller.answers("kinesis", "subscribeToShard"));
        assertTrue(SdkActionCaller.answers("iam", "getRole"));
        assertTrue(SdkActionCaller.answers("ec2", "describeVpcs"));
        assertTrue(SdkActionCaller.answers("lambda", "invoke"));
        assertFalse(SdkActionCaller.answers("lambda", "invokeWithResponseStream"));
        assertTrue(SdkActionCaller.answers("route53", "listHostedZones"));
        assertFalse(SdkActionCaller.answers("s3", "selectObjectContent"));
        assertFalse(SdkActionCaller.answers("eventbridgev2", "putEvents"));
    }

    @Test
    void theThrottlingCodes_areThoseOfTheSdk() {
        JsonNode codes = VendoredResources.read("aws/eventbridgev2-universal-targets.json", "universal target index",
                input -> JacksonConfig.jsonMapper().readTree(input)).path("throttlingCodes");

        assertEquals(AwsErrorCode.THROTTLING_ERROR_CODES,
                codes.valueStream().map(JsonNode::stringValue).collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @CsvSource({"TooManyRequestsException, 429, true", "Anything, 429, true", "ThrottlingException, 400, true",
            "RequestLimitExceeded, 503, true", "ServiceUnavailable, 503, false", "LimitExceededException, 400, false"})
    void aThrottledCall_isToldByItsStatusOrItsCode(String code, int status, boolean throttled) {
        assertEquals(throttled, new SdkActionCaller.ServiceException("ec2", code, "", status, "r", "x").isThrottling());
    }

    @Test
    void anActionOfAServiceWithAModel_isSupported() {
        assertTrue(SdkActionCaller.supports("sqs", "sendMessage"));
        assertFalse(SdkActionCaller.supports("sqs", "nope"));
        assertFalse(SdkActionCaller.supports("appflow", "startFlow"));
    }
}
