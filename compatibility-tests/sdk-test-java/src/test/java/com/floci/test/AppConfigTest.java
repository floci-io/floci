package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.*;
import software.amazon.awssdk.services.appconfigdata.AppConfigDataClient;
import software.amazon.awssdk.services.appconfigdata.model.BadRequestException;
import software.amazon.awssdk.services.appconfigdata.model.GetLatestConfigurationRequest;
import software.amazon.awssdk.services.appconfigdata.model.GetLatestConfigurationResponse;
import software.amazon.awssdk.services.appconfigdata.model.StartConfigurationSessionRequest;
import software.amazon.awssdk.services.appconfigdata.model.StartConfigurationSessionResponse;

import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;

@DisplayName("AppConfig")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class AppConfigTest {

    private static AppConfigClient appConfig;
    private static AppConfigDataClient appConfigData;

    private static String applicationId;
    private static String environmentId;
    private static String configurationProfileId;
    private static String deploymentStrategyId;
    private static String configurationToken;
    private static String secondConfigurationToken;
    private static String unchangedConfigurationToken;
    private static String intervalSessionToken;
    private static String emptyAppId;
    private static String emptyEnvId;
    private static String emptyProfileId;

    @BeforeAll
    static void setup() {
        appConfig = TestFixtures.appConfigClient();
        appConfigData = TestFixtures.appConfigDataClient();
    }

    @AfterAll
    static void cleanup() {
        if (appConfig != null) {
            appConfig.close();
        }
        if (appConfigData != null) {
            appConfigData.close();
        }
    }

    @Test
    @Order(1)
    void createApplication() {
        CreateApplicationResponse response = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(TestFixtures.uniqueName("app"))
                .description("Test Application")
                .build());

        applicationId = response.id();
        assertThat(applicationId).isNotNull();
    }

    @Test
    @Order(2)
    void createEnvironment() {
        CreateEnvironmentResponse response = appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                .applicationId(applicationId)
                .name("dev")
                .build());

        environmentId = response.id();
        assertThat(environmentId).isNotNull();
    }

    @Test
    @Order(3)
    void createConfigurationProfile() {
        CreateConfigurationProfileResponse response = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                .applicationId(applicationId)
                .name("main-config")
                .locationUri("hosted")
                .type("AWS.Freeform")
                .build());

        configurationProfileId = response.id();
        assertThat(configurationProfileId).isNotNull();
    }

    @Test
    @Order(4)
    void createHostedConfigurationVersion() {
        CreateHostedConfigurationVersionResponse response = appConfig.createHostedConfigurationVersion(
                CreateHostedConfigurationVersionRequest.builder()
                        .applicationId(applicationId)
                        .configurationProfileId(configurationProfileId)
                        .content(SdkBytes.fromString("{\"key\": \"value\"}", StandardCharsets.UTF_8))
                        .contentType("application/json")
                        .build());

        assertThat(response.versionNumber()).isEqualTo(1);
    }

    @Test
    @DisplayName("A hosted configuration write can require the latest version of its profile")
    void conditionalHostedVersionCreateRejectsAnOutdatedVersion() {
        String app = appConfig.createApplication(r -> r.name(TestFixtures.uniqueName("version-lock"))).id();
        try {
            String profile = appConfig.createConfigurationProfile(r -> r.applicationId(app)
                    .name("hosted").locationUri("hosted").type("AWS.Freeform")).id();
            CreateHostedConfigurationVersionRequest request = CreateHostedConfigurationVersionRequest.builder()
                    .applicationId(app).configurationProfileId(profile).contentType("text/plain")
                    .content(SdkBytes.fromUtf8String("first")).build();
            int first = appConfig.createHostedConfigurationVersion(request).versionNumber();
            CreateHostedConfigurationVersionRequest update = request.toBuilder().latestVersionNumber(first)
                    .content(SdkBytes.fromUtf8String("second")).build();
            int second = appConfig.createHostedConfigurationVersion(update).versionNumber();

            ConflictException stale = assertThrows(ConflictException.class,
                    () -> appConfig.createHostedConfigurationVersion(update));
            assertThat(stale.statusCode()).isEqualTo(409);
            assertThat(stale.awsErrorDetails().errorMessage())
                    .isEqualTo("Expected latest version 1 does not match actual latest version 2");
            assertThat(appConfig.getHostedConfigurationVersion(r -> r.applicationId(app)
                    .configurationProfileId(profile).versionNumber(second)).content().asUtf8String()).isEqualTo("second");

            CreateHostedConfigurationVersionRequest malformed = request.toBuilder()
                    .overrideConfiguration(c -> c.putHeader("Latest-Version-Number", "invalid")).build();
            AppConfigException invalid = assertThrows(AppConfigException.class,
                    () -> appConfig.createHostedConfigurationVersion(malformed));
            assertThat(invalid.statusCode()).isEqualTo(400);
            assertThat(invalid.awsErrorDetails().errorCode()).isEqualTo("BadRequestException");

            int third = appConfig.createHostedConfigurationVersion(request.toBuilder()
                    .latestVersionNumber(second).content(SdkBytes.fromUtf8String("third")).build()).versionNumber();
            assertThat(third).isEqualTo(second + 1);
        } finally {
            appConfig.deleteApplication(r -> r.applicationId(app));
        }
    }

    @Test
    @Order(5)
    void createDeploymentStrategy() {
        CreateDeploymentStrategyResponse response = appConfig.createDeploymentStrategy(CreateDeploymentStrategyRequest.builder()
                .name("immediate")
                .deploymentDurationInMinutes(0)
                .finalBakeTimeInMinutes(0)
                .growthFactor(100.0f)
                .build());

        deploymentStrategyId = response.id();
        assertThat(deploymentStrategyId).isNotNull();
    }

    @Test
    @Order(6)
    void startDeployment() {
        StartDeploymentResponse response = appConfig.startDeployment(StartDeploymentRequest.builder()
                .applicationId(applicationId)
                .environmentId(environmentId)
                .configurationProfileId(configurationProfileId)
                .configurationVersion("1")
                .deploymentStrategyId(deploymentStrategyId)
                .build());

        assertThat(response.deploymentNumber()).isNotNull();
    }

    @Test
    @Order(7)
    void startConfigurationSession() {
        StartConfigurationSessionResponse response = appConfigData.startConfigurationSession(StartConfigurationSessionRequest.builder()
                .applicationIdentifier(applicationId)
                .environmentIdentifier(environmentId)
                .configurationProfileIdentifier(configurationProfileId)
                .build());

        configurationToken = response.initialConfigurationToken();
        assertThat(configurationToken).isNotNull();
    }

    @Test
    @Order(8)
    void getLatestConfiguration() {
        GetLatestConfigurationResponse response = appConfigData.getLatestConfiguration(GetLatestConfigurationRequest.builder()
                .configurationToken(configurationToken)
                .build());

        assertThat(response.configuration().asString(StandardCharsets.UTF_8)).isEqualTo("{\"key\": \"value\"}");
        assertThat(response.contentType()).startsWith("application/json");
        assertThat(response.versionLabel()).isNull();
        assertThat(response.nextPollConfigurationToken()).isNotNull();
        assertThat(response.nextPollConfigurationToken()).isNotEqualTo(configurationToken);
        secondConfigurationToken = response.nextPollConfigurationToken();
    }

    @Test
    @Order(9)
    void staleConfigurationTokenIsRejected() {
        assertThrows(BadRequestException.class, () -> appConfigData.getLatestConfiguration(
                GetLatestConfigurationRequest.builder()
                        .configurationToken(configurationToken)
                        .build()));
    }

    @Test
    @Order(10)
    void invalidConfigurationTokenIsRejected() {
        assertThrows(BadRequestException.class, () -> appConfigData.getLatestConfiguration(
                GetLatestConfigurationRequest.builder()
                        .configurationToken("not-a-real-token")
                        .build()));
    }

    @Test
    @Order(11)
    void repeatedPollWithSameVersionReturnsEmptyPayload() {
        GetLatestConfigurationResponse response = appConfigData.getLatestConfiguration(GetLatestConfigurationRequest.builder()
                .configurationToken(secondConfigurationToken)
                .build());

        assertThat(response.configuration().asByteArray()).isEmpty();
        assertThat(response.contentType()).isEqualTo("application/octet-stream");
        assertThat(response.versionLabel()).isNull();
        assertThat(response.nextPollConfigurationToken()).isNotNull();
        assertThat(response.nextPollConfigurationToken()).isNotEqualTo(secondConfigurationToken);
        unchangedConfigurationToken = response.nextPollConfigurationToken();
    }

    @Test
    @Order(12)
    void updatedDeploymentIsVisibleOnNextPollToken() {
        CreateHostedConfigurationVersionResponse versionResponse = appConfig.createHostedConfigurationVersion(
                CreateHostedConfigurationVersionRequest.builder()
                        .applicationId(applicationId)
                        .configurationProfileId(configurationProfileId)
                        .versionLabel("release-two")
                        .content(SdkBytes.fromString("{\"key\": \"value-2\"}", StandardCharsets.UTF_8))
                        .contentType("application/json")
                        .build());
        assertThat(versionResponse.versionNumber()).isEqualTo(2);

        appConfig.startDeployment(StartDeploymentRequest.builder()
                .applicationId(applicationId)
                .environmentId(environmentId)
                .configurationProfileId(configurationProfileId)
                .configurationVersion("2")
                .deploymentStrategyId(deploymentStrategyId)
                .build());

        GetLatestConfigurationResponse response = appConfigData.getLatestConfiguration(GetLatestConfigurationRequest.builder()
                .configurationToken(unchangedConfigurationToken)
                .build());

        assertThat(response.configuration().asString(StandardCharsets.UTF_8)).isEqualTo("{\"key\": \"value-2\"}");
        assertThat(response.versionLabel()).isEqualTo("release-two");
        assertThat(response.nextPollConfigurationToken()).isNotNull();
        assertThat(response.nextPollConfigurationToken()).isNotEqualTo(unchangedConfigurationToken);
    }

    @Test
    @Order(13)
    @DisplayName("Poll interval: requested minimum is returned to the client")
    void requiredMinimumPollIntervalIsReturned() {
        StartConfigurationSessionResponse sessionResponse = appConfigData.startConfigurationSession(StartConfigurationSessionRequest.builder()
                .applicationIdentifier(applicationId)
                .environmentIdentifier(environmentId)
                .configurationProfileIdentifier(configurationProfileId)
                .requiredMinimumPollIntervalInSeconds(60)
                .build());

        intervalSessionToken = sessionResponse.initialConfigurationToken();
        GetLatestConfigurationResponse firstResponse = appConfigData.getLatestConfiguration(GetLatestConfigurationRequest.builder()
                .configurationToken(intervalSessionToken)
                .build());

        assertThat(firstResponse.nextPollIntervalInSeconds()).isEqualTo(60);
        assertThat(firstResponse.nextPollConfigurationToken()).isNotNull();

        GetLatestConfigurationResponse secondResponse = appConfigData.getLatestConfiguration(GetLatestConfigurationRequest.builder()
                .configurationToken(firstResponse.nextPollConfigurationToken())
                .build());

        assertThat(secondResponse.nextPollIntervalInSeconds()).isEqualTo(60);
        assertThat(secondResponse.nextPollConfigurationToken()).isNotNull();
    }

    @Test
    @Order(14)
    void emptyConfigurationReturnsEmptyPayload() {
        emptyAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(TestFixtures.uniqueName("empty-app"))
                .build()).id();

        emptyEnvId = appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                .applicationId(emptyAppId)
                .name("empty-env")
                .build()).id();

        emptyProfileId = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                .applicationId(emptyAppId)
                .name("empty-config")
                .locationUri("hosted")
                .type("AWS.Freeform")
                .build()).id();

        String emptyToken = appConfigData.startConfigurationSession(StartConfigurationSessionRequest.builder()
                .applicationIdentifier(emptyAppId)
                .environmentIdentifier(emptyEnvId)
                .configurationProfileIdentifier(emptyProfileId)
                .build()).initialConfigurationToken();

        GetLatestConfigurationResponse response = appConfigData.getLatestConfiguration(GetLatestConfigurationRequest.builder()
                .configurationToken(emptyToken)
                .build());

        assertThat(response.configuration().asByteArray()).isEmpty();
        assertThat(response.contentType()).isEqualTo("application/octet-stream");
        // SDK deserializes the empty Version-Label header as null.
        // The RestAssured internal test sees "" (raw HTTP header value).
        assertThat(response.versionLabel()).isNull();
    }

    @Test
    @Order(50)
    @DisplayName("TagResource / ListTagsForResource - SDK round-trip")
    void tagAndListViaSdk() {
        // Reproducer for the wire-format mismatch that previously made AWS SDK callers
        // silently get an empty tag set: SDK serializes as {"Tags": {...}} (capital),
        // floci must accept and echo back that exact shape.
        String tagAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name("tag-roundtrip-app")
                .build()).id();
        String arn = "arn:aws:appconfig:us-east-1:000000000000:application/" + tagAppId;
        try {
            appConfig.tagResource(TagResourceRequest.builder()
                    .resourceArn(arn)
                    .tags(Map.of("env", "prod", "owner", "Alice"))
                    .build());

            ListTagsForResourceResponse listed = appConfig.listTagsForResource(
                    ListTagsForResourceRequest.builder().resourceArn(arn).build());
            assertThat(listed.tags())
                    .containsEntry("env", "prod")
                    .containsEntry("owner", "Alice");

            appConfig.untagResource(UntagResourceRequest.builder()
                    .resourceArn(arn)
                    .tagKeys("env")
                    .build());

            assertThat(appConfig.listTagsForResource(
                    ListTagsForResourceRequest.builder().resourceArn(arn).build()).tags())
                    .doesNotContainKey("env")
                    .containsEntry("owner", "Alice");
        } finally {
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder()
                        .applicationId(tagAppId).build());
            } catch (Exception ignored) {}
        }
    }

    @Test
    @Order(51)
    @DisplayName("TagResource / ListTagsForResource - deploymentstrategy ARN (top-level, not nested under application/)")
    void tagDeploymentStrategyViaSdk() {
        // deploymentstrategy/extension/extensionassociation ARNs don't nest under application/
        // like every other AppConfig resource tested above - a naive ARN parser can end up
        // hardcoding the application/ prefix and rejecting these as invalid, even though AWS
        // documents all three as taggable (see e.g. AWS::AppConfig::DeploymentStrategy's Tags
        // property). This asserts the SDK call succeeds end-to-end, not just that some ARN shape
        // is accepted internally.
        String tagStrategyId = appConfig.createDeploymentStrategy(CreateDeploymentStrategyRequest.builder()
                .name("tag-roundtrip-strategy")
                .deploymentDurationInMinutes(0)
                .growthFactor(100f)
                .finalBakeTimeInMinutes(0)
                .tags(Map.of("owner", "Alice"))
                .build()).id();
        String arn = "arn:aws:appconfig:us-east-1:000000000000:deploymentstrategy/" + tagStrategyId;
        try {
            assertTagRoundTrip(arn);
        } finally {
            try {
                appConfig.deleteDeploymentStrategy(DeleteDeploymentStrategyRequest.builder()
                        .deploymentStrategyId(tagStrategyId).build());
            } catch (Exception ignored) {
                // Best-effort cleanup: a failed delete must not hide the assertion that failed above it.
            }
        }
    }

    @Test
    @Order(60)
    @DisplayName("TagResource / ListTagsForResource / UntagResource - configuration profile, create-time Tags kept")
    void tagConfigurationProfileViaSdk() {
        String tagAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name("tag-roundtrip-profile-app")
                .build()).id();
        try {
            String profileId = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                    .applicationId(tagAppId)
                    .name("tag-roundtrip-profile")
                    .locationUri("hosted")
                    .tags(Map.of("owner", "Alice"))
                    .build()).id();
            assertTagRoundTrip("arn:aws:appconfig:us-east-1:000000000000:application/" + tagAppId
                    + "/configurationprofile/" + profileId);
            appConfig.deleteConfigurationProfile(DeleteConfigurationProfileRequest.builder()
                    .applicationId(tagAppId).configurationProfileId(profileId).build());
        } finally {
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder()
                        .applicationId(tagAppId).build());
            } catch (Exception ignored) {
                // Best-effort cleanup: a failed delete must not hide the assertion that failed above it.
            }
        }
    }

    /** The resource {@code arn} names was created with owner=Alice: a tag is added, then one removed. */
    private void assertTagRoundTrip(String arn) {
        assertThat(appConfig.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(arn).build()).tags())
                .containsExactlyEntriesOf(Map.of("owner", "Alice"));
        appConfig.tagResource(TagResourceRequest.builder()
                .resourceArn(arn)
                .tags(Map.of("env", "prod"))
                .build());
        appConfig.untagResource(UntagResourceRequest.builder()
                .resourceArn(arn)
                .tagKeys("owner")
                .build());
        assertThat(appConfig.listTagsForResource(ListTagsForResourceRequest.builder().resourceArn(arn).build()).tags())
                .containsExactlyEntriesOf(Map.of("env", "prod"));
    }

    @Test
    @Order(52)
    @DisplayName("DeleteConfigurationProfile / DeleteHostedConfigurationVersion / ListDeploymentStrategies / DeleteDeploymentStrategy")
    void deleteAndListOperationsPreviouslyReturnedNoSuchBucket() {
        // These four operations had no route at all, so the request fell through to S3's
        // generic path-style catch-all and returned a raw S3 NoSuchBucket 404 instead of a real
        // AppConfig response. Exercised via the SDK (not raw HTTP) so a regression here surfaces
        // as an SDK-level exception, matching how a real caller would hit it.
        String delAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name("delete-ops-app")
                .build()).id();
        try {
            String delProfileId = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                    .applicationId(delAppId)
                    .name("delete-ops-profile")
                    .locationUri("hosted")
                    .type("AWS.Freeform")
                    .build()).id();

            appConfig.createHostedConfigurationVersion(CreateHostedConfigurationVersionRequest.builder()
                    .applicationId(delAppId)
                    .configurationProfileId(delProfileId)
                    .contentType("application/json")
                    .content(SdkBytes.fromUtf8String("{\"throwaway\": true}"))
                    .build());

            appConfig.deleteHostedConfigurationVersion(DeleteHostedConfigurationVersionRequest.builder()
                    .applicationId(delAppId)
                    .configurationProfileId(delProfileId)
                    .versionNumber(1)
                    .build());
            assertThrows(ResourceNotFoundException.class, () -> appConfig.getHostedConfigurationVersion(
                    GetHostedConfigurationVersionRequest.builder()
                            .applicationId(delAppId).configurationProfileId(delProfileId).versionNumber(1).build()));

            appConfig.deleteConfigurationProfile(DeleteConfigurationProfileRequest.builder()
                    .applicationId(delAppId)
                    .configurationProfileId(delProfileId)
                    .build());
            assertThrows(ResourceNotFoundException.class, () -> appConfig.getConfigurationProfile(
                    GetConfigurationProfileRequest.builder()
                            .applicationId(delAppId).configurationProfileId(delProfileId).build()));

            String delStrategyId = appConfig.createDeploymentStrategy(CreateDeploymentStrategyRequest.builder()
                    .name("delete-ops-strategy")
                    .deploymentDurationInMinutes(0)
                    .growthFactor(100f)
                    .finalBakeTimeInMinutes(0)
                    .build()).id();

            ListDeploymentStrategiesResponse listed = appConfig.listDeploymentStrategies(
                    ListDeploymentStrategiesRequest.builder().build());
            assertThat(listed.items())
                    .extracting(strategy -> strategy.id())
                    .contains("AppConfig.AllAtOnce", "AppConfig.Linear50PercentEvery30Seconds",
                            "AppConfig.Canary10Percent20Minutes", delStrategyId);

            appConfig.deleteDeploymentStrategy(DeleteDeploymentStrategyRequest.builder()
                    .deploymentStrategyId(delStrategyId).build());
            assertThrows(ResourceNotFoundException.class, () -> appConfig.getDeploymentStrategy(
                    GetDeploymentStrategyRequest.builder().deploymentStrategyId(delStrategyId).build()));
        } finally {
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder()
                        .applicationId(delAppId).build());
            } catch (Exception e) {
                System.err.println("Best-effort cleanup for delete-ops-app failed: " + e.getMessage());
            }
        }
    }

    @Test
    @Order(53)
    @DisplayName("DeleteConfigurationProfile rejects a profile that belongs to a different application")
    void deleteConfigurationProfileRejectsWrongApplication() {
        String ownerAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name("profile-owner-app").build()).id();
        String otherAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name("profile-other-app").build()).id();
        try {
            String profileId = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                    .applicationId(ownerAppId)
                    .name("owned-profile")
                    .locationUri("hosted")
                    .type("AWS.Freeform")
                    .build()).id();

            // Addressing the owner's profile through a DIFFERENT application's path must not
            // delete it - only "not found", never a real cross-application deletion.
            assertThrows(ResourceNotFoundException.class, () -> appConfig.deleteConfigurationProfile(
                    DeleteConfigurationProfileRequest.builder()
                            .applicationId(otherAppId).configurationProfileId(profileId).build()));

            assertThat(appConfig.getConfigurationProfile(GetConfigurationProfileRequest.builder()
                    .applicationId(ownerAppId).configurationProfileId(profileId).build()).id())
                    .isEqualTo(profileId);
        } finally {
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder().applicationId(ownerAppId).build());
            } catch (Exception e) {
                System.err.println("Best-effort cleanup for profile-owner-app failed: " + e.getMessage());
            }
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder().applicationId(otherAppId).build());
            } catch (Exception e) {
                System.err.println("Best-effort cleanup for profile-other-app failed: " + e.getMessage());
            }
        }
    }

    @Test
    @Order(54)
    @DisplayName("DeleteDeploymentStrategy rejects a predefined strategy")
    void deleteDeploymentStrategyRejectsPredefined() {
        assertThrows(software.amazon.awssdk.services.appconfig.model.BadRequestException.class, () -> appConfig.deleteDeploymentStrategy(
                DeleteDeploymentStrategyRequest.builder().deploymentStrategyId("AppConfig.AllAtOnce").build()));

        assertThat(appConfig.getDeploymentStrategy(GetDeploymentStrategyRequest.builder()
                .deploymentStrategyId("AppConfig.AllAtOnce").build()).id())
                .isEqualTo("AppConfig.AllAtOnce");
    }

    @Test
    @Order(55)
    @DisplayName("GetLatestConfiguration resolves basic Feature Flags to retrieval-time format")
    void getLatestConfigurationReturnsFeatureFlagsRetrievalFormat() {
        String featureFlagsAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(TestFixtures.uniqueName("feature-flags-app"))
                .build()).id();
        String featureFlagsEnvId = appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                .applicationId(featureFlagsAppId)
                .name("test")
                .build()).id();
        String featureFlagsProfileId = appConfig.createConfigurationProfile(
                CreateConfigurationProfileRequest.builder()
                        .applicationId(featureFlagsAppId)
                        .name("flags")
                        .locationUri("hosted")
                        .type("AWS.AppConfig.FeatureFlags")
                        .build()).id();
        String deploymentContent = "{\"flags\":{\"enabled\":{\"name\":\"enabled\"},"
                + "\"disabled\":{\"name\":\"disabled\"}},\"values\":{"
                + "\"enabled\":{\"enabled\":true,\"number\":0,\"beta\":false,"
                + "\"_createdAt\":\"created\",\"_updatedAt\":\"updated\"},"
                + "\"disabled\":{\"enabled\":false,\"secret\":\"must-not-leak\"}},"
                + "\"version\":\"1\"}";

        CreateHostedConfigurationVersionResponse version = appConfig.createHostedConfigurationVersion(
                CreateHostedConfigurationVersionRequest.builder()
                        .applicationId(featureFlagsAppId)
                        .configurationProfileId(featureFlagsProfileId)
                        .content(SdkBytes.fromString(deploymentContent, StandardCharsets.UTF_8))
                        .contentType("application/json")
                        .build());
        assertThat(version.versionNumber()).isEqualTo(1);

        GetHostedConfigurationVersionResponse stored = appConfig.getHostedConfigurationVersion(
                GetHostedConfigurationVersionRequest.builder()
                        .applicationId(featureFlagsAppId)
                        .configurationProfileId(featureFlagsProfileId)
                        .versionNumber(1)
                        .build());
        assertThat(stored.content().asString(StandardCharsets.UTF_8)).isEqualTo(deploymentContent);

        appConfig.startDeployment(StartDeploymentRequest.builder()
                .applicationId(featureFlagsAppId)
                .environmentId(featureFlagsEnvId)
                .configurationProfileId(featureFlagsProfileId)
                .configurationVersion("1")
                .deploymentStrategyId("AppConfig.AllAtOnce")
                .build());

        StartConfigurationSessionResponse session = appConfigData.startConfigurationSession(
                StartConfigurationSessionRequest.builder()
                        .applicationIdentifier(featureFlagsAppId)
                        .environmentIdentifier(featureFlagsEnvId)
                        .configurationProfileIdentifier(featureFlagsProfileId)
                        .build());
        GetLatestConfigurationResponse response = appConfigData.getLatestConfiguration(
                GetLatestConfigurationRequest.builder()
                        .configurationToken(session.initialConfigurationToken())
                        .build());

        assertThat(response.configuration().asString(StandardCharsets.UTF_8))
                .isEqualTo("{\"enabled\":{\"enabled\":true,\"number\":0,\"beta\":false},"
                        + "\"disabled\":{\"enabled\":false}}");
        assertThat(response.contentType()).startsWith("application/json");
        assertThat(response.versionLabel()).isNull();
        assertThat(response.nextPollConfigurationToken()).isNotBlank();
    }

    @Test
    @Order(56)
    @DisplayName("GetConfiguration (deprecated) returns the deployed version by IDs or names")
    @SuppressWarnings("deprecation")
    void legacyGetConfigurationReturnsDeployedVersion() {
        String legacyAppName = TestFixtures.uniqueName("legacy-app");
        String legacyAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(legacyAppName).build()).id();
        try {
            String legacyEnvId = appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                    .applicationId(legacyAppId).name("legacy-env").build()).id();
            String legacyProfileId = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                    .applicationId(legacyAppId)
                    .name("legacy-config")
                    .locationUri("hosted")
                    .type("AWS.Freeform")
                    .build()).id();
            appConfig.createHostedConfigurationVersion(CreateHostedConfigurationVersionRequest.builder()
                    .applicationId(legacyAppId)
                    .configurationProfileId(legacyProfileId)
                    .content(SdkBytes.fromUtf8String("{\"legacy\": true}"))
                    .contentType("application/json")
                    .build());
            appConfig.startDeployment(StartDeploymentRequest.builder()
                    .applicationId(legacyAppId)
                    .environmentId(legacyEnvId)
                    .configurationProfileId(legacyProfileId)
                    .configurationVersion("1")
                    .deploymentStrategyId("AppConfig.AllAtOnce")
                    .build());

            GetConfigurationResponse byIds = appConfig.getConfiguration(GetConfigurationRequest.builder()
                    .application(legacyAppId).environment(legacyEnvId).configuration(legacyProfileId)
                    .clientId("sdk-client").build());
            assertThat(byIds.content().asUtf8String()).isEqualTo("{\"legacy\": true}");
            assertThat(byIds.contentType()).startsWith("application/json");
            assertThat(byIds.configurationVersion()).isEqualTo("1");

            GetConfigurationResponse byNames = appConfig.getConfiguration(GetConfigurationRequest.builder()
                    .application(legacyAppName).environment("legacy-env").configuration("legacy-config")
                    .clientId("sdk-client").build());
            assertThat(byNames.content().asUtf8String()).isEqualTo("{\"legacy\": true}");
            assertThat(byNames.configurationVersion()).isEqualTo("1");

            GetConfigurationResponse unchanged = appConfig.getConfiguration(GetConfigurationRequest.builder()
                    .application(legacyAppId).environment(legacyEnvId).configuration(legacyProfileId)
                    .clientId("sdk-client").clientConfigurationVersion("1").build());
            assertThat(unchanged.content().asByteArray()).isEmpty();
            assertThat(unchanged.configurationVersion()).isEqualTo("1");

            // Qualified: the imported BadRequestException is AppConfigData's, this one is AppConfig's.
            assertThrows(software.amazon.awssdk.services.appconfig.model.BadRequestException.class,
                    () -> appConfig.getConfiguration(GetConfigurationRequest.builder()
                            .application(legacyAppId).environment("absent").configuration(legacyProfileId)
                            .clientId("sdk-client").build()));
            assertThrows(ResourceNotFoundException.class,
                    () -> appConfig.getConfiguration(GetConfigurationRequest.builder()
                            .application(legacyAppId).environment(legacyEnvId).configuration("absent-config")
                            .clientId("sdk-client").build()));
        } finally {
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder().applicationId(legacyAppId).build());
            } catch (Exception ignored) {
                // Best-effort cleanup: the application name is unique, so a leftover cannot affect other tests.
            }
        }
    }

    @Test
    @Order(57)
    @DisplayName("Environments return their monitors and deployments their profile's name and location")
    void monitorsAndDeploymentSourceRoundTrip() {
        String monitoredAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(TestFixtures.uniqueName("monitored-app")).build()).id();
        try {
            Monitor withRole = Monitor.builder()
                    .alarmArn("arn:aws:cloudwatch:us-east-1:000000000000:alarm:configuration-errors")
                    .alarmRoleArn("arn:aws:iam::000000000000:role/appconfig-alarm-monitor")
                    .build();
            Monitor withoutRole = Monitor.builder()
                    .alarmArn("arn:aws:cloudwatch:us-east-1:000000000000:alarm:configuration-latency")
                    .build();
            CreateEnvironmentResponse monitored = appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                    .applicationId(monitoredAppId).name("monitored").monitors(withRole, withoutRole).build());
            assertThat(monitored.monitors()).containsExactly(withRole, withoutRole);
            assertThat(appConfig.getEnvironment(GetEnvironmentRequest.builder()
                    .applicationId(monitoredAppId).environmentId(monitored.id()).build()).monitors())
                    .containsExactly(withRole, withoutRole);
            assertThat(appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                    .applicationId(monitoredAppId).name("unmonitored").build()).hasMonitors()).isFalse();

            // Qualified: the imported BadRequestException is AppConfigData's, this one is AppConfig's.
            assertThrows(software.amazon.awssdk.services.appconfig.model.BadRequestException.class,
                    () -> appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                            .applicationId(monitoredAppId).name("refused")
                            .monitors(Collections.nCopies(6, withoutRole)).build()));

            String profileId = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                    .applicationId(monitoredAppId)
                    .name("service-settings")
                    .locationUri("ssm-parameter://service-settings")
                    .type("AWS.Freeform")
                    .build()).id();
            StartDeploymentResponse started = appConfig.startDeployment(StartDeploymentRequest.builder()
                    .applicationId(monitoredAppId)
                    .environmentId(monitored.id())
                    .configurationProfileId(profileId)
                    .configurationVersion("1")
                    .deploymentStrategyId("AppConfig.AllAtOnce")
                    .build());
            assertThat(started.configurationName()).isEqualTo("service-settings");
            assertThat(started.configurationLocationUri()).isEqualTo("ssm-parameter://service-settings");

            GetDeploymentResponse deployment = appConfig.getDeployment(GetDeploymentRequest.builder()
                    .applicationId(monitoredAppId)
                    .environmentId(monitored.id())
                    .deploymentNumber(started.deploymentNumber())
                    .build());
            assertThat(deployment.configurationName()).isEqualTo("service-settings");
            assertThat(deployment.configurationLocationUri()).isEqualTo("ssm-parameter://service-settings");

            // A hosted profile without an explicit Type defaults to freeform.
            assertThat(appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                    .applicationId(monitoredAppId).name("untyped").locationUri("hosted").build()).type())
                    .isEqualTo("AWS.Freeform");
        } finally {
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder().applicationId(monitoredAppId).build());
            } catch (Exception ignored) {
                // Best-effort cleanup: the application name is unique, so a leftover cannot affect other tests.
            }
        }
    }

    @Test
    @Order(58)
    @DisplayName("Deployments report the strategy settings they started with, also once the strategy is deleted")
    void deploymentsKeepTheirStrategySettings() {
        String historyAppId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(TestFixtures.uniqueName("history-app")).build()).id();
        try {
            String historyEnvId = appConfig.createEnvironment(CreateEnvironmentRequest.builder()
                    .applicationId(historyAppId).name("history").build()).id();
            String profileId = appConfig.createConfigurationProfile(CreateConfigurationProfileRequest.builder()
                    .applicationId(historyAppId).name("history-settings").locationUri("hosted").build()).id();
            appConfig.createHostedConfigurationVersion(CreateHostedConfigurationVersionRequest.builder()
                    .applicationId(historyAppId)
                    .configurationProfileId(profileId)
                    .content(SdkBytes.fromString("{\"key\": \"value\"}", StandardCharsets.UTF_8))
                    .contentType("application/json")
                    .build());
            String strategyId = appConfig.createDeploymentStrategy(CreateDeploymentStrategyRequest.builder()
                    .name(TestFixtures.uniqueName("gradual"))
                    .deploymentDurationInMinutes(15)
                    .finalBakeTimeInMinutes(5)
                    .growthFactor(25.0f)
                    .growthType(GrowthType.LINEAR)
                    .replicateTo(ReplicateTo.NONE)
                    .build()).id();
            StartDeploymentResponse started = appConfig.startDeployment(StartDeploymentRequest.builder()
                    .applicationId(historyAppId)
                    .environmentId(historyEnvId)
                    .configurationProfileId(profileId)
                    .configurationVersion("1")
                    .deploymentStrategyId(strategyId)
                    .build());

            appConfig.deleteDeploymentStrategy(DeleteDeploymentStrategyRequest.builder()
                    .deploymentStrategyId(strategyId).build());

            ListDeploymentsResponse listed = appConfig.listDeployments(ListDeploymentsRequest.builder()
                    .applicationId(historyAppId).environmentId(historyEnvId).build());
            assertThat(listed.items()).hasSize(1);
            DeploymentSummary summary = listed.items().get(0);
            assertThat(summary.deploymentNumber()).isEqualTo(started.deploymentNumber());
            assertThat(summary.configurationName()).isEqualTo("history-settings");
            assertThat(summary.deploymentDurationInMinutes()).isEqualTo(15);
            assertThat(summary.finalBakeTimeInMinutes()).isEqualTo(5);
            assertThat(summary.growthFactor()).isEqualTo(25.0f);
            assertThat(summary.growthType()).isEqualTo(GrowthType.LINEAR);

            GetDeploymentResponse deployment = appConfig.getDeployment(GetDeploymentRequest.builder()
                    .applicationId(historyAppId)
                    .environmentId(historyEnvId)
                    .deploymentNumber(started.deploymentNumber())
                    .build());
            assertThat(deployment.deploymentDurationInMinutes()).isEqualTo(15);
            assertThat(deployment.finalBakeTimeInMinutes()).isEqualTo(5);
            assertThat(deployment.growthFactor()).isEqualTo(25.0f);
            assertThat(deployment.growthType()).isEqualTo(GrowthType.LINEAR);
            assertThat(started.deploymentDurationInMinutes()).isEqualTo(15);
            assertThat(started.finalBakeTimeInMinutes()).isEqualTo(5);
            assertThat(started.growthFactor()).isEqualTo(25.0f);
            assertThat(started.growthType()).isEqualTo(GrowthType.LINEAR);
        } finally {
            try {
                appConfig.deleteApplication(DeleteApplicationRequest.builder().applicationId(historyAppId).build());
            } catch (Exception ignored) {
                // Best-effort cleanup: the application name is unique, so a leftover cannot affect other tests.
            }
        }
    }

    @Test
    @Order(59)
    @DisplayName("UpdateApplication preserves fields omitted by the SDK request")
    void updateApplication() {
        String applicationId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(TestFixtures.uniqueName("update-app"))
                .description("original")
                .build()).id();
        try {
            UpdateApplicationResponse renamed = appConfig.updateApplication(UpdateApplicationRequest.builder()
                    .applicationId(applicationId)
                    .name("updated-app")
                    .build());
            assertThat(renamed.name()).isEqualTo("updated-app");
            assertThat(renamed.description()).isEqualTo("original");

            UpdateApplicationResponse described = appConfig.updateApplication(UpdateApplicationRequest.builder()
                    .applicationId(applicationId)
                    .description("updated")
                    .build());
            assertThat(described.name()).isEqualTo("updated-app");
            assertThat(described.description()).isEqualTo("updated");

            GetApplicationResponse retrieved = appConfig.getApplication(GetApplicationRequest.builder()
                    .applicationId(applicationId)
                    .build());
            assertThat(retrieved.name()).isEqualTo("updated-app");
            assertThat(retrieved.description()).isEqualTo("updated");
        } finally {
            appConfig.deleteApplication(DeleteApplicationRequest.builder().applicationId(applicationId).build());
        }
    }

    @Test
    @DisplayName("A non-hosted profile without a type stays untyped")
    void nonHostedProfileWithoutTypeStaysUntyped() {
        String applicationId = appConfig.createApplication(CreateApplicationRequest.builder()
                .name(TestFixtures.uniqueName("external-profile")).build()).id();
        try {
            CreateConfigurationProfileResponse profile = appConfig.createConfigurationProfile(
                    CreateConfigurationProfileRequest.builder().applicationId(applicationId)
                            .name("external").locationUri("ssm-parameter://configuration").build());
            assertThat(profile.type()).isNull();
            assertThat(appConfig.getConfigurationProfile(GetConfigurationProfileRequest.builder()
                    .applicationId(applicationId).configurationProfileId(profile.id()).build()).type()).isNull();
        } finally {
            appConfig.deleteApplication(DeleteApplicationRequest.builder().applicationId(applicationId).build());
        }
    }

}
