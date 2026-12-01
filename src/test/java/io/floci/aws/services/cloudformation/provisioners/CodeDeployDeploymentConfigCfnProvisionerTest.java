package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codedeploy.CodeDeployService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class CodeDeployDeploymentConfigCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private final ObjectMapper mapper = new ObjectMapper();
    private final CodeDeployService service = mock(CodeDeployService.class);
    private final CodeDeployCfnProvisioner provisioner = new CodeDeployCfnProvisioner(service);

    @Test
    void configurationDeletionToleratesOnlyTheMissingConfigurationError() {
        StackResource resource = configurationResource();
        resource.setPhysicalId("config");
        AwsException denied = new AwsException("AccessDeniedException", "not allowed", 403);
        doThrow(denied).when(service).deleteDeploymentConfig(REGION, "config");
        assertSame(denied, assertThrows(AwsException.class, () -> provisioner.delete(resource, REGION)));
        doThrow(new AwsException("DeploymentConfigDoesNotExistException", "already gone", 400))
                .when(service).deleteDeploymentConfig(REGION, "config");
        provisioner.delete(resource, REGION);
    }

    @Test
    void configurationReplacementRetriesFailedCleanupWithoutDeletingThePriorConfiguration() throws Exception {
        StackResource resource = configurationResource();
        provisioner.provision(resource, mapper.readTree("{\"DeploymentConfigName\":\"old\"}"), context(null));
        provisioner.provision(resource, mapper.readTree("{\"DeploymentConfigName\":\"new\"}"), context("old"));
        doThrow(new IllegalStateException("delete failed")).when(service).deleteDeploymentConfig(REGION, "new");
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        assertEquals("old", resource.getPhysicalId());
        verify(service, never()).deleteDeploymentConfig(REGION, "old");
        doNothing().when(service).deleteDeploymentConfig(REGION, "new");
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(service, times(2)).deleteDeploymentConfig(REGION, "new");
        provisioner.clearUpdate(resource);
        provisioner.delete(resource, REGION);
        verify(service).deleteDeploymentConfig(REGION, "old");
    }

    @Test
    void rollingBackAStubMigrationRestoresTheOldRefAndDeletesOnlyTheNewConfiguration() {
        String stubId = "Config-1a2b3c4d";
        StackResource resource = configurationResource();
        resource.setPhysicalId(stubId);
        resource.getAttributes().put("Arn", "arn:aws:stub:::Config");
        provisioner.provision(resource, mapper.createObjectNode(), context(stubId));

        String name = resource.getPhysicalId();
        assertNotEquals(stubId, name);
        assertFalse(resource.getAttributes().containsKey("Arn"));
        verify(service).createDeploymentConfig(REGION, name, null, "Server", null, null);
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(service).deleteDeploymentConfig(REGION, name);
        verify(service, never()).deleteDeploymentConfig(REGION, stubId);
        assertEquals(stubId, resource.getPhysicalId());
        assertEquals("arn:aws:stub:::Config", resource.getAttributes().get("Arn"));
    }

    @Test
    void configurationRejectsInvalidPropertiesBeforeCreatingAnything() throws Exception {
        Map<String, String> invalidProperties = Map.of(
                "{\"DeploymentConfigName\":\"  \"}", "DeploymentConfigName must be nonblank and at most 100 characters",
                "{\"MinimumHealthyHosts\":{\"Value\":1}}", "MinimumHealthyHosts.Type is required",
                "{\"MinimumHealthyHosts\":{\"Type\":\"HOST_COUNT\",\"Value\":\"not-a-number\"}}",
                "Value must be a valid integer",
                "{\"TrafficRoutingConfig\":{\"Type\":\"TimeBasedCanary\",\"TimeBasedCanary\":[]}}",
                "TimeBasedCanary must be an object",
                "{\"TrafficRoutingConfig\":{\"Type\":\"TimeBasedLinear\",\"Extra\":true}}",
                "TrafficRoutingConfig does not support Extra");
        for (Map.Entry<String, String> example : invalidProperties.entrySet()) {
            JsonNode parsed = mapper.readTree(example.getKey());
            AwsException error = assertThrows(AwsException.class,
                    () -> provisioner.provision(configurationResource(), parsed, context(null)));
            assertEquals("ValidationError", error.getErrorCode());
            assertEquals(example.getValue(), error.getMessage());
        }
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @CsvSource({"Canary,0,1", "Canary,100,1", "Linear,0,1", "Linear,100,1", "Canary,25,-1", "Linear,25,-1"})
    void invalidTrafficStepsAreRejectedBeforeCreatingTheConfiguration(String mode, int percentage, int interval)
            throws Exception {
        JsonNode props = trafficProperties(mode, percentage, interval);
        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(configurationResource(), props, context(null)));
        assertEquals("ValidationError", error.getErrorCode());
        String expected = interval < 0 ? mode + "Interval must be nonnegative"
                : mode + "Percentage must be between 1 and 99";
        assertEquals(expected, error.getMessage());
        verifyNoInteractions(service);
    }

    @ParameterizedTest
    @CsvSource({"Canary,1", "Canary,99", "Linear,1", "Linear,99"})
    void documentedTrafficPercentageLimitsReachCodeDeploy(String mode, int percentage) throws Exception {
        provisioner.provision(configurationResource(), trafficProperties(mode, percentage, 5), context(null));
        String prefix = "Canary".equals(mode) ? "canary" : "linear";
        Map<String, Object> shift = Map.of(prefix + "Percentage", percentage, prefix + "Interval", 5);
        Map<String, Object> traffic = Map.of("type", "TimeBased" + mode, "timeBased" + mode, shift);
        verify(service).createDeploymentConfig(REGION, "config", null, "Lambda", traffic, null);
    }

    private JsonNode trafficProperties(String mode, int percentage, int interval) throws Exception {
        return mapper.readTree("""
                {"DeploymentConfigName":"config","ComputePlatform":"Lambda",
                 "TrafficRoutingConfig":{"Type":"TimeBased%1$s","TimeBased%1$s":{
                 "%1$sPercentage":%2$d,"%1$sInterval":%3$d}}}
                """.formatted(mode, percentage, interval));
    }

    @Test
    void configurationPreservesTheSchemasInt64ZoneDuration() throws Exception {
        provisioner.provision(configurationResource(), mapper.readTree("""
                {"DeploymentConfigName":"config",
                 "ZonalConfig":{"MonitorDurationInSeconds":"4294967296"}}
                """), context(null));
        verify(service).createDeploymentConfig(eq(REGION), eq("config"), isNull(), eq("Server"), isNull(),
                eq(Map.of("monitorDurationInSeconds", 4294967296L)));
    }

    private ProvisionContext context(String prior) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "stack", prior);
    }

    private static StackResource configurationResource() {
        StackResource resource = new StackResource();
        resource.setAttributes(new HashMap<>());
        resource.setLogicalId("Config");
        resource.setResourceType("AWS::CodeDeploy::DeploymentConfig");
        return resource;
    }
}
