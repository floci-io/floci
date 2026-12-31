package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codedeploy.CodeDeployService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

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
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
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
        StackResource previous = configurationResource();
        provisioner.provision(previous, mapper.readTree("{\"DeploymentConfigName\":\"old\"}"), context(null));
        StackResource resource = ProvisionContexts.provisionUpdate(provisioner, previous,
                mapper.readTree("{\"DeploymentConfigName\":\"new\"}"), context("old"));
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
        StackResource previous = configurationResource();
        previous.setPhysicalId(stubId);
        previous.getAttributes().put("Arn", "arn:aws:stub:::Config");
        StackResource resource = ProvisionContexts.provisionUpdate(provisioner, previous,
                mapper.createObjectNode(), context(stubId));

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

    @Test
    void missingNestedConfigurationMemberReportsItsModelPath() throws Exception {
        JsonNode props = mapper.readTree("""
                {"ZonalConfig":{"MinimumHealthyHostsPerZone":{"Value":1}}}
                """);
        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(configurationResource(), props, context(null)));
        assertEquals("InvalidRequest", error.getErrorCode());
        assertEquals("Model validation failed (#/ZonalConfig/MinimumHealthyHostsPerZone: required key [Type] not found)",
                error.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void rollingBackAnUnchangedUpdateLeavesThePriorConfigurationInPlace() throws Exception {
        JsonNode props = mapper.readTree("{\"DeploymentConfigName\":\"config\"}");
        StackResource resource = configurationResource();
        resource.setPhysicalId("config");
        ProvisionContext update = new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION,
                "000000000000", "stack", "config", event -> {}, props);
        provisioner.provision(resource, props, update);
        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("config", resource.getPhysicalId());
        verify(service).getDeploymentConfig(REGION, "config");
        verify(service, never()).deleteDeploymentConfig(REGION, "config");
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
