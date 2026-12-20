package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockInvocationLoggingServiceTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/bedrock-logging";
    private static final String CROSS_ACCOUNT_PASS_ROLE = "Cross-account pass role is not allowed.";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private BedrockInvocationLoggingService service;

    @BeforeEach
    void setUp() {
        service = new BedrockInvocationLoggingService(new InMemoryStorage<>());
    }

    private ObjectNode fullRequest() {
        return (ObjectNode) mapper.readTree("""
                {"loggingConfig":{
                  "cloudWatchConfig":{"logGroupName":"/aws/bedrock/invocations","roleArn":"%s",
                    "largeDataDeliveryS3Config":{"bucketName":"large-data","keyPrefix":"large/"}},
                  "s3Config":{"bucketName":"invocation-logs","keyPrefix":"logs/"},
                  "textDataDeliveryEnabled":true,"imageDataDeliveryEnabled":false,
                  "embeddingDataDeliveryEnabled":true,"videoDataDeliveryEnabled":false,
                  "audioDataDeliveryEnabled":true}}
                """.formatted(ROLE_ARN));
    }

    private AwsException rejected(String json) {
        return assertThrows(AwsException.class, () -> service.putConfiguration(mapper.readTree(json), REGION, ACCOUNT));
    }

    @Test
    void getBeforeAnyPutIsEmpty() {
        assertTrue(service.getConfiguration(REGION).isEmpty());
    }

    @Test
    void putStoresEveryMemberAsSent() {
        ObjectNode request = fullRequest();
        service.putConfiguration(request, REGION, ACCOUNT);

        assertEquals(request.get("loggingConfig"), service.getConfiguration(REGION).orElseThrow());
    }

    @Test
    void putReplacesTheWholeConfiguration() {
        service.putConfiguration(fullRequest(), REGION, ACCOUNT);
        service.putConfiguration(mapper.readTree("""
                {"loggingConfig":{"s3Config":{"bucketName":"second"}}}
                """), REGION, ACCOUNT);

        assertEquals(mapper.readTree("""
                {"s3Config":{"bucketName":"second"},"textDataDeliveryEnabled":true,
                 "imageDataDeliveryEnabled":true,"embeddingDataDeliveryEnabled":true,"videoDataDeliveryEnabled":true}
                """), service.getConfiguration(REGION).orElseThrow());
    }

    /** Measured on AWS: four flags default to true and audio stays absent; a flag sent keeps its value. */
    @Test
    void flagsLeftOutAreStoredAsTrueExceptAudio() {
        service.putConfiguration(mapper.readTree("""
                {"loggingConfig":{"s3Config":{"bucketName":"bucket"},"imageDataDeliveryEnabled":false}}
                """), REGION, ACCOUNT);

        ObjectNode stored = service.getConfiguration(REGION).orElseThrow();
        assertEquals(mapper.readTree("""
                {"s3Config":{"bucketName":"bucket"},"imageDataDeliveryEnabled":false,"textDataDeliveryEnabled":true,
                 "embeddingDataDeliveryEnabled":true,"videoDataDeliveryEnabled":true}
                """), stored);
        assertFalse(stored.has("audioDataDeliveryEnabled"));
    }

    @Test
    void configurationIsScopedToTheRegion() {
        service.putConfiguration(fullRequest(), REGION, ACCOUNT);

        assertTrue(service.getConfiguration(OTHER_REGION).isEmpty());
        service.deleteConfiguration(OTHER_REGION);
        assertTrue(service.getConfiguration(REGION).isPresent());
    }

    @Test
    void deleteRemovesTheConfigurationAndIsIdempotent() {
        service.putConfiguration(fullRequest(), REGION, ACCOUNT);
        service.deleteConfiguration(REGION);
        assertTrue(service.getConfiguration(REGION).isEmpty());

        service.deleteConfiguration(REGION);
        assertTrue(service.getConfiguration(REGION).isEmpty());
    }

    @Test
    void mutatingTheRequestOrTheReadCannotChangeTheStoredConfiguration() {
        ObjectNode request = fullRequest();
        service.putConfiguration(request, REGION, ACCOUNT);
        ((ObjectNode) request.get("loggingConfig")).put("textDataDeliveryEnabled", false);
        ((ObjectNode) service.getConfiguration(REGION).orElseThrow()).put("imageDataDeliveryEnabled", true);

        assertEquals(fullRequest().get("loggingConfig"), service.getConfiguration(REGION).orElseThrow());
    }

    @Test
    void missingLoggingConfigIsRejected() {
        AwsException e = rejected("{}");

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("1 validation error detected: Value null at 'loggingConfig' failed to satisfy constraint: "
                + "Member must not be null", e.getMessage());
    }

    @Test
    void cloudWatchConfigRequiresLogGroupNameAndRoleArn() {
        AwsException e = rejected("{\"loggingConfig\":{\"cloudWatchConfig\":{}}}");

        assertEquals("2 validation errors detected: "
                + "Value null at 'loggingConfig.cloudWatchConfig.logGroupName' failed to satisfy constraint: "
                + "Member must not be null; "
                + "Value null at 'loggingConfig.cloudWatchConfig.roleArn' failed to satisfy constraint: "
                + "Member must not be null", e.getMessage());
    }

    @Test
    void roleArnMustMatchTheModelPattern() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"arn:aws:iam::000000000000:user/u"}}}
                """);

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("The provided role ARN is invalid.", e.getMessage());
    }

    @Test
    void roleArnOfAnotherPartitionIsAccepted() {
        service.putConfiguration(mapper.readTree("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g",
                  "roleArn":"arn:aws-us-gov:iam::000000000000:role/r"}}}
                """), REGION, ACCOUNT);

        assertTrue(service.getConfiguration(REGION).isPresent());
    }

    /** Measured on AWS: a role ARN without an account or in another account, in any partition. */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:iam:::role/x", "arn:aws-cn:iam:::role/x", "arn:aws:iam::123456789012:role/x"})
    void roleArnOutsideTheCallersAccountIsAccessDenied(String roleArn) {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"%s"}}}
                """.formatted(roleArn));

        assertEquals("AccessDeniedException", e.getErrorCode());
        assertEquals(403, e.getHttpStatus());
        assertEquals(CROSS_ACCOUNT_PASS_ROLE, e.getMessage());
    }

    @Test
    void roleArnInTheCallersAccountIsAccepted() {
        service.putConfiguration(mapper.readTree("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"arn:aws:iam::123456789012:role/x"}}}
                """), REGION, "123456789012");

        assertTrue(service.getConfiguration(REGION).isPresent());
    }

    /** Measured on AWS: the 403 wins over a too-short bucket name and an empty log group name. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"loggingConfig\":{\"cloudWatchConfig\":{\"logGroupName\":\"g\",\"roleArn\":\"arn:aws:iam:::role/x\"},"
                    + "\"s3Config\":{\"bucketName\":\"ab\"}}}",
            "{\"loggingConfig\":{\"cloudWatchConfig\":{\"logGroupName\":\"\",\"roleArn\":\"arn:aws:iam:::role/x\"}}}"})
    void crossAccountRoleIsReportedBeforeConstraintViolations(String json) {
        AwsException e = rejected(json);

        assertEquals("AccessDeniedException", e.getErrorCode());
        assertEquals(CROSS_ACCOUNT_PASS_ROLE, e.getMessage());
    }

    @Test
    void wrongJsonTypeIsReportedBeforeTheCrossAccountRole() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"arn:aws:iam:::role/x"},
                  "textDataDeliveryEnabled":1}}
                """);

        assertEquals("SerializationException", e.getErrorCode());
    }

    @Test
    void logGroupNameLongerThan512IsRejected() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"%s","roleArn":"%s"}}}
                """.formatted("g".repeat(513), ROLE_ARN));

        assertEquals("1 validation error detected: Value at 'loggingConfig.cloudWatchConfig.logGroupName' "
                + "failed to satisfy constraint: Member must have length less than or equal to 512", e.getMessage());
    }

    @Test
    void bucketNameOutsideThreeTo63IsRejectedInBothS3Configs() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"%s",
                  "largeDataDeliveryS3Config":{"bucketName":"ab"}},
                  "s3Config":{"bucketName":"%s"}}}
                """.formatted(ROLE_ARN, "b".repeat(64)));

        assertEquals("2 validation errors detected: "
                + "Value at 'loggingConfig.cloudWatchConfig.largeDataDeliveryS3Config.bucketName' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 3; "
                + "Value at 'loggingConfig.s3Config.bucketName' failed to satisfy constraint: "
                + "Member must have length less than or equal to 63", e.getMessage());
    }

    /** Measured on AWS, word for word. */
    @Test
    void bucketNameShorterThanThreeNamesTheMemberWithoutItsValue() {
        AwsException e = rejected("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"ab\"}}}");

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals("1 validation error detected: Value at 'loggingConfig.s3Config.bucketName' failed to satisfy "
                + "constraint: Member must have length greater than or equal to 3", e.getMessage());
    }

    @Test
    void s3ConfigRequiresBucketName() {
        AwsException e = rejected("{\"loggingConfig\":{\"s3Config\":{\"keyPrefix\":\"p\"}}}");

        assertEquals("1 validation error detected: Value null at 'loggingConfig.s3Config.bucketName' "
                + "failed to satisfy constraint: Member must not be null", e.getMessage());
    }

    @Test
    void keyPrefixLongerThan1024IsRejected() {
        AwsException e = rejected("""
                {"loggingConfig":{"s3Config":{"bucketName":"bucket","keyPrefix":"%s"}}}
                """.formatted("p".repeat(1025)));

        assertEquals("1 validation error detected: Value at 'loggingConfig.s3Config.keyPrefix' failed to satisfy "
                + "constraint: Member must have length less than or equal to 1024", e.getMessage());
    }

    /** Measured on AWS: a configuration naming neither destination, whatever flags it holds. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"loggingConfig\":{}}",
            "{\"loggingConfig\":{\"textDataDeliveryEnabled\":true,\"audioDataDeliveryEnabled\":false}}"})
    void configurationWithoutDestinationIsRejected(String json) {
        AwsException e = rejected(json);

        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("At least one logging config must be specified.", e.getMessage());
    }

    /** The number and string cases are measured on AWS: a string that names no boolean is refused. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"b\"},\"textDataDeliveryEnabled\":1}}"
                    + "|NUMBER_VALUE cannot be converted to Boolean",
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"bucket\"},\"textDataDeliveryEnabled\":\"abc\"}}"
                    + "|Unexpected token received from parser",
            "{\"loggingConfig\":{\"textDataDeliveryEnabled\":\"abc\"}}|Unexpected token received from parser",
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"bucket\"},\"audioDataDeliveryEnabled\":\"abc\"}}"
                    + "|Unexpected token received from parser",
            "{\"loggingConfig\":{\"cloudWatchConfig\":{\"logGroupName\":123,\"roleArn\":\"x\"}}}"
                    + "|NUMBER_VALUE cannot be converted to String",
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":true}}}|TRUE_VALUE cannot be converted to String",
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"bucket\",\"keyPrefix\":{\"a\":1}}}}"
                    + "|Start of structure or map found where not expected",
            "{\"loggingConfig\":\"text\"}|Unexpected token received from parser",
            "{\"loggingConfig\":{\"s3Config\":\"bucket\"}}|Unexpected token received from parser"
    })
    void wrongJsonTypeIsASerializationException(String json, String message) {
        AwsException e = rejected(json);

        assertEquals("SerializationException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals(message, e.getMessage());
    }

    /** Measured on AWS for a flag: an array is refused with no message. */
    @ParameterizedTest
    @ValueSource(strings = {
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"bucket\"},\"textDataDeliveryEnabled\":[true]}}",
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":[\"bucket\"]}}}",
            "{\"loggingConfig\":{\"cloudWatchConfig\":[]}}"})
    void arrayWhereAMemberBelongsIsASerializationExceptionWithoutMessage(String json) {
        AwsException e = rejected(json);

        assertEquals("SerializationException", e.getErrorCode());
        assertNull(e.getMessage());
    }

    /** Measured on AWS for "yes", "no" and "false"; the rest is the set JsonBooleanCoercion reads. */
    @ParameterizedTest
    @CsvSource({"yes,true", "no,false", "false,false", "TRUE,true", "t,true", "0,false"})
    void flagGivenAsAStringIsStoredAsTheBooleanItNames(String flag, boolean expected) {
        ObjectNode request = (ObjectNode) mapper.readTree("""
                {"loggingConfig":{"s3Config":{"bucketName":"bucket"},"textDataDeliveryEnabled":"%s",
                  "audioDataDeliveryEnabled":"%s"}}
                """.formatted(flag, flag));
        ObjectNode sent = request.deepCopy();
        service.putConfiguration(request, REGION, ACCOUNT);

        ObjectNode stored = service.getConfiguration(REGION).orElseThrow();
        assertTrue(stored.get("textDataDeliveryEnabled").isBoolean());
        assertEquals(expected, stored.get("textDataDeliveryEnabled").booleanValue());
        assertTrue(stored.get("audioDataDeliveryEnabled").isBoolean());
        assertEquals(expected, stored.get("audioDataDeliveryEnabled").booleanValue());
        assertTrue(stored.get("imageDataDeliveryEnabled").booleanValue());
        assertEquals(sent, request);
    }

    @Test
    void flagStringNamingNoBooleanIsReportedBeforeTheCrossAccountRole() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"arn:aws:iam:::role/x"},
                  "textDataDeliveryEnabled":"abc"}}
                """);

        assertEquals("SerializationException", e.getErrorCode());
        assertEquals("Unexpected token received from parser", e.getMessage());
    }

    @Test
    void flagStringNamingABooleanStillGoesThroughTheLaterChecks() {
        AwsException crossAccount = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"arn:aws:iam:::role/x"},
                  "textDataDeliveryEnabled":"yes"}}
                """);
        AwsException noDestination = rejected("{\"loggingConfig\":{\"textDataDeliveryEnabled\":\"no\"}}");

        assertEquals("AccessDeniedException", crossAccount.getErrorCode());
        assertEquals("At least one logging config must be specified.", noDestination.getMessage());
    }

    @Test
    void wrongJsonTypeIsReportedBeforeConstraintViolations() {
        AwsException e = rejected("""
                {"loggingConfig":{"s3Config":{"bucketName":"ab"},"textDataDeliveryEnabled":1}}
                """);

        assertEquals("SerializationException", e.getErrorCode());
    }

    @Test
    void constraintViolationsAreReportedBeforeTheRoleArn() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"","roleArn":"not-a-role"}}}
                """);

        assertEquals("1 validation error detected: Value at 'loggingConfig.cloudWatchConfig.logGroupName' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 1", e.getMessage());
    }

    @Test
    void rejectedPutLeavesTheStoredConfigurationUntouched() {
        service.putConfiguration(fullRequest(), REGION, ACCOUNT);
        rejected("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"ab\"}}}");

        assertEquals(fullRequest().get("loggingConfig"), service.getConfiguration(REGION).orElseThrow());
    }
}
