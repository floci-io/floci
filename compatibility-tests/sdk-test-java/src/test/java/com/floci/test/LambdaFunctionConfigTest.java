package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.*;
import software.amazon.awssdk.services.lambda.model.ImageConfig;
import software.amazon.awssdk.services.lambda.model.PackageType;
import software.amazon.awssdk.services.lambda.model.Runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

/**
 * Compatibility tests for #471 — UpdateFunctionConfiguration missing fields.
 *
 * Verifies that CreateFunction and UpdateFunctionConfiguration accept and round-trip
 * Architectures, EphemeralStorage, TracingConfig, DeadLetterConfig, Environment,
 * CodeSha256, and LastModified via the AWS SDK for Java v2.
 */
@DisplayName("#471 — FunctionConfiguration fields")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class LambdaFunctionConfigTest {

    private static LambdaClient lambda;
    private static final String ROLE = "arn:aws:iam::000000000000:role/lambda-role";

    // Shared function used across ordered tests
    private static final String FN = TestFixtures.uniqueName("fn-config");
    private static String revisionId;

    @BeforeAll
    static void setup() {
        lambda = TestFixtures.lambdaClient();
    }

    @AfterAll
    static void cleanup() {
        if (lambda != null) {
            try {
                lambda.deleteFunction(DeleteFunctionRequest.builder().functionName(FN).build());
            } catch (Exception ignored) {}
            lambda.close();
        }
    }

    // ─── CreateFunction ──────────────────────────────────────────────────────

    @Test
    @Order(1)
    @DisplayName("createFunction includes CodeSha256 and ISO-8601 LastModified in response")
    void createFunctionResponseHasCodeSha256AndLastModified() {
        CreateFunctionResponse resp = lambda.createFunction(CreateFunctionRequest.builder()
                .functionName(FN)
                .runtime(Runtime.NODEJS20_X)
                .role(ROLE)
                .handler("index.handler")
                .code(FunctionCode.builder()
                        .zipFile(SdkBytes.fromByteArray(LambdaUtils.minimalZip()))
                        .build())
                .build());

        assertThat(resp.codeSha256())
                .as("CodeSha256 must be a non-empty Base64 string")
                .isNotNull().isNotEmpty();

        assertThat(resp.lastModified())
                .as("LastModified must be a non-null ISO-8601 string")
                .isNotNull().isNotEmpty();

        // Verify it parses as a valid ISO-8601 date-time with offset
        assertThatCode(() -> OffsetDateTime.parse(resp.lastModified(),
                DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ")))
                .as("LastModified must parse as yyyy-MM-dd'T'HH:mm:ss.SSSZ")
                .doesNotThrowAnyException();

        revisionId = resp.revisionId();
    }

    @Test
    @Order(2)
    @DisplayName("getFunctionConfiguration returns default Architectures, EphemeralStorage, TracingConfig, Environment")
    void getFunctionConfigurationHasDefaults() {
        GetFunctionConfigurationResponse resp = lambda.getFunctionConfiguration(
                GetFunctionConfigurationRequest.builder().functionName(FN).build());

        assertThat(resp.architectures())
                .as("default Architectures must be [x86_64]")
                .containsExactly(Architecture.X86_64);

        assertThat(resp.ephemeralStorage())
                .as("default EphemeralStorage must be present")
                .isNotNull();
        assertThat(resp.ephemeralStorage().size())
                .as("default EphemeralStorage.Size must be 512")
                .isEqualTo(512);

        assertThat(resp.tracingConfig())
                .as("TracingConfig must always be present")
                .isNotNull();
        assertThat(resp.tracingConfig().modeAsString())
                .as("default TracingConfig.Mode must be PassThrough")
                .isEqualTo("PassThrough");

        // AWS omits Environment entirely for a function with no variables — verified
        // against the live service — so the SDK deserialises it as null here, the same
        // as layers() and vpcConfig(). Returning an empty block instead gives Terraform
        // a permanent `- environment {}` diff.
        assertThat(resp.environment())
                .as("Environment must be omitted when no variables are set")
                .isNull();
    }

    // ─── UpdateFunctionConfiguration ─────────────────────────────────────────

    @Test
    @Order(3)
    @DisplayName("updateFunctionConfiguration round-trips EphemeralStorage and TracingConfig")
    void updateFunctionConfigurationRoundTripsNewFields() {
        UpdateFunctionConfigurationResponse resp = lambda.updateFunctionConfiguration(
                UpdateFunctionConfigurationRequest.builder()
                        .functionName(FN)
                        .timeout(60)
                        .ephemeralStorage(EphemeralStorage.builder().size(1024).build())
                        .tracingConfig(TracingConfig.builder().mode(TracingMode.ACTIVE).build())
                        .build());

        assertThat(resp.ephemeralStorage().size())
                .as("EphemeralStorage.Size must be updated to 1024")
                .isEqualTo(1024);

        assertThat(resp.tracingConfig().modeAsString())
                .as("TracingConfig.Mode must be updated to Active")
                .isEqualTo("Active");

        assertThat(resp.timeout())
                .as("Timeout must be updated to 60")
                .isEqualTo(60);

        // Verify update persists via a subsequent get
        GetFunctionConfigurationResponse getResp = lambda.getFunctionConfiguration(
                GetFunctionConfigurationRequest.builder().functionName(FN).build());

        assertThat(getResp.ephemeralStorage().size()).isEqualTo(1024);
        assertThat(getResp.tracingConfig().modeAsString()).isEqualTo("Active");
    }

    @Test
    @Order(3)
    @DisplayName("createFunction with arm64 architecture round-trips via getFunction")
    void createFunctionWithArm64ArchitectureRoundTrips() {
        String armFn = TestFixtures.uniqueName("fn-arm64");
        try {
            CreateFunctionResponse resp = lambda.createFunction(CreateFunctionRequest.builder()
                    .functionName(armFn)
                    .runtime(Runtime.NODEJS20_X)
                    .role(ROLE)
                    .handler("index.handler")
                    .architectures(List.of(Architecture.ARM64))
                    .code(FunctionCode.builder()
                            .zipFile(SdkBytes.fromByteArray(LambdaUtils.minimalZip()))
                            .build())
                    .build());

            assertThat(resp.architectures())
                    .as("createFunction must persist arm64 architecture")
                    .containsExactly(Architecture.ARM64);

            GetFunctionConfigurationResponse getResp = lambda.getFunctionConfiguration(
                    GetFunctionConfigurationRequest.builder().functionName(armFn).build());

            assertThat(getResp.architectures())
                    .as("getFunctionConfiguration must return arm64 architecture")
                    .containsExactly(Architecture.ARM64);
        } finally {
            try {
                lambda.deleteFunction(DeleteFunctionRequest.builder().functionName(armFn).build());
            } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(4)
    @DisplayName("updateFunctionConfiguration with stale RevisionId returns 412")
    void updateFunctionConfigurationStaleRevisionIdThrows412() {
        assertThatThrownBy(() -> lambda.updateFunctionConfiguration(
                UpdateFunctionConfigurationRequest.builder()
                        .functionName(FN)
                        .timeout(10)
                        .revisionId("00000000-0000-0000-0000-000000000000")
                        .build()))
                .as("Stale RevisionId must throw PreconditionFailedException (412)")
                .isInstanceOf(PreconditionFailedException.class);
    }

    @Test
    @Order(5)
    @DisplayName("updateFunctionConfiguration with environment variables round-trips correctly")
    void updateFunctionConfigurationEnvironmentRoundTrips() {
        UpdateFunctionConfigurationResponse resp = lambda.updateFunctionConfiguration(
                UpdateFunctionConfigurationRequest.builder()
                        .functionName(FN)
                        .environment(Environment.builder()
                                .variables(Map.of("KEY_A", "value-a", "KEY_B", "value-b"))
                                .build())
                        .build());

        assertThat(resp.environment()).isNotNull();
        assertThat(resp.environment().variables())
                .containsEntry("KEY_A", "value-a")
                .containsEntry("KEY_B", "value-b");

        // An Environment with no Variables member is "leave unchanged", not "clear" — the
        // existing variables survive. Verified against the live service: sending
        // Environment={} keeps {"KEY_A": "value-a"} on both the update response and the
        // following read. (Clearing takes an empty Variables map, which AWS answers by
        // omitting the member entirely.)
        UpdateFunctionConfigurationResponse unchanged = lambda.updateFunctionConfiguration(
                UpdateFunctionConfigurationRequest.builder()
                        .functionName(FN)
                        .environment(Environment.builder().build())
                        .build());

        assertThat(unchanged.environment())
                .as("an Environment with no Variables member must leave the variables alone")
                .isNotNull();
        assertThat(unchanged.environment().variables())
                .containsEntry("KEY_A", "value-a")
                .containsEntry("KEY_B", "value-b");
    }

    @Test
    @Order(6)
    @DisplayName("ImageConfig.WorkingDirectory round-trips via create and get")
    void imageConfigWorkingDirectoryRoundTrips() {
        String imageFn = TestFixtures.uniqueName("fn-image-wd");
        try {
            CreateFunctionResponse createResp = lambda.createFunction(CreateFunctionRequest.builder()
                    .functionName(imageFn)
                    .packageType(PackageType.IMAGE)
                    .role(ROLE)
                    .code(FunctionCode.builder()
                            .imageUri("123456789012.dkr.ecr." + TestFixtures.region().id() + ".amazonaws.com/fake-repo:latest")
                            .build())
                    .imageConfig(ImageConfig.builder()
                            .workingDirectory("/app")
                            .build())
                    .build());

            assertThat(createResp.imageConfigResponse().imageConfig().workingDirectory())
                    .as("CreateFunction response must include ImageConfig.WorkingDirectory")
                    .isEqualTo("/app");

            GetFunctionConfigurationResponse getResp = lambda.getFunctionConfiguration(
                    GetFunctionConfigurationRequest.builder().functionName(imageFn).build());

            assertThat(getResp.imageConfigResponse().imageConfig().workingDirectory())
                    .as("GetFunctionConfiguration must persist ImageConfig.WorkingDirectory")
                    .isEqualTo("/app");

            UpdateFunctionConfigurationResponse updateResp = lambda.updateFunctionConfiguration(
                    UpdateFunctionConfigurationRequest.builder()
                            .functionName(imageFn)
                            .imageConfig(ImageConfig.builder()
                                    .workingDirectory("/updated")
                                    .build())
                            .build());

            assertThat(updateResp.imageConfigResponse().imageConfig().workingDirectory())
                    .as("UpdateFunctionConfiguration must update ImageConfig.WorkingDirectory")
                    .isEqualTo("/updated");
        } finally {
            try {
                lambda.deleteFunction(DeleteFunctionRequest.builder().functionName(imageFn).build());
            } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(7)
    @DisplayName("DurableConfig round-trips via create, update and get")
    void durableConfigRoundTrips() {
        String durableFn = TestFixtures.uniqueName("fn-durable");
        try {
            CreateFunctionResponse createResp = lambda.createFunction(CreateFunctionRequest.builder()
                    .functionName(durableFn)
                    .runtime(Runtime.NODEJS20_X)
                    .role(ROLE)
                    .handler("index.handler")
                    .code(FunctionCode.builder()
                            .zipFile(SdkBytes.fromByteArray(LambdaUtils.minimalZip()))
                            .build())
                    .durableConfig(DurableConfig.builder().executionTimeout(3600).build())
                    .build());

            assertThat(createResp.durableConfig().executionTimeout()).isEqualTo(3600);
            assertThat(createResp.durableConfig().retentionPeriodInDays())
                    .as("RetentionPeriodInDays defaults to 14")
                    .isEqualTo(14);
            assertThat(createResp.timeout())
                    .as("Timeout of a durable function defaults to the 15 minute cap")
                    .isEqualTo(900);

            UpdateFunctionConfigurationResponse updateResp = lambda.updateFunctionConfiguration(
                    UpdateFunctionConfigurationRequest.builder()
                            .functionName(durableFn)
                            .durableConfig(DurableConfig.builder().retentionPeriodInDays(7).build())
                            .build());
            assertThat(updateResp.durableConfig().executionTimeout())
                    .as("a member left out of the update keeps its value")
                    .isEqualTo(3600);
            assertThat(updateResp.durableConfig().retentionPeriodInDays()).isEqualTo(7);

            GetFunctionConfigurationResponse getResp = lambda.getFunctionConfiguration(
                    GetFunctionConfigurationRequest.builder().functionName(durableFn).build());
            assertThat(getResp.durableConfig().retentionPeriodInDays()).isEqualTo(7);

            GetFunctionConfigurationResponse plain = lambda.getFunctionConfiguration(
                    GetFunctionConfigurationRequest.builder().functionName(FN).build());
            assertThat(plain.durableConfig())
                    .as("a function created without DurableConfig has none")
                    .isNull();
        } finally {
            try {
                lambda.deleteFunction(DeleteFunctionRequest.builder().functionName(durableFn).build());
            } catch (Exception ignored) {
                // Cleanup only. A failed delete must not hide the test result.
            }
        }
    }

    @Test
    @Order(8)
    @DisplayName("a log level under Text is refused on create and on update, as Lambda refuses it")
    void logLevelUnderTextIsRefused() {
        // Measured on Lambda (eu-west-1, 2026-10-18), with the format named or left to its default.
        String refused = "LogLevel is not supported when LogFormat is set to \"Text\". Remove LogLevel from your "
                + "request or change the LogFormat to \"JSON\" and try again.";
        assertThatThrownBy(() -> lambda.createFunction(CreateFunctionRequest.builder()
                .functionName(TestFixtures.uniqueName("fn-text-level"))
                .runtime(Runtime.NODEJS20_X)
                .role(ROLE)
                .handler("index.handler")
                .code(FunctionCode.builder()
                        .zipFile(SdkBytes.fromByteArray(LambdaUtils.minimalZip()))
                        .build())
                .loggingConfig(LoggingConfig.builder()
                        .logFormat(LogFormat.TEXT)
                        .applicationLogLevel(ApplicationLogLevel.WARN)
                        .build())
                .build()))
                .isInstanceOf(InvalidParameterValueException.class)
                .hasMessageContaining(refused);

        assertThatThrownBy(() -> lambda.updateFunctionConfiguration(UpdateFunctionConfigurationRequest.builder()
                .functionName(FN)
                .loggingConfig(LoggingConfig.builder().systemLogLevel(SystemLogLevel.WARN).build())
                .build()))
                .isInstanceOf(InvalidParameterValueException.class)
                .hasMessageContaining(refused);
    }

    @Test
    @Order(9)
    @DisplayName("GetFunction reports Code.ResolvedImageUri as the digest of the pushed image")
    void getFunctionResolvesImageUriToDigest() throws Exception {
        try (EcrClient ecr = TestFixtures.ecrClient()) {
            String repo = "floci-it/resolved-image-" + System.nanoTime();
            String imageFn = TestFixtures.uniqueName("fn-image-resolved");
            try {
                String repoUri = ecr.createRepository(b -> b.repositoryName(repo)).repository().repositoryUri();
                String config = "{\"architecture\":\"amd64\",\"os\":\"linux\"}";
                String configDigest = sha256(config.getBytes(StandardCharsets.UTF_8));
                String uploadId = ecr.initiateLayerUpload(b -> b.repositoryName(repo)).uploadId();
                ecr.uploadLayerPart(b -> b.repositoryName(repo).uploadId(uploadId).partFirstByte(0L)
                        .partLastByte((long) config.length() - 1).layerPartBlob(SdkBytes.fromUtf8String(config)));
                ecr.completeLayerUpload(b -> b.repositoryName(repo).uploadId(uploadId).layerDigests(configDigest));
                String manifest = "{\"schemaVersion\":2,\"mediaType\":\"application/vnd.oci.image.manifest.v1+json\","
                        + "\"config\":{\"mediaType\":\"application/vnd.oci.image.config.v1+json\",\"size\":"
                        + config.length() + ",\"digest\":\"" + configDigest + "\"},\"layers\":[]}";
                ecr.putImage(b -> b.repositoryName(repo).imageTag("v1").imageManifest(manifest));

                lambda.createFunction(CreateFunctionRequest.builder()
                        .functionName(imageFn)
                        .packageType(PackageType.IMAGE)
                        .role(ROLE)
                        .code(FunctionCode.builder().imageUri(repoUri + ":v1").build())
                        .build());

                GetFunctionResponse get = lambda.getFunction(
                        GetFunctionRequest.builder().functionName(imageFn).build());
                assertThat(get.code().resolvedImageUri())
                        .as("Code.ResolvedImageUri must pin the repository to the pushed manifest digest")
                        .isEqualTo(repoUri + "@" + sha256(manifest.getBytes(StandardCharsets.UTF_8)));
            } finally {
                try {
                    lambda.deleteFunction(DeleteFunctionRequest.builder().functionName(imageFn).build());
                } catch (Exception ignored) {
                    // best-effort cleanup; the unique names keep a leftover harmless
                }
                try {
                    ecr.deleteRepository(b -> b.repositoryName(repo).force(true));
                } catch (Exception ignored) {
                    // best-effort cleanup; the unique names keep a leftover harmless
                }
            }
        }
    }

    @Test
    @Order(10)
    @DisplayName("an image function naming an ECR image of another Region is refused, as Lambda refuses it")
    void imageOfAnotherRegionIsRefused() {
        String otherRegion = TestFixtures.region().id().equals("eu-west-1") ? "us-west-2" : "eu-west-1";
        String uri = "123456789012.dkr.ecr." + otherRegion + ".amazonaws.com/fake-repo:latest";
        String fn = TestFixtures.uniqueName("fn-image-xregion");
        assertThatThrownBy(() -> lambda.createFunction(CreateFunctionRequest.builder()
                .functionName(fn)
                .packageType(PackageType.IMAGE)
                .role(ROLE)
                .code(FunctionCode.builder().imageUri(uri).build())
                .build()))
                .isInstanceOf(InvalidParameterValueException.class)
                .hasMessageContaining("Source image " + uri + " is not valid. Provide a valid source image.");
        assertThatThrownBy(() -> lambda.getFunction(GetFunctionRequest.builder().functionName(fn).build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    private static String sha256(byte[] bytes) throws Exception {
        return "sha256:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }
}
