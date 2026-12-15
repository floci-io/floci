package io.floci.aws.services.appconfig;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.storage.RegionScopedStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.appconfig.model.Deployment;
import io.floci.aws.services.appconfig.model.DeploymentSummary;
import io.floci.aws.services.appconfig.model.Environment;
import io.floci.aws.services.appconfig.model.Monitor;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AppConfigServicePersistenceTest {

    private static final String ALARM_ARN = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:configuration-errors";
    private static final String SECOND_ALARM_ARN = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:configuration-latency";
    private static final String ALARM_ROLE_ARN = "arn:aws:iam::000000000000:role/appconfig-alarm-monitor";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @TempDir
    Path dir;

    @Test
    void anUpgradeKeepsTheNumericMeaningOfAnActiveSelectorThatAlsoNamesALabel() {
        StorageFactory storage = newFactory();
        RegionResolver regions = new RegionResolver("us-east-1", "000000000000");
        try {
            AppConfigService service = new AppConfigService(storage, regions);
            AppConfigDataService data = new AppConfigDataService(storage, service, MAPPER, regions);
            String app = service.createApplication(Map.of("Name", "old-label")).getId();
            String env = service.createEnvironment(app, Map.of("Name", "local")).getId();
            String profile = service.createConfigurationProfile(app,
                    Map.of("Name", "settings", "LocationUri", "hosted")).getId();
            service.createHostedConfigurationVersion(app, profile, new byte[]{1}, "text/plain", null);
            StorageBackend<String, String> active = new RegionScopedStorage<>(storage, regions,
                    "appconfig", "appconfig-active-configs.json", new TypeReference<>() {});
            active.put(env + "::" + profile, "+1");

            Map<String, Object> request = Map.of("ApplicationIdentifier", app,
                    "EnvironmentIdentifier", env, "ConfigurationProfileIdentifier", profile);
            AppConfigDataService.ConfigurationData first = data.getLatestConfiguration(data.startConfigurationSession(request));
            assertArrayEquals(new byte[]{1}, first.content());
            service.createHostedConfigurationVersion(app, profile, new byte[]{2}, "text/plain", null, null, "+1");

            storage.shutdownAll();
            storage = newFactory();
            service = new AppConfigService(storage, regions);
            data = new AppConfigDataService(storage, service, MAPPER, regions);
            AppConfigDataService.LegacyConfiguration legacy = data.getConfiguration(app, env, profile, "reader", null, null);
            assertEquals("+1", legacy.configurationVersion());
            assertArrayEquals(new byte[]{1}, legacy.content());
            AppConfigDataService.ConfigurationData fresh = data.getLatestConfiguration(data.startConfigurationSession(request));
            assertNull(fresh.versionLabel());
            assertArrayEquals(new byte[]{1}, fresh.content());
            assertEquals(0, data.getLatestConfiguration(first.nextPollConfigurationToken()).content().length);
        } finally {
            storage.shutdownAll();
        }
    }

    @Test
    void stateStoredWithoutMonitorsOrDeploymentLocationsStillLoads() throws IOException {
        // Written the way earlier builds persisted these records: no Monitors, no ConfigurationLocationUri.
        Files.writeString(dir.resolve("appconfig-applications.json"), """
                {"000000000000/app1": {"Id": "app1", "Name": "stored-app", "Description": null, "tags": {}}}
                """);
        Files.writeString(dir.resolve("appconfig-environments.json"), """
                {"000000000000/env1": {"Id": "env1", "ApplicationId": "app1", "Name": "stored-env",
                  "Description": null, "State": "READY"}}
                """);
        Files.writeString(dir.resolve("appconfig-profiles.json"), """
                {"000000000000/prof1": {"Id": "prof1", "ApplicationId": "app1", "Name": "stored-profile",
                  "Description": null, "LocationUri": "hosted", "Type": null}}
                """);
        Files.writeString(dir.resolve("appconfig-deployments.json"), """
                {"000000000000/app1::env1::1": {"ApplicationId": "app1", "EnvironmentId": "env1",
                  "ConfigurationProfileId": "prof1", "DeploymentNumber": 1, "ConfigurationName": null,
                  "ConfigurationVersion": "1", "DeploymentStrategyId": "AppConfig.AllAtOnce",
                  "State": "COMPLETE", "Description": null}}
                """);

        AppConfigService service = new AppConfigService(newFactory(), new RegionResolver("us-east-1", "000000000000"));

        Environment environment = service.getEnvironment("app1", "env1");
        assertEquals("stored-env", environment.getName());
        assertEquals("ReadyForDeployment", environment.getState(), "the stored READY is answered as AppConfig names it");
        assertNull(environment.getMonitors());
        assertFalse(MAPPER.valueToTree(environment).has("Monitors"));

        Deployment deployment = service.getDeployment("app1", "env1", 1);
        assertEquals("prof1", deployment.getConfigurationProfileId());
        assertEquals("COMPLETE", deployment.getState());
        assertNull(deployment.getConfigurationLocationUri());
        JsonNode deploymentJson = MAPPER.valueToTree(deployment);
        for (String unrecorded : List.of("ConfigurationLocationUri", "DeploymentDurationInMinutes",
                "FinalBakeTimeInMinutes", "GrowthFactor", "GrowthType")) {
            assertFalse(deploymentJson.has(unrecorded), unrecorded);
        }

        DeploymentSummary summary = service.listDeployments("app1", "env1", null, null).items().get(0);
        assertEquals("stored-profile", summary.getConfigurationName());
        assertEquals(0, summary.getDeploymentDurationInMinutes());
        assertEquals(10, summary.getFinalBakeTimeInMinutes());
        assertEquals(100f, summary.getGrowthFactor());
        assertEquals("LINEAR", summary.getGrowthType());

        assertNull(service.getConfigurationProfile("app1", "prof1").getType());
    }

    @Test
    void deploymentStrategySettingsSurviveARestart() {
        StorageFactory first = newFactory();
        AppConfigService service = new AppConfigService(first, new RegionResolver("us-east-1", "000000000000"));
        String appId = service.createApplication(Map.of("Name", "restarted-app")).getId();
        String environmentId = service.createEnvironment(appId, Map.of("Name", "restarted-env")).getId();
        String profileId = service.createConfigurationProfile(appId, Map.of(
                "Name", "service-settings", "LocationUri", "hosted")).getId();
        String strategyId = service.createDeploymentStrategy(Map.of(
                "Name", "gradual", "DeploymentDurationInMinutes", 15, "FinalBakeTimeInMinutes", 5,
                "GrowthFactor", 25, "GrowthType", "EXPONENTIAL")).getId();
        service.createHostedConfigurationVersion(appId, profileId, new byte[0], "text/plain", null);
        service.startDeployment(appId, environmentId, Map.of(
                "ConfigurationProfileId", profileId,
                "ConfigurationVersion", "1",
                "DeploymentStrategyId", strategyId));
        first.shutdownAll();

        AppConfigService restarted = new AppConfigService(newFactory(), new RegionResolver("us-east-1", "000000000000"));
        // With the strategy gone, the settings can only come from the stored deployment.
        restarted.deleteDeploymentStrategy(strategyId);

        DeploymentSummary summary = restarted.listDeployments(appId, environmentId, null, null).items().get(0);
        assertEquals(15, summary.getDeploymentDurationInMinutes());
        assertEquals(5, summary.getFinalBakeTimeInMinutes());
        assertEquals(25f, summary.getGrowthFactor());
        assertEquals("EXPONENTIAL", summary.getGrowthType());
    }

    @Test
    void monitorsAndDeploymentLocationsSurviveARestart() {
        StorageFactory first = newFactory();
        AppConfigService service = new AppConfigService(first, new RegionResolver("us-east-1", "000000000000"));
        String appId = service.createApplication(Map.of("Name", "restarted-app")).getId();
        String monitoredId = service.createEnvironment(appId, Map.of("Name", "monitored", "Monitors", List.of(
                Map.of("AlarmArn", ALARM_ARN, "AlarmRoleArn", ALARM_ROLE_ARN),
                Map.of("AlarmArn", SECOND_ALARM_ARN)))).getId();
        String unmonitoredId = service.createEnvironment(appId, Map.of("Name", "unmonitored")).getId();
        String profileId = service.createConfigurationProfile(appId, Map.of(
                "Name", "service-settings", "LocationUri", "ssm-parameter://service-settings")).getId();
        int deploymentNumber = service.startDeployment(appId, monitoredId, Map.of(
                "ConfigurationProfileId", profileId,
                "ConfigurationVersion", "1",
                "DeploymentStrategyId", "AppConfig.AllAtOnce")).getDeploymentNumber();
        first.shutdownAll();

        AppConfigService restarted = new AppConfigService(newFactory(), new RegionResolver("us-east-1", "000000000000"));

        assertEquals(List.of(new Monitor(ALARM_ARN, ALARM_ROLE_ARN), new Monitor(SECOND_ALARM_ARN, null)),
                restarted.getEnvironment(appId, monitoredId).getMonitors());
        assertNull(restarted.getEnvironment(appId, unmonitoredId).getMonitors());
        Deployment deployment = restarted.getDeployment(appId, monitoredId, deploymentNumber);
        assertEquals("service-settings", deployment.getConfigurationName());
        assertEquals("ssm-parameter://service-settings", deployment.getConfigurationLocationUri());
    }

    private StorageFactory newFactory() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn("000000000000");
        when(config.storage().persistentPath()).thenReturn(dir.toString());
        ServiceConfigAccess serviceConfigAccess = mock(ServiceConfigAccess.class);
        when(serviceConfigAccess.storageMode(anyString())).thenReturn("persistent");
        return new StorageFactory(config, serviceConfigAccess);
    }
}
