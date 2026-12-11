package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ssoadmin.SsoAdminService;
import io.floci.aws.services.ssoadmin.model.SsoInstance;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsoInstanceCfnProvisionerTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ACCOUNT = "123456789012";
    private static final String ARN = "arn:aws:sso:::instance/ssoins-0123456789abcdef";
    private static final SsoInstance INSTANCE = new SsoInstance(ARN, "d-0123456789", "first", ACCOUNT,
            "us-east-1", 0L, "ACTIVE", null, true, Map.of());

    private static final String OTHER_ACCOUNT = "210987654321";

    private final SsoAdminService service = mock(SsoAdminService.class);
    private final RegionResolver regionResolver = mock(RegionResolver.class);
    private final SsoInstanceCfnProvisioner provisioner = new SsoInstanceCfnProvisioner(service, regionResolver);

    {
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
    }

    private static ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : node.asString();
        });
        return new ProvisionContext(engine, "us-east-1", ACCOUNT, "stack", priorPhysicalId);
    }

    private static StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Instance");
        resource.setResourceType("AWS::SSO::Instance");
        return resource;
    }

    private static JsonNode props(String json) {
        return MAPPER.readTree(json);
    }

    @Test
    void createSendsNameAndTagsAndSetsRefAndEveryAttribute() {
        when(service.createInstance(any(), eq(ACCOUNT), eq("us-east-1"))).thenReturn(INSTANCE);
        StackResource resource = resource();

        provisioner.provision(resource,
                props("{\"Name\":\"first\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}"), ctx(null));

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).createInstance(request.capture(), eq(ACCOUNT), eq("us-east-1"));
        assertEquals("first", request.getValue().path("Name").asString());
        assertEquals("team", request.getValue().path("Tags").path(0).path("Key").asString());
        assertEquals("blue", request.getValue().path("Tags").path(0).path("Value").asString());
        assertEquals(ARN, resource.getPhysicalId());
        assertEquals(Map.of("InstanceArn", ARN, "IdentityStoreId", "d-0123456789",
                "OwnerAccountId", ACCOUNT, "Status", "ACTIVE"), resource.getAttributes());
    }

    @Test
    void updateRenamesAndReconcilesTagsWithoutCreating() {
        when(service.describeInstance(any())).thenReturn(INSTANCE);
        when(service.listTagsForResource(any())).thenReturn(new PaginatedResult<>(
                List.of(Map.entry("team", "blue"), Map.entry("stale", "x")), null));
        StackResource resource = resource();

        provisioner.provision(resource,
                props("{\"Name\":\"second\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"green\"}]}"), ctx(ARN));

        verify(service, never()).createInstance(any(), anyString(), anyString());
        ArgumentCaptor<JsonNode> update = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).updateInstance(update.capture(), eq(ACCOUNT));
        assertEquals(ARN, update.getValue().path("InstanceArn").asString());
        assertEquals("second", update.getValue().path("Name").asString());
        ArgumentCaptor<JsonNode> untag = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).untagResource(untag.capture());
        assertEquals("[\"stale\"]", untag.getValue().path("TagKeys").toString());
        ArgumentCaptor<JsonNode> tag = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).tagResource(tag.capture());
        assertEquals("green", tag.getValue().path("Tags").path(0).path("Value").asString());
        assertEquals(ARN, resource.getPhysicalId());
    }

    @Test
    void updateWithoutNameKeepsTheCurrentName() {
        when(service.describeInstance(any())).thenReturn(INSTANCE);
        when(service.listTagsForResource(any())).thenReturn(new PaginatedResult<>(List.of(), null));

        provisioner.provision(resource(), props("{}"), ctx(ARN));

        verify(service, never()).updateInstance(any(), anyString());
        verify(service, never()).untagResource(any());
        verify(service, never()).tagResource(any());
    }

    @Test
    void updateOfAStubbedResourceCreatesTheInstance() {
        when(service.createInstance(any(), eq(ACCOUNT), eq("us-east-1"))).thenReturn(INSTANCE);
        StackResource resource = resource();

        provisioner.provision(resource, props("{\"Name\":\"first\"}"), ctx("Instance-5a2bdb60"));

        verify(service, never()).describeInstance(any());
        assertEquals(ARN, resource.getPhysicalId());
    }

    @Test
    void aRolledBackUpdateOfAStubbedResourceDeletesTheInstanceItCreated() {
        String stubId = "Instance-5a2bdb60";
        when(service.createInstance(any(), eq(ACCOUNT), eq("us-east-1"))).thenReturn(INSTANCE);
        when(service.describeInstance(any())).thenReturn(INSTANCE);
        StackResource resource = resource();
        resource.setPhysicalId(stubId);

        provisioner.provision(resource, props("{\"Name\":\"first\"}"), ctx(stubId));

        assertTrue(provisioner.rollbackUpdate(resource));
        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).deleteInstance(request.capture(), eq(ACCOUNT));
        assertEquals(ARN, request.getValue().path("InstanceArn").asString());
        assertEquals(stubId, resource.getPhysicalId());
    }

    @Test
    void anInPlaceUpdateLeavesRollbackToThePreviousProperties() {
        when(service.describeInstance(any())).thenReturn(INSTANCE);
        when(service.listTagsForResource(any())).thenReturn(new PaginatedResult<>(List.of(), null));
        StackResource resource = resource();
        resource.setPhysicalId(ARN);

        provisioner.provision(resource, props("{\"Name\":\"second\"}"), ctx(ARN));

        assertFalse(provisioner.rollbackUpdate(resource));
        assertTrue(provisioner.rollsBackByPreviousProperties("AWS::SSO::Instance"));
        verify(service, never()).deleteInstance(any(), anyString());
    }

    @Test
    void deleteRunsAsTheRequestAccount() {
        when(service.describeInstance(any())).thenReturn(INSTANCE);
        StackResource resource = resource();
        resource.setPhysicalId(ARN);

        provisioner.delete(resource, "us-east-1");

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        verify(service).deleteInstance(request.capture(), eq(ACCOUNT));
        assertEquals(ARN, request.getValue().path("InstanceArn").asString());
    }

    @Test
    void deleteByAnotherAccountIsRefused() {
        when(regionResolver.getAccountId()).thenReturn(OTHER_ACCOUNT);
        when(service.describeInstance(any())).thenReturn(INSTANCE);
        AwsException refusal = new AwsException("AccessDeniedException", "not the owner", 400);
        doThrow(refusal).when(service).deleteInstance(any(), eq(OTHER_ACCOUNT));
        StackResource resource = resource();
        resource.setPhysicalId(ARN);

        assertSame(refusal, assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1")));
        verify(service, never()).deleteInstance(any(), eq(ACCOUNT));
    }

    @Test
    void deleteToleratesAnInstanceAlreadyGone() {
        when(service.describeInstance(any()))
                .thenThrow(new AwsException("ResourceNotFoundException", "gone", 400));
        StackResource resource = resource();
        resource.setPhysicalId(ARN);

        provisioner.delete(resource, "us-east-1");

        verify(service, never()).deleteInstance(any(), anyString());
    }

    @Test
    void deletePropagatesARefusal() {
        AwsException conflict = new AwsException("ConflictException", "regions remain", 400);
        when(service.describeInstance(any())).thenReturn(INSTANCE);
        doThrow(conflict).when(service).deleteInstance(any(), anyString());
        StackResource resource = resource();
        resource.setPhysicalId(ARN);

        assertSame(conflict, assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1")));
    }
}
