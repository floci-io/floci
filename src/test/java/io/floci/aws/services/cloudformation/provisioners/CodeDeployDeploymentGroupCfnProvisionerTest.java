package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CodeDeployDeploymentGroupCfnProvisionerTest {
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/codedeploy";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CodeDeployService service = mock(CodeDeployService.class);
    private final CodeDeployDeploymentGroupCfnProvisioner provisioner = new CodeDeployDeploymentGroupCfnProvisioner(service);

    @Test
    void createSendsTemplatePropertiesAsCodeDeployRequestMembers() throws Exception {
        JsonNode props = mapper.readTree("""
                {"ApplicationName": "app", "DeploymentGroupName": "group", "ServiceRoleArn": "%s",
                 "DeploymentConfigName": "CodeDeployDefault.ECSAllAtOnce",
                 "ECSServices": [{"ClusterName": "cluster", "ServiceName": "service"}],
                 "OnPremisesTagSet": {"OnPremisesTagSetList": [{"OnPremisesTagGroup": [{"Key": "k", "Type": "KEY_ONLY"}]}]},
                 "BlueGreenDeploymentConfiguration": {"TerminateBlueInstancesOnDeploymentSuccess":
                     {"Action": "TERMINATE", "TerminationWaitTimeInMinutes": "5"}},
                 "AlarmConfiguration": {"Enabled": "false", "Alarms": [{"Name": "alarm"}]},
                 "LoadBalancerInfo": {"ElbInfoList": [{"Name": "classic"}]},
                 "Tags": [{"Key": "team", "Value": "a"}]}
                """.formatted(ROLE));

        StackResource resource = resource();
        provisioner.provision(resource, props, context(null));

        assertEquals("group", resource.getPhysicalId());
        verify(service).createDeploymentGroup(REGION, "app", "group", "CodeDeployDefault.ECSAllAtOnce", ROLE, Map.of(
                "ecsServices", List.of(Map.of("clusterName", "cluster", "serviceName", "service")),
                "onPremisesTagSet", Map.of("onPremisesTagSetList", List.of(List.of(Map.of("Key", "k", "Type", "KEY_ONLY")))),
                "blueGreenDeploymentConfiguration", Map.of("terminateBlueInstancesOnDeploymentSuccess",
                        Map.of("action", "TERMINATE", "terminationWaitTimeInMinutes", 5)),
                "alarmConfiguration", Map.of("enabled", false, "alarms", List.of(Map.of("name", "alarm"))),
                "loadBalancerInfo", Map.of("elbInfoList", List.of(Map.of("name", "classic")))),
                List.of(Map.of("Key", "team", "Value", "a")));
    }

    @Test
    void createWithoutServiceRoleArnFailsBeforeAnyCall() throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                mapper.readTree("{\"ApplicationName\": \"app\"}"), context(null)));
        assertEquals("InvalidRequest", error.getErrorCode());
        assertEquals("Model validation failed (#: required key [ServiceRoleArn] not found)", error.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void anInPlaceUpdateRewritesTheConfigurationAndRollsBackFromTheSnapshot() throws Exception {
        StackResource resource = resource();
        provisioner.provision(resource, props("app", "group"), context(null));
        DeploymentGroup live = new DeploymentGroup();
        live.setApplicationName("app");
        live.setDeploymentGroupName("group");
        live.setServiceRoleArn(ROLE);
        live.setDeploymentConfigName("CodeDeployDefault.AllAtOnce");
        live.setDeploymentStyle(Map.of("deploymentType", "IN_PLACE"));
        when(service.getDeploymentGroup(REGION, "app", "group")).thenReturn(live);
        when(service.listTagsForResource(any())).thenReturn(List.of(Map.of("Key", "owner", "Value", "ops")));

        JsonNode next = mapper.readTree("{\"ApplicationName\": \"app\", \"DeploymentGroupName\": \"group\","
                + " \"ServiceRoleArn\": \"other\", \"Tags\": [{\"Key\": \"stage\", \"Value\": \"v2\"}]}");
        provisioner.provision(resource, next, update("group", props("app", "group")));
        verify(service).replaceDeploymentGroupSettings(REGION, "app", "group", null, "other", Map.of());
        verify(service, never()).untagResource(any(), any());

        assertTrue(provisioner.rollbackUpdate(resource));
        verify(service).replaceDeploymentGroupSettings(REGION, "app", "group", "CodeDeployDefault.AllAtOnce", ROLE,
                Map.of("deploymentStyle", Map.of("deploymentType", "IN_PLACE")));
        verify(service).untagResource(any(), eq(List.of("stage")));
        assertFalse(provisioner.rollbackUpdate(resource));
    }

    @Test
    void aFailedRestoreKeepsTheSnapshotOnThePreviousResourceForARetry() throws Exception {
        StackResource previous = resource();
        provisioner.provision(previous, props("app", "group"), context(null));
        DeploymentGroup live = new DeploymentGroup();
        live.setApplicationName("app");
        live.setDeploymentGroupName("group");
        when(service.getDeploymentGroup(REGION, "app", "group")).thenReturn(live);
        doThrow(new IllegalStateException("store unavailable")).when(service)
                .replaceDeploymentGroupSettings(any(), any(), any(), any(), any(), any());

        StackResource attempted = resource();
        attempted.setPhysicalId("group");
        attempted.getAttributes().putAll(previous.getAttributes());
        assertThrows(IllegalStateException.class, () -> provisioner.provision(attempted, props("app", "group"),
                update("group", props("app", "group"))));

        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertTrue(previous.getAttributes().containsKey(CodeDeployDeploymentGroupCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void anApplicationMoveTheEngineMissedStillReplacesAnUnnamedGroup() throws Exception {
        StackResource resource = resource();
        provisioner.provision(resource, unnamed("first"), context(null));
        String original = resource.getPhysicalId();

        provisioner.provision(resource, unnamed("second"), context(original));
        assertNotEquals(original, resource.getPhysicalId());
        verify(service, never()).replaceDeploymentGroupSettings(any(), any(), any(), any(), any(), any());
        verify(service).createDeploymentGroup(eq(REGION), eq("second"), eq(resource.getPhysicalId()), isNull(),
                eq(ROLE), any(), any());
    }

    @Test
    void aBooleanMemberOtherThanTrueOrFalseFailsBeforeAnyCall() throws Exception {
        JsonNode props = mapper.readTree("{\"ApplicationName\": \"app\", \"ServiceRoleArn\": \"%s\","
                .formatted(ROLE) + " \"AutoRollbackConfiguration\": {\"Enabled\": \"yes\"}}");
        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, context(null)));
        assertEquals("Enabled must be a boolean", error.getMessage());
        verifyNoInteractions(service);
    }

    @Test
    void changingTheApplicationReplacesTheGroupAndCleanupDeletesItFromTheOldApplication() throws Exception {
        StackResource resource = resource();
        provisioner.provision(resource, unnamed("first"), context(null));
        String original = resource.getPhysicalId();

        resource = ProvisionContexts.provisionUpdate(provisioner, resource, unnamed("second"),
                update(original, unnamed("first")));
        String replacement = resource.getPhysicalId();
        assertNotEquals(original, replacement);
        verify(service).createDeploymentGroup(eq(REGION), eq("second"), eq(replacement), isNull(), eq(ROLE), any(), any());

        provisioner.completeUpdate(resource);
        verify(service).deleteDeploymentGroup(REGION, "first", original);
        verify(service, never()).deleteDeploymentGroup(anyString(), eq("second"), anyString());

        provisioner.delete(resource, REGION);
        verify(service).deleteDeploymentGroup(REGION, "second", replacement);
    }

    @Test
    void deletionToleratesOnlyAMissingGroupOrApplication() throws Exception {
        StackResource resource = resource();
        provisioner.provision(resource, props("app", "group"), context(null));
        AwsException denied = new AwsException("AccessDeniedException", "not allowed", 403);
        doThrow(denied).when(service).deleteDeploymentGroup(REGION, "app", "group");
        assertSame(denied, assertThrows(AwsException.class, () -> provisioner.delete(resource, REGION)));

        doThrow(new AwsException("ApplicationDoesNotExistException", "gone", 400))
                .when(service).deleteDeploymentGroup(REGION, "app", "group");
        provisioner.delete(resource, REGION);
    }

    @Test
    void rollingBackAStubMigrationRestoresTheStubAndDeletesOnlyTheNewGroup() throws Exception {
        String stubId = "Group-1a2b3c4d";
        StackResource resource = resource();
        resource.setPhysicalId(stubId);
        resource.getAttributes().put("Arn", "arn:aws:stub:::Group");
        resource = ProvisionContexts.provisionUpdate(provisioner, resource, unnamed("app"),
                update(stubId, unnamed("app")));

        String name = resource.getPhysicalId();
        assertNotEquals(stubId, name);
        assertFalse(resource.getAttributes().containsKey("Arn"));
        verify(service).createDeploymentGroup(eq(REGION), eq("app"), eq(name), isNull(), eq(ROLE), any(), any());

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(stubId, resource.getPhysicalId());
        verify(service).deleteDeploymentGroup(REGION, "app", name);
        verify(service, never()).deleteDeploymentGroup(REGION, "app", stubId);
    }

    @Test
    void deletingAStubCallsNothing() {
        StackResource resource = resource();
        resource.setPhysicalId("Group-1a2b3c4d");
        provisioner.delete(resource, REGION);
        verifyNoInteractions(service);
    }

    private JsonNode props(String application, String name) throws Exception {
        return mapper.readTree("{\"ApplicationName\": \"%s\", \"DeploymentGroupName\": \"%s\", \"ServiceRoleArn\": \"%s\"}"
                .formatted(application, name, ROLE));
    }

    private JsonNode unnamed(String application) throws Exception {
        return mapper.readTree("{\"ApplicationName\": \"%s\", \"ServiceRoleArn\": \"%s\"}".formatted(application, ROLE));
    }

    private ProvisionContext context(String prior) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "stack", prior);
    }

    private ProvisionContext update(String prior, JsonNode priorProps) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000", "stack", prior,
                event -> { }, priorProps);
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setAttributes(new HashMap<>());
        resource.setLogicalId("Group");
        resource.setResourceType("AWS::CodeDeploy::DeploymentGroup");
        return resource;
    }
}
