package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.GetModelInvocationLoggingConfigurationRequest;
import software.amazon.awssdk.services.bedrock.model.LoggingConfig;
import software.amazon.awssdk.services.bedrock.model.ValidationException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Bedrock model invocation logging configuration")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BedrockInvocationLoggingTest {

    private static final LoggingConfig CONFIG = LoggingConfig.builder()
            .cloudWatchConfig(c -> c.logGroupName("/aws/bedrock/sdk-compat")
                    .roleArn("arn:aws:iam::000000000000:role/sdk-compat-bedrock-logging")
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
        bedrock = TestFixtures.bedrockClient();
        bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
    }

    @AfterAll
    static void cleanup() {
        if (bedrock != null) {
            bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
            bedrock.close();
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
        assertThatThrownBy(() -> bedrock.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                .cloudWatchConfig(w -> w.logGroupName("g").roleArn("not-a-role-arn")))))
                .isInstanceOf(ValidationException.class)
                .hasMessageStartingWith("The provided role ARN is invalid.");

        assertThat(read()).isEqualTo(CONFIG);
    }

    @Test
    @Order(4)
    void configurationWithoutDestinationIsRejected() {
        assertThatThrownBy(() -> bedrock.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                .textDataDeliveryEnabled(true))))
                .isInstanceOf(ValidationException.class)
                .hasMessageStartingWith("At least one logging config must be specified.");

        assertThat(read()).isEqualTo(CONFIG);
    }

    @Test
    @Order(5)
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
    @Order(6)
    void deleteRemovesTheConfigurationAndIsIdempotent() {
        bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
        assertThat(read()).isNull();

        bedrock.deleteModelInvocationLoggingConfiguration(r -> { });
        assertThat(read()).isNull();
    }
}
