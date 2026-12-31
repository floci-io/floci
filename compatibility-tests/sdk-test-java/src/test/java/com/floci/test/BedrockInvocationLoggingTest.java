package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.AccessDeniedException;
import software.amazon.awssdk.services.bedrock.model.GetModelInvocationLoggingConfigurationRequest;
import software.amazon.awssdk.services.bedrock.model.LoggingConfig;
import software.amazon.awssdk.services.bedrock.model.ValidationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

@DisplayName("Bedrock model invocation logging configuration")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BedrockInvocationLoggingTest {

    /** The account the client signs as, so same-account and cross-account roles do not depend on the server's default. */
    private static final String ACCOUNT = "210987654321";
    private static final String OTHER_ACCOUNT = "123456789012";

    private static final LoggingConfig CONFIG = LoggingConfig.builder()
            .cloudWatchConfig(c -> c.logGroupName("/aws/bedrock/sdk-compat")
                    .roleArn("arn:aws:iam::" + ACCOUNT + ":role/sdk-compat-bedrock-logging")
                    .largeDataDeliveryS3Config(s -> s.bucketName("sdk-compat-large").keyPrefix("large/")))
            .s3Config(s -> s.bucketName("sdk-compat-logs").keyPrefix("logs/"))
            .textDataDeliveryEnabled(true)
            .imageDataDeliveryEnabled(false)
            .embeddingDataDeliveryEnabled(true)
            .videoDataDeliveryEnabled(false)
            .audioDataDeliveryEnabled(false)
            .build();

    private static BedrockClient bedrock;

    @BeforeAll
    static void setup() {
        bedrock = TestFixtures.bedrockClient(ACCOUNT);
        bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
    }

    @AfterAll
    static void cleanup() {
        if (bedrock != null) {
            try {
                bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
            } finally {
                bedrock.close();
            }
        }
    }

    private static LoggingConfig read() {
        return bedrock.getModelInvocationLoggingConfiguration(
                GetModelInvocationLoggingConfigurationRequest.builder().build()).loggingConfig();
    }

    @Test
    @Order(1)
    void getWithNothingStoredHasNoLoggingConfig() {
        assertThat(read()).isNull();
    }

    @Test
    @Order(2)
    void putThenGetReturnsEveryMember() {
        bedrock.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(CONFIG));

        assertThat(read()).isEqualTo(CONFIG);
    }

    @Test
    @Order(3)
    void invalidRoleArnIsRejectedAndKeepsTheStoredConfiguration() {
        ValidationException e = catchThrowableOfType(
                () -> bedrock.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                        .cloudWatchConfig(w -> w.logGroupName("g").roleArn("not-a-role-arn")))),
                ValidationException.class);

        assertThat(e).isNotNull();
        assertThat(e.awsErrorDetails().errorCode()).isEqualTo("ValidationException");
        assertThat(e.awsErrorDetails().errorMessage()).isEqualTo("The provided role ARN is invalid.");

        assertThat(read()).isEqualTo(CONFIG);
    }

    @Test
    @Order(4)
    void configurationWithoutDestinationIsRejected() {
        ValidationException e = catchThrowableOfType(
                () -> bedrock.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                        .textDataDeliveryEnabled(true))),
                ValidationException.class);

        assertThat(e).isNotNull();
        assertThat(e.awsErrorDetails().errorCode()).isEqualTo("ValidationException");
        assertThat(e.awsErrorDetails().errorMessage()).isEqualTo("At least one logging config must be specified.");
        assertThat(read()).isEqualTo(CONFIG);
    }

    @Test
    @Order(5)
    void roleArnOfAnotherAccountIsAccessDenied() {
        AccessDeniedException e = catchThrowableOfType(
                () -> bedrock.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                        .cloudWatchConfig(w -> w.logGroupName("g")
                                .roleArn(TestFixtures.globalArn("iam", OTHER_ACCOUNT, "role/sdk-compat"))))),
                AccessDeniedException.class);

        assertThat(e).isNotNull();
        assertThat(e.statusCode()).isEqualTo(403);
        assertThat(e.awsErrorDetails().errorCode()).isEqualTo("AccessDeniedException");
        assertThat(e.awsErrorDetails().errorMessage()).isEqualTo("Cross-account pass role is not allowed.");
        assertThat(read()).isEqualTo(CONFIG);
    }

    @Test
    @Order(6)
    void flagsLeftOutReadBackAsTrueExceptAudio() {
        bedrock.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                .s3Config(s -> s.bucketName("sdk-compat-logs"))));

        assertThat(read()).isEqualTo(LoggingConfig.builder()
                .s3Config(s -> s.bucketName("sdk-compat-logs"))
                .textDataDeliveryEnabled(true)
                .imageDataDeliveryEnabled(true)
                .embeddingDataDeliveryEnabled(true)
                .videoDataDeliveryEnabled(true)
                .build());
    }

    @Test
    @Order(7)
    void deleteRemovesTheConfigurationAndIsIdempotent() {
        bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
        assertThat(read()).isNull();

        bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
        assertThat(read()).isNull();
    }
}
