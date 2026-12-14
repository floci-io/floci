package io.floci.aws.services.bedrock;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BedrockInvocationLoggingServiceTest {

    private static final String REGION = "us-east-1";
    private static final String OTHER_REGION = "eu-west-1";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/bedrock-logging";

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
        return assertThrows(AwsException.class, () -> service.putConfiguration(mapper.readTree(json), REGION));
    }

    @Test
    void getBeforeAnyPutIsEmpty() {
        assertTrue(service.getConfiguration(REGION).isEmpty());
    }

    @Test
    void putStoresEveryMemberAsSent() {
        ObjectNode request = fullRequest();
        service.putConfiguration(request, REGION);

        assertEquals(request.get("loggingConfig"), service.getConfiguration(REGION).orElseThrow());
    }

    @Test
    void putReplacesTheWholeConfiguration() {
        service.putConfiguration(fullRequest(), REGION);
        service.putConfiguration(mapper.readTree("""
                {"loggingConfig":{"s3Config":{"bucketName":"second"}}}
                """), REGION);

        assertEquals(mapper.readTree("{\"s3Config\":{\"bucketName\":\"second\"}}"),
                service.getConfiguration(REGION).orElseThrow());
    }

    @Test
    void configurationIsScopedToTheRegion() {
        service.putConfiguration(fullRequest(), REGION);

        assertTrue(service.getConfiguration(OTHER_REGION).isEmpty());
        service.deleteConfiguration(OTHER_REGION);
        assertTrue(service.getConfiguration(REGION).isPresent());
    }

    @Test
    void deleteRemovesTheConfigurationAndIsIdempotent() {
        service.putConfiguration(fullRequest(), REGION);
        service.deleteConfiguration(REGION);
        assertTrue(service.getConfiguration(REGION).isEmpty());

        service.deleteConfiguration(REGION);
        assertTrue(service.getConfiguration(REGION).isEmpty());
    }

    @Test
    void mutatingTheRequestOrTheReadCannotChangeTheStoredConfiguration() {
        ObjectNode request = fullRequest();
        service.putConfiguration(request, REGION);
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

        assertTrue(e.getMessage().contains("'loggingConfig.cloudWatchConfig.roleArn' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern"), e.getMessage());
    }

    @Test
    void roleArnOfAnotherPartitionIsAccepted() {
        service.putConfiguration(mapper.readTree("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g",
                  "roleArn":"arn:aws-us-gov:iam::000000000000:role/r"}}}
                """), REGION);

        assertTrue(service.getConfiguration(REGION).isPresent());
    }

    @Test
    void logGroupNameLongerThan512IsRejected() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"%s","roleArn":"%s"}}}
                """.formatted("g".repeat(513), ROLE_ARN));

        assertTrue(e.getMessage().contains("'loggingConfig.cloudWatchConfig.logGroupName' failed to satisfy "
                + "constraint: Member must have length less than or equal to 512"), e.getMessage());
    }

    @Test
    void bucketNameOutsideThreeTo63IsRejectedInBothS3Configs() {
        AwsException e = rejected("""
                {"loggingConfig":{"cloudWatchConfig":{"logGroupName":"g","roleArn":"%s",
                  "largeDataDeliveryS3Config":{"bucketName":"ab"}},
                  "s3Config":{"bucketName":"%s"}}}
                """.formatted(ROLE_ARN, "b".repeat(64)));

        assertTrue(e.getMessage().startsWith("2 validation errors detected: "), e.getMessage());
        assertTrue(e.getMessage().contains("'loggingConfig.cloudWatchConfig.largeDataDeliveryS3Config.bucketName' "
                + "failed to satisfy constraint: Member must have length greater than or equal to 3"), e.getMessage());
        assertTrue(e.getMessage().contains("'loggingConfig.s3Config.bucketName' failed to satisfy constraint: "
                + "Member must have length less than or equal to 63"), e.getMessage());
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

        assertTrue(e.getMessage().contains("'loggingConfig.s3Config.keyPrefix' failed to satisfy constraint: "
                + "Member must have length less than or equal to 1024"), e.getMessage());
    }

    @Test
    void wrongJsonTypesAreRejected() {
        assertEquals(400, rejected("{\"loggingConfig\":\"text\"}").getHttpStatus());
        assertEquals(400, rejected("{\"loggingConfig\":{\"textDataDeliveryEnabled\":\"yes\"}}").getHttpStatus());
        assertEquals(400, rejected("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":123}}}").getHttpStatus());
        assertEquals(400, rejected("{\"loggingConfig\":{\"cloudWatchConfig\":[]}}").getHttpStatus());
    }

    @Test
    void rejectedPutLeavesTheStoredConfigurationUntouched() {
        service.putConfiguration(fullRequest(), REGION);
        rejected("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"ab\"}}}");

        assertEquals(fullRequest().get("loggingConfig"), service.getConfiguration(REGION).orElseThrow());
    }
}
