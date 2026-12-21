package io.floci.aws.services.bedrock;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.AccessDeniedException;
import software.amazon.awssdk.services.bedrock.model.BedrockException;
import software.amazon.awssdk.services.bedrock.model.GetModelInvocationLoggingConfigurationRequest;
import software.amazon.awssdk.services.bedrock.model.LoggingConfig;
import software.amazon.awssdk.services.bedrock.model.ValidationException;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class BedrockInvocationLoggingIntegrationTest {

    private static final String ACCOUNT = "941000000201";
    private static final String OTHER_ACCOUNT = "941000000202";
    private static final String ROLE_ARN = "arn:aws:iam::" + ACCOUNT + ":role/bedrock-logging";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20260101/us-east-1/bedrock/aws4_request, SignedHeaders=host, Signature=x";

    private static BedrockClient client(String account, Region region) {
        return AwsTestClients.create(BedrockClient.builder(), account, region);
    }

    private static LoggingConfig fullConfig() {
        return LoggingConfig.builder()
                .cloudWatchConfig(c -> c.logGroupName("/aws/bedrock/invocations").roleArn(ROLE_ARN)
                        .largeDataDeliveryS3Config(s -> s.bucketName("large-data").keyPrefix("large/")))
                .s3Config(s -> s.bucketName("invocation-logs").keyPrefix("logs/"))
                .textDataDeliveryEnabled(true)
                .imageDataDeliveryEnabled(false)
                .embeddingDataDeliveryEnabled(true)
                .videoDataDeliveryEnabled(false)
                .audioDataDeliveryEnabled(true)
                .build();
    }

    private static LoggingConfig read(BedrockClient client) {
        return client.getModelInvocationLoggingConfiguration(
                GetModelInvocationLoggingConfigurationRequest.builder().build()).loggingConfig();
    }

    @Test
    void putGetAndDeleteRoundTripEveryMember() {
        try (BedrockClient client = client(ACCOUNT, Region.US_EAST_1)) {
            client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(fullConfig()));
            try {
                assertEquals(fullConfig(), read(client));
            } finally {
                client.deleteModelInvocationLoggingConfiguration(r -> { });
            }
            assertNull(read(client));
        }
    }

    /** AWS documents no response body for Put and Delete. */
    @Test
    void putAndDeleteAnswer200WithAnEmptyBody() {
        try {
            given().header("Authorization", AUTHORIZATION)
                    .contentType("application/json")
                    .body("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"invocation-logs\"}}}")
                    .when().put("/logging/modelinvocations")
                    .then().statusCode(200).body(emptyString());
        } finally {
            given().header("Authorization", AUTHORIZATION)
                    .when().delete("/logging/modelinvocations")
                    .then().statusCode(200).body(emptyString());
        }
    }

    @Test
    void getWithNothingStoredAnswers200WithoutLoggingConfig() {
        given().header("Authorization", AUTHORIZATION.replace(ACCOUNT, OTHER_ACCOUNT))
                .when().get("/logging/modelinvocations")
                .then().statusCode(200).body("isEmpty()", equalTo(true));
    }

    @Test
    void deleteWithNothingStoredSucceeds() {
        try (BedrockClient client = client(OTHER_ACCOUNT, Region.AP_SOUTHEAST_2)) {
            client.deleteModelInvocationLoggingConfiguration(r -> { });
            client.deleteModelInvocationLoggingConfiguration(r -> { });
            assertNull(read(client));
        }
    }

    @Test
    void configurationIsScopedToTheAccountAndRegion() {
        try (BedrockClient client = client(ACCOUNT, Region.EU_WEST_1);
             BedrockClient otherRegion = client(ACCOUNT, Region.EU_CENTRAL_1);
             BedrockClient otherAccount = client(OTHER_ACCOUNT, Region.EU_WEST_1)) {
            client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(fullConfig()));
            try {
                assertNull(read(otherRegion));
                assertNull(read(otherAccount));
                otherAccount.deleteModelInvocationLoggingConfiguration(r -> { });
                assertEquals(fullConfig(), read(client));
            } finally {
                client.deleteModelInvocationLoggingConfiguration(r -> { });
            }
        }
    }

    @Test
    void invalidConfigurationIsRejectedWithoutReplacingTheStoredOne() {
        try (BedrockClient client = client(ACCOUNT, Region.US_WEST_2)) {
            client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(fullConfig()));
            try {
                BedrockException e = assertThrows(BedrockException.class,
                        () -> client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                                .cloudWatchConfig(w -> w.logGroupName("g").roleArn("not-a-role"))
                                .s3Config(s -> s.bucketName("ab")))));
                assertEquals(400, e.statusCode());
                assertEquals("ValidationException", e.awsErrorDetails().errorCode());
                assertEquals("1 validation error detected: Value at 'loggingConfig.s3Config.bucketName' failed to "
                        + "satisfy constraint: Member must have length greater than or equal to 3",
                        e.awsErrorDetails().errorMessage());
                assertEquals(fullConfig(), read(client));
            } finally {
                client.deleteModelInvocationLoggingConfiguration(r -> { });
            }
        }
    }

    @Test
    void flagsLeftOutReadBackAsTrueExceptAudio() {
        try (BedrockClient client = client(ACCOUNT, Region.AP_NORTHEAST_1)) {
            client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                    .s3Config(s -> s.bucketName("invocation-logs")).videoDataDeliveryEnabled(false)));
            try {
                assertEquals(LoggingConfig.builder().s3Config(s -> s.bucketName("invocation-logs"))
                        .textDataDeliveryEnabled(true).imageDataDeliveryEnabled(true)
                        .embeddingDataDeliveryEnabled(true).videoDataDeliveryEnabled(false).build(), read(client));
            } finally {
                client.deleteModelInvocationLoggingConfiguration(r -> { });
            }
        }
    }

    @Test
    void invalidRoleArnIsRejectedWithAwsMessage() {
        try (BedrockClient client = client(ACCOUNT, Region.US_EAST_2)) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                            .cloudWatchConfig(w -> w.logGroupName("g").roleArn("not-a-role")))));
            assertEquals("The provided role ARN is invalid.", e.awsErrorDetails().errorMessage());
            assertNull(read(client));
        }
    }

    /** Measured on AWS: checked before the too-short bucket name the same request carries. */
    @Test
    void roleArnOfAnotherAccountIsAccessDenied() {
        try (BedrockClient client = client(OTHER_ACCOUNT, Region.CA_CENTRAL_1)) {
            AccessDeniedException e = assertThrows(AccessDeniedException.class,
                    () -> client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                            .cloudWatchConfig(w -> w.logGroupName("g").roleArn(ROLE_ARN))
                            .s3Config(s -> s.bucketName("ab")))));
            assertEquals(403, e.statusCode());
            assertEquals("AccessDeniedException", e.awsErrorDetails().errorCode());
            assertEquals("Cross-account pass role is not allowed.", e.awsErrorDetails().errorMessage());
            assertNull(read(client));
        }
    }

    @Test
    void configurationWithoutDestinationIsRejected() {
        try (BedrockClient client = client(ACCOUNT, Region.US_EAST_2)) {
            ValidationException e = assertThrows(ValidationException.class,
                    () -> client.putModelInvocationLoggingConfiguration(r -> r.loggingConfig(c -> c
                            .textDataDeliveryEnabled(true))));
            assertEquals("At least one logging config must be specified.", e.awsErrorDetails().errorMessage());
        }
    }

    /** Measured on AWS: a flag sent as "yes" reads back as true, "no" and "false" as false. */
    @Test
    void flagGivenAsAStringReadsBackAsTheBooleanItNames() {
        String authorization = AUTHORIZATION.replace("us-east-1", "sa-east-1");
        try (BedrockClient client = client(ACCOUNT, Region.SA_EAST_1)) {
            given().header("Authorization", authorization)
                    .contentType("application/json")
                    .body("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"invocation-logs\"},"
                            + "\"textDataDeliveryEnabled\":\"yes\",\"imageDataDeliveryEnabled\":\"no\","
                            + "\"audioDataDeliveryEnabled\":\"false\"}}")
                    .when().put("/logging/modelinvocations")
                    .then().statusCode(200);
            try {
                given().header("Authorization", authorization)
                        .when().get("/logging/modelinvocations")
                        .then().statusCode(200)
                        .body("loggingConfig.textDataDeliveryEnabled", equalTo(true))
                        .body("loggingConfig.imageDataDeliveryEnabled", equalTo(false))
                        .body("loggingConfig.audioDataDeliveryEnabled", equalTo(false));
                assertEquals(LoggingConfig.builder().s3Config(s -> s.bucketName("invocation-logs"))
                        .textDataDeliveryEnabled(true).imageDataDeliveryEnabled(false)
                        .embeddingDataDeliveryEnabled(true).videoDataDeliveryEnabled(true)
                        .audioDataDeliveryEnabled(false).build(), read(client));
            } finally {
                client.deleteModelInvocationLoggingConfiguration(r -> { });
            }
        }
    }

    /** Measured on AWS: a string that names no boolean is refused. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"bucket\"},\"textDataDeliveryEnabled\":1}}"
                    + "|NUMBER_VALUE cannot be converted to Boolean",
            "{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"bucket\"},\"textDataDeliveryEnabled\":\"abc\"}}"
                    + "|Unexpected token received from parser",
            "{\"loggingConfig\":{\"cloudWatchConfig\":{\"logGroupName\":123,\"roleArn\":\"%s\"}}}"
                    + "|NUMBER_VALUE cannot be converted to String"
    })
    void wrongJsonTypeIsASerializationException(String body, String message) {
        given().header("Authorization", AUTHORIZATION)
                .contentType("application/json").body(body.formatted(ROLE_ARN))
                .when().put("/logging/modelinvocations")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo(message));
    }

    @Test
    void arrayWhereAFlagBelongsIsASerializationExceptionWithoutMessage() {
        given().header("Authorization", AUTHORIZATION)
                .contentType("application/json")
                .body("{\"loggingConfig\":{\"s3Config\":{\"bucketName\":\"bucket\"},\"textDataDeliveryEnabled\":[]}}")
                .when().put("/logging/modelinvocations")
                .then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", nullValue());
    }

    @Test
    void putWithoutLoggingConfigIsRejected() {
        given().header("Authorization", AUTHORIZATION)
                .contentType("application/json").body("{}")
                .when().put("/logging/modelinvocations")
                .then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", equalTo("1 validation error detected: Value null at 'loggingConfig' "
                        + "failed to satisfy constraint: Member must not be null"));
    }
}
